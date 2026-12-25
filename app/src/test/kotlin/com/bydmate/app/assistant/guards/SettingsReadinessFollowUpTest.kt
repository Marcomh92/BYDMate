package com.bydmate.app.assistant.guards

import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.R
import com.bydmate.app.assistant.testkit.P2Harness
import com.bydmate.app.assistant.voice.AnswerIntent
import com.bydmate.app.assistant.voice.AssistantVoiceBridge
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.util.appLocalizedContext
import com.bydmate.app.voice.VoiceLanguage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Follow-up settings readiness cases not covered by `ui/settings/SettingsReadinessW18Test`
 * (which pins the string resources and the page wiring by source scan):
 *
 * - SET-07 / CLL-18 through the real bridge: a single short media word ("stil") must NOT be
 *   taken as be-quiet while idle (it becomes a normal turn), and MUST be taken as
 *   [AnswerIntent.BE_QUIET] while a Stage prompt (question listening window) is active —
 *   the production wiring passes `duringPrompt = stage.isPromptActive()`.
 * - SET-13 by behavior: the unknown-caller label resolves through the app-language context
 *   (`appLocalizedContext()` over `LocalePreferences`), so the language the driver picked in
 *   the app — not the head unit's system locale — decides "Unknown caller" vs its Russian
 *   form. The announcer is pinned to that same call by source scan.
 *
 * Logic verified: real `P2Harness` bridge + Stage question window, and Robolectric
 * localized resources over a real `LocalePreferences`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class SettingsReadinessFollowUpTest {

    private var harness: P2Harness? = null

    @After
    fun tearDown() {
        harness?.close()
        harness = null
    }

    @Test
    fun `SET-07 a short be-quiet word is a normal turn while idle and be-quiet during a prompt`() {
        val h = P2Harness().also { harness = it }
        h.settings.setVoiceLanguage(VoiceLanguage.NL)
        h.bridge.attachSession(h.port)
        val handled = mutableListOf<AnswerIntent>()
        h.bridge.setCallAnswerHandler(AssistantVoiceBridge.CallAnswerHandler { intent ->
            handled += intent
            intent == AnswerIntent.BE_QUIET
        })

        // Idle: "stil" is an ordinary utterance — it reaches the agent as a turn and the
        // handler is never offered a BE_QUIET intent.
        h.llm.enqueueText("Gewoon antwoord.")
        h.port.say("stil")
        P2Harness.awaitTrue { h.speech.allTexts().contains("Gewoon antwoord.") }
        assertTrue("idle short word must not be offered as be-quiet: $handled", handled.isEmpty())
        assertEquals(1, h.llm.requests.size)

        // Prompt active: a question reply opens the Stage listening window; the same word
        // is now consumed locally as BE_QUIET and starts no turn.
        h.llm.enqueueText("Wil je koffie?")
        h.port.say("hoe gaat het")
        P2Harness.awaitTrue { h.speech.allTexts().contains("Wil je koffie?") }
        h.speech.lastHandle().fireStart(0)
        h.speech.lastHandle().fireEnd(0)
        h.speech.lastHandle().fireDrained()
        P2Harness.awaitTrue { h.stage.isPromptActive() }

        h.port.say("stil")
        P2Harness.awaitTrue { handled == listOf(AnswerIntent.BE_QUIET) }
        assertEquals("prompt-time 'stil' must not start a turn", 2, h.llm.requests.size)
    }

    @Test
    fun `SET-13 the unknown-caller label follows the app language, not the system locale`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val prefs = LocalePreferences(context)
        try {
            prefs.setLanguage("en")
            assertEquals(
                "Unknown caller",
                context.appLocalizedContext().getString(R.string.assistant_calls_unknown_caller),
            )
            prefs.setLanguage("ru")
            val russian = context.appLocalizedContext().getString(R.string.assistant_calls_unknown_caller)
            assertTrue("Russian unknown-caller label must not be blank", russian.isNotBlank())
            assertFalse("Russian app language must not yield the English label", russian == "Unknown caller")
        } finally {
            prefs.setLanguage("ru")
        }

        // The announcer resolves its unknown-caller label through the same app-language
        // context for both the strip sender and the spoken announcement (SET-13).
        val announcer = mainSource("assistant/services/IncomingCallAnnouncer.kt")
        assertTrue(
            "announcer must resolve the label via appLocalizedContext()",
            announcer.contains("appLocalizedContext().getString(R.string.assistant_calls_unknown_caller)"),
        )
    }

    private fun mainSource(relative: String): String {
        val roots = listOf(
            File("app/src/main/kotlin/com/bydmate/app"),
            File("src/main/kotlin/com/bydmate/app"),
        )
        val root = roots.firstOrNull { it.isDirectory } ?: error("main source root not found")
        return File(root, relative).readText(Charsets.UTF_8)
    }
}
