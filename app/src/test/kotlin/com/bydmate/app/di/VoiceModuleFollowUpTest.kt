package com.bydmate.app.di

import android.content.Context
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.voice.VoiceGate
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P5: the runtime follow-up window (`assistant_follow_up_sec`) decoded by the shared
 * [AssistantSettings.followUpSecondsFromPrefs] (used by [VoiceModule]'s gate and the preset
 * snapshot), including the legacy `close_after_command` fallback and the
 * [VoiceGate.closeAfterCommand] compatibility shim the existing voice controller still calls.
 */
class VoiceModuleFollowUpTest {

    private fun prefs(block: FakeSharedPreferences.() -> Unit): FakeSharedPreferences =
        FakeSharedPreferences().apply(block)

    private fun gateWithFollowUp(seconds: Int): VoiceGate = object : VoiceGate {
        override fun isEnabled(): Boolean = true
        override fun vehicleSnapshot(): DiParsData? = null
        override fun ttsEnabled(): Boolean = true
        override fun followUpSeconds(): Int = seconds
    }

    private fun defaultGate(): VoiceGate = object : VoiceGate {
        override fun isEnabled(): Boolean = true
        override fun vehicleSnapshot(): DiParsData? = null
        override fun ttsEnabled(): Boolean = true
    }

    private fun contextReturning(prefs: FakeSharedPreferences): Context = mockk {
        every { getSharedPreferences("voice", Context.MODE_PRIVATE) } returns prefs
    }

    @Test
    fun `followUpSecondsFromPrefs accepts every offered value`() {
        for (seconds in AssistantSettings.FOLLOW_UP_SECONDS) {
            assertEquals(
                "stored $seconds",
                seconds,
                AssistantSettings.followUpSecondsFromPrefs(prefs { seed(AssistantSettings.KEY_FOLLOW_UP_SEC, seconds) }),
            )
        }
        assertEquals(
            "string form stored by old writers",
            15,
            AssistantSettings.followUpSecondsFromPrefs(prefs { seed(AssistantSettings.KEY_FOLLOW_UP_SEC, "15") }),
        )
    }

    @Test
    fun `followUpSecondsFromPrefs defaults on unoffered values and empty prefs`() {
        assertEquals(8, AssistantSettings.followUpSecondsFromPrefs(FakeSharedPreferences()))
        assertEquals(8, AssistantSettings.followUpSecondsFromPrefs(prefs { seed(AssistantSettings.KEY_FOLLOW_UP_SEC, 7) }))
        assertEquals(8, AssistantSettings.followUpSecondsFromPrefs(prefs { seed(AssistantSettings.KEY_FOLLOW_UP_SEC, -1) }))
        assertEquals(8, AssistantSettings.followUpSecondsFromPrefs(prefs { seed(AssistantSettings.KEY_FOLLOW_UP_SEC, 99) }))
        assertEquals(8, AssistantSettings.followUpSecondsFromPrefs(prefs { seed(AssistantSettings.KEY_FOLLOW_UP_SEC, "junk") }))
    }

    @Test
    fun `followUpSecondsFromPrefs falls back to the legacy close flag until the new key exists`() {
        assertEquals(
            0,
            AssistantSettings.followUpSecondsFromPrefs(prefs { seed(AssistantSettings.KEY_LEGACY_CLOSE_AFTER_COMMAND, true) }),
        )
        assertEquals(
            8,
            AssistantSettings.followUpSecondsFromPrefs(prefs { seed(AssistantSettings.KEY_LEGACY_CLOSE_AFTER_COMMAND, false) }),
        )
        assertEquals(
            0,
            AssistantSettings.followUpSecondsFromPrefs(prefs { seed(AssistantSettings.KEY_LEGACY_CLOSE_AFTER_COMMAND, "true") }),
        )
        assertEquals(
            8,
            AssistantSettings.followUpSecondsFromPrefs(prefs { seed(AssistantSettings.KEY_LEGACY_CLOSE_AFTER_COMMAND, "false") }),
        )
    }

    @Test
    fun `followUpSecondsFromPrefs prefers the new key over the legacy flag`() {
        val stored = prefs {
            seed(AssistantSettings.KEY_LEGACY_CLOSE_AFTER_COMMAND, true)
            seed(AssistantSettings.KEY_FOLLOW_UP_SEC, 15)
        }
        assertEquals(15, AssistantSettings.followUpSecondsFromPrefs(stored))
    }

    @Test
    fun `followUpSecondsFromPrefs never falls through to the legacy flag when the new key is invalid`() {
        val stored = prefs {
            seed(AssistantSettings.KEY_LEGACY_CLOSE_AFTER_COMMAND, true)
            seed(AssistantSettings.KEY_FOLLOW_UP_SEC, 7)
        }
        assertEquals(8, AssistantSettings.followUpSecondsFromPrefs(stored))
    }

    @Test
    fun `followUpSecondsFromPrefs coerces Long seeds like Int seeds`() {
        assertEquals(
            15,
            AssistantSettings.followUpSecondsFromPrefs(prefs { seed(AssistantSettings.KEY_FOLLOW_UP_SEC, 15L) }),
        )
        assertEquals(
            0,
            AssistantSettings.followUpSecondsFromPrefs(prefs { seed(AssistantSettings.KEY_FOLLOW_UP_SEC, 0L) }),
        )
        assertEquals(
            8,
            AssistantSettings.followUpSecondsFromPrefs(prefs { seed(AssistantSettings.KEY_FOLLOW_UP_SEC, 7L) }),
        )
    }

    @Test
    fun `followUpSecondsFromPrefs falls back to the default when the prefs snapshot is unreadable`() {
        val broken = mockk<android.content.SharedPreferences> {
            every { getAll() } throws RuntimeException("prefs snapshot unavailable")
        }
        assertEquals(8, AssistantSettings.followUpSecondsFromPrefs(broken))
    }

    @Test
    fun `closeAfterCommand is true exactly when the follow-up window is zero`() {
        assertTrue(gateWithFollowUp(0).closeAfterCommand())
        assertFalse(gateWithFollowUp(5).closeAfterCommand())
        assertFalse(gateWithFollowUp(8).closeAfterCommand())
        assertFalse(gateWithFollowUp(15).closeAfterCommand())
    }

    @Test
    fun `a gate that does not override the follow-up window keeps the eight second default`() {
        assertEquals(8, defaultGate().followUpSeconds())
        assertFalse(defaultGate().closeAfterCommand())
    }

    @Test
    fun `provideVoiceGate reads the runtime follow-up setting from the voice prefs`() {
        val closing = VoiceModule.provideVoiceGate(
            contextReturning(prefs { seed(AssistantSettings.KEY_FOLLOW_UP_SEC, 0) }),
        )
        assertEquals(0, closing.followUpSeconds())
        assertTrue(closing.closeAfterCommand())

        val invalid = VoiceModule.provideVoiceGate(
            contextReturning(prefs { seed(AssistantSettings.KEY_FOLLOW_UP_SEC, 42) }),
        )
        assertEquals(8, invalid.followUpSeconds())
        assertFalse(invalid.closeAfterCommand())
    }
}
