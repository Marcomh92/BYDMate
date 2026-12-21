package com.bydmate.app.assistant.core

import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.data.automation.GoogleMultistopMode
import com.bydmate.app.data.automation.RouteNavigatorUris
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * D2.0: `google_multistop_mode` defaults to `legs`, blank/unknown values fall back to `legs`,
 * matching is trimmed and case-insensitive, and the setter round-trips through the voice prefs.
 */
class GoogleMultistopModeSettingsTest {

    private fun settings(seed: String? = null): Pair<AssistantSettings, FakeSharedPreferences> {
        val prefs = FakeSharedPreferences()
        if (seed != null) prefs.seed(RouteNavigatorUris.KEY_GOOGLE_MULTISTOP_MODE, seed)
        return AssistantSettings(prefs) to prefs
    }

    @Test fun `unset preference defaults to legs`() {
        val (settings, _) = settings()

        assertEquals(GoogleMultistopMode.LEGS, settings.googleMultistopMode())
    }

    @Test fun `blank and unknown stored values fall back to legs`() {
        for (raw in listOf("", "   ", "turbo", "leg", "nativ", "google")) {
            val (settings, _) = settings(raw)
            assertEquals("stored '$raw' must read as legs", GoogleMultistopMode.LEGS, settings.googleMultistopMode())
        }
    }

    @Test fun `stored values match trimmed and case-insensitively`() {
        assertEquals(GoogleMultistopMode.LEGS, settings("LEGS").first.googleMultistopMode())
        assertEquals(GoogleMultistopMode.NATIVE, settings("Native").first.googleMultistopMode())
        assertEquals(GoogleMultistopMode.NATIVE, settings("  native  ").first.googleMultistopMode())
    }

    @Test fun `setter round-trips the wire value under the voice pref key`() {
        val (settings, prefs) = settings()

        settings.setGoogleMultistopMode(GoogleMultistopMode.NATIVE)
        assertEquals("native", prefs.values[RouteNavigatorUris.KEY_GOOGLE_MULTISTOP_MODE])
        assertEquals(GoogleMultistopMode.NATIVE, settings.googleMultistopMode())

        settings.setGoogleMultistopMode(GoogleMultistopMode.LEGS)
        assertEquals("legs", prefs.values[RouteNavigatorUris.KEY_GOOGLE_MULTISTOP_MODE])
        assertEquals(GoogleMultistopMode.LEGS, settings.googleMultistopMode())
    }

    @Test fun `fromWire mirrors the same fallback rules`() {
        assertEquals(GoogleMultistopMode.LEGS, GoogleMultistopMode.fromWire(null))
        assertEquals(GoogleMultistopMode.LEGS, GoogleMultistopMode.fromWire(" "))
        assertEquals(GoogleMultistopMode.LEGS, GoogleMultistopMode.fromWire("unknown"))
        assertEquals(GoogleMultistopMode.LEGS, GoogleMultistopMode.fromWire("legs"))
        assertEquals(GoogleMultistopMode.NATIVE, GoogleMultistopMode.fromWire("NATIVE"))
        assertEquals("legs", GoogleMultistopMode.LEGS.wire)
        assertEquals("native", GoogleMultistopMode.NATIVE.wire)
    }
}
