package com.bydmate.app.split

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * App-switcher persistence ([SplitPreferencesImpl]): the ordered `switcher_apps` CSV and the
 * process-lifetime pane overrides, including the precedence the L2 review pinned — an active
 * override masks the session pair for its role, not only the menu pair.
 *
 * The "empty selection means all apps" half of the CSV contract lives in the layer that owns
 * it ([SplitOverlayController.applySwitcherSelection], private): it is pinned at the
 * controller level in `SplitOverlayControllerSwitcherTest`, not here.
 */
class SplitSwitcherPrefsTest {

    private lateinit var store: MutableMap<String, Any?>

    private val menu = SplitPair("pkg.menu.narrow", "pkg.menu.wide", SplitSide.RIGHT)

    /** A new instance over the same file = a new process. */
    private fun newProcess(): SplitPreferencesImpl {
        val ctx = mockk<Context>()
        every { ctx.getSharedPreferences(SplitPreferencesImpl.PREFS_NAME, Context.MODE_PRIVATE) } returns
            fakeSplitSharedPrefs(store)
        return SplitPreferencesImpl(ctx)
    }

    @Before fun setUp() { store = mutableMapOf() }

    // ── switcher_apps CSV ───────────────────────────────────────────────────

    @Test fun `an unset switcher selection reads as empty`() {
        assertTrue(newProcess().getSwitcherApps().isEmpty())
    }

    @Test fun `the switcher selection round-trips in order`() {
        val prefs = newProcess()
        prefs.setSwitcherApps(listOf("pkg.c", "pkg.a", "pkg.b"))

        assertEquals(listOf("pkg.c", "pkg.a", "pkg.b"), newProcess().getSwitcherApps())
    }

    @Test fun `blank entries are dropped and survivors are trimmed`() {
        val prefs = newProcess()
        prefs.setSwitcherApps(listOf("  pkg.a  ", "", "   ", "pkg.b"))

        assertEquals(listOf("pkg.a", "pkg.b"), newProcess().getSwitcherApps())
    }

    @Test fun `a directly stored CSV with spaces and empty segments parses in order`() {
        store[SplitPreferencesImpl.KEY_SWITCHER_APPS] = "pkg.a, pkg.b ,,pkg.c,"

        assertEquals(listOf("pkg.a", "pkg.b", "pkg.c"), newProcess().getSwitcherApps())
    }

    @Test fun `rewriting the selection replaces it instead of appending`() {
        val prefs = newProcess()
        prefs.setSwitcherApps(listOf("pkg.a", "pkg.b"))
        prefs.setSwitcherApps(listOf("pkg.c"))

        assertEquals(listOf("pkg.c"), newProcess().getSwitcherApps())
    }

    @Test fun `clearing the selection persists empty`() {
        val prefs = newProcess()
        prefs.setSwitcherApps(listOf("pkg.a"))
        prefs.setSwitcherApps(emptyList())

        assertTrue(newProcess().getSwitcherApps().isEmpty())
    }

    // ── Override precedence (L2 pinning) ────────────────────────────────────

    @Test fun `an override masks the menu pair for its role only`() {
        val prefs = newProcess()
        prefs.saveMenuPair(menu)
        prefs.setPaneOverride(Pane.NARROW, "pkg.replacement")

        assertEquals(
            SplitPair("pkg.replacement", "pkg.menu.wide", SplitSide.RIGHT),
            prefs.getLastPair(),
        )
    }

    @Test fun `an active override masks the session pair too, not only the menu pair`() {
        // The exact L2 divergence sequence: menu (A, B) configured, NARROW replaced by X,
        // then an explicit start of (A, B) records (A, B) as the session pair — the next
        // restore must still open (X, B) because the override is process-lifetime.
        val prefs = newProcess()
        prefs.saveMenuPair(menu)
        prefs.setPaneOverride(Pane.NARROW, "pkg.replacement")
        prefs.saveLastPair(menu)

        assertEquals(
            "an active override masks the session pair for its role",
            SplitPair("pkg.replacement", "pkg.menu.wide", SplitSide.RIGHT),
            prefs.getLastPair(),
        )
        assertEquals("the menu pair itself is untouched", menu, prefs.getMenuPair())
    }

    @Test fun `clearing overrides unmasks the session pair`() {
        val prefs = newProcess()
        prefs.saveMenuPair(menu)
        prefs.setPaneOverride(Pane.NARROW, "pkg.replacement")
        prefs.saveLastPair(menu)

        prefs.clearPaneOverrides()

        assertEquals(menu, prefs.getLastPair())
        assertTrue(prefs.getPaneOverrides().isEmpty())
    }

    @Test fun `a WIDE override masks the wide role of the session pair`() {
        val prefs = newProcess()
        prefs.saveMenuPair(menu)
        prefs.saveLastPair(menu)
        prefs.setPaneOverride(Pane.WIDE, "pkg.replacement")

        assertEquals(
            SplitPair("pkg.menu.narrow", "pkg.replacement", SplitSide.RIGHT),
            prefs.getLastPair(),
        )
    }

    @Test fun `a later override for the same pane wins`() {
        val prefs = newProcess()
        prefs.saveMenuPair(menu)
        prefs.setPaneOverride(Pane.NARROW, "pkg.first")
        prefs.setPaneOverride(Pane.NARROW, "pkg.second")

        assertEquals("pkg.second", prefs.getLastPair()?.narrowPkg)
    }

    // ── Override clearing by the settings pair ──────────────────────────────

    @Test fun `saving the menu pair clears overrides and the session pair`() {
        val prefs = newProcess()
        prefs.saveMenuPair(menu)
        prefs.saveLastPair(menu)
        prefs.setPaneOverride(Pane.NARROW, "pkg.replacement")

        val updated = SplitPair("pkg.new.narrow", "pkg.new.wide", SplitSide.LEFT)
        prefs.saveMenuPair(updated)

        assertTrue(prefs.getPaneOverrides().isEmpty())
        assertNull(prefs.getSessionPair())
        assertEquals(updated, prefs.getLastPair())
    }

    @Test fun `clearing the menu pair clears overrides`() {
        val prefs = newProcess()
        prefs.saveMenuPair(menu)
        prefs.setPaneOverride(Pane.WIDE, "pkg.replacement")

        prefs.clearMenuPair()

        assertTrue(prefs.getPaneOverrides().isEmpty())
        assertNull(prefs.getLastPair())
    }

    @Test fun `the memory-only session pair keeps overrides and never touches the menu pair`() {
        val prefs = newProcess()
        prefs.saveMenuPair(menu)
        prefs.setPaneOverride(Pane.NARROW, "pkg.replacement")

        val session = SplitPair("pkg.session.narrow", "pkg.session.wide", SplitSide.LEFT)
        prefs.setSessionPair(session)

        assertEquals(menu, prefs.getMenuPair())
        assertEquals(
            SplitPair("pkg.replacement", "pkg.session.wide", SplitSide.LEFT),
            prefs.getLastPair(),
        )
    }

    @Test fun `overrides and the session pair die with the process`() {
        // Memory-only by contract: a fresh instance over the same persisted file — the
        // process-restart shape — sees neither the override nor the session pair, so a
        // regression that routed overrides through the prefs file would fail here.
        val prefs = newProcess()
        prefs.saveMenuPair(menu)
        prefs.setPaneOverride(Pane.NARROW, "pkg.replacement")
        prefs.setSessionPair(
            SplitPair("pkg.session.narrow", "pkg.session.wide", SplitSide.LEFT),
        )

        val restarted = newProcess()

        assertTrue(restarted.getPaneOverrides().isEmpty())
        assertNull(restarted.getSessionPair())
        assertEquals("the restore falls back to the plain menu pair", menu, restarted.getLastPair())
    }
}
