package com.bydmate.app.split

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * App-switcher override application ([applyPaneOverrides], pure).
 *
 * The function resolves the pair a start should open: the configured pair with any
 * process-lifetime pane replacements applied. A replacement that would put the same app
 * in both panes is rejected — two panes cannot track one app task.
 */
class SplitPaneOverridesTest {

    private val configured = SplitPair("pkg.narrow", "pkg.wide", SplitSide.RIGHT)

    // ── Null / empty ────────────────────────────────────────────────────────

    @Test fun `null configured returns null regardless of overrides`() {
        // One branch: the configured pair is absent, so there is nothing to apply the
        // overrides to — empty and non-empty override maps fail for the same reason.
        assertNull(applyPaneOverrides(null, mapOf(Pane.NARROW to "pkg.other")))
    }

    @Test fun `empty overrides returns the configured pair unchanged`() {
        assertEquals(configured, applyPaneOverrides(configured, emptyMap()))
    }

    // ── Role mapping ────────────────────────────────────────────────────────

    @Test fun `a NARROW override replaces only the narrow package`() {
        val result = applyPaneOverrides(configured, mapOf(Pane.NARROW to "pkg.new"))

        assertEquals(SplitPair("pkg.new", "pkg.wide", SplitSide.RIGHT), result)
    }

    @Test fun `a WIDE override replaces only the wide package`() {
        val result = applyPaneOverrides(configured, mapOf(Pane.WIDE to "pkg.new"))

        assertEquals(SplitPair("pkg.narrow", "pkg.new", SplitSide.RIGHT), result)
    }

    @Test fun `both overrides replace both packages`() {
        val result = applyPaneOverrides(
            configured,
            mapOf(Pane.NARROW to "pkg.n2", Pane.WIDE to "pkg.w2"),
        )

        assertEquals(SplitPair("pkg.n2", "pkg.w2", SplitSide.RIGHT), result)
    }

    // ── Same-app guard ──────────────────────────────────────────────────────

    @Test fun `a NARROW override matching the wide package leaves the pair unchanged`() {
        val result = applyPaneOverrides(configured, mapOf(Pane.NARROW to "pkg.wide"))

        assertEquals(configured, result)
    }

    @Test fun `a WIDE override matching the narrow package leaves the pair unchanged`() {
        val result = applyPaneOverrides(configured, mapOf(Pane.WIDE to "pkg.narrow"))

        assertEquals(configured, result)
    }

    @Test fun `both overrides resolving to one package leave the pair unchanged`() {
        val result = applyPaneOverrides(
            configured,
            mapOf(Pane.NARROW to "pkg.same", Pane.WIDE to "pkg.same"),
        )

        assertEquals(configured, result)
    }

    // ── Side stability ──────────────────────────────────────────────────────

    @Test fun `overrides never move the narrow side`() {
        val left = SplitPair("pkg.narrow", "pkg.wide", SplitSide.LEFT)

        assertEquals(
            SplitPair("pkg.new", "pkg.wide", SplitSide.LEFT),
            applyPaneOverrides(left, mapOf(Pane.NARROW to "pkg.new")),
        )
        assertEquals(
            SplitPair("pkg.narrow", "pkg.new", SplitSide.LEFT),
            applyPaneOverrides(left, mapOf(Pane.WIDE to "pkg.new")),
        )
    }
}
