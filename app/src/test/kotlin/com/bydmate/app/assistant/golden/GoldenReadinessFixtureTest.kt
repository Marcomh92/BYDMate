package com.bydmate.app.assistant.golden

import android.content.Context
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.navdata.NavGuidance
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.assistant.capabilities.calendar.phoneEvent
import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.core.CalendarDetailLevel
import com.bydmate.app.assistant.core.PhoneContentKind
import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.initiative.Initiative
import com.bydmate.app.assistant.initiative.InitiativeDecision
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.initiative.InitiativeHoldInputs
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.assistant.initiative.InitiativeOffer
import com.bydmate.app.assistant.signals.AndroidAudioActivityPort
import com.bydmate.app.assistant.signals.DebugAudioActivitySeam
import com.bydmate.app.assistant.safety.ActionOrigin
import com.bydmate.app.assistant.services.LeaveTimeMonitor
import com.bydmate.app.assistant.services.PhoneDataReadiness
import com.bydmate.app.assistant.signals.CarSignalEvent
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.assistant.testkit.FakeCarSignals
import com.bydmate.app.assistant.testkit.P13FeedHandle
import com.bydmate.app.assistant.testkit.P2Harness
import com.bydmate.app.assistant.testkit.P13_T0
import com.bydmate.app.assistant.testkit.P13_ZONE
import com.bydmate.app.assistant.testkit.RecordingInitiativeDeliverer
import com.bydmate.app.assistant.testkit.p13At
import com.bydmate.app.assistant.testkit.p13CalendarService
import com.bydmate.app.assistant.testkit.p13Event
import com.bydmate.app.assistant.testkit.p13Settings
import com.bydmate.app.phonelink.PhoneEventsPage
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

/**
 * W-19b fixture goldens for D-1 to D-4, D-7, D-11, D-12, D-13 and D-14 plus the TST-2 production
 * session shape, on [AssistantV3GoldenFixture] (real runner, real calendar and message
 * services) and a raw production-default [InitiativeEngine] (10-minute gap, 3 per drive —
 * the P13 harness's gap=0 divergence deliberately not used here).
 *
 * Logic verified: messages off-switch end to end through the real `MessagesService` with
 * the production `PhoneContentAccess` wired, navigation-prompt hold and its 20 s cap, the
 * D-3 gap deferral (and the same-alert exemption), phone-zone context time,
 * D-7 repeat-rule summaries, street-beats-online projection, busy-calendar projection in
 * tool results, System[0] capability lines with the unread context item, and the D-14
 * start-of-drive wait for the first phone calendar refresh.
 */
class GoldenReadinessFixtureTest {

    /** Raw engine on production defaults (gap and per-drive max come from the constructor). */
    private class RawEngineHarness {
        var now: Long = P13_T0
        var holds = InitiativeHoldInputs()
        val signals = FakeCarSignals().apply { powered(P13_T0) }
        val deliverer = RecordingInitiativeDeliverer()
        val engine: InitiativeEngine = InitiativeEngine(
            deliverer = deliverer,
            trace = TurnTrace(ActionOrigin.SYSTEM) { now },
            clock = { now },
            holdInputs = { holds },
            signals = signals,
        )

        init {
            engine.onSignalEvent(CarSignalEvent.Start(P13_T0, firstDriveOfDay = false))
        }

        fun item(
            id: String,
            kind: InitiativeKind,
            dedupeKey: String? = null,
            alertKey: String? = null,
        ): Initiative = Initiative(
            id = id,
            kind = kind,
            text = "item $id",
            createdAtMs = now,
            dedupeKey = dedupeKey,
            alertKey = alertKey,
        )

        suspend fun pump() {
            repeat(100) {
                if (engine.tick() == null) return
            }
        }
    }

    // --- D-1 off means off -------------------------------------------------------------

    @Test
    fun `D1 messages off ingests nothing, on posts the strip, off again clears the unread list`() {
        val fixture = AssistantV3GoldenFixture()
        val harness = fixture.messagesHarness
        fixture.settings.setLinkUseMessages(false)
        assertTrue(
            "switching messages off evicts held content at once: ${fixture.evictedPhoneKinds}",
            PhoneContentKind.MESSAGES in fixture.evictedPhoneKinds,
        )

        harness.post(
            harness.thread(
                GoldenThreadSpec(threadId = "th-off"),
                messages = listOf(harness.msg("you should not see this", tsMs = AssistantV3GoldenFixture.FRI_T0 - 60_000L)),
            ),
        )
        // No settle wait: the harness service ingests synchronously on its Unconfined scope,
        // so post() returns only after the collector has processed (and here dropped) the
        // thread. The on-post below is the FIFO drain proof: this off-post was queued first.
        assertTrue("no strip while messages are off", harness.specs.isEmpty())
        assertTrue("nothing is listed while messages are off", harness.listed().isEmpty())
        assertTrue("nothing is spoken while messages are off", harness.spokenText().isEmpty())

        fixture.settings.setLinkUseMessages(true)
        harness.post(
            harness.thread(
                GoldenThreadSpec(threadId = "th-on"),
                messages = listOf(harness.msg("now you may see this", tsMs = AssistantV3GoldenFixture.FRI_T0 - 30_000L)),
            ),
        )
        P2Harness.awaitTrue(deadlineMs = 5_000) { harness.specs.isNotEmpty() }
        // Drain proof for the off-post above: the posted flow is FIFO, so the on-thread's
        // strip landing proves the earlier off-thread was already processed — and dropped.
        assertEquals("only the on-thread posts a strip", 1, harness.specs.size)
        assertTrue(
            "the off-thread's text is never spoken",
            "you should not see this" !in harness.spokenText(),
        )
        assertTrue("the unread list carries the thread while on", harness.listed().isNotEmpty())

        fixture.settings.setLinkUseMessages(false)
        assertTrue("switching off clears the unread list at once", harness.listed().isEmpty())
        assertTrue(
            "the unread context source is empty while off",
            fixture.messagesHarness.service.unread(AssistantV3GoldenFixture.FRI_T0).isEmpty(),
        )
    }

    // --- D-2 navigation prompt hold -----------------------------------------------------

    @Test
    fun `D2 reminder held only while the navigation prompt plays`() = runTest {
        val harness = RawEngineHarness()
        harness.holds = InitiativeHoldInputs(navigationPromptPlaying = true)
        harness.engine.submit(harness.item("nav-1", InitiativeKind.REMINDER))

        assertNull("held while the prompt plays", harness.engine.tick())

        harness.holds = InitiativeHoldInputs()
        harness.now += 1_500
        assertEquals("nav-1", harness.engine.tick()?.id)
        assertEquals(listOf("nav-1"), harness.deliverer.deliveredIds())
    }

    @Test
    fun `D2 navigation hold never lasts longer than the 20 second cap`() = runTest {
        val harness = RawEngineHarness()
        harness.holds = InitiativeHoldInputs(navigationPromptPlaying = true)
        harness.engine.submit(harness.item("nav-cap", InitiativeKind.REMINDER))

        assertNull(harness.engine.tick())
        harness.now += AssistantBudgets.INITIATIVE_NAV_HOLD_CAP_MS
        assertEquals(
            "the cap releases the item even while the prompt still plays",
            "nav-cap",
            harness.engine.tick()?.id,
        )
    }

    /** Engine wired exactly like production's hold provider, but through the real audio port. */
    private class AudioPortHarness {
        var now: Long = P13_T0
        val port = AndroidAudioActivityPort(mockk<Context>(relaxed = true))
        val signals = FakeCarSignals().apply { powered(P13_T0) }
        val deliverer = RecordingInitiativeDeliverer()
        val engine: InitiativeEngine = InitiativeEngine(
            deliverer = deliverer,
            trace = TurnTrace(ActionOrigin.SYSTEM) { now },
            clock = { now },
            holdInputs = {
                InitiativeHoldInputs(navigationPromptPlaying = port.navigationPromptSignal().playing)
            },
            signals = signals,
        )

        init {
            engine.onSignalEvent(CarSignalEvent.Start(P13_T0, firstDriveOfDay = false))
        }

        fun item(id: String, kind: InitiativeKind, offer: InitiativeOffer? = null): Initiative =
            Initiative(
                id = id,
                kind = kind,
                text = "item $id",
                createdAtMs = now,
                offer = offer,
            )
    }

    @Test
    fun `HAR-01 real audio port over an active route with no prompt playing speaks within seconds`() = runTest {
        val previousSeam = DebugAudioActivitySeam.navigationPromptPlaying
        DebugAudioActivitySeam.navigationPromptPlaying = { false }
        try {
            NavGuidanceHub.update(
                NavGuidance(maneuverGaode = 2, distanceMeters = 500),
                NavGuidanceHub.Source.A11Y,
                nowMs = System.currentTimeMillis(),
            )
            assertTrue("the route is active (D-2 holds on prompt playback only)", NavGuidanceHub.isActiveNow())

            val harness = AudioPortHarness()
            assertFalse(
                "no prompt audio is playing through the real port",
                harness.port.navigationPromptSignal().playing,
            )

            harness.engine.submit(harness.item("reminder-1", InitiativeKind.REMINDER))
            assertEquals("reminder-1", harness.engine.tick()?.id)
            harness.now += 2_000

            harness.engine.submit(
                harness.item(
                    "msg-1",
                    InitiativeKind.MESSAGE_READING,
                    offer = InitiativeOffer(question = "Reply?"),
                ),
            )
            assertEquals("msg-1", harness.engine.tick()?.id)
            harness.now += 2_000

            harness.engine.submit(harness.item("late-1", InitiativeKind.RUNNING_LATE))
            assertEquals("late-1", harness.engine.tick()?.id)
            assertEquals(
                listOf("reminder-1", "msg-1", "late-1"),
                harness.deliverer.deliveredIds(),
            )
        } finally {
            DebugAudioActivitySeam.navigationPromptPlaying = previousSeam
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `HAR-01 inverse real port prompt playing holds then the one second tail releases`() = runTest {
        val previousSeam = DebugAudioActivitySeam.navigationPromptPlaying
        var promptPlaying = true
        DebugAudioActivitySeam.navigationPromptPlaying = { promptPlaying }
        try {
            val harness = AudioPortHarness()
            harness.engine.submit(harness.item("reminder-held", InitiativeKind.REMINDER))
            assertNull("a playing prompt holds the item (D-2)", harness.engine.tick())

            promptPlaying = false
            harness.now += 500
            assertNull("still inside the 1 s tail after the prompt ends", harness.engine.tick())

            harness.now += 1_000
            assertEquals("reminder-held", harness.engine.tick()?.id)
        } finally {
            DebugAudioActivitySeam.navigationPromptPlaying = previousSeam
        }
    }

    @Test
    fun `D2 navigation hold cap runs from when navigation started holding the item`() = runTest {
        val harness = RawEngineHarness()
        harness.engine.submit(harness.item("nav-anchor", InitiativeKind.REMINDER))

        // The item is already 25 s old when the prompt starts: the 20 s cap must count from
        // the hold start, not from creation, or this would deliver immediately.
        harness.now += 25_000
        harness.holds = InitiativeHoldInputs(navigationPromptPlaying = true)
        assertNull(harness.engine.tick())
        harness.now += 19_000
        assertNull("19 s into the hold the item is still held", harness.engine.tick())
        harness.now += 1_500
        assertEquals(
            "past 20 s from the hold start the cap releases it",
            "nav-anchor",
            harness.engine.tick()?.id,
        )
    }

    @Test
    fun `HAR-14 optional P2 item is dropped at power-off and never delivered at the next start`() = runTest {
        val harness = RawEngineHarness()
        harness.engine.submit(harness.item("wx-1", InitiativeKind.DESTINATION_WEATHER))
        harness.engine.onSignalEvent(CarSignalEvent.Off(harness.now + 1_000))
        harness.now += 1_000

        assertTrue("the optional item leaves the queue at power-off", harness.engine.pendingSnapshot().isEmpty())
        assertTrue(
            "the drop is recorded as car_off",
            harness.engine.diagnostics.snapshot().any {
                it is InitiativeDecision.Dropped && it.id == "wx-1" && it.reason == "car_off"
            },
        )

        harness.engine.onSignalEvent(CarSignalEvent.Start(harness.now + 1_000, firstDriveOfDay = false))
        harness.pump()
        assertTrue(
            "a dropped optional item is not resurrected at the next start",
            harness.deliverer.deliveredIds().isEmpty(),
        )
    }

    // --- D-3 the gap defers -------------------------------------------------------------

    @Test
    fun `D3 a distinct P2 alert inside the gap waits until the gap ends`() = runTest {
        val harness = RawEngineHarness()
        harness.engine.submit(
            harness.item("lead-1", InitiativeKind.LEAVE_TIME, dedupeKey = "lead:e1", alertKey = "leave:e1"),
        )
        harness.pump()
        assertEquals(listOf("lead-1"), harness.deliverer.deliveredIds())

        harness.now += 120_000
        // A break offer outlives the gap (15 min TTL); a leave alert would expire after 5.
        harness.engine.submit(
            harness.item("lead-2", InitiativeKind.BREAK, dedupeKey = "break:drive", alertKey = "break:drive"),
        )
        assertNull("inside the 10-minute gap the second alert defers, it is not dropped", harness.engine.tick())
        assertTrue(
            "the deferred alert stays pending",
            harness.engine.pendingSnapshot().any { it.id == "lead-2" },
        )

        harness.now += 481_000
        harness.pump()
        assertEquals(listOf("lead-1", "lead-2"), harness.deliverer.deliveredIds())
    }

    @Test
    fun `D3 the due phase of the same alert is not blocked by the gap`() = runTest {
        // D-3 same-alert exemption: "Leave in 10 minutes" and "Time to leave" share one
        // alertKey (one alert, never blocking each other), so the gap hold must not defer
        // the due phase behind the lead phase's gap.
        val harness = RawEngineHarness()
        harness.engine.submit(
            harness.item("lead", InitiativeKind.LEAVE_TIME, dedupeKey = "lead:e1", alertKey = "leave:e1"),
        )
        harness.pump()
        assertEquals(listOf("lead"), harness.deliverer.deliveredIds())

        harness.now += 60_000
        harness.engine.submit(
            harness.item("due", InitiativeKind.LEAVE_TIME, dedupeKey = "due:e1", alertKey = "leave:e1"),
        )
        assertEquals(
            "the due phase of the same alert speaks inside the lead's gap",
            "due",
            harness.engine.tick()?.id,
        )
    }

    @Test
    fun `PRO-02 closing time waits out the production gap after the briefing`() = runTest {
        val harness = RawEngineHarness()
        harness.engine.submit(harness.item("briefing-1", InitiativeKind.BRIEFING))
        harness.pump()
        assertEquals(listOf("briefing-1"), harness.deliverer.deliveredIds())

        harness.now += 120_000
        harness.engine.submit(harness.item("closing-1", InitiativeKind.CLOSING_TIME))
        assertNull("inside the 10-minute production gap the closing item defers", harness.engine.tick())
        assertTrue(
            "the deferred closing item stays pending",
            harness.engine.pendingSnapshot().any { it.id == "closing-1" },
        )

        harness.now += 481_000
        harness.pump()
        assertEquals(listOf("briefing-1", "closing-1"), harness.deliverer.deliveredIds())
    }

    @Test
    fun `PRO-02 destination weather waits out the production gap after closing time`() = runTest {
        val harness = RawEngineHarness()
        harness.engine.submit(harness.item("closing-2", InitiativeKind.CLOSING_TIME))
        harness.pump()
        assertEquals(listOf("closing-2"), harness.deliverer.deliveredIds())

        harness.now += 120_000
        harness.engine.submit(harness.item("wx-2", InitiativeKind.DESTINATION_WEATHER))
        assertNull("inside the gap the weather item defers", harness.engine.tick())
        assertTrue(harness.engine.pendingSnapshot().any { it.id == "wx-2" })

        harness.now += 481_000
        harness.pump()
        assertEquals(listOf("closing-2", "wx-2"), harness.deliverer.deliveredIds())
    }

    // --- D-4 phone clock and zone ---------------------------------------------------------

    @Test
    fun `D4 context time uses the phone zone not the JVM default zone`() = runTest {
        val original = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
            val fixture = AssistantV3GoldenFixture()
            fixture.seedTodayAgenda()
            fixture.llm.enqueueText("Hello.")
            fixture.runner.run(TurnInput.voice("Hello"))

            val request = llmRequestText(fixture.llm)
            assertTrue("08:41 Amsterdam is stamped: ${request.take(400)}", request.contains("08:41"))
            assertFalse("15:41 Shanghai must not appear", request.contains("15:41"))
        } finally {
            TimeZone.setDefault(original)
        }
    }

    // --- D-7 say what will be written -----------------------------------------------------

    private fun AssistantV3GoldenFixture.seedWeeklyEvent() {
        seedTodayAgenda()
        calendarPort.eventsPage = PhoneEventsPage(
            listOf(
                phoneEvent(
                    eventId = "evt-weekly",
                    title = "Weekly invented",
                    beginMs = at(18, 9, 30),
                    recurring = true,
                    rrule = "FREQ=WEEKLY;BYDAY=MO",
                ),
            ),
            truncated = false,
        )
    }

    private suspend fun AssistantV3GoldenFixture.deleteSummary(scope: String): String {
        llm.enqueue { toolCall("calendar", """{"when":"today"}""") }
        llm.enqueueText("The weekly invented is at half nine.")
        runner.run(TurnInput.voice("What's on today?"))

        llm.enqueue {
            toolCall("calendar_change", """{"action":"delete","ref":"e1","scope":"$scope"}""")
        }
        llm.enqueueText("Cancel it?")
        val turn = runner.run(TurnInput.voice("Cancel the weekly invented"))
        val outcome = turn.assertStatus("calendar_change", "needs_confirmation")
        return JSONObject(outcome.resultJson).getString("summary")
    }

    @Test
    fun `D7 deleting one occurrence of a series says only this one`() = runTest {
        val fixture = AssistantV3GoldenFixture()
        fixture.settings.setCalendarWriteId("cal-1")
        fixture.seedWeeklyEvent()

        val summary = fixture.deleteSummary("this")
        assertTrue(summary, summary.contains("Weekly invented"))
        assertTrue(summary, summary.contains("only this one"))
        assertFalse(summary, summary.contains("whole series"))
    }

    @Test
    fun `D7 deleting the whole series says the whole series`() = runTest {
        val fixture = AssistantV3GoldenFixture()
        fixture.settings.setCalendarWriteId("cal-1")
        fixture.seedWeeklyEvent()

        val summary = fixture.deleteSummary("all")
        assertTrue(summary, summary.contains("Weekly invented"))
        assertTrue(summary, summary.contains("the whole series"))
    }

    @Test
    fun `D7 moving an event names the current title and the new time`() = runTest {
        val fixture = AssistantV3GoldenFixture()
        fixture.settings.setCalendarWriteId("cal-1")
        fixture.seedTodayAgenda()
        fixture.llm.enqueue { toolCall("calendar", """{"when":"today"}""") }
        fixture.llm.enqueueText("The dentist is at half nine.")
        fixture.runner.run(TurnInput.voice("What's on today?"))

        fixture.llm.enqueue {
            toolCall("calendar_change", """{"action":"update","ref":"e1","start":"2026-12-18T10:00"}""")
        }
        fixture.llm.enqueueText("Move the dentist to ten?")
        val turn = fixture.runner.run(TurnInput.voice("Move the dentist to ten"))

        val outcome = turn.assertStatus("calendar_change", "needs_confirmation")
        val summary = JSONObject(outcome.resultJson).getString("summary")
        assertTrue(summary, summary.contains("Dentist"))
        assertTrue("the new time is stated: $summary", summary.contains("10:00"))
        assertTrue("the current time is stated: $summary", summary.contains("09:30"))
    }

    private fun AssistantV3GoldenFixture.seedDailyEvent() {
        seedTodayAgenda()
        calendarPort.eventsPage = PhoneEventsPage(
            listOf(
                phoneEvent(
                    eventId = "evt-daily",
                    title = "Daily invented",
                    beginMs = at(18, 9, 30),
                    recurring = true,
                    rrule = "FREQ=DAILY",
                ),
            ),
            truncated = false,
        )
    }

    @Test
    fun `D7 deleting one occurrence of a daily series names the daily series`() = runTest {
        val fixture = AssistantV3GoldenFixture()
        fixture.settings.setCalendarWriteId("cal-1")
        fixture.seedDailyEvent()

        val summary = fixture.deleteSummary("this")
        assertTrue(summary, summary.contains("Daily invented"))
        assertTrue(summary, summary.contains("only this one of the daily series"))
    }

    @Test
    fun `D7 renaming an event names both the current and the new title`() = runTest {
        val fixture = AssistantV3GoldenFixture()
        fixture.settings.setCalendarWriteId("cal-1")
        fixture.seedTodayAgenda()
        fixture.llm.enqueue { toolCall("calendar", """{"when":"today"}""") }
        fixture.llm.enqueueText("The dentist is at half nine.")
        fixture.runner.run(TurnInput.voice("What's on today?"))

        fixture.llm.enqueue {
            toolCall("calendar_change", """{"action":"update","ref":"e1","title":"New dentist name"}""")
        }
        fixture.llm.enqueueText("Rename it?")
        val turn = fixture.runner.run(TurnInput.voice("Rename the dentist"))

        val outcome = turn.assertStatus("calendar_change", "needs_confirmation")
        val summary = JSONObject(outcome.resultJson).getString("summary")
        assertTrue(summary, summary.contains("Dentist"))
        assertTrue(summary, summary.contains("New dentist name"))
        assertTrue("the rename is stated: $summary", summary.contains("rename to"))
    }

    // --- D-11 street address beats online link --------------------------------------------

    @Test
    fun `D11 an online event with a street address keeps leave-by and drops online`() = runTest {
        val fixture = AssistantV3GoldenFixture()
        fixture.seedTodayAgenda()
        fixture.calendarPort.eventsPage = PhoneEventsPage(
            listOf(
                phoneEvent(
                    eventId = "evt-street",
                    title = "Office meeting",
                    beginMs = fixture.at(18, 9, 30),
                    endMs = fixture.at(18, 10, 0),
                    location = "Zijlweg 120, Haarlem",
                    online = true,
                ),
            ),
            truncated = false,
        )
        fixture.llm.enqueue { toolCall("calendar", """{"when":"today"}""") }
        fixture.llm.enqueueText("At half nine on Zijlweg.")
        val turn = fixture.runner.run(TurnInput.voice("What's on today?"))

        val resultJson = turn.assertStatus("calendar", "events").resultJson
        assertFalse("a street address is not an online event: $resultJson", resultJson.contains("\"online\":true"))
        assertTrue("leave_by survives: $resultJson", resultJson.contains("leave_by"))
        assertTrue("travel minutes survive: $resultJson", resultJson.contains("travel_min"))
    }

    // --- D-12 one confident geocode match for a venue location (W-10 CAL-10) ------------------

    /**
     * One `calendar today` turn over a single event located at [locationWithVenue], with the
     * multi-candidate geocode knob set to [candidates] (the fake answers like the production
     * confident-match seam: a single covering candidate or null). Returns the tool result JSON.
     */
    private suspend fun AssistantV3GoldenFixture.calendarResultForVenueLocation(
        candidates: List<com.bydmate.app.assistant.ports.AddressCandidate>,
    ): String {
        // Wire the multi-candidate knob for this turn only: clear the fixture's single-result
        // fallback (the Zijlweg HOUSE candidate) and the counters, so the resolver answers
        // solely through confidentSingle over [candidates] (default precision UNKNOWN =
        // named-venue match), exactly like the service-level CAL-10 cases.
        calendarHarness.geocodeResult = null
        calendarHarness.geocodeCalls = 0
        calendarHarness.mapsKeyPresent = true
        calendarHarness.geocodeCandidates = candidates
        calendarPort.eventsPage = PhoneEventsPage(
            listOf(
                phoneEvent(
                    eventId = "evt-venue",
                    title = "Concert",
                    beginMs = at(18, 9, 30),
                    endMs = at(18, 10, 0),
                    location = "Invented Sports Centre, Haarlem",
                ),
            ),
            truncated = false,
        )
        llm.enqueue { toolCall("calendar", """{"when":"today"}""") }
        llm.enqueueText("At half nine at the sports centre.")
        val turn = runner.run(TurnInput.voice("What's on today?"))
        return turn.assertStatus("calendar", "events").resultJson
    }

    @Test
    fun `D12 a single venue geocode match covering the location gets leave-by`() = runTest {
        val fixture = AssistantV3GoldenFixture()
        fixture.seedTodayAgenda()
        val resultJson = fixture.calendarResultForVenueLocation(
            listOf(
                com.bydmate.app.assistant.ports.AddressCandidate(
                    formatted = "Invented Sports Centre, Haarlem",
                    lat = 52.40,
                    lon = 4.65,
                ),
            ),
        )
        assertTrue("the single venue match is accepted: $resultJson", resultJson.contains("leave_by"))
        assertTrue("travel minutes survive: $resultJson", resultJson.contains("travel_min"))
        assertEquals(1, fixture.calendarHarness.geocodeCalls)
    }

    @Test
    fun `D12 two geocode candidates for a venue location get no leave-by`() = runTest {
        val fixture = AssistantV3GoldenFixture()
        fixture.seedTodayAgenda()
        val resultJson = fixture.calendarResultForVenueLocation(
            listOf(
                com.bydmate.app.assistant.ports.AddressCandidate(
                    formatted = "Invented Sports Centre, Haarlem",
                    lat = 52.40,
                    lon = 4.65,
                ),
                com.bydmate.app.assistant.ports.AddressCandidate(
                    formatted = "Invented Sports Centre, Haarlem Noord",
                    lat = 52.42,
                    lon = 4.66,
                ),
            ),
        )
        assertFalse("several candidates are never guessed from: $resultJson", resultJson.contains("leave_by"))
        assertEquals(1, fixture.calendarHarness.geocodeCalls)
    }

    @Test
    fun `D12 a venue match in another town gets no leave-by`() = runTest {
        val fixture = AssistantV3GoldenFixture()
        fixture.seedTodayAgenda()
        val resultJson = fixture.calendarResultForVenueLocation(
            listOf(
                com.bydmate.app.assistant.ports.AddressCandidate(
                    formatted = "Invented Sports Centre, Amsterdam",
                    lat = 52.37,
                    lon = 4.89,
                ),
            ),
        )
        assertFalse(
            "a candidate that does not cover the named town is rejected: $resultJson",
            resultJson.contains("leave_by"),
        )
        assertEquals(1, fixture.calendarHarness.geocodeCalls)
    }

    // --- D-13 detail projection once ---------------------------------------------------------

    @Test
    fun `D13 a busy calendar title and place never reach the tool result`() = runTest {
        val fixture = AssistantV3GoldenFixture()
        // fixture.settings is the same instance the calendar harness service reads (the
        // fixture unifies them), so this BUSY level is the one CalendarTool projects with.
        fixture.settings.setCalendarDetailLevels(mapOf("cal-1" to CalendarDetailLevel.BUSY))
        fixture.seedTodayAgenda()
        fixture.calendarPort.eventsPage = PhoneEventsPage(
            listOf(
                phoneEvent(
                    eventId = "evt-busy",
                    title = "SENTINEL-BUSY-TITLE",
                    beginMs = fixture.at(18, 9, 30),
                    location = "SENTINEL STREET 9",
                ),
            ),
            truncated = false,
        )
        fixture.llm.enqueue { toolCall("calendar", """{"when":"today"}""") }
        fixture.llm.enqueueText("You're busy at half nine.")
        val turn = fixture.runner.run(TurnInput.voice("What's on today?"))

        val resultJson = turn.assertStatus("calendar", "events").resultJson
        assertFalse("busy title projected away: $resultJson", resultJson.contains("SENTINEL-BUSY-TITLE"))
        assertFalse("busy place projected away: $resultJson", resultJson.contains("SENTINEL STREET"))
        assertFalse("busy events carry no title key: $resultJson", resultJson.contains("\"title\""))
    }

    // --- TST-2 production session shape -------------------------------------------------------

    @Test
    fun `TST2 System0 carries calendar messages and calls lines and context carries unread`() = runTest {
        val fixture = AssistantV3GoldenFixture()
        fixture.seedTodayAgenda()
        val harness = fixture.messagesHarness
        harness.post(
            harness.thread(
                GoldenThreadSpec(threadId = "th1"),
                messages = listOf(harness.msg("TST2 invented hello", tsMs = AssistantV3GoldenFixture.FRI_T0 - 60_000L)),
            ),
        )
        P2Harness.awaitTrue(deadlineMs = 5_000) { harness.specs.isNotEmpty() }

        fixture.llm.enqueueText("Hello.")
        fixture.runner.run(TurnInput.voice("Hello"))

        val request = llmRequestText(fixture.llm)
        assertTrue("calendar capability line present", request.contains("- Calendar: use calendar for agenda and timing"))
        assertTrue("messages capability line present", request.contains("- Messages: the app reads messages aloud itself"))
        assertTrue(
            "calls capability line present (call history offered in the frozen snapshot)",
            request.contains("- Calls: call_history gives contact refs; calling back is still two-step."),
        )
        assertTrue(
            "proposals line present",
            request.contains("confirm is only for proposals (calendar, reminders, messages)"),
        )
        assertTrue("unread context item present: ${request.take(600)}", request.contains("unread"))
        assertFalse("message text stays out of the default request", request.contains("TST2 invented hello"))
    }

    // --- D-14 start-of-drive waits for the phone ------------------------------------------------

    private class FakePhoneDataReadiness : PhoneDataReadiness {
        val updates = MutableStateFlow(0L)

        override fun isPaired(): Boolean = true

        override val calendarUpdatedAtMs: StateFlow<Long> = updates

        override fun requestRefresh() = Unit
    }

    @Test
    fun `D14 at-start leave check waits for the first phone refresh then alerts once`() = runTest {
        val harness = P2Harness()
        try {
            val signals = FakeCarSignals().apply { powered(P13_T0) }
            val settings = p13Settings().apply {
                setVoiceLanguage(VoiceLanguage.EN)
                setProactiveLeave(true)
            }
            val event = p13Event(
                store = harness.conversation().entityStore,
                startMs = p13At(9, 30),
                endMs = p13At(10, 30),
                leaveByMs = p13At(9, 5),
                travelMin = 24,
            )
            var phoneEvents: List<com.bydmate.app.assistant.entities.Entity.Event> = emptyList()
            val raw = RawEngineHarness()
            val phoneData = FakePhoneDataReadiness()
            val monitor = LeaveTimeMonitor(
                settings = settings,
                initiativeEngine = raw.engine,
                feed = P13FeedHandle().feed,
                signals = signals,
                calendarService = p13CalendarService(events = { phoneEvents }),
                navStore = NavigationStateStore(),
                conversationStore = harness.store,
                clock = { P13_T0 },
                phrases = PhraseCatalog(),
                zone = { P13_ZONE },
                navSnapshot = { com.bydmate.app.navdata.NavGuidanceHub.Snapshot() },
                phoneData = phoneData,
            )
            monitor.start(backgroundScope)
            monitor.onBriefingSettled(P13_T0, accepted = false)
            runCurrent()

            assertTrue(
                "nothing is submitted before the phone data arrives",
                raw.engine.pendingSnapshot().isEmpty() && raw.deliverer.deliveredIds().isEmpty(),
            )

            phoneEvents = listOf(event)
            phoneData.updates.value = P13_T0
            runCurrent()
            raw.pump()

            assertTrue(
                "the leave alert is submitted once the first refresh lands: ${raw.engine.pendingSnapshot()}",
                raw.engine.pendingSnapshot().any { it.kind == InitiativeKind.LEAVE_TIME } ||
                    raw.deliverer.deliveredIds().isNotEmpty(),
            )
            assertEquals(
                listOf(InitiativeKind.LEAVE_TIME),
                raw.deliverer.delivered.map { it.first.kind },
            )
        } finally {
            harness.close()
        }
    }
}
