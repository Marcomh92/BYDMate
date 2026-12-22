package com.bydmate.app.di

import com.bydmate.app.R
import com.bydmate.app.voice.online.GoogleSetupException
import com.bydmate.app.voice.online.GoogleSetupReason
import com.bydmate.app.voice.online.LastOnlineTtsFailure
import com.bydmate.app.voice.online.OnlineTtsFailure
import com.bydmate.app.voice.online.OnlineTtsFailureKind
import com.bydmate.app.voice.online.OnlineTtsFailureNotifier
import com.bydmate.app.voice.online.OnlineTtsFailureOutcome
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Pins the I2/D9 wiring in [VoiceModule]: the notifier hands both the failure kind and the
 * outcome to the toast, [failureReasonRes] names why the online voice failed (the Google kinds
 * carry the reworded Gemini API wording resources) and [failureOutcomeRes] says what covered
 * the rest of the reply. A heard failure is a single PARTIAL toast clause whatever the reason;
 * unheard failures say the reply went local or stayed silent. The resource IDs are pinned
 * exactly (not just for distinctness) so swapping two Google kinds cannot pass unnoticed.
 * Router-side PARTIAL-once reporting is covered by the TtsRouter failure-policy tests and
 * notifier dedupe by OnlineTtsFailureTest; this suite covers the DI mapping layer they feed.
 */
class VoiceModuleTtsFailureMappingTest {

    // LastOnlineTtsFailure is process-wide: clear it so dump-header tests elsewhere see "(none)".
    @After fun clearLastFailure() = LastOnlineTtsFailure.resetForTest()

    @Test
    fun `failureOutcomeRes maps each outcome to its D9 sentence resource`() {
        assertEquals(
            R.string.tts_online_failed_spoken_local,
            failureOutcomeRes(OnlineTtsFailureOutcome.LOCAL),
        )
        assertEquals(
            R.string.tts_online_failed_silent,
            failureOutcomeRes(OnlineTtsFailureOutcome.SILENT),
        )
        assertEquals(
            R.string.tts_online_failed_partial,
            failureOutcomeRes(OnlineTtsFailureOutcome.PARTIAL),
        )
    }

    @Test
    fun `failureReasonRes maps every kind to its exact resource`() {
        val expected = mapOf(
            OnlineTtsFailureKind.DATA_POLICY to R.string.tts_online_failed_policy,
            OnlineTtsFailureKind.GOOGLE_API_DISABLED to R.string.tts_online_failed_google_api_disabled,
            OnlineTtsFailureKind.GOOGLE_BILLING_DISABLED to R.string.tts_online_failed_google_billing_disabled,
            OnlineTtsFailureKind.GOOGLE_KEY_RESTRICTED to R.string.tts_online_failed_google_key_restricted,
            OnlineTtsFailureKind.GOOGLE_KEY_TYPE_UNSUPPORTED to R.string.tts_online_failed_google_key_type,
            OnlineTtsFailureKind.OTHER to R.string.tts_online_failed_other,
        )
        for ((kind, res) in expected) {
            assertEquals(kind.name, res, failureReasonRes(kind))
        }
    }

    @Test
    fun `the partial clause is the same single outcome for every failure kind`() {
        for (kind in OnlineTtsFailureKind.entries) {
            val partial = failureOutcomeRes(OnlineTtsFailureOutcome.PARTIAL)
            assertEquals(kind.name, R.string.tts_online_failed_partial, partial)
            assertTrue(
                kind.name,
                failureOutcomeRes(OnlineTtsFailureOutcome.LOCAL) != partial &&
                    failureOutcomeRes(OnlineTtsFailureOutcome.SILENT) != partial,
            )
        }
    }

    @Test
    fun `reason and outcome resources never share a sentence`() {
        val reasons = OnlineTtsFailureKind.entries.map { failureReasonRes(it) }
        val outcomes = OnlineTtsFailureOutcome.entries.map { failureOutcomeRes(it) }
        assertEquals("distinct resource per kind", reasons.size, reasons.toSet().size)
        assertEquals("distinct resource per outcome", outcomes.size, outcomes.toSet().size)
        assertTrue("no reason res is an outcome res", (reasons intersect outcomes.toSet()).isEmpty())
        assertTrue("no zero resource", 0 !in reasons && 0 !in outcomes)
    }

    @Test
    fun `a heard partial Google setup failure reaches the mapping as partial`() {
        val shown = mutableListOf<Pair<Int, Int>>()
        val notifier = OnlineTtsFailureNotifier { kind, outcome ->
            shown += failureReasonRes(kind) to failureOutcomeRes(outcome)
        }
        val cause = IOException("outer", GoogleSetupException(GoogleSetupReason.SERVICE_DISABLED, 403))
        notifier.onFailure(OnlineTtsFailure("gemini", cause, OnlineTtsFailureOutcome.PARTIAL))

        assertEquals(
            listOf(R.string.tts_online_failed_google_api_disabled to R.string.tts_online_failed_partial),
            shown,
        )
    }

    @Test
    fun `unheard local and silent failures reach the mapping without the partial clause`() {
        val shown = mutableListOf<Pair<Int, Int>>()
        val notifier = OnlineTtsFailureNotifier { kind, outcome ->
            shown += failureReasonRes(kind) to failureOutcomeRes(outcome)
        }
        notifier.onFailure(
            OnlineTtsFailure("gemini", IOException("data policy refused"), OnlineTtsFailureOutcome.LOCAL),
        )
        notifier.onFailure(
            OnlineTtsFailure("minimax", IOException("boom"), OnlineTtsFailureOutcome.SILENT),
        )

        assertEquals(
            listOf(
                R.string.tts_online_failed_policy to R.string.tts_online_failed_spoken_local,
                R.string.tts_online_failed_other to R.string.tts_online_failed_silent,
            ),
            shown,
        )
    }

    @Test
    fun `the legacy spokenOffline constructor lands on local or silent, never partial`() {
        val local = OnlineTtsFailure("gemini", IOException("x"), spokenOffline = true)
        val silent = OnlineTtsFailure("gemini", IOException("x"), spokenOffline = false)

        assertEquals(R.string.tts_online_failed_spoken_local, failureOutcomeRes(local.outcome))
        assertEquals(R.string.tts_online_failed_silent, failureOutcomeRes(silent.outcome))
        assertFalse(failureOutcomeRes(local.outcome) == R.string.tts_online_failed_partial)
        assertFalse(failureOutcomeRes(silent.outcome) == R.string.tts_online_failed_partial)
    }

    @Test
    fun `the kind and outcome catalogues stay at the sizes the toast mapping covers`() {
        assertEquals(3, OnlineTtsFailureOutcome.entries.size)
        assertEquals(6, OnlineTtsFailureKind.entries.size)
    }
}
