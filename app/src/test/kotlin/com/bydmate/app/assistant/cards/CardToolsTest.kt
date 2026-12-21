package com.bydmate.app.assistant.cards

import com.bydmate.app.assistant.capabilities.places.PlaceDetailsTool
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.ScopeFixture
import com.bydmate.app.assistant.fakes.Section5Fixtures
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.ports.ActiveRoute
import com.bydmate.app.assistant.ports.DESTINATION_UNKNOWN_HINT
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.RouteStatusOutcome
import com.bydmate.app.assistant.tools.ToolOrigin
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Card tools, validator, entity factories and the default-card policy (Section 4.11, P1-U7). */
@Suppress("LargeClass") // one suite per card surface, sharing the ScopeFixture/putPlace wiring
class CardToolsTest {

    private fun json(result: com.bydmate.app.assistant.tools.ToolResult) = JSONObject(result.json)

    private fun putPlace(
        scope: ScopeFixture,
        record: com.bydmate.app.assistant.ports.PlaceRecord,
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

    private fun stagerScope(scope: ScopeFixture): Pair<CardStager, com.bydmate.app.assistant.tools.ToolContext> {
        val stager = CardStager()
        stager.startTurn()
        return stager to scope.context(stager = stager)
    }

    // --- EntityCardFactory -------------------------------------------------------

    @Test
    fun `place card buttons are navigate call and add stop on a route`() = runTest {
        val ports = FakePorts()
        ports.routeStatus.showRoute()
        val factory = EntityCardFactory(routes = ports.routeStatus)
        val scope = ScopeFixture()
        val place = putPlace(scope, Section5Fixtures.ahDamrak)

        val card = factory.card("k1", place)!!

        assertEquals("Albert Heijn Damrak", card.title)
        assertEquals("Damrak 70, Amsterdam", card.primaryLine)
        assertEquals(listOf("Navigate", "Call", "Add stop"), card.buttons.map { it.label })
        assertTrue(card.buttons.first().primary)
        assertEquals(EntityCardSubject.PLACE, card.subject)
    }

    @Test
    fun `place card without a phone has no call button and no add stop off route`() = runTest {
        val factory = EntityCardFactory(routes = FakePorts().routeStatus)
        val scope = ScopeFixture()
        val place = putPlace(scope, Section5Fixtures.lidlNoord)

        val card = factory.card("k1", place)!!

        assertEquals(listOf("Navigate"), card.buttons.map { it.label })
    }

    @Test
    fun `place card with a non-dialable phone text has no call button`() = runTest {
        val factory = EntityCardFactory(routes = FakePorts().routeStatus)
        val scope = ScopeFixture()
        val place = putPlace(scope, Section5Fixtures.ahDamrak).copy(phone = "call the shop")

        val card = factory.card("k1", place)!!

        assertEquals(
            "a phone string without digits must not offer a Call button",
            listOf("Navigate"),
            card.buttons.map { it.label },
        )
    }

    @Test
    fun `place card with a formatted phone keeps the call button after navigate`() = runTest {
        val factory = EntityCardFactory(routes = FakePorts().routeStatus)
        val scope = ScopeFixture()
        val place = putPlace(scope, Section5Fixtures.ahDamrak).copy(phone = "+31 20 555 0102")

        val card = factory.card("k1", place)!!

        assertEquals(listOf("Navigate", "Call"), card.buttons.map { it.label })
        assertTrue(
            "a dialable phone also renders as a card line (D5.4): ${card.secondaryLines}",
            card.secondaryLines.contains("+31 20 555 0102"),
        )
    }

    @Test
    fun `contact card has one call button per number plus navigate`() = runTest {
        val factory = EntityCardFactory()
        val ref = EntityRef.of(EntityKind.CONTACT, 1)
        val contact = Entity.Contact(
            ref = ref,
            level = EntityLevel.DETAIL,
            provenance = Provenance("contact_details", "fake-contacts", turnId = 1L),
            name = "Anna de Vries",
            numbers = listOf(
                Entity.ContactNumber("mobile", "+31 6 1234 4821"),
                Entity.ContactNumber("work", "+31 20 555 1170"),
            ),
            addresses = listOf("Prinsengracht 420, Amsterdam"),
        )

        val card = factory.card("k1", contact)!!

        assertEquals("Anna de Vries", card.title)
        assertEquals(listOf("Call mobile", "Call work", "Navigate"), card.buttons.map { it.label })
        assertEquals("Prinsengracht 420, Amsterdam", card.primaryLine)
    }

    @Test
    fun `weather card has no buttons`() = runTest {
        val factory = EntityCardFactory()
        val weather = Entity.Weather(
            ref = EntityRef.of(EntityKind.WEATHER, 1),
            level = EntityLevel.DETAIL,
            provenance = Provenance("get_weather", "fake-weather", turnId = 1L),
            location = "Amsterdam",
            now = Entity.WeatherNow(tempC = 18.0, text = "Clear"),
        )
        val card = factory.card("k1", weather)!!
        assertTrue(card.buttons.isEmpty())
        assertTrue(card.primaryLine!!.contains("18"))
        assertTrue(card.primaryLine!!.contains("Clear"))
    }

    @Test
    fun `list rows are written from refs by the factory`() = runTest {
        val factory = EntityCardFactory()
        val scope = ScopeFixture()
        val damrak = putPlace(scope, Section5Fixtures.ahDamrak, EntityLevel.SUMMARY)
        val rokin = putPlace(scope, Section5Fixtures.ahRokin, EntityLevel.SUMMARY)

        val damrakRow = factory.listRow(1, damrak) as ListCardRow.Ref
        val rokinRow = factory.listRow(2, rokin) as ListCardRow.Ref

        assertEquals(1, damrakRow.ordinal)
        assertEquals("Albert Heijn Damrak", damrakRow.name)
        assertTrue(damrakRow.secondary!!.contains("0.6"))
        assertTrue("closed place row says closed: ${rokinRow.secondary}", rokinRow.secondary!!.contains("Closed") || rokinRow.secondary!!.contains("07:00"))
    }

    // --- Validator ---------------------------------------------------------------

    @Test
    fun `validator truncates over length text with warnings`() {
        val longTitle = "A very long place name that exceeds the title limit"
        val place = Entity.Place(
            ref = EntityRef.of(EntityKind.PLACE, 1),
            level = EntityLevel.DETAIL,
            provenance = Provenance("place_details", "fake", turnId = 1L),
            name = longTitle,
            address = "Damrak 70, Amsterdam",
        )
        val card = EntityCard(
            id = "k1",
            subject = EntityCardSubject.PLACE,
            ref = place.ref,
            title = longTitle,
            primaryLine = "x".repeat(200),
            secondaryLines = listOf("one", "two"),
            buttons = emptyList(),
        )
        val valid = CardValidator.validate(card) as CardValidation.Valid
        assertTrue(valid.warnings.contains(CardValidator.WARNING_TITLE))
        assertTrue(valid.warnings.contains(CardValidator.WARNING_TEXT))
        assertTrue((valid.card as EntityCard).title.length <= CardValidator.MAX_TITLE_CHARS)
        val validated = valid.card as EntityCard
        val composedTextChars = validated.title.length +
            (validated.primaryLine?.length ?: 0) +
            validated.secondaryLines.sumOf { it.length }
        assertTrue(
            "composed text of $composedTextChars chars exceeds the glance budget",
            composedTextChars <= CardValidator.MAX_NON_LIST_TEXT_CHARS,
        )
    }

    @Test
    fun `validator rejects structural errors instead of truncating them`() {
        val tooManySecondary = EntityCard(
            id = "k1",
            subject = EntityCardSubject.PLACE,
            ref = EntityRef.of(EntityKind.PLACE, 1),
            title = "Shop",
            primaryLine = "line",
            secondaryLines = listOf("a", "b", "c"),
        )
        assertTrue(CardValidator.validate(tooManySecondary) is CardValidation.Invalid)

        val mismatchedRef = EntityCard(
            id = "k1",
            subject = EntityCardSubject.CONTACT,
            ref = EntityRef.of(EntityKind.PLACE, 1),
            title = "Shop",
        )
        assertTrue(CardValidator.validate(mismatchedRef) is CardValidation.Invalid)

        val tooManyButtons = EntityCard(
            id = "k1",
            subject = EntityCardSubject.PLACE,
            ref = EntityRef.of(EntityKind.PLACE, 1),
            title = "Shop",
            buttons = (1..5).map { EntityCardButton("B$it", CardAction.Navigate(EntityRef.of(EntityKind.PLACE, 1))) },
        )
        assertTrue(CardValidator.validate(tooManyButtons) is CardValidation.Invalid)
    }

    @Test
    fun `validator rejects a list with one row or both metrics and rows`() {
        val oneRow = ListCard(
            id = "k1",
            title = "Which one?",
            rows = listOf(ListCardRow.Option(1, "Only")),
        )
        assertTrue(CardValidator.validate(oneRow) is CardValidation.Invalid)

        val info = InfoCard(
            id = "k1",
            title = "Battery",
            metrics = listOf(InfoMetric(label = "Charge", value = "78", unit = "%")),
            rows = listOf(InfoRow(label = "Range", value = "312 km")),
        )
        assertTrue(CardValidator.validate(info) is CardValidation.Invalid)
    }

    @Test
    fun `validator ellipsizes surrogate pairs whole`() {
        val prefix = "Nice " + "\uD83D\uDE00".repeat(20)
        val card = EntityCard(
            id = "k1",
            subject = EntityCardSubject.PLACE,
            ref = EntityRef.of(EntityKind.PLACE, 1),
            title = prefix,
        )
        val valid = CardValidator.validate(card) as CardValidation.Valid
        val title = (valid.card as EntityCard).title
        assertTrue(title.length <= CardValidator.MAX_TITLE_CHARS)
        // No lone surrogates: every high surrogate is followed by its low partner.
        for (index in title.indices) {
            if (title[index].code in 0xD800..0xDBFF) {
                assertTrue(index + 1 < title.length && title[index + 1].code in 0xDC00..0xDFFF)
            }
        }
    }

    // --- Show tools --------------------------------------------------------------

    @Test
    fun `show_card stages the entity card and records a card tool call`() = runTest {
        val ports = FakePorts()
        val factory = EntityCardFactory(routes = ports.routeStatus)
        val scope = ScopeFixture()
        val place = putPlace(scope, Section5Fixtures.ahDamrak)
        val (stager, ctx) = stagerScope(scope)
        val tool = ShowCardTool(factory = factory)

        val result = tool.execute(validatedArgs(tool, """{"ref":"${place.ref.value}"}"""), ctx)

        assertEquals("staged", result.status)
        assertEquals("k1", json(result).getString("card"))
        assertTrue(stager.isCardToolCalled())
        assertEquals(1, stager.stagedCards().size)
        assertEquals(place.ref, (stager.stagedCards().single() as EntityCard).ref)
    }

    @Test
    fun `show_card upgrades a summary within two seconds`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val summary = putPlace(scope, Section5Fixtures.ahDamrak, EntityLevel.SUMMARY)
        val detail = summary.copy(
            level = EntityLevel.DETAIL,
            phone = "+31 20 555 0102",
            provenance = Provenance("place_details", "fake-places", 2L),
        )
        val (stager, ctx) = stagerScope(scope)
        val tool = ShowCardTool(
            factory = EntityCardFactory(routes = ports.routeStatus),
            upgrader = EntityDetailUpgrader { entity -> delay(500L); (entity as? Entity.Place)?.let { detail.copy(ref = it.ref) } },
        )

        val result = tool.execute(validatedArgs(tool, """{"ref":"${summary.ref.value}"}"""), ctx)

        assertEquals("staged", result.status)
        val stored = scope.entities.place(summary.ref)!!
        assertEquals(EntityLevel.DETAIL, stored.level)
        val card = stager.stagedCards().single() as EntityCard
        assertTrue("upgraded card gains the call button", card.buttons.any { it.label == "Call" })
    }

    @Test
    fun `show_card upgrade timeout keeps the summary card`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val summary = putPlace(scope, Section5Fixtures.ahDamrak, EntityLevel.SUMMARY)
        val (stager, ctx) = stagerScope(scope)
        val tool = ShowCardTool(
            factory = EntityCardFactory(routes = ports.routeStatus),
            upgrader = EntityDetailUpgrader { delay(10_000L); null },
        )

        val result = tool.execute(validatedArgs(tool, """{"ref":"${summary.ref.value}"}"""), ctx)

        assertEquals("staged", result.status)
        assertEquals(EntityLevel.SUMMARY, scope.entities.place(summary.ref)!!.level)
        assertEquals(1, stager.stagedCards().size)
    }

    @Test
    fun `show_card unknown ref is invalid args but still records the call`() = runTest {
        val factory = EntityCardFactory()
        val scope = ScopeFixture()
        val (stager, ctx) = stagerScope(scope)
        val tool = ShowCardTool(factory = factory)

        val result = tool.execute(validatedArgs(tool, """{"ref":"p9"}"""), ctx)

        assertEquals("invalid_args", result.status)
        assertTrue(stager.isCardToolCalled())
        assertTrue(stager.stagedCards().isEmpty())
    }

    @Test
    fun `show_card route without an active route reports no_active_route`() = runTest {
        val factory = EntityCardFactory(routes = FakePorts().routeStatus)
        val scope = ScopeFixture()
        val (_, ctx) = stagerScope(scope)
        val tool = ShowCardTool(factory = factory)

        val result = tool.execute(validatedArgs(tool, """{"ref":"route"}"""), ctx)

        assertEquals("no_active_route", result.status)
    }

    @Test
    fun `show_card route stages the route card without buttons`() = runTest {
        val ports = FakePorts()
        ports.routeStatus.showRoute()
        val factory = EntityCardFactory(routes = ports.routeStatus)
        val scope = ScopeFixture()
        val (stager, ctx) = stagerScope(scope)
        val tool = ShowCardTool(factory = factory)

        val result = tool.execute(validatedArgs(tool, """{"ref":"route"}"""), ctx)

        assertEquals("staged", result.status)
        val card = stager.stagedCards().single() as EntityCard
        assertEquals(EntityCardSubject.ROUTE, card.subject)
        assertEquals("Albert Heijn Damrak", card.title)
        assertTrue("route card has no buttons", card.buttons.isEmpty())
    }

    @Test
    fun `show_card route with a hidden destination stages with the current target as title and a hint`() = runTest {
        val ports = FakePorts()
        ports.routeStatus.showRoute(
            ActiveRoute(
                destination = null,
                currentTarget = "  Utrecht Centraal  ",
                eta = "14:15",
                remainingMin = 20,
            ),
        )
        val factory = EntityCardFactory(routes = ports.routeStatus)
        val scope = ScopeFixture()
        val (stager, ctx) = stagerScope(scope)
        val tool = ShowCardTool(factory = factory)

        val result = tool.execute(validatedArgs(tool, """{"ref":"route"}"""), ctx)

        assertEquals("staged", result.status)
        assertEquals(DESTINATION_UNKNOWN_HINT, json(result).getString("hint"))
        val card = stager.stagedCards().single() as EntityCard
        assertEquals(EntityCardSubject.ROUTE, card.subject)
        assertEquals("Utrecht Centraal", card.title)
        // Lines carry only fields the route actually reported: no stops, battery or maneuver.
        val lines = listOfNotNull(card.primaryLine) + card.secondaryLines
        assertTrue("lines: $lines", lines.any { it.contains("20 min") })
        assertTrue("lines: $lines", lines.any { it.contains("14:15") })
        assertTrue(
            "no fabricated fields in lines: $lines",
            lines.none { it.contains("Stops:") || it.contains("Battery") || it.contains("Next:") },
        )
    }

    @Test
    fun `show_card route with neither destination nor target stages with the generic route title and a hint`() = runTest {
        val ports = FakePorts()
        ports.routeStatus.showRoute(
            ActiveRoute(destination = "   ", currentTarget = null, remainingKm = 12.5),
        )
        val factory = EntityCardFactory(routes = ports.routeStatus)
        val scope = ScopeFixture()
        val (stager, ctx) = stagerScope(scope)
        val tool = ShowCardTool(factory = factory)

        val result = tool.execute(validatedArgs(tool, """{"ref":"route"}"""), ctx)

        assertEquals("staged", result.status)
        assertEquals(DESTINATION_UNKNOWN_HINT, json(result).getString("hint"))
        val card = stager.stagedCards().single() as EntityCard
        assertEquals("Route", card.title)
        val lines = listOfNotNull(card.primaryLine) + card.secondaryLines
        assertTrue("lines: $lines", lines.any { it.contains("12.5 km") })
        assertTrue(
            "no fabricated fields in lines: $lines",
            lines.none { it.contains("ETA") || it.contains("Stops:") || it.contains("Battery") },
        )
    }

    @Test
    fun `show_card route with a blank whitespace current target falls back to the generic route title`() = runTest {
        val ports = FakePorts()
        ports.routeStatus.showRoute(
            ActiveRoute(destination = null, currentTarget = "\t", remainingMin = 5),
        )
        val factory = EntityCardFactory(routes = ports.routeStatus)
        val scope = ScopeFixture()
        val (stager, ctx) = stagerScope(scope)
        val tool = ShowCardTool(factory = factory)

        val result = tool.execute(validatedArgs(tool, """{"ref":"route"}"""), ctx)

        assertEquals("staged", result.status)
        assertEquals(DESTINATION_UNKNOWN_HINT, json(result).getString("hint"))
        val card = stager.stagedCards().single() as EntityCard
        assertEquals("Route", card.title)
        val lines = listOfNotNull(card.primaryLine) + card.secondaryLines
        assertTrue("lines: $lines", lines.any { it.contains("5 min") })
    }

    @Test
    fun `show_card route with a known destination keeps it as title and carries no hint`() = runTest {
        val ports = FakePorts()
        ports.routeStatus.showRoute(
            ActiveRoute(destination = "Albert Heijn Damrak", currentTarget = "Somewhere else"),
        )
        val factory = EntityCardFactory(routes = ports.routeStatus)
        val scope = ScopeFixture()
        val (stager, ctx) = stagerScope(scope)
        val tool = ShowCardTool(factory = factory)

        val result = tool.execute(validatedArgs(tool, """{"ref":"route"}"""), ctx)

        assertEquals("staged", result.status)
        assertFalse("a known destination must not carry the unknown-destination hint", json(result).has("hint"))
        assertNull(result.hint)
        assertEquals("Albert Heijn Damrak", (stager.stagedCards().single() as EntityCard).title)
    }

    @Test
    fun `show_card route source failure still reports route_failed and stages nothing`() = runTest {
        val ports = FakePorts()
        ports.routeStatus.outcome = RouteStatusOutcome.Failure(PortFailure.FAILED)
        val factory = EntityCardFactory(routes = ports.routeStatus)
        val scope = ScopeFixture()
        val (stager, ctx) = stagerScope(scope)
        val tool = ShowCardTool(factory = factory)

        val result = tool.execute(validatedArgs(tool, """{"ref":"route"}"""), ctx)

        assertFalse(result.ok)
        assertEquals("route_failed", result.status)
        assertTrue(stager.stagedCards().isEmpty())
    }

    @Test
    fun `stageCard attaches the hint only when a non-blank hint is supplied`() {
        val stager = CardStager().apply { startTurn() }
        val factory = EntityCardFactory()
        val route = ActiveRoute(destination = null, eta = "14:15")

        val withHint = stageCard(
            factory.routeCard(stager.nextCardId(), route, "Route"),
            stager,
            ShowCardStatus.STAGED,
            hint = "Ask the driver",
        )
        assertEquals("staged", withHint.status)
        assertEquals("Ask the driver", json(withHint).getString("hint"))
        assertEquals("Ask the driver", withHint.hint)

        val withoutHint = stageCard(
            factory.routeCard(stager.nextCardId(), route, "Route"),
            stager,
            ShowCardStatus.STAGED,
        )
        assertFalse(json(withoutHint).has("hint"))
        assertNull(withoutHint.hint)

        val blankHint = stageCard(
            factory.routeCard(stager.nextCardId(), route, "Route"),
            stager,
            ShowCardStatus.STAGED,
            hint = "   ",
        )
        assertFalse("a blank hint is filtered by the result envelope", json(blankHint).has("hint"))
        assertNull(blankHint.hint)
        assertEquals(3, stager.stagedCards().size)
    }

    @Test
    fun `show_list rows come from refs and options`() = runTest {
        val factory = EntityCardFactory()
        val scope = ScopeFixture()
        val damrak = putPlace(scope, Section5Fixtures.ahDamrak, EntityLevel.SUMMARY)
        val centraal = putPlace(scope, Section5Fixtures.ahCentraal, EntityLevel.SUMMARY)
        val (stager, ctx) = stagerScope(scope)
        val tool = ShowListTool(factory = factory)

        val fromRefs = tool.execute(
            validatedArgs(tool, """{"title":"Which Albert Heijn?","refs":["${centraal.ref.value}","${damrak.ref.value}"]}"""),
            ctx,
        )
        assertEquals("staged", fromRefs.status)
        val listCard = stager.stagedCards().single() as ListCard
        assertEquals(2, listCard.rows.size)
        assertEquals("Albert Heijn Centraal Station", (listCard.rows[0] as ListCardRow.Ref).name)

        val options = tool.execute(
            validatedArgs(tool, """{"title":"Fuel or charge?","options":["Charge","Fuel"]}"""),
            ctx,
        )
        assertEquals("staged", options.status)
    }

    @Test
    fun `show_list unknown ref is invalid args`() = runTest {
        val factory = EntityCardFactory()
        val scope = ScopeFixture()
        val (_, ctx) = stagerScope(scope)
        val tool = ShowListTool(factory = factory)
        val result = tool.execute(
            validatedArgs(tool, """{"title":"Which?","refs":["p8","p9"]}"""),
            ctx,
        )
        assertEquals("invalid_args", result.status)
    }

    @Test
    fun `show_info stages metrics and buttons`() = runTest {
        val scope = ScopeFixture()
        val (stager, ctx) = stagerScope(scope)
        val tool = ShowInfoTool()

        val result = tool.execute(
            validatedArgs(
                tool,
                """{"title":"Battery","metrics":[{"label":"Charge","value":"78","unit":"%","tone":"good"}],"buttons":[{"label":"Find charger","say":"Find a charger"}]}""",
            ),
            ctx,
        )

        assertEquals("staged", result.status)
        val card = stager.stagedCards().single() as InfoCard
        assertEquals("Battery", card.title)
        assertEquals(1, card.metrics.size)
        assertEquals("Find charger", card.buttons.single().label)
        assertEquals("Find a charger", card.buttons.single().say)
    }

    @Test
    fun `close_card suppresses the default card`() = runTest {
        val scope = ScopeFixture()
        val (stager, ctx) = stagerScope(scope)
        val tool = CloseCardTool()

        val result = tool.execute(validatedArgs(tool, """{}"""), ctx)

        assertEquals("closed", result.status)
        assertTrue(stager.isCloseRequested())
        assertTrue(stager.isDefaultCardSuppressed())

        val policy = DefaultCardPolicy()
        val place = putPlace(scope, Section5Fixtures.ahDamrak)
        val card = policy.cardFor(
            DefaultCardInput(
                origin = ToolOrigin.VOICE,
                cardsEnabled = true,
                defaultCardSuppressed = stager.isDefaultCardSuppressed(),
                events = listOf(
                    TurnToolEvent(
                        toolName = "place_details",
                        ok = true,
                        status = "found",
                        resultJson = """{"ok":true,"status":"found","place":{"ref":"${place.ref.value}"}}""",
                    ),
                    TurnToolEvent(toolName = "close_card", ok = true, status = "closed"),
                ),
            ),
            entities = scope.entities,
            stager = stager,
        )
        assertNull("close_card suppresses the default card", card)
    }

    // --- DefaultCardPolicy --------------------------------------------------------

    @Test
    fun `default policy shows the found entity card`() = runTest {
        val ports = FakePorts()
        val search = PlaceDetailsTool(ports.places)
        val scope = ScopeFixture()
        val found = search.execute(validatedArgs(search, """{"query":"Jumbo"}"""), scope.context())
        val ref = json(found).getJSONObject("place").getString("ref")
        val stager = CardStager().apply { startTurn() }

        val card = DefaultCardPolicy(factory = EntityCardFactory(routes = ports.routeStatus)).cardFor(
            DefaultCardInput(
                origin = ToolOrigin.VOICE,
                cardsEnabled = true,
                events = listOf(
                    TurnToolEvent("place_details", ok = true, status = "found", resultJson = found.json),
                ),
            ),
            entities = scope.entities,
            stager = stager,
        )

        assertNotNull(card)
        assertEquals(EntityRef.parseOrNull(ref), (card as EntityCard).ref)
        assertEquals("k1", card.id)
    }

    @Test
    fun `default policy shows a which one list for multiple`() = runTest {
        val ports = FakePorts()
        val search = PlaceDetailsTool(ports.places)
        val scope = ScopeFixture()
        val multiple = search.execute(validatedArgs(search, """{"query":"Albert Heijn"}"""), scope.context())
        val stager = CardStager().apply { startTurn() }

        val card = DefaultCardPolicy().cardFor(
            DefaultCardInput(
                origin = ToolOrigin.VOICE,
                cardsEnabled = true,
                events = listOf(
                    TurnToolEvent("place_details", ok = true, status = "multiple", resultJson = multiple.json),
                ),
            ),
            entities = scope.entities,
            stager = stager,
        ) as ListCard

        assertEquals("Which one?", card.title)
        assertEquals(3, card.rows.size)
        assertEquals("Albert Heijn Centraal Station", (card.rows.first() as ListCardRow.Ref).name)
    }

    // --- A3: multiple from call/navigate/set_place, and the harness battery card ----

    private fun multipleEvent(toolName: String, refs: List<String>, ok: Boolean = true): TurnToolEvent {
        val matches = refs.joinToString(",") { ref -> "{\"ref\":\"$ref\"}" }
        return TurnToolEvent(
            toolName,
            ok = ok,
            status = "multiple",
            resultJson = """{"ok":$ok,"status":"multiple","matches":[$matches]}""",
        )
    }

    private fun batteryEvent(
        topics: String,
        status: String = "snapshot",
        ok: Boolean = true,
    ) = TurnToolEvent(
        "vehicle_status",
        ok = ok,
        status = status,
        resultJson = """{"ok":$ok,"status":"$status","topics":{$topics}}""",
    )

    @Test
    fun `default policy lists multiple matches from call navigate and set_place`() = runTest {
        val scope = ScopeFixture()
        val first = putPlace(scope, Section5Fixtures.ahCentraal)
        val second = putPlace(scope, Section5Fixtures.ahDamrak)
        val refs = listOf(first.ref.value, second.ref.value)
        val policy = DefaultCardPolicy()

        for (toolName in listOf("call", "navigate", "set_place")) {
            val stager = CardStager().apply { startTurn() }
            val card = policy.cardFor(
                defaultInput(events = listOf(multipleEvent(toolName, refs))),
                scope.entities,
                stager,
            ) as ListCard

            assertEquals("$toolName multiple title", "Which one?", card.title)
            assertEquals("$toolName multiple rows", refs, card.rows.mapNotNull { (it as? ListCardRow.Ref)?.ref?.value })
        }
    }

    @Test
    fun `default policy ignores travel_time multiple and failed multiple results`() = runTest {
        val scope = ScopeFixture()
        val first = putPlace(scope, Section5Fixtures.ahCentraal)
        val policy = DefaultCardPolicy()
        val stager = CardStager().apply { startTurn() }

        assertNull(
            "travel_time multiple is not a deciding lookup",
            policy.cardFor(
                defaultInput(events = listOf(multipleEvent("travel_time", listOf(first.ref.value)))),
                scope.entities,
                stager,
            ),
        )
        assertNull(
            "a failed call multiple is not a deciding lookup",
            policy.cardFor(
                defaultInput(events = listOf(multipleEvent("call", listOf(first.ref.value), ok = false))),
                scope.entities,
                stager,
            ),
        )
    }

    @Test
    fun `default policy stands down when an action succeeds after a call multiple`() = runTest {
        val scope = ScopeFixture()
        val first = putPlace(scope, Section5Fixtures.ahCentraal)
        val policy = DefaultCardPolicy()
        val stager = CardStager().apply { startTurn() }
        val events = listOf(
            multipleEvent("call", listOf(first.ref.value)),
            TurnToolEvent("set_place", ok = true, status = "saved"),
        )

        assertNull(
            "a later successful action suppresses the default list",
            policy.cardFor(defaultInput(events = events), scope.entities, stager),
        )
    }

    @Test
    fun `default policy shows the harness battery card from live values for a battery snapshot`() = runTest {
        val scope = ScopeFixture()
        val stager = CardStager().apply { startTurn() }
        // The tool readings (11 / 22) must be ignored: charge and range come from live only.
        val battery = batteryEvent(
            """"battery":[{"label":"Charge","value":"11","unit":"%"},{"label":"Range","value":"22","unit":"km"}]""",
        )

        val card = DefaultCardPolicy().cardFor(
            DefaultCardInput(
                origin = ToolOrigin.VOICE,
                cardsEnabled = true,
                events = listOf(battery),
                liveBatteryPercent = 78,
                liveRangeKm = 312,
            ),
            scope.entities,
            stager,
        ) as InfoCard

        assertEquals("Battery", card.title)
        assertEquals(listOf("Charge" to "78", "Range" to "312"), card.metrics.map { it.label to it.value })
        assertEquals(listOf("%", "km"), card.metrics.map { it.unit })
        assertEquals("Find charger", card.buttons.single().label)
        assertEquals("Find a charger", card.buttons.single().say)
    }

    @Test
    fun `battery card uses live charge and range when topics carry no readings`() = runTest {
        val scope = ScopeFixture()
        val stager = CardStager().apply { startTurn() }
        val charging = batteryEvent(""""charging":[{"label":"Charging","value":"No"}]""")

        val card = DefaultCardPolicy().cardFor(
            DefaultCardInput(
                origin = ToolOrigin.VOICE,
                cardsEnabled = true,
                events = listOf(charging),
                liveBatteryPercent = 64,
                liveRangeKm = 280,
            ),
            scope.entities,
            stager,
        ) as InfoCard

        assertEquals(listOf("64", "280"), card.metrics.map { it.value })
    }

    @Test
    fun `battery card stands down for agent cards other topics and later actions`() = runTest {
        val scope = ScopeFixture()
        val policy = DefaultCardPolicy()
        val battery = batteryEvent(
            """"battery":[{"label":"Charge","value":"78","unit":"%"}]""",
        )
        val stager = CardStager().apply { startTurn() }

        // Live values are present throughout, so each null is caused by the stand-down
        // reason named in its message, not by a missing live reading.
        fun liveInput(events: List<TurnToolEvent>) = DefaultCardInput(
            origin = ToolOrigin.VOICE,
            cardsEnabled = true,
            events = events,
            liveBatteryPercent = 78,
            liveRangeKm = 312,
        )
        assertNull(
            "an agent card tool wins over the harness battery card",
            policy.cardFor(
                liveInput(
                    listOf(
                        battery,
                        TurnToolEvent("show_info", ok = true, status = "staged"),
                    ),
                ),
                scope.entities,
                stager,
            ),
        )
        assertNull(
            "a climate-only snapshot gets no battery card",
            policy.cardFor(
                liveInput(
                    listOf(
                        batteryEvent(""""climate":[{"label":"Cabin temperature","value":"21","unit":"degC"}]"""),
                    ),
                ),
                scope.entities,
                stager,
            ),
        )
        assertNull(
            "a later successful action suppresses the battery card",
            policy.cardFor(
                liveInput(
                    listOf(
                        battery,
                        TurnToolEvent("media", ok = true, status = "done"),
                    ),
                ),
                scope.entities,
                stager,
            ),
        )
        assertNull(
            "a failed vehicle_status snapshot gets no battery card",
            policy.cardFor(
                liveInput(listOf(batteryEvent(
                    """"battery":[{"label":"Charge","value":"78"}]""",
                    ok = false,
                ))),
                scope.entities,
                stager,
            ),
        )
    }

    private fun foundEvent(placeRef: String) = TurnToolEvent(
        "place_details",
        ok = true,
        status = "found",
        resultJson = """{"ok":true,"status":"found","place":{"ref":"$placeRef"}}""",
    )

    private fun defaultInput(
        origin: ToolOrigin = ToolOrigin.VOICE,
        cardsEnabled: Boolean = true,
        events: List<TurnToolEvent>,
    ) = DefaultCardInput(origin, cardsEnabled = cardsEnabled, events = events)

    @Test
    fun `default policy stands down in automation and when cards are off`() = runTest {
        val scope = ScopeFixture()
        val place = putPlace(scope, Section5Fixtures.ahDamrak)
        val found = foundEvent(place.ref.value)
        val stager = CardStager().apply { startTurn() }
        val policy = DefaultCardPolicy()

        assertNull(
            policy.cardFor(defaultInput(ToolOrigin.AUTOMATION, events = listOf(found)), scope.entities, stager),
        )
        assertNull(
            policy.cardFor(defaultInput(cardsEnabled = false, events = listOf(found)), scope.entities, stager),
        )
    }

    @Test
    fun `default policy stands down after actions card tools and started calls`() = runTest {
        val scope = ScopeFixture()
        val place = putPlace(scope, Section5Fixtures.ahDamrak)
        val found = foundEvent(place.ref.value)
        val stager = CardStager().apply { startTurn() }
        val policy = DefaultCardPolicy()
        val afterNavigate = listOf(found, TurnToolEvent("navigate", ok = true, status = "started"))
        val afterShowCard = listOf(found, TurnToolEvent("show_card", ok = true, status = "staged"))
        val afterCall = listOf(
            found,
            TurnToolEvent("call", ok = true, status = "calling", endsTurn = true),
        )

        assertNull(policy.cardFor(defaultInput(events = afterNavigate), scope.entities, stager))
        assertNull(policy.cardFor(defaultInput(events = afterShowCard), scope.entities, stager))
        assertNull(policy.cardFor(defaultInput(events = afterCall), scope.entities, stager))
        // A failed action after the lookup does not block the default card.
        val afterFailedNavigate = listOf(
            found,
            TurnToolEvent("navigate", ok = false, status = "navigator_not_installed"),
        )
        assertNotNull(policy.cardFor(defaultInput(events = afterFailedNavigate), scope.entities, stager))
    }

    @Test
    fun `card tools are final when ok`() {
        assertTrue(ShowCardTool().policy.finalWhenOk)
        assertTrue(ShowListTool().policy.finalWhenOk)
        assertTrue(ShowInfoTool().policy.finalWhenOk)
        assertTrue(CloseCardTool().policy.finalWhenOk)
    }
}
