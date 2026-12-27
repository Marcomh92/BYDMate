package com.bydmate.app.assistant.guards

import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.services.MessagesService
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.testkit.FakePhoneTimeSource
import com.bydmate.app.phonelink.LinkContentGate
import com.bydmate.app.phonelink.LinkMessagesSource
import com.bydmate.app.phonelink.PhoneMessage
import com.bydmate.app.phonelink.PhoneMessageSender
import com.bydmate.app.phonelink.PhoneMessageThread
import com.bydmate.app.phonelink.PhoneMessagesRemoved
import com.bydmate.app.ui.assistant.strip.Notifier
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.ZoneId
import javax.inject.Provider

/**
 * W-04 / D-4 clock-domain guard: phone timestamps (message keep-unread expiry, the two-hour
 * link-content rules, calendar windows) must be judged on the phone-aligned clock
 * (`PhoneTimeSource.phoneNowMs()` over `LinkClockSync`), never on the car's
 * `System.currentTimeMillis()`. The one legitimate reader of the car clock for phone time is
 * the phone clock adapter itself (`phonelink/LinkClockSync.kt`, which derives the offset).
 *
 * The v3 roots still contain car-clock uses that are correct — DI-overridable default clock
 * lambdas, deadlines, transcript stamps, the fake phone. Those are pinned below by exact
 * per-file occurrence counts: any NEW `System.currentTimeMillis` use in the roots fails here
 * until it is reviewed and pinned (or, better, routed through the phone clock). The two
 * phone-timestamp judges with no possible car-clock excuse — `MessagesService` (keep-unread
 * and last-off) and `CalendarService` — must stay at zero and must read `phoneNowMs()`.
 *
 * Logic verified: source scan over the assistant root and the phonelink root (comments
 * included, matching the no-Cyrillic guard's raw-scan precedent).
 */
class ClockDomainGuardTest {

    private val sourceRoot: File by lazy {
        listOf(
            File("app/src/main/kotlin/com/bydmate/app"),
            File("src/main/kotlin/com/bydmate/app"),
        ).firstOrNull { it.isDirectory }
            ?: error("Could not locate main source root from user.dir=${System.getProperty("user.dir")}")
    }

    private val carClockPattern = Regex("""System\.currentTimeMillis|System::currentTimeMillis""")

    /** Pinned car-clock occurrences per file (relative to the app package root), reviewed 2026-12-24. */
    private val pinnedCounts = mapOf(
        "assistant/AssistantEngine.kt" to 2,
        "assistant/capabilities/calendar/CalendarLeaveByResolver.kt" to 1,
        "assistant/capabilities/calendar/CalendarWriteStore.kt" to 1,
        "assistant/capabilities/contacts/ContactDetailsTool.kt" to 1,
        // The fallback of a nullable PhoneTimeSource; production injects the phone clock.
        "assistant/capabilities/messages/MessageProposalHandler.kt" to 1,
        "assistant/capabilities/navigation/NavigateTool.kt" to 1,
        "assistant/capabilities/phone/CallTool.kt" to 1,
        "assistant/cards/ImageRefStore.kt" to 1,
        "assistant/core/ConversationEvent.kt" to 1,
        "assistant/core/ConversationStore.kt" to 1,
        "assistant/core/EarlierTodayStore.kt" to 1,
        "assistant/core/SessionTranscriptRecorder.kt" to 1,
        "assistant/core/SessionTranscriptStore.kt" to 1,
        "assistant/core/TurnRunner.kt" to 1,
        "assistant/initiative/InitiativeEngine.kt" to 1,
        "assistant/llm/OpenAiCompatLlmClient.kt" to 1,
        "assistant/llm/RecordingLlmClient.kt" to 1,
        "assistant/memory/MemoryMigration.kt" to 1,
        "assistant/memory/MemoryStore.kt" to 1,
        "assistant/ports/ContactsPort.kt" to 1,
        "assistant/services/BriefingComposer.kt" to 1,
        "assistant/services/CallControlService.kt" to 1,
        "assistant/services/CallHistoryService.kt" to 1,
        "assistant/services/CarDataService.kt" to 1,
        "assistant/services/ChargeLogService.kt" to 1,
        "assistant/services/ChargerService.kt" to 1,
        "assistant/services/DeviceLiveContextProvider.kt" to 1,
        "assistant/services/LeaveTimeMonitor.kt" to 1,
        "assistant/services/LocationService.kt" to 2,
        "assistant/services/MemoryService.kt" to 1,
        "assistant/services/PlaceSearchService.kt" to 1,
        "assistant/services/ReminderService.kt" to 1,
        "assistant/services/RouteStarter.kt" to 1,
        "assistant/services/RouteStatusService.kt" to 1,
        "assistant/services/RunningLateMonitor.kt" to 1,
        "assistant/services/TripCompanion.kt" to 1,
        "assistant/services/VehicleService.kt" to 1,
        "assistant/services/WeatherService.kt" to 1,
        "assistant/services/WebSearchService.kt" to 1,
        "assistant/signals/CarSignalsFeed.kt" to 1,
        "assistant/signals/IgnitionSource.kt" to 1,
        "assistant/stage/Stage.kt" to 1,
        "assistant/voice/AssistantVoiceBridge.kt" to 1,
        "phonelink/FakePhoneSource.kt" to 1,
        "phonelink/LinkCalendarCache.kt" to 1,
        "phonelink/LinkCallStateSource.kt" to 1,
        "phonelink/LinkCapabilities.kt" to 1,
        "phonelink/LinkClient.kt" to 1,
        "phonelink/LinkClockSync.kt" to 1,
        "phonelink/LinkContactsSource.kt" to 1,
        "phonelink/LinkContentGate.kt" to 1,
        "phonelink/LinkTrace.kt" to 1,
    )

    private fun roots(): List<File> = listOf("assistant", "phonelink")
        .flatMap { rel ->
            File(sourceRoot, rel).walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .sortedBy { it.path }
                .toList()
        }

    private fun relative(file: File): String =
        file.toRelativeString(sourceRoot).replace('\\', '/')

    private fun carClockCount(file: File): Int =
        carClockPattern.findAll(file.readText(Charsets.UTF_8)).count()

    @Test
    fun `no new car-clock reads appear in the v3 roots`() {
        val files = roots()
        assertTrue("Expected v3 sources, found ${files.size}", files.size >= 100)
        val violations = mutableListOf<String>()
        for (file in files) {
            val rel = relative(file)
            val expected = pinnedCounts[rel] ?: 0
            val actual = carClockCount(file)
            if (actual != expected) {
                violations += "$rel: $actual car-clock reads (pinned $expected) — " +
                    "judge phone timestamps via PhoneTimeSource.phoneNowMs(), or pin the new " +
                    "car-clock use here with a justification"
            }
        }
        for (rel in pinnedCounts.keys) {
            assertTrue("pinned file $rel no longer exists", File(sourceRoot, rel).isFile)
        }
        assertTrue(
            "Car-clock drift in assistant + phonelink roots:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }

    @Test
    fun `phone-timestamp judges read the phone clock and never the car clock`() {
        // MessagesService judges keep-unread expiry and last-off; CalendarService judges the
        // calendar window/cache. Both are wired to PhoneTimeSource in production DI (W-04).
        for (rel in listOf("assistant/services/MessagesService.kt", "assistant/services/CalendarService.kt")) {
            val file = File(sourceRoot, rel)
            assertTrue("expected $rel", file.isFile)
            val text = file.readText(Charsets.UTF_8)
            assertTrue("$rel must judge phone timestamps on phoneNowMs()", text.contains("phoneNowMs()"))
            assertTrue(
                "$rel must not read the car clock",
                carClockPattern.findAll(text).count() == 0,
            )
        }
    }

    // The scans above only count reads. A car clock handed to the inbox and compared with
    // phone message times is caught by behaviour: `TurnRunnerPhoneContextTest` (D1),
    // `MessagesTakeoverTest` (D2) and the case below.
    @Test
    fun `an inbox asked with a car clock hours ahead still judges age on the phone clock`() {
        val phoneNow = 1_785_000_000_000L
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val posted = MutableSharedFlow<PhoneMessageThread>(extraBufferCapacity = 1)
        val linkMessages = mockk<LinkMessagesSource> {
            every { this@mockk.posted } returns posted
            every { removed } returns MutableSharedFlow<PhoneMessagesRemoved>()
            every { activeThreads } returns MutableSharedFlow<List<PhoneMessageThread>>()
            every { sessionReady } returns MutableSharedFlow<Unit>()
        }
        val service = MessagesService(
            settings = AssistantSettings(FakeSharedPreferences()).apply { setMessagesKeepMin(60) },
            linkMessages = linkMessages,
            notifier = mockk<Notifier>(relaxed = true),
            stage = mockk<Stage>(relaxed = true),
            contentGate = LinkContentGate(scope) { phoneNow },
            engine = Provider { mockk<AssistantEngine>(relaxed = true) },
            initiatives = Provider { mockk<InitiativeEngine>(relaxed = true) },
            scope = scope,
            phoneTime = FakePhoneTimeSource.of({ phoneNow }, ZoneId.of("Europe/Amsterdam")),
        )
        try {
            service.start()
            check(
                posted.tryEmit(
                    PhoneMessageThread(
                        threadId = "th1",
                        app = "com.whatsapp",
                        appLabel = "WhatsApp",
                        group = false,
                        title = "",
                        messages = listOf(PhoneMessage(tsMs = phoneNow, from = "Femke", text = "Tot zo")),
                        canReply = true,
                        canMarkRead = true,
                        sender = PhoneMessageSender(name = "Femke", number = null),
                    ),
                ),
            )

            assertEquals(1, service.unread(phoneNow + 3 * 3_600_000L).size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `the phone clock adapter is the one sanctioned car-clock reader for phone time`() {
        val adapter = File(sourceRoot, "phonelink/LinkClockSync.kt")
        assertTrue("phone clock adapter exists", adapter.isFile)
        val text = adapter.readText(Charsets.UTF_8)
        assertTrue("adapter derives phone time", text.contains("fun phoneNowMs()"))
        val port = File(sourceRoot, "assistant/ports/PhoneTimeSource.kt")
        assertTrue("PhoneTimeSource port exists", port.isFile)
        assertTrue(
            "the port speaks phoneNowMs",
            port.readText(Charsets.UTF_8).contains("fun phoneNowMs()"),
        )
    }
}
