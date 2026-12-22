package com.bydmate.app.voice.online

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

class OnlineTtsFailureTest {

    // LastOnlineTtsFailure is process-wide: clear it so dump-header tests elsewhere see "(none)".
    @org.junit.After fun clearLastFailure() = LastOnlineTtsFailure.resetForTest()

    private fun fixture(): String =
        javaClass.getResourceAsStream("/voice-fixtures/openrouter-tts-404-data-policy.txt")!!
            .bufferedReader().readText().trim()

    private fun failure(cause: Throwable?, backendId: String = "gemini") =
        OnlineTtsFailure(backendId, cause, spokenOffline = true)

    private fun failure(cause: Throwable?, backendId: String, outcome: OnlineTtsFailureOutcome) =
        OnlineTtsFailure(backendId, cause, outcome)

    @Test
    fun `the secondary constructor maps spokenOffline onto LOCAL and SILENT`() {
        val local = OnlineTtsFailure("gemini", IOException("x"), spokenOffline = true)
        assertEquals(OnlineTtsFailureOutcome.LOCAL, local.outcome)
        assertTrue(local.spokenOffline)

        val silent = OnlineTtsFailure("gemini", IOException("x"), spokenOffline = false)
        assertEquals(OnlineTtsFailureOutcome.SILENT, silent.outcome)
        assertFalse(silent.spokenOffline)
    }

    @Test
    fun `a partial failure is neither spoken offline nor silent`() {
        val f = failure(IOException("stream cut"), "gemini", OnlineTtsFailureOutcome.PARTIAL)
        assertEquals(OnlineTtsFailureOutcome.PARTIAL, f.outcome)
        assertFalse(f.spokenOffline)
    }

    @Test
    fun `hasGoogleSetupCause walks causes and is false without one`() {
        assertTrue(
            hasGoogleSetupCause(
                IOException("outer", GoogleSetupException(GoogleSetupReason.SERVICE_DISABLED, 403)),
            ),
        )
        assertTrue(hasGoogleSetupCause(GoogleSetupException(GoogleSetupReason.BILLING_DISABLED, 403)))
        assertFalse(hasGoogleSetupCause(IOException("plain")))
        assertFalse(hasGoogleSetupCause(null))
    }

    @Test
    fun `a data policy refusal from OpenRouter is classified as DATA_POLICY`() {
        val f = failure(IOException("OpenRouter TTS HTTP 404: " + fixture()))
        assertEquals(OnlineTtsFailureKind.DATA_POLICY, f.kind())
    }

    @Test
    fun `other failures are classified as OTHER`() {
        assertEquals(OnlineTtsFailureKind.OTHER, failure(IOException("OpenRouter TTS HTTP 500: boom")).kind())
        assertEquals(OnlineTtsFailureKind.OTHER, failure(null).kind())
        assertEquals(OnlineTtsFailureKind.OTHER, failure(SocketTimeoutException("timeout")).kind())
    }

    private fun googleBody(reason: String) =
        """{"error":{"code":403,"message":"nope","status":"PERMISSION_DENIED","details":[{"@type":"x","reason":"$reason"}]}}"""

    private val reasonToKind = mapOf(
        GoogleSetupReason.SERVICE_DISABLED to OnlineTtsFailureKind.GOOGLE_API_DISABLED,
        GoogleSetupReason.BILLING_DISABLED to OnlineTtsFailureKind.GOOGLE_BILLING_DISABLED,
        GoogleSetupReason.API_KEY_SERVICE_BLOCKED to OnlineTtsFailureKind.GOOGLE_KEY_RESTRICTED,
        GoogleSetupReason.ACCESS_TOKEN_TYPE_UNSUPPORTED to OnlineTtsFailureKind.GOOGLE_KEY_TYPE_UNSUPPORTED,
    )

    @Test
    fun `each Google reason in error details maps at both 401 and 403`() {
        for (reason in GoogleSetupReason.entries) {
            for (code in listOf(401, 403)) {
                assertEquals("$reason@$code", reason, GoogleSetupReason.fromErrorBody(code, googleBody(reason.code)))
            }
        }
    }

    @Test
    fun `a plain-text or malformed body falls back to a reason substring`() {
        assertEquals(
            GoogleSetupReason.BILLING_DISABLED,
            GoogleSetupReason.fromErrorBody(403, "upstream said: BILLING_DISABLED for project"),
        )
        assertEquals(
            GoogleSetupReason.API_KEY_SERVICE_BLOCKED,
            GoogleSetupReason.fromErrorBody(401, """{"error":{"details":[ API_KEY_SERVICE_BLOCKED"""),
        )
    }

    // Verbatim from the owner's device check: Cloud TTS refuses API keys outright.
    @Test
    fun `Cloud TTS API-keys-not-supported 401 is a key-type problem`() {
        val body = """{"error":{"code":401,"message":"API keys are not supported by this API. Expected OAuth2 access token or other authentication credentials that assert a principal. See https://cloud.google.com/docs/authentication","status":"UNAUTHENTICATED","details":[{"@type":"type.googleapis.com/google.rpc.ErrorInfo","reason":"CREDENTIALS_MISSING","domain":"googleapis.com","metadata":{"service":"texttospeech.googleapis.com"}}]}}"""
        val reason = GoogleSetupReason.fromErrorBody(401, body)
        assertEquals(GoogleSetupReason.ACCESS_TOKEN_TYPE_UNSUPPORTED, reason)
        assertEquals(
            OnlineTtsFailureKind.GOOGLE_KEY_TYPE_UNSUPPORTED,
            failure(GoogleSetupException(reason!!, 401)).kind(),
        )
        // the same text on a non-auth status stays generic
        assertEquals(null, GoogleSetupReason.fromErrorBody(500, body))
    }

    @Test
    fun `details reason wins over a different code mentioned in the message`() {
        val body = """{"error":{"message":"see SERVICE_DISABLED docs","details":[{"reason":"BILLING_DISABLED"}]}}"""
        assertEquals(GoogleSetupReason.BILLING_DISABLED, GoogleSetupReason.fromErrorBody(403, body))
    }

    @Test
    fun `other statuses and unknown reasons stay generic`() {
        for (code in listOf(400, 404, 429, 500, 503)) {
            assertEquals("HTTP $code", null, GoogleSetupReason.fromErrorBody(code, googleBody("SERVICE_DISABLED")))
        }
        assertEquals(null, GoogleSetupReason.fromErrorBody(403, googleBody("RATE_LIMIT_EXCEEDED")))
        assertEquals(null, GoogleSetupReason.fromErrorBody(403, ""))
    }

    @Test
    fun `a Google setup exception maps to its kind and never carries a key`() {
        for ((reason, kind) in reasonToKind) {
            val e = GoogleSetupException(reason, 403)
            assertEquals(kind, failure(e).kind())
            assertTrue(e.message!!.contains(reason.code))
            assertTrue(e.message!!.contains("403"))
        }
    }

    @Test
    fun `kind walks the cause chain to a wrapped Google setup exception`() {
        val wrapped = IOException("outer", RuntimeException("middle", GoogleSetupException(GoogleSetupReason.SERVICE_DISABLED, 403)))
        assertEquals(OnlineTtsFailureKind.GOOGLE_API_DISABLED, failure(wrapped).kind())
    }

    @Test
    fun `the notifier records the last failure for the diagnostic dump`() {
        val notifier = OnlineTtsFailureNotifier { _, _ -> }
        notifier.onFailure(failure(GoogleSetupException(GoogleSetupReason.BILLING_DISABLED, 403), backendId = "chirp"))
        val line = LastOnlineTtsFailure.describe()!!
        assertTrue(line, line.contains("backend=chirp"))
        assertTrue(line, line.contains("reason=BILLING_DISABLED"))
        assertTrue(line, line.contains("spoken_offline=true"))
        assertTrue(line, line.contains("outcome=local"))
        // a non-Google failure reports only the exception class, never its message
        notifier.onFailure(failure(IOException("secret-key-AIza123"), backendId = "gemini"))
        val other = LastOnlineTtsFailure.describe()!!
        assertTrue(other, other.contains("reason=IOException"))
        assertFalse(other, other.contains("AIza123"))
    }

    @Test
    fun `the last failure line names the outcome for local, silent and partial`() {
        val notifier = OnlineTtsFailureNotifier { _, _ -> }
        val cause = IOException("boom")
        notifier.onFailure(failure(cause, "gemini", OnlineTtsFailureOutcome.LOCAL))
        assertTrue(LastOnlineTtsFailure.describe()!!, LastOnlineTtsFailure.describe()!!.contains("outcome=local"))
        notifier.onFailure(failure(cause, "gemini", OnlineTtsFailureOutcome.SILENT))
        val silent = LastOnlineTtsFailure.describe()!!
        assertTrue(silent, silent.contains("outcome=silent"))
        assertTrue(silent, silent.contains("spoken_offline=false"))
        notifier.onFailure(failure(cause, "gemini", OnlineTtsFailureOutcome.PARTIAL))
        val partial = LastOnlineTtsFailure.describe()!!
        assertTrue(partial, partial.contains("outcome=partial"))
        assertTrue(partial, partial.contains("spoken_offline=false"))
    }

    @Test
    fun `the notifier shows a failure once per backend and kind`() {
        val shown = mutableListOf<Pair<OnlineTtsFailureKind, OnlineTtsFailureOutcome>>()
        val notifier = OnlineTtsFailureNotifier { kind, outcome -> shown += kind to outcome }
        val policy = IOException("HTTP 404: data policy")

        notifier.onFailure(failure(policy))
        assertEquals(listOf(OnlineTtsFailureKind.DATA_POLICY to OnlineTtsFailureOutcome.LOCAL), shown)

        notifier.onFailure(failure(policy))
        assertEquals(1, shown.size)

        notifier.onFailure(failure(IOException("HTTP 500")))
        assertEquals(2, shown.size)

        notifier.onFailure(failure(policy, backendId = "minimax"))
        assertEquals(3, shown.size)
    }

    @Test
    fun `dedupe is per backend and kind whatever the outcome, but the record still updates`() {
        val shown = mutableListOf<Pair<OnlineTtsFailureKind, OnlineTtsFailureOutcome>>()
        val notifier = OnlineTtsFailureNotifier { kind, outcome -> shown += kind to outcome }
        val policy = IOException("HTTP 404: data policy")

        notifier.onFailure(failure(policy))
        // Same (backend, kind) with a PARTIAL outcome: not shown again, but recorded.
        notifier.onFailure(failure(policy, "gemini", OnlineTtsFailureOutcome.PARTIAL))

        assertEquals(listOf(OnlineTtsFailureKind.DATA_POLICY to OnlineTtsFailureOutcome.LOCAL), shown)
        assertTrue(LastOnlineTtsFailure.describe()!!.contains("outcome=partial"))
    }
}
