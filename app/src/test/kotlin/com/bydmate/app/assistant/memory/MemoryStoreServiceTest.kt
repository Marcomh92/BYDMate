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

    @Test
    fun `prompt block stays within 3072 UTF-8 bytes and drops oldest facts first`() {
        val f = Fixture()
        f.settings.setMemoryMaxFacts(50)
        // 160-char Cyrillic facts: 2 bytes per char, so the block overflows fast.
        val texts = (0 until 40).map { index ->
            buildString {
                append("Fact-$index ")
                repeat(30) { append("\u0416") }
            }
        }
        texts.forEach { text -> f.store.rememberFact(text, MemoryTopic.OTHER, source = "driver") }
        f.store.setComfort(ComfortPreference.CLIMATE, "21 degrees", source = "driver")

        val block = f.store.promptBlock()

        assertTrue("block is ${block.toByteArray(Charsets.UTF_8).size} bytes", block.toByteArray(Charsets.UTF_8).size <= 3072)
        assertTrue(block.startsWith(MemoryPromptBlock.HEADER))
        assertTrue("newest fact must survive trimming", block.contains("Fact-39"))
        assertFalse("oldest fact must be trimmed first", block.contains("Fact-0 "))
        assertTrue("comfort survives while facts are trimmed", block.contains("climate = 21 degrees"))
    }

    @Test
    fun `prompt block drops every fact before it drops any place slot`() {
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

        assertTrue(block.toByteArray(Charsets.UTF_8).size <= MemoryPromptBlock.MAX_BLOCK_BYTES)
        assertTrue("extra places survive while facts remain to drop", block.contains("gym ="))
        assertTrue("comfort survives while facts remain to drop", block.contains("climate ="))
        assertFalse("oldest fact dropped first", block.contains("Fact-0 "))
        assertTrue("newest fact survives trimming", block.contains("Fact-39"))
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

        val migrated = MemoryMigration(f.prefs, f.store, f.repository, clock = { Fixture.NOW_MS })
            .migrateIfNeeded()

        assertTrue(migrated)
        val facts = f.store.facts()
        assertEquals(listOf("Wife: Anna", "Likes tea"), facts.map { it.text })
        assertTrue(facts.all { it.source == MemoryStore.SOURCE_MIGRATED })
        assertTrue(f.prefs.getBoolean(MemoryMigration.KEY_MIGRATION_DONE, false))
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
    fun `migration with corrupt legacy data marks done and adds nothing`() = runTest {
        val f = Fixture()
        f.prefs.seed(MemoryMigration.KEY_LEGACY_MEMORY, "{not json")

        val migrated = MemoryMigration(f.prefs, f.store, f.repository, clock = { Fixture.NOW_MS })
            .migrateIfNeeded()

        assertFalse(migrated)
        assertTrue(f.prefs.getBoolean(MemoryMigration.KEY_MIGRATION_DONE, false))
        assertTrue(f.store.facts().isEmpty())
    }
}
