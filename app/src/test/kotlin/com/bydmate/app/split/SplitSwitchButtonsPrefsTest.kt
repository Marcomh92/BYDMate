package com.bydmate.app.split

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The per-pane switch-button visibility toggle ([SplitPreferencesImpl]): default on,
 * persisted under `switch_buttons`, and independent of the other split prefs.
 *
 * Write-side note: the toggle the user flips lives in `SettingsSplit.kt` (a
 * `SettingToggleRow` callback) and has no unit-observable seam — `compose-ui-test` is
 * not a test dependency — so the wiring from the row to the setter stays review-gated.
 * What is pinned here is the contract the row writes through: default, persistence,
 * storage shape, and independence.
 */
class SplitSwitchButtonsPrefsTest {

    private lateinit var store: MutableMap<String, Any?>

    /** A new instance over the same file = a new process. */
    private fun newProcess(): SplitPreferencesImpl {
        val ctx = mockk<Context>()
        // Match on the literal file name, not the constant: renaming the file must fail
        // loudly here instead of silently orphaning the persisted toggle on upgrade.
        every { ctx.getSharedPreferences("bydmate_split", Context.MODE_PRIVATE) } returns
            fakeSplitSharedPrefs(store)
        return SplitPreferencesImpl(ctx)
    }

    @Before fun setUp() { store = mutableMapOf() }

    // ── Default ─────────────────────────────────────────────────────────────

    @Test fun `unset switch buttons preference reads true`() {
        assertTrue(newProcess().getSwitchButtonsEnabled())
    }

    // ── Round-trip ──────────────────────────────────────────────────────────

    @Test fun `disabling the switch buttons round-trips through a new instance`() {
        newProcess().setSwitchButtonsEnabled(false)

        assertFalse(newProcess().getSwitchButtonsEnabled())
    }

    @Test fun `re-enabling the switch buttons round-trips through a new instance`() {
        val prefs = newProcess()
        prefs.setSwitchButtonsEnabled(false)
        prefs.setSwitchButtonsEnabled(true)

        assertTrue(newProcess().getSwitchButtonsEnabled())
    }

    @Test fun `the toggle persists under the switch_buttons key`() {
        newProcess().setSwitchButtonsEnabled(false)

        assertEquals(false, store[SplitPreferencesImpl.KEY_SWITCH_BUTTONS])
        // Persisted-key pin, not a constant-vs-constant check: renaming the key would
        // silently reset the user's toggle to the default on upgrade and orphan the value.
        assertEquals("switch_buttons", SplitPreferencesImpl.KEY_SWITCH_BUTTONS)
    }

    // ── Independence ────────────────────────────────────────────────────────

    @Test fun `the switch buttons toggle leaves the other split prefs untouched`() {
        val prefs = newProcess()
        prefs.setFeatureEnabled(true)
        prefs.setNarrowSide(SplitSide.LEFT)
        prefs.setNarrowFraction(0.5f)
        prefs.setPaneMode(SplitPaneMode.TAP_FOCUS)
        prefs.setSwitcherApps(listOf("pkg.a"))
        prefs.setSteeringKeyCode(123)

        prefs.setSwitchButtonsEnabled(false)

        val restarted = newProcess()
        assertFalse(restarted.getSwitchButtonsEnabled())
        assertTrue(restarted.isFeatureEnabled())
        assertEquals(SplitSide.LEFT, restarted.getNarrowSide())
        assertEquals(0.5f, restarted.getNarrowFraction(), 0.0f)
        assertEquals(SplitPaneMode.TAP_FOCUS, restarted.getPaneMode())
        assertEquals(listOf("pkg.a"), restarted.getSwitcherApps())
        assertEquals(123, restarted.getSteeringKeyCode())
    }

    @Test fun `changing the other split prefs leaves the switch buttons toggle untouched`() {
        newProcess().setSwitchButtonsEnabled(false)

        val prefs = newProcess()
        prefs.setFeatureEnabled(true)
        prefs.setNarrowSide(SplitSide.LEFT)
        prefs.setSwitcherApps(listOf("pkg.a"))

        assertFalse("a neighbour write must not flip the toggle", newProcess().getSwitchButtonsEnabled())
    }

    // ── Interface default ───────────────────────────────────────────────────

    @Test fun `legacy fakes without the toggle report it as enabled`() {
        val legacy = object : SplitPreferences {
            override fun getLastPair(): SplitPair? = null
            override fun saveLastPair(pair: SplitPair) = Unit
            override fun clearLastPair() = Unit
            override fun isFeatureEnabled(): Boolean = true
            override fun setFeatureEnabled(enabled: Boolean) = Unit
        }
        assertTrue(legacy.getSwitchButtonsEnabled())
        // The default setter is a no-op: a legacy fake never changes what it reports.
        legacy.setSwitchButtonsEnabled(false)
        assertTrue(legacy.getSwitchButtonsEnabled())
    }
}
