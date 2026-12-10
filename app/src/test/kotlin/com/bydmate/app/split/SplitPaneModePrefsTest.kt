package com.bydmate.app.split

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * U1/U2 split-interaction change: [SplitPreferences] persists a [SplitPaneMode] and a
 * narrow-pane fraction. Defaults preserve today's behavior (AUTO + 1/3); malformed or
 * non-finite stored values fall back instead of corrupting the next session's geometry.
 */
class SplitPaneModePrefsTest {

    private lateinit var store: MutableMap<String, Any?>

    private fun newProcess(): SplitPreferencesImpl {
        val ctx = mockk<Context>()
        every { ctx.getSharedPreferences(SplitPreferencesImpl.PREFS_NAME, Context.MODE_PRIVATE) } returns
            fakeSplitSharedPrefs(store)
        return SplitPreferencesImpl(ctx)
    }

    @Before fun setUp() { store = mutableMapOf() }

    // ── Defaults ──────────────────────────────────────────────────────────────

    @Test fun `unset preferences default to AUTO and one third`() {
        val prefs = newProcess()
        assertEquals(SplitPaneMode.AUTO, prefs.getPaneMode())
        assertEquals(DEFAULT_NARROW_FRACTION, prefs.getNarrowFraction(), 0.0f)
    }

    // ── Mode round-trip ───────────────────────────────────────────────────────

    @Test fun `all three modes survive a new process`() {
        for (mode in SplitPaneMode.entries) {
            val prefs = newProcess()
            prefs.setPaneMode(mode)
            assertEquals("mode $mode must survive a restart", mode, newProcess().getPaneMode())
        }
    }

    @Test fun `modes persist under the documented tokens`() {
        newProcess().setPaneMode(SplitPaneMode.AUTO)
        assertEquals("auto", store[SplitPreferencesImpl.KEY_PANE_MODE])
        newProcess().setPaneMode(SplitPaneMode.TAP_FOCUS)
        assertEquals("tap_focus", store[SplitPreferencesImpl.KEY_PANE_MODE])
        newProcess().setPaneMode(SplitPaneMode.RAISE_OTHER)
        assertEquals("raise_other", store[SplitPreferencesImpl.KEY_PANE_MODE])
    }

    @Test fun `stored tokens resolve to their modes without a setter call`() {
        store[SplitPreferencesImpl.KEY_PANE_MODE] = "tap_focus"
        assertEquals(SplitPaneMode.TAP_FOCUS, newProcess().getPaneMode())
        store[SplitPreferencesImpl.KEY_PANE_MODE] = "raise_other"
        assertEquals(SplitPaneMode.RAISE_OTHER, newProcess().getPaneMode())
        store[SplitPreferencesImpl.KEY_PANE_MODE] = "auto"
        assertEquals(SplitPaneMode.AUTO, newProcess().getPaneMode())
    }

    @Test fun `a later mode overwrites the earlier one`() {
        val prefs = newProcess()
        prefs.setPaneMode(SplitPaneMode.TAP_FOCUS)
        prefs.setPaneMode(SplitPaneMode.AUTO)
        assertEquals(SplitPaneMode.AUTO, newProcess().getPaneMode())
    }

    // ── Malformed tokens ──────────────────────────────────────────────────────

    @Test fun `unknown stored mode tokens fall back to AUTO`() {
        for (token in listOf("standard", "recents", "", "tap-focus", "TAP_FOCUS", "auto ", "  ", "2")) {
            store[SplitPreferencesImpl.KEY_PANE_MODE] = token
            assertEquals("token '$token' must fall back to AUTO", SplitPaneMode.AUTO, newProcess().getPaneMode())
        }
    }

    // ── Fraction round-trip ───────────────────────────────────────────────────

    @Test fun `representative fractions survive a new process`() {
        for (fraction in listOf(0.25f, 1f / 3f, 0.4f, 0.5f, MIN_NARROW_FRACTION, MAX_NARROW_FRACTION)) {
            val prefs = newProcess()
            prefs.setNarrowFraction(fraction)
            assertEquals(
                "fraction $fraction must survive a restart",
                fraction, newProcess().getNarrowFraction(), 0.0f,
            )
        }
    }

    // ── Clamping ──────────────────────────────────────────────────────────────

    @Test fun `setting an out-of-range fraction persists the clamped value`() {
        newProcess().setNarrowFraction(0.1f)
        assertEquals(0.2f, newProcess().getNarrowFraction(), 0.0f)
        newProcess().setNarrowFraction(0.95f)
        assertEquals(0.8f, newProcess().getNarrowFraction(), 0.0f)
    }

    @Test fun `a directly stored out-of-range fraction is coerced on read`() {
        store[SplitPreferencesImpl.KEY_NARROW_FRACTION] = 0.1999f
        assertEquals(0.2f, newProcess().getNarrowFraction(), 0.0f)
        store[SplitPreferencesImpl.KEY_NARROW_FRACTION] = 0.8001f
        assertEquals(0.8f, newProcess().getNarrowFraction(), 0.0f)
    }

    @Test fun `exact min and max fractions survive untouched`() {
        store[SplitPreferencesImpl.KEY_NARROW_FRACTION] = 0.2f
        assertEquals(0.2f, newProcess().getNarrowFraction(), 0.0f)
        store[SplitPreferencesImpl.KEY_NARROW_FRACTION] = 0.8f
        assertEquals(0.8f, newProcess().getNarrowFraction(), 0.0f)
    }

    // ── Non-finite ────────────────────────────────────────────────────────────

    @Test fun `non-finite stored fractions fall back to the default`() {
        for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            store[SplitPreferencesImpl.KEY_NARROW_FRACTION] = bad
            assertEquals(
                "stored $bad must fall back to default",
                DEFAULT_NARROW_FRACTION, newProcess().getNarrowFraction(), 0.0f,
            )
        }
    }

    @Test fun `setting a non-finite fraction stores the default`() {
        for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            newProcess().setNarrowFraction(bad)
            assertEquals(
                "set($bad) must store the default",
                DEFAULT_NARROW_FRACTION, newProcess().getNarrowFraction(), 0.0f,
            )
        }
    }

    // ── DisabledSplitPreferences ──────────────────────────────────────────────

    @Test fun `DisabledSplitPreferences keeps the interaction defaults and ignores writes`() {
        assertEquals(SplitPaneMode.AUTO, DisabledSplitPreferences.getPaneMode())
        assertEquals(DEFAULT_NARROW_FRACTION, DisabledSplitPreferences.getNarrowFraction(), 0.0f)
        DisabledSplitPreferences.setPaneMode(SplitPaneMode.RAISE_OTHER)
        DisabledSplitPreferences.setNarrowFraction(0.5f)
        assertEquals(SplitPaneMode.AUTO, DisabledSplitPreferences.getPaneMode())
        assertEquals(DEFAULT_NARROW_FRACTION, DisabledSplitPreferences.getNarrowFraction(), 0.0f)
    }

    @Test fun `interface defaults keep old fakes on AUTO and one third`() {
        val legacy = object : SplitPreferences {
            override fun getLastPair(): SplitPair? = null
            override fun saveLastPair(pair: SplitPair) = Unit
            override fun clearLastPair() = Unit
            override fun isFeatureEnabled(): Boolean = true
            override fun setFeatureEnabled(enabled: Boolean) = Unit
        }
        assertEquals(SplitPaneMode.AUTO, legacy.getPaneMode())
        assertEquals(DEFAULT_NARROW_FRACTION, legacy.getNarrowFraction(), 0.0f)
        // Default setters are no-ops: a legacy fake never changes the mode it reports.
        legacy.setPaneMode(SplitPaneMode.TAP_FOCUS)
        legacy.setNarrowFraction(0.5f)
        assertEquals(SplitPaneMode.AUTO, legacy.getPaneMode())
        assertEquals(DEFAULT_NARROW_FRACTION, legacy.getNarrowFraction(), 0.0f)
    }
}
