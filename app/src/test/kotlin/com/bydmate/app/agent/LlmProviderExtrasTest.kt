package com.bydmate.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Provider-extras pins for [LlmProviderExtras], the active helper behind the one-shot
 * web-search completion and the custom-connection extras validation: provider dialect
 * fields per endpoint (OpenRouter/Google/custom), streaming-only `stream_options`
 * gating, reserved-key stripping, and malformed-input handling.
 */
class LlmProviderExtrasTest {

    private fun conn(id: String, base: String = "https://$id/v1", extraJson: String = "") =
        LlmConnection(id, id, base, "key-$id", "model-$id", extraJson)

    @Test
    fun `providerExtras disables reasoning for openrouter`() {
        val or = LlmProviderExtras.providerExtras(conn(LlmConnectionResolver.ID_OPENROUTER), streaming = true)!!
        assertEquals("minimal", or.getJSONObject("reasoning").getString("effort"))
        assertTrue(or.getJSONObject("reasoning").getBoolean("exclude"))
        assertTrue(or.getJSONObject("stream_options").getBoolean("include_usage"))
    }

    @Test
    fun `providerExtras for google streaming sets reasoning_effort minimal and stream_options`() {
        val googleConn = LlmConnection(
            LlmConnectionResolver.ID_GOOGLE,
            "Google",
            LlmConnectionResolver.GOOGLE_BASE_URL,
            "g",
            LlmConnectionResolver.DEFAULT_GOOGLE_MODEL,
        )
        val extras = LlmProviderExtras.providerExtras(googleConn, streaming = true)!!
        assertEquals(2, extras.length())
        assertEquals("minimal", extras.getString("reasoning_effort"))
        assertEquals(1, extras.getJSONObject("stream_options").length())
        assertTrue(extras.getJSONObject("stream_options").getBoolean("include_usage"))
        assertFalse(extras.has("reasoning"))
        assertFalse(extras.has("provider"))
    }

    @Test
    fun `providerExtras for google non-streaming sets only reasoning_effort minimal`() {
        val googleConn = LlmConnection(
            LlmConnectionResolver.ID_GOOGLE,
            "Google",
            LlmConnectionResolver.GOOGLE_BASE_URL,
            "g",
            LlmConnectionResolver.DEFAULT_GOOGLE_MODEL,
        )
        val extras = LlmProviderExtras.providerExtras(googleConn, streaming = false)!!
        assertEquals(1, extras.length())
        assertEquals("minimal", extras.getString("reasoning_effort"))
        assertFalse(extras.has("stream_options"))
        assertFalse(extras.has("reasoning"))
        assertFalse(extras.has("provider"))
    }

    // stream_options is only legal with stream=true — a non-streaming request
    // would be rejected outright if it carried the field.
    @Test
    fun `providerExtras omits stream_options off the streaming path`() {
        val or = LlmProviderExtras.providerExtras(conn(LlmConnectionResolver.ID_OPENROUTER), streaming = false)!!
        assertEquals("minimal", or.getJSONObject("reasoning").getString("effort"))
        assertFalse(or.has("stream_options"))
    }

    // The one-shot helper has no OpenCode Go dialect: no reasoning knob is documented for
    // the slot, so it sends nothing rather than borrowing another slot's fields.
    @Test
    fun `providerExtras sends nothing extra to the opencode go slot`() {
        assertNull(LlmProviderExtras.providerExtras(conn(LlmConnectionResolver.ID_OPENCODE_GO), streaming = true))
        assertNull(LlmProviderExtras.providerExtras(conn(LlmConnectionResolver.ID_OPENCODE_GO), streaming = false))
    }

    @Test
    fun `providerExtras sends nothing extra to a custom endpoint`() {
        assertNull(LlmProviderExtras.providerExtras(conn(LlmConnectionResolver.ID_CUSTOM), streaming = true))
    }

    // A half-typed custom extras object must degrade to no extras, not break the call
    // (the parse failure is logged; unit tests run with returnDefaultValues, so the
    // Android Log stub is harmless here).
    @Test
    fun `providerExtras sends nothing extra for malformed custom extras`() {
        assertNull(
            LlmProviderExtras.providerExtras(
                conn(LlmConnectionResolver.ID_CUSTOM, extraJson = "{bad"),
                streaming = true,
            )
        )
    }

    // #167: the custom slot sends whatever the user typed, so a DeepSeek-style endpoint can be
    // told to skip reasoning.
    @Test
    fun `providerExtras forwards user extras for a custom endpoint`() {
        val extras = LlmProviderExtras.providerExtras(
            conn(LlmConnectionResolver.ID_CUSTOM, extraJson = """{"thinking": false, "top_p": 0.5}"""),
            streaming = true,
        )!!
        assertFalse(extras.getBoolean("thinking"))
        assertEquals(0.5, extras.getDouble("top_p"), 0.0001)
    }

    @Test
    fun `custom extras cannot reroute the request`() {
        val extras = LlmProviderExtras.providerExtras(
            conn(LlmConnectionResolver.ID_CUSTOM, extraJson = """{"model":"other","tools":[],"temperature":1}"""),
            streaming = false,
        )!!
        assertFalse(extras.has("model"))
        assertFalse(extras.has("tools"))
        assertTrue(extras.has("temperature"))
        // A custom endpoint's extras are its own: they never reach the OpenRouter body.
        val openrouter = LlmProviderExtras.providerExtras(
            conn(LlmConnectionResolver.ID_OPENROUTER), streaming = false)!!
        assertEquals("latency", openrouter.getJSONObject("provider").getString("sort"))
    }

    @Test
    fun `parseExtraJson strips reserved request fields but keeps provider knobs`() {
        val obj = LlmProviderExtras.parseExtraJson(
            """{"model":"x","messages":[],"tools":[],"stream":false,"thinking":false,"top_p":0.5}"""
        )!!
        assertFalse(obj.has("model"))
        assertFalse(obj.has("messages"))
        assertFalse(obj.has("tools"))
        assertFalse(obj.has("stream"))
        assertEquals(false, obj.getBoolean("thinking"))
        assertEquals(0.5, obj.getDouble("top_p"), 0.0)
    }

    @Test
    fun `parseExtraJson returns null for blank and malformed input`() {
        assertNull(LlmProviderExtras.parseExtraJson(""))
        assertNull(LlmProviderExtras.parseExtraJson("   \n  "))
        assertNull(LlmProviderExtras.parseExtraJson("{\"thinking\": "))
        assertNull(LlmProviderExtras.parseExtraJson("не json"))
        // A bare array is valid JSON but cannot be merged into the request body.
        assertNull(LlmProviderExtras.parseExtraJson("[1, 2]"))
    }

    @Test
    fun `parseExtraJson keeps every field of a valid object`() {
        val o = LlmProviderExtras.parseExtraJson("""  {"thinking": false, "nested": {"a": 1}}  """)!!
        assertFalse(o.getBoolean("thinking"))
        assertEquals(1, o.getJSONObject("nested").getInt("a"))
    }
}
