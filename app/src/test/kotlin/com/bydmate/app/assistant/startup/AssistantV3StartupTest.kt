package com.bydmate.app.assistant.startup

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.util.CrashLog
import com.bydmate.app.voice.VoiceJournal
import com.bydmate.app.voice.VoiceJournalEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * W-03 / LNK-12: v3 services are resolved and started after the crash handler is installed, each
 * in its own guard. A throwing provider (or a throwing `start()`) must be recorded in [CrashLog]
 * and the voice journal, must not propagate out of [AssistantV3Startup.start], and must not stop
 * the remaining services — trip recording included — from starting.
 *
 * Adversary angles: provider throws before any service object exists, `start()` throws, the
 * failing service sits in the middle of the list, and even the journaling of the failure throws.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class AssistantV3StartupTest {

    private lateinit var context: Context
    private lateinit var journal: VoiceJournal
    private val started = mutableListOf<String>()

    @Before fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        journal = VoiceJournal()
        started.clear()
    }

    private fun startup(vararg services: AssistantV3Startup.Service) = AssistantV3Startup(
        context = context,
        voiceJournal = { journal },
        services = services.toList(),
    )

    private fun recording(name: String) = AssistantV3Startup.Service(name) { started += name }

    @Test fun `throwing provider is logged to CrashLog and journal and later services still start`() {
        val marker = "w03-provider-boom"
        val startup = startup(
            recording("before"),
            AssistantV3Startup.Service("boom_service") { throw IllegalStateException(marker) },
            recording("trip_recorder"),
        )

        startup.start() // must not throw

        assertEquals(listOf("before", "trip_recorder"), started)
        assertTrue(
            "CrashLog must contain the failure",
            CrashLog.read(context).any { it.contains(marker) && it.contains("IllegalStateException") },
        )
        val entry = journal.entries.value.single { it.command == "assistant_v3_start:boom_service" }
        assertEquals("", entry.transcript)
        assertEquals(VoiceJournalEntry.Route.REFUSED, entry.route)
        assertEquals(VoiceJournalEntry.Outcome.ERROR, entry.outcome)
        assertEquals("assistant v3 start failed: boom_service", entry.detail)
        assertTrue(entry.reason.orEmpty().contains(marker))
    }

    @Test fun `throwing start of a resolved service is guarded the same way`() {
        val marker = "w03-start-boom"
        val startup = startup(
            AssistantV3Startup.Service("broken_start") { throw IllegalArgumentException(marker) },
            recording("after"),
        )

        startup.start()

        assertEquals(listOf("after"), started)
        assertTrue(CrashLog.read(context).any { it.contains(marker) })
        assertTrue(
            journal.entries.value.any { it.command == "assistant_v3_start:broken_start" },
        )
    }

    @Test fun `every service throwing still completes start and reports each failure`() {
        val startup = startup(
            AssistantV3Startup.Service("first_boom") { throw IllegalStateException("w03-first") },
            AssistantV3Startup.Service("second_boom") { throw IllegalStateException("w03-second") },
        )

        startup.start()

        val commands = journal.entries.value.map { it.command }
        assertTrue("assistant_v3_start:first_boom" in commands)
        assertTrue("assistant_v3_start:second_boom" in commands)
        val crashes = CrashLog.read(context).joinToString("\n")
        assertTrue(crashes.contains("w03-first"))
        assertTrue(crashes.contains("w03-second"))
    }

    @Test fun `a throwing voice journal provider cannot crash start either`() {
        val startup = AssistantV3Startup(
            context = context,
            voiceJournal = { throw IllegalStateException("journal gone") },
            services = listOf(
                AssistantV3Startup.Service("boom_service") { throw IllegalStateException("w03-x") },
                recording("survivor"),
            ),
        )

        startup.start()

        assertEquals(listOf("survivor"), started)
    }

    @Test fun `all services start in order and nothing is reported`() {
        startup(recording("a"), recording("b"), recording("c")).start()

        assertEquals(listOf("a", "b", "c"), started)
        assertTrue(journal.entries.value.isEmpty())
    }
}
