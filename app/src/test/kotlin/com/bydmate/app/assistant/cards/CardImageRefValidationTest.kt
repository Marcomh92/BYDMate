package com.bydmate.app.assistant.cards

import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.ScopeFixture
import com.bydmate.app.assistant.fakes.Section5Fixtures
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.ports.PlaceRecord
import com.bydmate.app.assistant.ports.RouteStatusOutcome
import com.bydmate.app.assistant.ports.RouteStatusPort
import com.bydmate.app.assistant.testkit.TestToolRegistry
import com.bydmate.app.assistant.tools.ToolContext
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Card-image validation and tool wiring (D4): [CardValidator] accepts an `imageRef` only
 * when it resolves in the [ImageRefStore] (unknown, URL-shaped, data: and store-less refs
 * fail with `image ref not found`; blank normalizes to null), [ShowInfoTool] and
 * [ShowCardTool] stage cards carrying a valid ref, and an invalid `image_ref` fails fast —
 * in ShowCardTool before any route read, entity lookup or summary upgrade, with no staged
 * card and no entity mutation. One shared store instance injected into both card tools is
 * the contract the I3 DI wiring must provide (the tools' default stores are per-instance);
 * the ToolContext attachment, when present, wins over the constructor store.
 */
class CardImageRefValidationTest {

    private fun storeWithImage(): Pair<ImageRefStore, String> {
        val store = ImageRefStore()
        val ref = store.register(
            url = "https://img.example.com/cat.jpg",
            sourceHost = "example.com",
            title = "Sleeping cat",
        )!!
        return store to ref
    }

    private fun infoCard(imageRef: String?) = InfoCard(
        id = "k1",
        title = "Battery",
        metrics = listOf(InfoMetric(label = "Charge", value = "78", unit = "%")),
        imageRef = imageRef,
    )

    private fun entityCard(imageRef: String?) = EntityCard(
        id = "k1",
        subject = EntityCardSubject.PLACE,
        ref = EntityRef.of(EntityKind.PLACE, 1),
        title = "Shop",
        primaryLine = "Damrak 70, Amsterdam",
        imageRef = imageRef,
    )

    private fun contextWith(scope: ScopeFixture, stager: CardStager, imageStore: ImageRefStore): ToolContext =
        TestToolRegistry.toolContext(
            attachments = mapOf(
                CapabilityScope.ATTACHMENT_KEY to scope.scope,
                CardAttachments.ENTITIES to scope.entities,
                CardAttachments.CARDS to stager,
                IMAGE_REFS_ATTACHMENT to imageStore,
            ),
        )

    private fun putPlace(
        scope: ScopeFixture,
        record: PlaceRecord,
        level: EntityLevel = EntityLevel.DETAIL,
    ): Entity.Place {
        val ref = scope.entities.allocate(EntityKind.PLACE)
        val entity = Entity.Place(
            ref = ref,
            level = level,
            provenance = Provenance("place_details", "fake-places", scope.turnId),
            name = record.name,
            address = record.address,
            lat = record.lat,
            lon = record.lon,
            phone = record.phone,
            hours = record.hours,
            openNow = record.openNow,
            closesAt = record.closesAt,
            opensAt = record.opensAt,
            distanceKm = record.distanceKm,
            travelMin = record.travelMin,
            providerId = record.providerId,
        )
        scope.entities.put(entity)
        return entity
    }

    private fun stagerScope(scope: ScopeFixture, imageStore: ImageRefStore? = null): Pair<CardStager, ToolContext> {
        val stager = CardStager()
        stager.startTurn()
        val ctx = if (imageStore == null) scope.context(stager = stager) else contextWith(scope, stager, imageStore)
        return stager to ctx
    }

    private class CountingRoutePort(var outcome: RouteStatusOutcome) : RouteStatusPort {
        var calls = 0
        override suspend fun current(): RouteStatusOutcome {
            calls++
            return outcome
        }
    }

    // --- CardValidator -----------------------------------------------------------

    @Test
    fun `validator accepts a registered ref on info and entity cards`() {
        val (store, ref) = storeWithImage()

        val info = CardValidator.validate(infoCard(ref), store) as CardValidation.Valid
        assertEquals(ref, (info.card as InfoCard).imageRef)

        val entity = CardValidator.validate(entityCard(ref), store) as CardValidation.Valid
        assertEquals(ref, (entity.card as EntityCard).imageRef)
    }

    @Test
    fun `validator normalizes a padded ref to the canonical ref`() {
        val (store, ref) = storeWithImage()

        val valid = CardValidator.validate(infoCard("  $ref  "), store) as CardValidation.Valid

        assertEquals(ref, (valid.card as InfoCard).imageRef)
    }

    @Test
    fun `validator normalizes a blank ref to null with or without a store`() {
        val (store, _) = storeWithImage()

        val withStore = CardValidator.validate(infoCard("   "), store) as CardValidation.Valid
        assertNull((withStore.card as InfoCard).imageRef)
        val withoutStore = CardValidator.validate(entityCard(""), null) as CardValidation.Valid
        assertNull((withoutStore.card as EntityCard).imageRef)
        val absent = CardValidator.validate(infoCard(null)) as CardValidation.Valid
        assertNull((absent.card as InfoCard).imageRef)
    }

    @Test
    fun `validator rejects unknown url shaped and data refs with the pinned hint`() {
        val (store, _) = storeWithImage()
        val rejected = listOf(
            "i99",
            "https://img.example.com/cat.jpg",
            "http://img.example.com/cat.jpg",
            "data:image/png;base64,AAAA",
            "DATA:image/png;base64,AAAA",
        )

        for (bad in rejected) {
            val info = CardValidator.validate(infoCard(bad), store)
            assertTrue("info ref <$bad> must be invalid: $info", info is CardValidation.Invalid)
            assertEquals("image ref not found", (info as CardValidation.Invalid).hint)
            val entity = CardValidator.validate(entityCard(bad), store)
            assertTrue("entity ref <$bad> must be invalid: $entity", entity is CardValidation.Invalid)
            assertEquals("image ref not found", (entity as CardValidation.Invalid).hint)
        }
    }

    @Test
    fun `validator fails closed for a non blank ref when no store is passed`() {
        val (_, ref) = storeWithImage()

        val result = CardValidator.validate(infoCard(ref))

        assertTrue(result is CardValidation.Invalid)
        assertEquals("image ref not found", (result as CardValidation.Invalid).hint)
    }

    @Test
    fun `validator rejects a ref after its entry was evicted from the store`() {
        val (store, ref) = storeWithImage()
        assertTrue(CardValidator.validate(infoCard(ref), store) is CardValidation.Valid)

        repeat(ImageRefStore.MAX_ENTRIES) { index ->
            store.register("https://img.example.com/filler-$index.jpg")
        }

        val result = CardValidator.validate(infoCard(ref), store)
        assertTrue("an evicted ref must fail on revalidation: $result", result is CardValidation.Invalid)
        assertEquals("image ref not found", (result as CardValidation.Invalid).hint)
    }

    @Test
    fun `imageRefError mirrors the validator decision for the fast fail path`() {
        val (store, ref) = storeWithImage()

        assertNull(CardValidator.imageRefError(null, store))
        assertNull(CardValidator.imageRefError("   ", store))
        assertNull(CardValidator.imageRefError(ref, store))
        assertEquals("image ref not found", CardValidator.imageRefError("i99", store))
        assertEquals("image ref not found", CardValidator.imageRefError("https://x.y/z.jpg", store))
        assertEquals("image ref not found", CardValidator.imageRefError(ref, null))
        assertNull("blank stays null even without a store", CardValidator.imageRefError(null, null))
    }

    // --- ShowInfoTool --------------------------------------------------------------

    @Test
    fun `show_info stages the card with a valid constructor injected ref`() = runTest {
        val (store, ref) = storeWithImage()
        val scope = ScopeFixture()
        val (stager, ctx) = stagerScope(scope)
        val tool = ShowInfoTool(imageRefs = store)

        val result = tool.execute(
            validatedArgs(tool, """{"title":"Battery","image_ref":"$ref"}"""),
            ctx,
        )

        assertEquals("staged", result.status)
        assertEquals(ref, (stager.stagedCards().single() as InfoCard).imageRef)
    }

    @Test
    fun `show_info prefers the ToolContext attached store over the constructor store`() = runTest {
        val (attachedStore, ref) = storeWithImage()
        val scope = ScopeFixture()
        val (stager, ctx) = stagerScope(scope, attachedStore)
        val tool = ShowInfoTool(imageRefs = ImageRefStore())

        val result = tool.execute(
            validatedArgs(tool, """{"title":"Battery","image_ref":"$ref"}"""),
            ctx,
        )

        assertEquals("staged", result.status)
        assertEquals(ref, (stager.stagedCards().single() as InfoCard).imageRef)
    }

    @Test
    fun `show_info with an unknown or url shaped ref is invalid args and stages nothing`() = runTest {
        val (store, _) = storeWithImage()
        val scope = ScopeFixture()
        val (stager, ctx) = stagerScope(scope)
        val tool = ShowInfoTool(imageRefs = store)

        val unknown = tool.execute(
            validatedArgs(tool, """{"title":"Battery","image_ref":"i99"}"""),
            ctx,
        )
        assertEquals("invalid_args", unknown.status)
        assertEquals("image ref not found", unknown.hint)
        assertTrue(stager.stagedCards().isEmpty())

        val urlShaped = tool.execute(
            validatedArgs(tool, """{"title":"Battery","image_ref":"https://x.y/z"}"""),
            ctx,
        )
        assertEquals("invalid_args", urlShaped.status)
        assertEquals("image ref not found", urlShaped.hint)
        assertTrue(stager.stagedCards().isEmpty())
    }

    @Test
    fun `show_info without image_ref stages a card with no image`() = runTest {
        val scope = ScopeFixture()
        val (stager, ctx) = stagerScope(scope)
        val tool = ShowInfoTool()

        val result = tool.execute(
            validatedArgs(
                tool,
                """{"title":"Battery","metrics":[{"label":"Charge","value":"78","unit":"%"}]}""",
            ),
            ctx,
        )

        assertEquals("staged", result.status)
        assertNull((stager.stagedCards().single() as InfoCard).imageRef)
    }

    @Test
    fun `show_info default store does not resolve a ref from another instance`() = runTest {
        val (_, ref) = storeWithImage()
        val scope = ScopeFixture()
        val (stager, ctx) = stagerScope(scope)
        val tool = ShowInfoTool()

        val result = tool.execute(
            validatedArgs(tool, """{"title":"Battery","image_ref":"$ref"}"""),
            ctx,
        )

        assertEquals("invalid_args", result.status)
        assertEquals("image ref not found", result.hint)
        assertTrue(stager.stagedCards().isEmpty())
    }

    // --- ShowCardTool ----------------------------------------------------------------

    @Test
    fun `show_card stages the entity card with a valid ref`() = runTest {
        val (store, ref) = storeWithImage()
        val ports = FakePorts()
        val scope = ScopeFixture()
        val place = putPlace(scope, Section5Fixtures.ahDamrak)
        val (stager, ctx) = stagerScope(scope)
        val tool = ShowCardTool(factory = EntityCardFactory(routes = ports.routeStatus), imageRefs = store)

        val result = tool.execute(
            validatedArgs(tool, """{"ref":"${place.ref.value}","image_ref":"$ref"}"""),
            ctx,
        )

        assertEquals("staged", result.status)
        assertEquals(ref, (stager.stagedCards().single() as EntityCard).imageRef)
    }

    @Test
    fun `show_card stages the route card with a valid ref`() = runTest {
        val (store, ref) = storeWithImage()
        val ports = FakePorts()
        ports.routeStatus.showRoute()
        val scope = ScopeFixture()
        val (stager, ctx) = stagerScope(scope)
        val tool = ShowCardTool(factory = EntityCardFactory(routes = ports.routeStatus), imageRefs = store)

        val result = tool.execute(
            validatedArgs(tool, """{"ref":"route","image_ref":"$ref"}"""),
            ctx,
        )

        assertEquals("staged", result.status)
        val card = stager.stagedCards().single() as EntityCard
        assertEquals(EntityCardSubject.ROUTE, card.subject)
        assertEquals(ref, card.imageRef)
    }

    @Test
    fun `show_card prefers the ToolContext attached store over the constructor store`() = runTest {
        val (attachedStore, ref) = storeWithImage()
        val scope = ScopeFixture()
        val place = putPlace(scope, Section5Fixtures.ahDamrak)
        val (stager, ctx) = stagerScope(scope, attachedStore)
        val tool = ShowCardTool(factory = EntityCardFactory(), imageRefs = ImageRefStore())

        val result = tool.execute(
            validatedArgs(tool, """{"ref":"${place.ref.value}","image_ref":"$ref"}"""),
            ctx,
        )

        assertEquals("staged", result.status)
        assertEquals(ref, (stager.stagedCards().single() as EntityCard).imageRef)
    }

    @Test
    fun `show_card invalid ref fails before the summary upgrade with no side effects`() = runTest {
        val (store, _) = storeWithImage()
        val scope = ScopeFixture()
        val summary = putPlace(scope, Section5Fixtures.ahDamrak, EntityLevel.SUMMARY)
        val (stager, ctx) = stagerScope(scope)
        var upgradeCalls = 0
        val tool = ShowCardTool(
            factory = EntityCardFactory(),
            upgrader = EntityDetailUpgrader { upgradeCalls++; null },
            imageRefs = store,
        )

        val result = tool.execute(
            validatedArgs(tool, """{"ref":"${summary.ref.value}","image_ref":"i99"}"""),
            ctx,
        )

        assertEquals("invalid_args", result.status)
        assertEquals("image ref not found", result.hint)
        assertEquals("the detail upgrader must not run for an invalid ref", 0, upgradeCalls)
        assertEquals(EntityLevel.SUMMARY, scope.entities.place(summary.ref)!!.level)
        assertTrue(stager.stagedCards().isEmpty())
    }

    @Test
    fun `show_card invalid ref fails before the route read with no side effects`() = runTest {
        val (store, _) = storeWithImage()
        val routes = CountingRoutePort(RouteStatusOutcome.Active(Section5Fixtures.activeRoute))
        val scope = ScopeFixture()
        val (stager, ctx) = stagerScope(scope)
        val tool = ShowCardTool(factory = EntityCardFactory(routes = routes), imageRefs = store)

        val result = tool.execute(
            validatedArgs(tool, """{"ref":"route","image_ref":"https://x.y/z"}"""),
            ctx,
        )

        assertEquals("invalid_args", result.status)
        assertEquals("image ref not found", result.hint)
        assertEquals("the route port must not be read for an invalid ref", 0, routes.calls)
        assertTrue(stager.stagedCards().isEmpty())
    }

    @Test
    fun `show_card without image_ref stages a card with no image`() = runTest {
        val scope = ScopeFixture()
        val place = putPlace(scope, Section5Fixtures.ahDamrak)
        val (stager, ctx) = stagerScope(scope)
        val tool = ShowCardTool(factory = EntityCardFactory())

        val result = tool.execute(validatedArgs(tool, """{"ref":"${place.ref.value}"}"""), ctx)

        assertEquals("staged", result.status)
        assertNull((stager.stagedCards().single() as EntityCard).imageRef)
    }

    @Test
    fun `one shared store injected into both card tools resolves the same ref`() = runTest {
        val (store, ref) = storeWithImage()
        val scope = ScopeFixture()
        val place = putPlace(scope, Section5Fixtures.ahDamrak)
        val (infoStager, infoCtx) = stagerScope(scope)
        val (cardStager, cardCtx) = stagerScope(scope)
        val infoTool = ShowInfoTool(imageRefs = store)
        val cardTool = ShowCardTool(factory = EntityCardFactory(), imageRefs = store)

        assertEquals(
            "staged",
            infoTool.execute(validatedArgs(infoTool, """{"title":"Battery","image_ref":"$ref"}"""), infoCtx).status,
        )
        assertEquals(
            "staged",
            cardTool.execute(
                validatedArgs(cardTool, """{"ref":"${place.ref.value}","image_ref":"$ref"}"""),
                cardCtx,
            ).status,
        )
        assertEquals(ref, (infoStager.stagedCards().single() as InfoCard).imageRef)
        assertEquals(ref, (cardStager.stagedCards().single() as EntityCard).imageRef)
    }

    @Test
    fun `card tool schemas bound image_ref to 16 chars`() {
        for (tool in listOf(ShowInfoTool(), ShowCardTool())) {
            val schema = JSONObject(tool.schema.json)
            val imageRef = schema.getJSONObject("properties").getJSONObject("image_ref")
            assertEquals("${tool.name} image_ref maxLength", 16, imageRef.getInt("maxLength"))
            val required = schema.getJSONArray("required")
            val isRequired = (0 until required.length()).any { required.getString(it) == "image_ref" }
            assertFalse("image_ref stays optional on ${tool.name}", isRequired)
        }
    }
}
