package com.bydmate.app.assistant.memory

import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.core.EarlierTodayEntry
import com.bydmate.app.assistant.core.EarlierTodayStore
import com.bydmate.app.assistant.fakes.FakePlaceDao
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.ports.ComfortPreference
import com.bydmate.app.assistant.ports.MemoryFact
import com.bydmate.app.assistant.ports.MemoryTopic
import com.bydmate.app.assistant.ports.PlaceSlot
import com.bydmate.app.assistant.ports.PlaceSlotSaveOutcome
import com.bydmate.app.assistant.ports.PlaceSlotWrite
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.RememberOutcome
import com.bydmate.app.assistant.services.MemoryEventSink
import com.bydmate.app.assistant.services.MemoryService
import com.bydmate.app.assistant.services.SavedPlacesService
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.repository.PlaceRepository
import io.mockk.mockk
import java.util.TimeZone
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P3-U1 memory v3 against the real store/service over fakes (Section 4.12): slot linking,
 * comfort preferences, fact ids/limit/duplicates, the 3 KB prompt block, Settings events and
 * the legacy migration. Adversarial angles: id reuse after forget-all, silent eviction,
 * duplicate Places on re-save, events for no-ops, and migration overwriting live data.
 */
@Suppress("LargeClass") // one memory suite (slots, facts, prompt block, migration) over one shared fixture
class MemoryStoreServiceTest {

    private class Fixture(
        val prefs: FakeSharedPreferences = FakeSharedPreferences(),
        val placeDao: FakePlaceDao = FakePlaceDao(),
        language: () -> com.bydmate.app.voice.VoiceLanguage = { com.bydmate.app.voice.VoiceLanguage.EN },
    ) {
        val settings = AssistantSettings(prefs)
        val repository = PlaceRepository(placeDao, mockk(relaxed = true))
        val store = MemoryStore(prefs, settings, repository, clock = { NOW_MS }, language = language)
        val events = mutableListOf<ConversationEvent>()
        val sink = MemoryEventSink { event -> events += event }
        val earlierToday = EarlierTodayStore(prefs, clock = { NOW_MS }, timeZone = TimeZone.getTimeZone("UTC"))
        val service = MemoryService(store, sink, earlierToday, clock = { NOW_MS })

        companion object {
            const val NOW_MS = 1_700_000_000_000L
        }
    }

    // --- Place slots ---

    @Test
    fun `slot with coordinates creates a linked Place and updating it keeps the Place id`() = runTest {
        val f = Fixture()

        val first = f.store.savePlaceSlot(
            PlaceSlotWrite("home", "Keizersgracht 1, Amsterdam", 52.37, 4.89, source = "driver"),
        )
        val saved = (first as PlaceSlotSaveOutcome.Saved).slot
        assertNotNull("slot must link to a created Place", saved.placeId)
        assertEquals(1, f.placeDao.getAllSnapshot().size)

        val second = f.store.savePlaceSlot(
            PlaceSlotWrite("home", "Keizersgracht 2, Amsterdam", 52.38, 4.90, source = "driver"),
        )
        val updated = (second as PlaceSlotSaveOutcome.Saved).slot
        assertEquals("re-save must update the linked Place in place", saved.placeId, updated.placeId)
        val rows = f.placeDao.getAllSnapshot()
        assertEquals("no duplicate Place may be created", 1, rows.size)
        assertEquals(52.38, rows.single().lat, 1e-9)
        assertEquals(4.90, rows.single().lon, 1e-9)
    }

    @Test
    fun `slot reuses an existing Place with the localized slot name`() = runTest {
        val f = Fixture()
        val seeded = f.placeDao.seed(PlaceEntity(name = "Home", lat = 1.0, lon = 2.0))

        val outcome = f.store.savePlaceSlot(
            PlaceSlotWrite("home", "Home street", 52.0, 5.0, source = "driver"),
        )

        val saved = (outcome as PlaceSlotSaveOutcome.Saved).slot
        assertEquals("same-name Place must be reused, not duplicated", seeded.id, saved.placeId)
        assertEquals(1, f.placeDao.getAllSnapshot().size)
    }

    @Test
    fun `text-only slot stores no coordinates and creates no Place`() = runTest {
        val f = Fixture()

        val outcome = f.store.savePlaceSlot(
            PlaceSlotWrite("home", "A farmhouse near the lake", null, null, source = "driver"),
        )

        val saved = (outcome as PlaceSlotSaveOutcome.Saved).slot
        assertNull(saved.lat)
        assertNull(saved.lon)
        assertNull("text-only slot must not link a Place", saved.placeId)
        assertTrue("no Place row may be created", f.placeDao.getAllSnapshot().isEmpty())
        assertEquals(
            "A farmhouse near the lake",
            f.store.placeSlot("home")?.address,
        )
    }

    @Test
    fun `slot without address and without coordinates fails and stores nothing`() = runTest {
        val f = Fixture()

        val outcome = f.store.savePlaceSlot(
            PlaceSlotWrite("home", "  ", null, null, source = "driver"),
        )

        assertEquals(PlaceSlotSaveOutcome.Failure(PortFailure.FAILED), outcome)
        assertNull(f.store.placeSlot("home"))
    }

    @Test
    fun `clearing a slot leaves the linked Place untouched`() = runTest {
        val f = Fixture()
        f.store.savePlaceSlot(PlaceSlotWrite("home", "Home street", 52.0, 5.0, source = "driver"))
        val placeId = f.store.placeSlot("home")!!.placeId!!

        assertTrue(f.store.clearPlaceSlot("home"))

        assertNull(f.store.placeSlot("home"))
        assertNotNull("the saved Place must survive slot clearing", f.placeDao.getById(placeId))
        assertFalse("clearing a missing slot reports false", f.store.clearPlaceSlot("home"))
    }

    @Test
    fun `place repository failure fails the slot save and stores nothing`() = runTest {
        val f = Fixture()
        f.placeDao.failNextWrite = true

        val outcome = f.store.savePlaceSlot(
            PlaceSlotWrite("home", "Home street", 52.0, 5.0, source = "driver"),
        )

        assertEquals(PlaceSlotSaveOutcome.Failure(PortFailure.FAILED), outcome)
        assertNull(f.store.placeSlot("home"))
    }

    @Test
    fun `extra slots keep canonical order after home and work`() = runTest {
        val f = Fixture()
        f.store.savePlaceSlot(PlaceSlotWrite("gym", "Gym street", source = "driver"))
        f.store.savePlaceSlot(PlaceSlotWrite("work", "Work street", source = "driver"))
        f.store.savePlaceSlot(PlaceSlotWrite("home", "Home street", source = "driver"))

        assertEquals(listOf("home", "work", "gym"), f.store.placeSlots().map { it.label })
    }

    // --- Comfort preferences ---

    @Test
    fun `comfort set reports saved then updated and clear removes it`() {
        val f = Fixture()

        assertEquals(
            RememberOutcome.Saved(null),
            f.store.setComfort(ComfortPreference.CLIMATE, "21 degrees", source = "driver"),
        )
        assertEquals(
            RememberOutcome.Updated(null),
            f.store.setComfort(ComfortPreference.CLIMATE, "22 degrees", source = "driver"),
        )
        assertEquals("22 degrees", f.store.comfortText(ComfortPreference.CLIMATE))

        assertTrue(f.store.clearComfort(ComfortPreference.CLIMATE))
        assertNull(f.store.comfortText(ComfortPreference.CLIMATE))
        assertFalse(f.store.clearComfort(ComfortPreference.CLIMATE))
    }

    @Test
    fun `blank comfort text is rejected without storing`() {
        val f = Fixture()

        assertEquals(
            RememberOutcome.Failure(PortFailure.FAILED),
            f.store.setComfort(ComfortPreference.SEAT, "   ", source = "driver"),
        )
        assertNull(f.store.comfortText(ComfortPreference.SEAT))
    }

    // --- Facts ---

    @Test
    fun `fact ids are monotonic and never reused after forget-all`() {
        val f = Fixture()
        val first = f.store.rememberFact("Wife: Anna", MemoryTopic.PERSON, source = "driver")
        val second = f.store.rememberFact("Dog: Rex", MemoryTopic.PERSON, source = "driver")
        assertEquals(RememberOutcome.Saved("m1"), first)
        assertEquals(RememberOutcome.Saved("m2"), second)

        f.store.forgetAll()

        val third = f.store.rememberFact("Cat: Minoes", MemoryTopic.PERSON, source = "driver")
        assertEquals("ids must not be reused after forget-all", RememberOutcome.Saved("m3"), third)
    }

    @Test
    fun `duplicate fact text matches ignoring case and topic`() {
        val f = Fixture()
        f.store.rememberFact("Likes tea", MemoryTopic.PREFERENCE, source = "driver")

        val outcome = f.store.rememberFact("LIKES TEA", MemoryTopic.OTHER, source = "driver")

        assertEquals(RememberOutcome.Duplicate, outcome)
        assertEquals(1, f.store.facts().size)
    }

    @Test
    fun `fact text is clipped to 160 characters`() {
        val f = Fixture()
        val long = "x".repeat(500)

        f.store.rememberFact(long, MemoryTopic.OTHER, source = "driver")

        assertEquals(160, f.store.facts().single().text.length)
    }

    @Test
    fun `at the fact limit the write returns memory_full with the five oldest ids and evicts nothing`() {
        val f = Fixture()
        f.settings.setMemoryMaxFacts(5)
        repeat(5) { index ->
            f.store.rememberFact("Fact number $index", MemoryTopic.OTHER, source = "driver")
        }

        val outcome = f.store.rememberFact("One fact too many", MemoryTopic.OTHER, source = "driver")

        val full = outcome as RememberOutcome.MemoryFull
        assertEquals(listOf("m1", "m2", "m3", "m4", "m5"), full.oldestIds)
        assertEquals("nothing may be evicted silently", 5, f.store.facts().size)
        assertTrue(f.store.facts().none { it.text == "One fact too many" })
    }

    @Test
    fun `lowering the limit below the fact count keeps the facts and only blocks new ones`() {
        val f = Fixture()
        f.settings.setMemoryMaxFacts(10)
        repeat(8) { index ->
            f.store.rememberFact("Fact $index", MemoryTopic.OTHER, source = "driver")
        }
        f.settings.setMemoryMaxFacts(5)

        assertEquals(8, f.store.facts().size)
        assertTrue(
            f.store.rememberFact("overflow", MemoryTopic.OTHER, source = "driver")
                is RememberOutcome.MemoryFull,
        )
    }

    @Test
    fun `update keeps topic and source when null and rejects collisions and unknown ids`() {
        val f = Fixture()
        f.store.rememberFact("Wife: Anna", MemoryTopic.PERSON, source = "utterance one")
        f.store.rememberFact("Dog: Rex", MemoryTopic.PERSON, source = "utterance two")

        val updated = f.store.updateFact("m1", "Wife: Annemarie", topic = null, source = null)
        assertEquals(RememberOutcome.Updated("m1"), updated)
        val fact = f.store.facts().first { it.id == "m1" }
        assertEquals(MemoryTopic.PERSON, fact.topic)
        assertEquals("utterance one", fact.source)

        assertEquals(
            RememberOutcome.Duplicate,
            f.store.updateFact("m1", "dog: rex", topic = null, source = null),
        )
        assertEquals(
            RememberOutcome.Failure(PortFailure.NOT_FOUND),
            f.store.updateFact("m99", "anything", topic = null, source = null),
        )
    }

    @Test
    fun `forgetting an empty store records no change`() {
        val f = Fixture()

        f.store.forgetAll()

        assertTrue(f.store.conversationChanges().isEmpty())
        assertEquals(0, f.store.recordedChangeCount())
    }

    @Test
    fun `memory survives a store rebuild over the same prefs`() = runTest {
        val f = Fixture()
        f.store.rememberFact("Wife: Anna", MemoryTopic.PERSON, source = "driver")
        f.store.setComfort(ComfortPreference.CLIMATE, "21 degrees", source = "driver")
        f.store.savePlaceSlot(PlaceSlotWrite("home", "Home street", source = "driver"))

        val rebuilt = MemoryStore(f.prefs, f.settings, f.repository, clock = { Fixture.NOW_MS })

        assertEquals(listOf("Wife: Anna"), rebuilt.facts().map { it.text })
        assertEquals("21 degrees", rebuilt.comfortText(ComfortPreference.CLIMATE))
        assertEquals("Home street", rebuilt.placeSlot("home")?.address)
    }

    // --- Prompt block ---

    /** Fills the store with ~40-char Cyrillic facts until the next one no longer fits the block. */
    private fun fillFactsUntilBlockFull(f: Fixture): RememberOutcome.MemoryFull {
        f.settings.setMemoryMaxFacts(50)
        for (index in 0 until 50) {
            val text = "F$index-" + "\u0416".repeat(36)
            when (val outcome = f.store.rememberFact(text, MemoryTopic.OTHER, source = "driver")) {
                is RememberOutcome.MemoryFull -> return outcome
                is RememberOutcome.Saved -> Unit
                else -> error("unexpected outcome while filling facts: $outcome")
            }
        }
        error("block budget was never reached")
    }

    @Test
    fun `rememberFact returns memory_full at the block budget and evicts nothing`() {
        val f = Fixture()
        val outcomes = mutableListOf<RememberOutcome>()
        // 160-char Cyrillic facts: 2 bytes per char, so the block budget bites well below 40 facts.
        val texts = (0 until 40).map { index ->
            buildString {
                append("Fact-$index ")
                repeat(30) { append("\u0416") }
            }
        }
        var refusedText: String? = null
        for (text in texts) {
            val outcome = f.store.rememberFact(text, MemoryTopic.OTHER, source = "driver")
            outcomes += outcome
            if (outcome is RememberOutcome.MemoryFull) {
                refusedText = text
                break
            }
        }

        val full = outcomes.filterIsInstance<RememberOutcome.MemoryFull>().singleOrNull()
        assertNotNull("a fact write must be refused at the block budget, outcomes=$outcomes", full)
        assertEquals(
            "hint lists the five oldest stored ids",
            f.store.facts().take(5).map { it.id },
            full!!.oldestIds,
        )
        assertTrue("the fact limit was not reached", f.store.facts().size < 40)
        assertTrue("the refused fact is not stored", f.store.facts().none { it.text == refusedText })

        val block = f.store.promptBlock()
        assertTrue("block is ${block.toByteArray(Charsets.UTF_8).size} bytes", block.toByteArray(Charsets.UTF_8).size <= 3072)
        assertTrue(block.startsWith(MemoryPromptBlock.HEADER))
        // No silent drop: every stored fact is rendered, oldest first included.
        assertTrue("every stored fact must render", f.store.facts().all { block.contains(it.text) })
        assertTrue("oldest fact renders", block.contains("Fact-0 "))
        assertTrue("newest stored fact renders", block.contains(f.store.facts().last().text))
    }

    @Test
    fun `prompt block never drops facts even when a legacy snapshot alone exceeds the budget`() {
        val facts = (0 until 40).map { index ->
            MemoryFact(
                id = "m$index",
                topic = MemoryTopic.OTHER,
                text = "Fact-$index " + "\u0416".repeat(30),
                source = "driver",
                createdAtMs = 0L,
                updatedAtMs = 0L,
            )
        }
        val snapshot = MemorySnapshot(
            places = listOf(
                PlaceSlot(label = "home", address = "H".repeat(100)),
                PlaceSlot(label = "work", address = "W".repeat(100)),
                PlaceSlot(label = "cottage", address = "C".repeat(600)),
                PlaceSlot(label = "gym", address = "G".repeat(600)),
            ),
            comfort = mapOf(ComfortPreference.CLIMATE to "M".repeat(100)),
            facts = facts,
        )

        val block = MemoryPromptBlock.render(snapshot)

        // Trimming order: extra places first, then comfort; facts are never dropped, so this
        // pre-guard snapshot renders over budget with every fact intact.
        assertTrue(
            "legacy snapshot renders over budget: ${block.toByteArray(Charsets.UTF_8).size} bytes",
            block.toByteArray(Charsets.UTF_8).size > MemoryPromptBlock.MAX_BLOCK_BYTES,
        )
        assertTrue("every fact survives, oldest included", facts.all { block.contains(it.text) })
        assertTrue(block.contains("Fact-0 "))
        assertTrue(block.contains("Fact-39"))
        assertTrue("home and work slots always stay", block.contains("home =") && block.contains("work ="))
        assertFalse("extra places are trimmed before facts", block.contains("gym =") || block.contains("cottage ="))
        assertFalse("comfort is trimmed before facts", block.contains("climate ="))
        assertFalse("fits must report the over-budget snapshot", MemoryPromptBlock.fits(snapshot))
        assertFalse(MemoryPromptBlock.fitsComfort(snapshot))
    }

    @Test
    fun `fits trims extra places and comfort while fitsComfort keeps the full comfort line`() {
        val smallFacts = listOf(
            MemoryFact(id = "m1", topic = MemoryTopic.OTHER, text = "Likes tea", source = "driver", createdAtMs = 0L, updatedAtMs = 0L),
        )
        // Untrimmed block is ~4.9 KB (> 3,072): render must drop the cottage extra place to
        // fit, after which the full comfort line (~2.3 KB total) fits and stays.
        val withHugeExtra = MemorySnapshot(
            places = listOf(
                PlaceSlot(label = "home", address = "H".repeat(100)),
                PlaceSlot(label = "cottage", address = "C".repeat(2_600)),
            ),
            comfort = mapOf(ComfortPreference.CLIMATE to "M".repeat(2_000)),
            facts = smallFacts,
        )
        assertTrue("extra place trims away", MemoryPromptBlock.fits(withHugeExtra))
        assertTrue("comfort still fits once extras are excluded", MemoryPromptBlock.fitsComfort(withHugeExtra))
        val renderedHugeExtra = MemoryPromptBlock.render(withHugeExtra)
        assertFalse("cottage trimmed out", renderedHugeExtra.contains("cottage ="))
        assertTrue("comfort retained once the block fits", renderedHugeExtra.contains("climate ="))

        val withHugeComfort = withHugeExtra.copy(
            comfort = mapOf(ComfortPreference.CLIMATE to "M".repeat(2_900)),
        )
        assertTrue("comfort trims away in the plain fits check", MemoryPromptBlock.fits(withHugeComfort))
        assertFalse("fitsComfort refuses a comfort line that would be trimmed out", MemoryPromptBlock.fitsComfort(withHugeComfort))
    }

    @Test
    fun `updateFact that would overflow the block returns memory_full and keeps the stored fact`() {
        val f = Fixture()
        val full = fillFactsUntilBlockFull(f)
        val original = f.store.facts().first { it.id == "m1" }.text

        val outcome = f.store.updateFact("m1", "U-" + "\u0416".repeat(158), topic = null, source = null)

        assertEquals(RememberOutcome.MemoryFull(full.oldestIds), outcome)
        assertEquals("the stored fact is unchanged", original, f.store.facts().first { it.id == "m1" }.text)
        assertTrue("no fact was evicted", f.store.facts().all { f.store.promptBlock().contains(it.text) })
    }

    @Test
    fun `savePlaceSlot at the block budget returns MemoryFull stores nothing creates no Place and retries after freeing space`() = runTest {
        val f = Fixture()
        val full = fillFactsUntilBlockFull(f)
        val longAddress = "\u0414".repeat(160)

        val outcome = f.store.savePlaceSlot(
            PlaceSlotWrite("home", longAddress, 52.0, 5.0, source = "driver"),
        )

        assertEquals(PlaceSlotSaveOutcome.MemoryFull(full.oldestIds), outcome)
        assertNull("nothing may be stored", f.store.placeSlot("home"))
        assertTrue("no Place may be created for a refused slot", f.placeDao.getAllSnapshot().isEmpty())

        // Freeing three facts makes room again: the same write now saves and links its Place.
        repeat(3) { index -> f.store.forgetFact("m${index + 1}") }
        val retry = f.store.savePlaceSlot(
            PlaceSlotWrite("home", longAddress, 52.0, 5.0, source = "driver"),
        )
        val saved = (retry as? PlaceSlotSaveOutcome.Saved)?.slot
        assertNotNull("retry after freeing space must save, got $retry", saved)
        assertEquals(longAddress, saved!!.address)
        assertEquals(1, f.placeDao.getAllSnapshot().size)
    }

    @Test
    fun `extra place slot at the block budget returns MemoryFull stores nothing creates no Place and retries after freeing space`() = runTest {
        val f = Fixture()
        val full = fillFactsUntilBlockFull(f)
        val longAddress = "\u0414".repeat(160)

        val outcome = f.store.savePlaceSlot(
            PlaceSlotWrite("gym", longAddress, 52.0, 5.0, source = "driver"),
        )

        assertEquals(PlaceSlotSaveOutcome.MemoryFull(full.oldestIds), outcome)
        assertNull("nothing may be stored", f.store.placeSlot("gym"))
        assertTrue("no Place may be created for a refused extra slot", f.placeDao.getAllSnapshot().isEmpty())
        assertFalse("the refused slot must not silently vanish from the block", f.store.promptBlock().contains("gym ="))

        // Freeing three facts makes room again: the same write now saves, links its Place,
        // and the written slot itself is rendered (never the slot trimmed to make room).
        repeat(3) { index -> f.store.forgetFact("m${index + 1}") }
        val retry = f.store.savePlaceSlot(
            PlaceSlotWrite("gym", longAddress, 52.0, 5.0, source = "driver"),
        )
        val saved = (retry as? PlaceSlotSaveOutcome.Saved)?.slot
        assertNotNull("retry after freeing space must save, got $retry", saved)
        assertEquals(longAddress, saved!!.address)
        assertEquals(1, f.placeDao.getAllSnapshot().size)
        assertTrue("the saved extra slot is rendered", f.store.promptBlock().contains("gym ="))
    }

    @Test
    fun `written extra sorting after a rendered extra is refused while one sorting before it saves and renders`() = runTest {
        val f = Fixture()
        // A long-address extra that is rendered while the block is small.
        assertTrue(
            f.store.savePlaceSlot(PlaceSlotWrite("cottage", "C".repeat(200), source = "driver")) is PlaceSlotSaveOutcome.Saved,
        )
        assertTrue(f.store.promptBlock().contains("cottage ="))
        fillFactsUntilBlockFull(f)
        f.store.forgetFact("m1")
        val placesBefore = f.placeDao.getAllSnapshot().size

        // "gym" sorts after "cottage": render would drop the written slot itself first, so
        // the write is refused (no silent omission), storing nothing and creating no Place.
        val refused = f.store.savePlaceSlot(
            PlaceSlotWrite("gym", "\u0414".repeat(160), 52.0, 5.0, source = "driver"),
        )
        assertTrue("expected MemoryFull, got $refused", refused is PlaceSlotSaveOutcome.MemoryFull)
        assertNull(f.store.placeSlot("gym"))
        assertEquals("a refused write creates no Place", placesBefore, f.placeDao.getAllSnapshot().size)

        // "cabin" sorts before "cottage": render trims the older extra instead, so the
        // written slot saves and is rendered.
        val saved = f.store.savePlaceSlot(
            PlaceSlotWrite("cabin", "Cabin road 1", source = "driver"),
        )
        assertTrue("expected Saved, got $saved", saved is PlaceSlotSaveOutcome.Saved)
        val block = f.store.promptBlock()
        assertTrue("the written earlier-sorting slot renders", block.contains("cabin ="))
        assertFalse("the later-sorting older extra is the one trimmed", block.contains("cottage ="))
        assertFalse(block.contains("gym ="))
        assertNotNull("the trimmed older extra stays stored", f.store.placeSlot("cottage"))
    }

    @Test
    fun `setComfort that would be trimmed from the block returns memory_full and keeps the old value`() {
        val f = Fixture()
        assertEquals(
            RememberOutcome.Saved(null),
            f.store.setComfort(ComfortPreference.CLIMATE, "21 degrees", source = "driver"),
        )
        val full = fillFactsUntilBlockFull(f)

        val outcome = f.store.setComfort(
            ComfortPreference.CLIMATE,
            "\u0414".repeat(160),
            source = "driver",
        )

        assertEquals(RememberOutcome.MemoryFull(full.oldestIds), outcome)
        assertEquals("the stored comfort is unchanged", "21 degrees", f.store.comfortText(ComfortPreference.CLIMATE))

        repeat(3) { index -> f.store.forgetFact("m${index + 1}") }
        assertEquals(
            RememberOutcome.Updated(null),
            f.store.setComfort(ComfortPreference.CLIMATE, "22 degrees", source = "driver"),
        )
        assertEquals("22 degrees", f.store.comfortText(ComfortPreference.CLIMATE))
    }

    @Test
    fun `localized slot labels normalize to canonical slots while spoken forms stay extra slots`() = runTest {
        val f = Fixture()

        // Label tier: the Spanish Home name and the Russian Home name are slot labels.
        val casa = f.store.savePlaceSlot(PlaceSlotWrite("Casa", "Casa street 1", source = "driver"))
        assertEquals("home", (casa as PlaceSlotSaveOutcome.Saved).slot.label)
        assertEquals("Casa street 1", f.store.placeSlot("Zuhause")?.address)

        // Spoken tier: "Office" is a spoken Work form, not a slot label, so it stays an extra.
        val office = f.store.savePlaceSlot(PlaceSlotWrite("Office", "Office park 2", source = "driver"))
        assertEquals("office", (office as PlaceSlotSaveOutcome.Saved).slot.label)
        assertNull("Office must not land in the work slot", f.store.placeSlot("work"))
        assertEquals("Office park 2", f.store.placeSlot("office")?.address)
    }

    @Test
    fun `decodePlaces prefers a canonical entry over a legacy duplicate and later wins otherwise`() {
        val dom = "\u0414\u043E\u043C"
        fun prefsWith(vararg placesJson: String): FakeSharedPreferences {
            val places = placesJson.joinToString(",")
            val json = """{"v":3,"nextFactId":1,"places":[$places],"comfort":{},"facts":[],"clearedPlaces":[]}"""
            return FakeSharedPreferences().seed(AssistantSettings.KEY_MEMORY_V3, json)
        }
        fun entry(label: String, address: String) = """{"label":"$label","address":"$address","updatedAt":0}"""

        val legacyThenCanonical = Fixture(prefs = prefsWith(entry(dom, "Legacy street"), entry("home", "Canonical street")))
        assertEquals("Canonical street", legacyThenCanonical.store.placeSlot("home")?.address)

        val canonicalThenLegacy = Fixture(prefs = prefsWith(entry("home", "Canonical street"), entry(dom, "Legacy street")))
        assertEquals(
            "a later legacy duplicate must not overwrite the canonical entry",
            "Canonical street",
            canonicalThenLegacy.store.placeSlot("home")?.address,
        )

        val twoLegacy = Fixture(prefs = prefsWith(entry(dom, "First legacy"), entry("Casa", "Later legacy")))
        assertEquals("later entry wins among non-canonical duplicates", "Later legacy", twoLegacy.store.placeSlot("home")?.address)
    }

    @Test
    fun `prompt block drops extra places from the end of the ordered list`() {
        val snapshot = MemorySnapshot(
            places = listOf(
                PlaceSlot(label = "home", address = "H".repeat(200)),
                PlaceSlot(label = "work", address = "W".repeat(200)),
                PlaceSlot(label = "cottage", address = "C".repeat(1_400)),
                PlaceSlot(label = "gym", address = "G".repeat(1_400)),
            ),
            comfort = mapOf(
                ComfortPreference.CLIMATE to "M".repeat(100),
                ComfortPreference.SEAT to "S".repeat(100),
            ),
        )

        val block = MemoryPromptBlock.render(snapshot)

        assertTrue(block.toByteArray(Charsets.UTF_8).size <= MemoryPromptBlock.MAX_BLOCK_BYTES)
        assertFalse("the last extra (gym) is dropped first", block.contains("gym ="))
        assertTrue("earlier extras stay", block.contains("cottage ="))
        assertTrue(block.contains("home ="))
        assertTrue("comfort untouched while extras remain", block.contains("climate =") && block.contains("seat ="))
    }

    @Test
    fun `prompt block drops the last comfort key only after places cannot shrink`() {
        val snapshot = MemorySnapshot(
            places = listOf(PlaceSlot(label = "home", address = "H".repeat(100))),
            comfort = mapOf(
                ComfortPreference.CLIMATE to "M".repeat(1_900),
                ComfortPreference.SEAT to "S".repeat(1_900),
            ),
        )

        val block = MemoryPromptBlock.render(snapshot)

        assertTrue(block.toByteArray(Charsets.UTF_8).size <= MemoryPromptBlock.MAX_BLOCK_BYTES)
        assertTrue(block.contains("home ="))
        assertTrue("earlier comfort key stays", block.contains("climate ="))
        assertFalse("last comfort key is dropped", block.contains("seat ="))
    }

    @Test
    fun `empty memory renders a blank prompt block`() {
        val f = Fixture()
        assertEquals("", f.store.promptBlock())
    }

    // --- MemoryService settings events ---

    @Test
    fun `settings edits emit one memory_changed event per recorded change and none for no-ops`() {
        val f = Fixture()

        val added = f.service.settingsAddFact("Wife: Anna", MemoryTopic.PERSON)
        assertTrue(added is RememberOutcome.Saved)
        assertEquals(1, f.events.size)
        assertTrue(f.events.single().text.startsWith("memory changed in Settings:"))
        assertTrue(f.events.single().text.contains("Wife: Anna"))

        val duplicate = f.service.settingsAddFact("wife: anna", MemoryTopic.OTHER)
        assertEquals(RememberOutcome.Duplicate, duplicate)
        assertEquals("a duplicate must not emit an event", 1, f.events.size)

        val missing = f.service.settingsDeleteFact("m99")
        assertEquals(com.bydmate.app.assistant.ports.ForgetOutcome.NotFound, missing)
        assertEquals("a missing delete must not emit an event", 1, f.events.size)
    }

    @Test
    fun `settings fact source is recorded and updates keep the stored source`() {
        val f = Fixture()
        val added = f.service.settingsAddFact("Wife: Anna", MemoryTopic.PERSON) as RememberOutcome.Saved

        f.service.settingsUpdateFact(added.id!!, "Wife: Annemarie", null)

        val fact = f.store.facts().single()
        assertEquals(MemoryService.SOURCE_FROM_SETTINGS, fact.source)
        assertEquals("Wife: Annemarie", fact.text)
    }

    @Test
    fun `settings forget-all clears digests and emits only when something was held`() {
        val f = Fixture()
        f.earlierToday.remember(
            EarlierTodayEntry(atMs = Fixture.NOW_MS, driver = "call mom", answer = "calling"),
        )
        f.store.rememberFact("Wife: Anna", MemoryTopic.PERSON, source = "driver")
        f.events.clear()

        f.service.settingsForgetAll()

        assertTrue(f.store.facts().isEmpty())
        assertTrue("digests must be cleared", f.earlierToday.entries(Fixture.NOW_MS).isEmpty())
        assertEquals(1, f.events.size)

        f.events.clear()
        f.service.settingsForgetAll()
        assertTrue("forget-all on empty memory must not emit", f.events.isEmpty())
    }

    @Test
    fun `concurrent settings saves each emit exactly their own event`() = runTest {
        val f = Fixture()

        val first = async { f.service.settingsAddFact("Fact alpha", MemoryTopic.OTHER) }
        val second = async { f.service.settingsAddFact("Fact beta", MemoryTopic.OTHER) }
        first.await()
        second.await()

        assertEquals(2, f.events.size)
        val texts = f.events.map { it.text }.toSet()
        assertTrue(texts.any { it.contains("Fact alpha") })
        assertTrue(texts.any { it.contains("Fact beta") })
        assertEquals(2, f.store.facts().size)
    }

    @Test
    fun `settings place save emits an event and clear leaves the Place`() = runTest {
        val f = Fixture()

        val outcome = f.service.settingsSavePlaceSlot(
            PlaceSlotWrite("home", "Home street", 52.0, 5.0, source = "settings"),
        )
        assertTrue(outcome is PlaceSlotSaveOutcome.Saved)
        assertEquals(1, f.events.size)

        assertTrue(f.service.settingsClearPlaceSlot("home"))
        assertEquals(2, f.events.size)
        assertEquals(1, f.placeDao.getAllSnapshot().size)
    }

    // --- SavedPlacesService ---

    @Test
    fun `saved places find prefers exact match over contains and reports misses`() = runTest {
        val f = Fixture()
        val service = SavedPlacesService(f.repository)
        f.placeDao.seed(PlaceEntity(name = "Home", lat = 52.0, lon = 5.0))
        f.placeDao.seed(PlaceEntity(name = "Home Gym", lat = 52.1, lon = 5.1))

        val exact = service.findSavedPlace("home")
        assertTrue(exact is com.bydmate.app.assistant.ports.SavedPlaceOutcome.Found)
        assertEquals(
            "Home",
            (exact as com.bydmate.app.assistant.ports.SavedPlaceOutcome.Found).place.name,
        )

        val partial = service.findSavedPlace("gym")
        assertEquals(
            "Home Gym",
            (partial as com.bydmate.app.assistant.ports.SavedPlaceOutcome.Found).place.name,
        )

        assertEquals(
            com.bydmate.app.assistant.ports.SavedPlaceOutcome.NotFound,
            service.findSavedPlace("airport"),
        )
        assertEquals(
            com.bydmate.app.assistant.ports.SavedPlaceOutcome.NotFound,
            service.findSavedPlace("   "),
        )
    }

    @Test
    fun `saved places repository failure maps to typed failure`() = runTest {
        val f = Fixture()
        f.placeDao.failReads = true
        val service = SavedPlacesService(f.repository)

        assertEquals(
            com.bydmate.app.assistant.ports.SavedPlaceOutcome.Failure(PortFailure.FAILED),
            service.findSavedPlace("home"),
        )
    }

    // --- Migration ---

    @Test
    fun `migration imports v1 free facts with the migrated source`() = runTest {
        val f = Fixture()
        f.prefs.seed(
            MemoryMigration.KEY_LEGACY_MEMORY,
            """["Wife: Anna", "Likes tea"]""",
        )
        f.prefs.seed(MemoryMigration.KEY_LEGACY_DAY_MEMORY, "yesterday digest")

        val migrated = MemoryMigration(f.prefs, f.store, f.repository, clock = { Fixture.NOW_MS })
            .migrateIfNeeded()

        assertTrue(migrated)
        val facts = f.store.facts()
        assertEquals(listOf("Wife: Anna", "Likes tea"), facts.map { it.text })
        assertTrue(facts.all { it.source == MemoryStore.SOURCE_MIGRATED })
        assertTrue(f.prefs.getBoolean(MemoryMigration.KEY_MIGRATION_DONE, false))
        assertFalse(
            "legacy keys are deleted after a successful migration (A7)",
            f.prefs.contains(MemoryMigration.KEY_LEGACY_MEMORY),
        )
        assertFalse(
            "the day-memory key is deleted on the successful-import path too (A7)",
            f.prefs.contains(MemoryMigration.KEY_LEGACY_DAY_MEMORY),
        )
    }

    @Test
    fun `migration imports v2 comfort and pinned slots as facts`() = runTest {
        val f = Fixture()
        f.prefs.seed(
            MemoryMigration.KEY_LEGACY_MEMORY,
            """
            {"v":2,"nextId":9,"slots":{
              "climate_pref":"21 degrees","seat_pref":"heated seat on",
              "name":"Anna de Vries","charge_pref":"charge at home","nav_pref":"avoid tolls"
            },"facts":[{"id":"m3","text":"Dog: Rex","at":123}]}
            """.trimIndent(),
        )

        val migrated = MemoryMigration(f.prefs, f.store, f.repository, clock = { Fixture.NOW_MS })
            .migrateIfNeeded()

        assertTrue(migrated)
        assertEquals("21 degrees", f.store.comfortText(ComfortPreference.CLIMATE))
        assertEquals("heated seat on", f.store.comfortText(ComfortPreference.SEAT))
        val texts = f.store.facts().map { it.text }
        assertTrue("Driver name: Anna de Vries" in texts)
        assertTrue("Charging preference: charge at home" in texts)
        assertTrue("Navigation preference: avoid tolls" in texts)
        assertTrue("Dog: Rex" in texts)
    }

    @Test
    fun `migration links Home and Work places in voice languages and legacy Russian names`() = runTest {
        val f = Fixture()
        // Legacy RU names written as escapes (AV-11 keeps sources free of Cyrillic literals).
        val dom = "\u0414\u043e\u043c"
        val rabota = "\u0420\u0430\u0431\u043e\u0442\u0430"
        val home = f.placeDao.seed(PlaceEntity(name = dom, lat = 52.0, lon = 5.0))
        val work = f.placeDao.seed(PlaceEntity(name = rabota, lat = 52.2, lon = 5.2))
        f.prefs.seed(MemoryMigration.KEY_LEGACY_MEMORY, """["Wife: Anna"]""")

        MemoryMigration(f.prefs, f.store, f.repository, clock = { Fixture.NOW_MS }).migrateIfNeeded()

        val homeSlot = f.store.placeSlot("home")!!
        assertEquals(home.id, homeSlot.placeId)
        assertEquals(52.0, homeSlot.lat)
        val workSlot = f.store.placeSlot("work")!!
        assertEquals(work.id, workSlot.placeId)
        assertEquals(52.2, workSlot.lat)
    }

    @Test
    fun `migration links Home and Work places named in a non-English voice language`() = runTest {
        val f = Fixture()
        // German voice-language names for the home/work shortcuts (VoiceOverlayText de strings).
        val home = f.placeDao.seed(PlaceEntity(name = "Zuhause", lat = 52.5, lon = 13.4))
        val work = f.placeDao.seed(PlaceEntity(name = "Arbeit", lat = 52.6, lon = 13.5))
        f.prefs.seed(MemoryMigration.KEY_LEGACY_MEMORY, """["Wife: Anna"]""")

        MemoryMigration(f.prefs, f.store, f.repository, clock = { Fixture.NOW_MS }).migrateIfNeeded()

        assertEquals(home.id, f.store.placeSlot("home")!!.placeId)
        assertEquals(52.5, f.store.placeSlot("home")!!.lat)
        assertEquals(work.id, f.store.placeSlot("work")!!.placeId)
        assertEquals(52.6, f.store.placeSlot("work")!!.lat)
    }

    @Test
    fun `migration links localized label names but not spoken-only forms`() = runTest {
        val f = Fixture()
        // Label tier (Spanish Home name links the home slot) vs spoken tier ("Office" is a
        // spoken Work form, not a Work slot label, so it must not link the work slot).
        val casa = f.placeDao.seed(PlaceEntity(name = "Casa", lat = 52.0, lon = 5.0))
        f.placeDao.seed(PlaceEntity(name = "Office", lat = 52.2, lon = 5.2))
        val migration = MemoryMigration(f.prefs, f.store, f.repository, clock = { Fixture.NOW_MS })

        migration.migrateIfNeeded()

        assertEquals(casa.id, f.store.placeSlot("home")!!.placeId)
        assertNull("a spoken-only Work form must not link the work slot", f.store.placeSlot("work"))
    }

    @Test
    fun `corrupt v3 json decodes to an empty but usable store`() {
        val prefs = FakeSharedPreferences().seed(AssistantSettings.KEY_MEMORY_V3, "{not json")
        val f = Fixture(prefs = prefs)

        assertTrue(f.store.snapshot().isEmpty)
        val outcome = f.store.rememberFact("Still works", MemoryTopic.OTHER, source = "driver")

        assertTrue(outcome is RememberOutcome.Saved)
        assertEquals(listOf("Still works"), f.store.facts().map { it.text })
    }

    @Test
    fun `migration is idempotent and never overwrites existing v3 data`() = runTest {
        val f = Fixture()
        f.store.rememberFact("Wife: Anna", MemoryTopic.PERSON, source = "driver utterance")
        f.store.setComfort(ComfortPreference.CLIMATE, "20 degrees", source = "driver")
        f.prefs.seed(
            MemoryMigration.KEY_LEGACY_MEMORY,
            """{"v":2,"slots":{"climate_pref":"21 degrees"},"facts":[{"id":"m1","text":"wife: anna"}]}""",
        )
        val migration = MemoryMigration(f.prefs, f.store, f.repository, clock = { Fixture.NOW_MS })

        migration.migrateIfNeeded()
        migration.migrateIfNeeded()

        // The pre-existing fact keeps its driver source (not "(migrated)"), no duplicate appears.
        assertEquals(1, f.store.facts().size)
        assertEquals("driver utterance", f.store.facts().single().source)
        assertEquals("20 degrees", f.store.comfortText(ComfortPreference.CLIMATE))
    }

    @Test
    fun `migration retries when the place repository fails and does not mark done`() = runTest {
        val f = Fixture()
        f.prefs.seed(MemoryMigration.KEY_LEGACY_MEMORY, """["Wife: Anna"]""")
        f.placeDao.failReads = true
        val migration = MemoryMigration(f.prefs, f.store, f.repository, clock = { Fixture.NOW_MS })

        assertFalse(migration.migrateIfNeeded())
        assertFalse(f.prefs.getBoolean(MemoryMigration.KEY_MIGRATION_DONE, false))
        assertTrue(f.store.facts().isEmpty())

        f.placeDao.failReads = false
        assertTrue(migration.migrateIfNeeded())
        assertEquals(listOf("Wife: Anna"), f.store.facts().map { it.text })
    }

    @Test
    fun `migration without any legacy data links saved Home and Work places and marks done`() = runTest {
        // A7: drivers who never had legacy agent_memory still get Home/Work linked at
        // startup from their saved Places, keeping the existing Place ids.
        val f = Fixture()
        val home = f.placeDao.seed(PlaceEntity(name = "Home", lat = 52.0, lon = 5.0))
        val work = f.placeDao.seed(PlaceEntity(name = "Work", lat = 52.2, lon = 5.2))
        val migration = MemoryMigration(f.prefs, f.store, f.repository, clock = { Fixture.NOW_MS })

        assertTrue(migration.migrateIfNeeded())

        assertEquals(home.id, f.store.placeSlot("home")!!.placeId)
        assertEquals(52.0, f.store.placeSlot("home")!!.lat)
        assertEquals(work.id, f.store.placeSlot("work")!!.placeId)
        assertEquals(2, f.placeDao.getAllSnapshot().size)
        assertTrue(f.prefs.getBoolean(MemoryMigration.KEY_MIGRATION_DONE, false))

        // Idempotent: a second startup adds nothing and creates no duplicate Places.
        assertFalse(migration.migrateIfNeeded())
        assertEquals(2, f.placeDao.getAllSnapshot().size)
    }

    @Test
    fun `migration without legacy data links the legacy Russian Home and Work names`() = runTest {
        val f = Fixture()
        val dom = "\u0414\u043e\u043c"
        val rabota = "\u0420\u0430\u0431\u043e\u0442\u0430"
        val home = f.placeDao.seed(PlaceEntity(name = dom, lat = 52.0, lon = 5.0))
        val work = f.placeDao.seed(PlaceEntity(name = rabota, lat = 52.2, lon = 5.2))

        MemoryMigration(f.prefs, f.store, f.repository, clock = { Fixture.NOW_MS }).migrateIfNeeded()

        assertEquals(home.id, f.store.placeSlot("home")!!.placeId)
        assertEquals(work.id, f.store.placeSlot("work")!!.placeId)
    }

    @Test
    fun `migration keeps linking until both slots are set`() = runTest {
        // The link runs on every startup while a slot is open, so a Home place saved
        // later still links on the next run (A7).
        val f = Fixture()
        val work = f.placeDao.seed(PlaceEntity(name = "Work", lat = 52.2, lon = 5.2))
        val migration = MemoryMigration(f.prefs, f.store, f.repository, clock = { Fixture.NOW_MS })

        assertTrue(migration.migrateIfNeeded())
        assertNull(f.store.placeSlot("home"))
        assertEquals(work.id, f.store.placeSlot("work")!!.placeId)

        val home = f.placeDao.seed(PlaceEntity(name = "Home", lat = 52.0, lon = 5.0))
        assertTrue(migration.migrateIfNeeded())
        assertEquals(home.id, f.store.placeSlot("home")!!.placeId)
    }

    @Test
    fun `migration never overwrites an existing slot`() = runTest {
        val f = Fixture()
        f.store.savePlaceSlot(
            PlaceSlotWrite("home", "Existing home text", null, null, source = "driver"),
        )
        f.placeDao.seed(PlaceEntity(name = "Home", lat = 52.0, lon = 5.0))
        val work = f.placeDao.seed(PlaceEntity(name = "Work", lat = 52.2, lon = 5.2))

        MemoryMigration(f.prefs, f.store, f.repository, clock = { Fixture.NOW_MS }).migrateIfNeeded()

        val homeSlot = f.store.placeSlot("home")!!
        assertEquals("Existing home text", homeSlot.address)
        assertNull(homeSlot.lat)
        assertNull(homeSlot.placeId)
        assertEquals(work.id, f.store.placeSlot("work")!!.placeId)
    }

    @Test
    fun `cleared slot is never resurrected by the startup link`() = runTest {
        val f = Fixture()
        f.store.savePlaceSlot(PlaceSlotWrite("home", "Home street", 52.0, 5.0, source = "driver"))
        assertTrue(f.store.clearPlaceSlot("home"))
        val work = f.placeDao.seed(PlaceEntity(name = "Work", lat = 52.2, lon = 5.2))

        MemoryMigration(f.prefs, f.store, f.repository, clock = { Fixture.NOW_MS }).migrateIfNeeded()

        assertNull("an explicitly cleared slot stays cleared (A7)", f.store.placeSlot("home"))
        assertEquals(work.id, f.store.placeSlot("work")!!.placeId)
    }

    @Test
    fun `clearing a label with no slot writes nothing and does not block the link`() = runTest {
        val f = Fixture()

        assertFalse(f.store.clearPlaceSlot("home"))
        assertTrue(f.store.canAutoLinkPlaceSlot("home"))

        val home = f.placeDao.seed(PlaceEntity(name = "Home", lat = 52.0, lon = 5.0))
        MemoryMigration(f.prefs, f.store, f.repository, clock = { Fixture.NOW_MS }).migrateIfNeeded()
        assertEquals(home.id, f.store.placeSlot("home")!!.placeId)
    }

    @Test
    fun `forget-all purges the legacy keys and blocks the startup link`() = runTest {
        val f = Fixture()
        f.prefs.seed(MemoryMigration.KEY_LEGACY_MEMORY, """["Wife: Anna"]""")
        f.prefs.seed(MemoryMigration.KEY_LEGACY_DAY_MEMORY, "yesterday")
        f.prefs.seed(AssistantSettings.KEY_LEGACY_CLOSE_AFTER_COMMAND, true)
        f.store.rememberFact("Wife: Anna", MemoryTopic.PERSON, source = "driver")
        f.placeDao.seed(PlaceEntity(name = "Home", lat = 52.0, lon = 5.0))

        f.store.forgetAll()

        assertFalse(f.prefs.contains(MemoryMigration.KEY_LEGACY_MEMORY))
        assertFalse(f.prefs.contains(MemoryMigration.KEY_LEGACY_DAY_MEMORY))
        assertFalse(f.prefs.contains(AssistantSettings.KEY_LEGACY_CLOSE_AFTER_COMMAND))
        assertFalse(f.store.canAutoLinkPlaceSlot("home"))

        MemoryMigration(f.prefs, f.store, f.repository, clock = { Fixture.NOW_MS }).migrateIfNeeded()
        assertNull("forgetting everything must not resurrect Home at the next startup", f.store.placeSlot("home"))

        // Saving the slot again works despite the cleared mark (the mark is consumed).
        val saved = f.store.savePlaceSlot(
            PlaceSlotWrite("home", "New home street", 52.9, 5.9, source = "driver"),
        )
        assertTrue(saved is PlaceSlotSaveOutcome.Saved)
        assertEquals(52.9, f.store.placeSlot("home")!!.lat)
    }

    @Test
    fun `slot coordinates resolve through the linked place so a Places edit reaches navigation`() = runTest {
        val f = Fixture()
        val saved = f.store.savePlaceSlot(
            PlaceSlotWrite("home", "Home street", 52.0, 5.0, source = "driver"),
        ) as PlaceSlotSaveOutcome.Saved
        val placeId = saved.slot.placeId!!
        val row = f.placeDao.getById(placeId)!!
        f.placeDao.update(row.copy(lat = 53.0, lon = 6.0))

        val resolved = f.store.placeSlotResolved("home")!!
        assertEquals("the Places edit must win over the stored slot copy", 53.0, resolved.lat)
        assertEquals(6.0, resolved.lon)
        assertEquals("the raw stored slot copy is untouched", 52.0, f.store.placeSlot("home")!!.lat)
        val viaService = f.service.placeSlot("home") as com.bydmate.app.assistant.ports.PlaceSlotOutcome.Found
        assertEquals("navigation reads must see the edited coordinates", 53.0, viaService.slot.lat)
    }

    @Test
    fun `resolved slot falls back to the stored coordinates when the linked place is gone or unreadable`() = runTest {
        val f = Fixture()
        val saved = f.store.savePlaceSlot(
            PlaceSlotWrite("home", "Home street", 52.0, 5.0, source = "driver"),
        ) as PlaceSlotSaveOutcome.Saved
        val row = f.placeDao.getById(saved.slot.placeId!!)!!

        f.placeDao.delete(row)
        assertEquals(52.0, f.store.placeSlotResolved("home")!!.lat)

        f.placeDao.seed(row)
        f.placeDao.failReads = true
        assertEquals(
            "a failed read must fall back to the stored copy, never throw",
            52.0,
            f.store.placeSlotResolved("home")!!.lat,
        )
    }

    @Test
    fun `resolved slot falls back to stored coordinates when the linked row has invalid coordinates`() = runTest {
        val f = Fixture()
        val saved = f.store.savePlaceSlot(
            PlaceSlotWrite("home", "Home street", 52.0, 5.0, source = "driver"),
        ) as PlaceSlotSaveOutcome.Saved
        val row = f.placeDao.getById(saved.slot.placeId!!)!!
        f.placeDao.update(row.copy(lat = Double.NaN, lon = 999.0))

        assertEquals(
            "a non-finite or out-of-range row must never replace the stored copy",
            52.0,
            f.store.placeSlotResolved("home")!!.lat,
        )
        assertEquals(5.0, f.store.placeSlotResolved("home")!!.lon)
    }

    @Test
    fun `text-only slot resolves unchanged without a linked place`() = runTest {
        val f = Fixture()
        f.store.savePlaceSlot(
            PlaceSlotWrite("home", "A farmhouse near the lake", null, null, source = "driver"),
        )

        val resolved = f.store.placeSlotResolved("home")!!
        assertEquals("A farmhouse near the lake", resolved.address)
        assertNull(resolved.lat)
        assertNull(resolved.placeId)
    }

    // --- D3.3 coord_precision in memory v3 JSON ---

    @Test
    fun `v3 json without coord_precision loads as legacy and unknown values behave the same`() {
        val json = """{"v":3,"nextFactId":1,"places":[
            {"label":"home","address":"Kerkstraat 12, Haarlem","lat":52.38,"lon":4.65,"updatedAt":0},
            {"label":"work","address":"Stationsplein 11","lat":52.37,"lon":4.89,"updatedAt":0,"coord_precision":"BOGUS"},
            {"label":"gym","address":"Gymkwartier 3","lat":52.1,"lon":5.1,"updatedAt":0,"coord_precision":"house"},
            {"label":"cottage","address":"Dune path 1","lat":52.2,"lon":5.2,"updatedAt":0,"coord_precision":"EXACT"}
        ],"comfort":{},"facts":[],"clearedPlaces":[]}"""
        val prefs = FakeSharedPreferences().seed(AssistantSettings.KEY_MEMORY_V3, json)
        val f = Fixture(prefs = prefs)

        val legacy = f.store.placeSlot("home")!!
        assertNull("an absent coord_precision is legacy/unknown (D3.3)", legacy.coordPrecision)
        assertEquals(52.38, legacy.lat)
        assertNull("an unknown stored precision normalizes to legacy", f.store.placeSlot("work")?.coordPrecision)
        assertEquals("HOUSE", f.store.placeSlot("gym")?.coordPrecision)
        assertEquals("EXACT", f.store.placeSlot("cottage")?.coordPrecision)
    }

    @Test
    fun `coord precision round-trips through a store rebuild and only exact or house are stored`() = runTest {
        val f = Fixture()
        f.store.savePlaceSlot(
            PlaceSlotWrite(
                "home", "Kerkstraat 12, Haarlem", 52.38, 4.65,
                source = "driver", coordPrecision = "HOUSE",
            ),
        )
        // The store layer keeps coordinates for any write; dropping weak coordinates for a
        // house-number address is the tool/Settings layer's job (keepsSlotCoordinates).
        f.store.savePlaceSlot(
            PlaceSlotWrite(
                "work", "Stationsplein 11", 52.37, 4.89,
                source = "driver", coordPrecision = "AREA",
            ),
        )
        f.store.savePlaceSlot(
            PlaceSlotWrite(
                "cottage", "Dune path 1", null, null,
                source = "driver", coordPrecision = "EXACT",
            ),
        )

        val rebuilt = MemoryStore(f.prefs, f.settings, f.repository, clock = { Fixture.NOW_MS })
        assertEquals("HOUSE", rebuilt.placeSlot("home")?.coordPrecision)
        val work = rebuilt.placeSlot("work")!!
        assertEquals(52.37, work.lat)
        assertNull("AREA is never stored as a slot precision", work.coordPrecision)
        assertNull(
            "a text-only write carries no coord precision",
            rebuilt.placeSlot("cottage")?.coordPrecision,
        )
    }

    @Test
    fun `linked place mirror row keeps the slot coord precision including legacy null`() = runTest {
        val f = Fixture()
        val legacySaved = f.store.savePlaceSlot(
            PlaceSlotWrite("home", "Kerkstraat 12, Haarlem", 52.38, 4.65, source = "driver"),
        ) as PlaceSlotSaveOutcome.Saved
        val houseSaved = f.store.savePlaceSlot(
            PlaceSlotWrite(
                "work", "Stationsplein 11", 52.37, 4.89,
                source = "driver", coordPrecision = "HOUSE",
            ),
        ) as PlaceSlotSaveOutcome.Saved
        assertNotNull(legacySaved.slot.placeId)
        assertNotNull(houseSaved.slot.placeId)

        // The linked rows hold the slots' own coordinates (a mirror, not a Places edit):
        // a legacy slot stays legacy so Google routing still goes by its address text (D3.4).
        assertNull(f.store.placeSlotResolved("home")?.coordPrecision)
        assertEquals("HOUSE", f.store.placeSlotResolved("work")?.coordPrecision)
    }

    @Test
    fun `linked place row with different coordinates resolves as exact`() = runTest {
        val f = Fixture()
        val saved = f.store.savePlaceSlot(
            PlaceSlotWrite("home", "Kerkstraat 12, Haarlem", 52.38, 4.65, source = "driver"),
        ) as PlaceSlotSaveOutcome.Saved
        val row = f.placeDao.getById(saved.slot.placeId!!)!!
        f.placeDao.update(row.copy(lat = 53.0, lon = 6.0))

        val resolved = f.store.placeSlotResolved("home")!!

        assertEquals(53.0, resolved.lat)
        assertEquals(
            "a Places-screen edit or map pick differs from the stored slot, so it is EXACT (D3.3)",
            "EXACT",
            resolved.coordPrecision,
        )
        assertNull("the stored slot copy keeps its legacy precision", f.store.placeSlot("home")?.coordPrecision)
    }

    @Test
    fun `blank legacy payload marks done and purges both legacy keys`() = runTest {
        val f = Fixture()
        f.prefs.seed(MemoryMigration.KEY_LEGACY_MEMORY, "   ")
        f.prefs.seed(MemoryMigration.KEY_LEGACY_DAY_MEMORY, "yesterday")

        MemoryMigration(f.prefs, f.store, f.repository, clock = { Fixture.NOW_MS }).migrateIfNeeded()

        assertTrue(f.prefs.getBoolean(MemoryMigration.KEY_MIGRATION_DONE, false))
        assertFalse(f.prefs.contains(MemoryMigration.KEY_LEGACY_MEMORY))
        assertFalse(f.prefs.contains(MemoryMigration.KEY_LEGACY_DAY_MEMORY))
    }

    @Test
    fun `leftover legacy keys are purged when the migration marker is already set`() = runTest {
        val f = Fixture()
        f.prefs.seed(MemoryMigration.KEY_MIGRATION_DONE, true)
        f.prefs.seed(MemoryMigration.KEY_LEGACY_MEMORY, """["leftover"]""")
        f.prefs.seed(MemoryMigration.KEY_LEGACY_DAY_MEMORY, "yesterday")

        MemoryMigration(f.prefs, f.store, f.repository, clock = { Fixture.NOW_MS }).migrateIfNeeded()

        assertFalse(f.prefs.contains(MemoryMigration.KEY_LEGACY_MEMORY))
        assertFalse(f.prefs.contains(MemoryMigration.KEY_LEGACY_DAY_MEMORY))
        assertTrue("no leftover fact may be imported", f.store.facts().isEmpty())
    }

    @Test
    fun `corrupt legacy payload is kept for recovery and never marked migrated`() = runTest {
        // A7: a non-blank payload that does not parse is logged and left in prefs (no
        // marker, retried next start) instead of being silently purged; Home/Work linking
        // still runs so the driver is not blocked meanwhile.
        val f = Fixture()
        f.prefs.seed(MemoryMigration.KEY_LEGACY_MEMORY, "{not json")
        val home = f.placeDao.seed(PlaceEntity(name = "Home", lat = 52.0, lon = 5.0))

        MemoryMigration(f.prefs, f.store, f.repository, clock = { Fixture.NOW_MS }).migrateIfNeeded()

        assertTrue(
            "the corrupt payload must stay in prefs for manual recovery",
            f.prefs.contains(MemoryMigration.KEY_LEGACY_MEMORY),
        )
        assertFalse(f.prefs.getBoolean(MemoryMigration.KEY_MIGRATION_DONE, false))
        assertTrue(f.store.facts().isEmpty())
        assertEquals(home.id, f.store.placeSlot("home")!!.placeId)
    }
}
