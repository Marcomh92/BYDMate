package com.bydmate.app.split

/**
 * Applies runtime app-switcher replacements to [configured].
 *
 * Replacements are keyed by [Pane] role, which stays stable while a session-only mirror moves the
 * panes between screen sides. A pair that would resolve both roles to the same package is left
 * untouched: two panes cannot track one app task.
 *
 * @param configured the persisted menu pair or the in-memory session pair, or null when no pair
 *   is configured at all.
 * @param overrides runtime replacements recorded by the app switcher; empty in a fresh process.
 * @return the pair a start should open, or null when [configured] is null.
 */
internal fun applyPaneOverrides(
    configured: SplitPair?,
    overrides: Map<Pane, String>,
): SplitPair? {
    if (configured == null || overrides.isEmpty()) return configured
    val narrowPkg = overrides[Pane.NARROW] ?: configured.narrowPkg
    val widePkg = overrides[Pane.WIDE] ?: configured.widePkg
    if (narrowPkg == widePkg) return configured
    return configured.copy(narrowPkg = narrowPkg, widePkg = widePkg)
}
