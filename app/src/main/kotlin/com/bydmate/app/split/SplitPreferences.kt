package com.bydmate.app.split

import android.content.Context
import android.content.SharedPreferences
import com.bydmate.app.cluster.voiceCompanionsFromCsv
import com.bydmate.app.cluster.voiceCompanionsToCsv

/** Which side of the screen holds the narrow pane. */
enum class SplitSide { LEFT, RIGHT }

/** Default share of the screen width occupied by the narrow pane (one third). */
const val DEFAULT_NARROW_FRACTION = 1f / 3f

/** Narrow-share limits that keep both panes usable. */
const val MIN_NARROW_FRACTION = 0.2f
const val MAX_NARROW_FRACTION = 0.8f

/**
 * How the two freeform panes are allowed to share input focus.
 *
 * [AUTO] keeps the firmware policy from [PaneTypePolicy]: STANDARD panes (both windows
 * independently touchable) on known-good firmware, RECENTS panes (only the top window
 * touchable) everywhere else.
 *
 * [TAP_FOCUS] forces STANDARD panes so each pane owns its root task and input region; a tap
 * on either pane focuses it. This is the desired mode, but firmware that kills a STANDARD
 * pane on its first tap reports the dead pane through the ordinary PaneClosed path.
 *
 * [RAISE_OTHER] forces RECENTS panes: only the top pane receives touch, and the pill menu's
 * "Switch window" action raises the other pane. The safe fallback when tap-to-focus is
 * unsupported.
 */
enum class SplitPaneMode { AUTO, TAP_FOCUS, RAISE_OTHER }

/** An app pair ready to fill the split layout: [narrowPkg] in the narrow pane, [widePkg] in the wide one. */
data class SplitPair(
    val narrowPkg: String,
    val widePkg: String,
    val narrowSide: SplitSide,
)

/**
 * Two pairs: the MENU pair the user picks in Settings (persisted) and the SESSION pair, the last
 * one actually launched in this process (in memory). The widget / voice agent / steering key
 * restore [getLastPair] without the user having to pick apps again; a new process (every car
 * power cycle) falls back to the menu pair.
 *
 * Backed by SharedPreferences file "bydmate_split".
 */
@Suppress("TooManyFunctions") // two pairs, the feature switches and the split key, one prefs file
interface SplitPreferences {
    /**
     * The pair a start-from-saved opens: the session pair if set, else the menu pair, with any
     * runtime pane replacements ([getPaneOverrides]) applied; null = none.
     *
     * An explicit start bypasses these replacements for that session — `SplitSessionManager.start`
     * receives the supplied pair verbatim — but this read still applies them: a pane replacement
     * is process-lifetime by design, so a later restore opens the replacement again.
     */
    fun getLastPair(): SplitPair?

    /** A launch/swap/adoption: sets the session pair; also persists it as the menu pair when that is empty. */
    fun saveLastPair(pair: SplitPair)
    fun clearLastPair()

    /** The pair picked in Settings → Разделение экрана. */
    fun getMenuPair(): SplitPair? = getLastPair()?.copy(narrowSide = getNarrowSide())

    /** Settings pickers: persists the menu pair and drops the session pair (the menu change wins). */
    fun saveMenuPair(pair: SplitPair) = saveLastPair(pair)

    /**
     * Settings «Очистить пару»: removes the menu pair and the session pair.
     * The configured narrow side survives — it is a layout preference, not part of the pair.
     */
    fun clearMenuPair() = clearLastPair()

    /** The last pair launched in this process, or null. */
    fun getSessionPair(): SplitPair? = null

    /** Drops the in-memory session pair only; the configured menu pair is untouched. */
    fun clearSessionPair() {}

    /**
     * Replaces the in-memory session pair without touching the persisted menu pair.
     *
     * Used by the pane app switcher: a replacement is a runtime decision, so it must never be
     * adopted into the menu pair (unlike [saveLastPair]'s first-run adoption).
     */
    fun setSessionPair(pair: SplitPair) {}

    /**
     * Runtime pane replacements recorded by the app switcher, keyed by pane role.
     *
     * Memory-only by design: a replaced app overrides the configured pair for the rest of the
     * process and is gone after a restart. Never written to the prefs file.
     */
    fun getPaneOverrides(): Map<Pane, String> = emptyMap()

    /** Records [pkg] as [pane]'s app for the rest of this process. */
    fun setPaneOverride(pane: Pane, pkg: String) {}

    /** Drops every runtime replacement; the configured pair applies again. */
    fun clearPaneOverrides() {}

    /** Ordered package list offered by the pane app switcher; empty = every launcher app. */
    fun getSwitcherApps(): List<String> = emptyList()

    /** Persists the switcher order; blank entries are dropped. */
    fun setSwitcherApps(pkgs: List<String>) {}

    /** Screen side that holds the narrow pane; persisted independently of the pair. */
    fun getNarrowSide(): SplitSide = SplitSide.RIGHT

    /** Persists the narrow-pane side; applied by the next split start. */
    fun setNarrowSide(side: SplitSide) {}

    /**
     * True when the per-pane app-switch buttons are drawn over a live split.
     *
     * Defaults to true. Turning it off hides the two corner buttons only: the pill menu still
     * changes either pane's app. Read on every visibility sync, so the change applies as soon as
     * our own UI leaves the foreground.
     */
    fun getSwitchButtonsEnabled(): Boolean = true

    /** Persists the per-pane switch-button visibility. */
    fun setSwitchButtonsEnabled(enabled: Boolean) {}

    /** Master switch: true when the split-screen feature is enabled (default false). */
    fun isFeatureEnabled(): Boolean

    /** Persists the master switch state. */
    fun setFeatureEnabled(enabled: Boolean)

    /**
     * True when a start must hand the pair to the FIRMWARE's own split instead of our freeform
     * layout (#139 firmwares where the freeform flag is gated and our split cannot run at all).
     *
     * Defaults to false everywhere — the whole fleet keeps the freeform path byte-identical.
     */
    fun isNativeModeEnabled(): Boolean = false

    /** Persists the native-mode switch state. */
    fun setNativeModeEnabled(enabled: Boolean) {}

    /** Selected freeform interaction mode; [SplitPaneMode.AUTO] preserves the firmware policy. */
    fun getPaneMode(): SplitPaneMode = SplitPaneMode.AUTO

    /** Persists the freeform interaction mode. */
    fun setPaneMode(mode: SplitPaneMode) {}

    /**
     * Narrow-pane share of the screen width, clamped to [MIN_NARROW_FRACTION]..[MAX_NARROW_FRACTION].
     * Non-finite stored values fall back to [DEFAULT_NARROW_FRACTION].
     */
    fun getNarrowFraction(): Float = DEFAULT_NARROW_FRACTION

    /** Persists the narrow-pane share; applied by the next split start. */
    fun setNarrowFraction(fraction: Float) {}

    /** Steering-wheel keycode that toggles the split (Settings → Разделение экрана); 0 = none. */
    fun getSteeringKeyCode(): Int = 0

    /** Persists the split key; 0 removes it. */
    fun setSteeringKeyCode(keyCode: Int) {}

    /** Other keycodes the split key's button sends in the same press (Atto 3: 304 then 327). */
    fun getSteeringKeyCompanions(): Set<Int> = emptySet()

    /** Persists the companions; an empty set removes them. */
    fun setSteeringKeyCompanions(codes: Set<Int>) {}

    /** True when a press of the split key does something: feature on and a key assigned. */
    fun isSteeringKeyActive(): Boolean = isFeatureEnabled() && getSteeringKeyCode() > 0

    /**
     * True when our freeform split is the one that runs, so the system flag
     * `enable_freeform_support` must be 1 for it (read by ClusterProjectionManager).
     */
    fun isFreeformSplitInUse(): Boolean = isFeatureEnabled()
}

/**
 * The split needs the freeform flag only on our freeform path: not in native mode and not on
 * platformized firmware (3:7 engine). The Android level is no part of it: the freeform path
 * runs below Android 12 too (#385).
 */
internal fun freeformSplitInUse(
    featureEnabled: Boolean,
    nativeMode: Boolean,
    platformizedFirmware: Boolean,
): Boolean = featureEnabled && !nativeMode && !platformizedFirmware

/**
 * No-op default used by ClusterProjectionManager before the production SplitPreferences
 * instance is wired in. Returns false for isFeatureEnabled() so the freeform flag
 * computation is byte-identical to the pre-split behavior.
 */
internal object DisabledSplitPreferences : SplitPreferences {
    override fun getLastPair(): SplitPair? = null
    override fun saveLastPair(pair: SplitPair) {}
    override fun clearLastPair() {}
    override fun isFeatureEnabled(): Boolean = false
    override fun setFeatureEnabled(enabled: Boolean) {}
    override fun isNativeModeEnabled(): Boolean = false
    override fun setNativeModeEnabled(enabled: Boolean) {}
    override fun getSteeringKeyCode(): Int = 0
    override fun setSteeringKeyCode(keyCode: Int) {}
}

/** SharedPreferences-backed production implementation of [SplitPreferences]. */
@Suppress("TooManyFunctions") // mirrors the interface
class SplitPreferencesImpl(context: Context) : SplitPreferences {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** In memory only: one process = one car power cycle (owner, 2026-10-26). */
    @Volatile private var sessionPair: SplitPair? = null

    /**
     * Runtime app-switcher replacements, in memory only by design. Copy-on-write under a
     * @Volatile reference so readers always see a complete map; writers are synchronized so
     * two concurrent replacements cannot lose one another.
     */
    @Volatile private var paneOverrides: Map<Pane, String> = emptyMap()

    override fun getLastPair(): SplitPair? =
        applyPaneOverrides(sessionPair ?: getMenuPair(), paneOverrides)

    override fun saveLastPair(pair: SplitPair) {
        sessionPair = pair
        if (getMenuPair() == null) writeMenuPair(pair)
    }

    override fun clearLastPair() = clearMenuPair()

    override fun getSessionPair(): SplitPair? = sessionPair

    override fun clearSessionPair() {
        sessionPair = null
    }

    override fun setSessionPair(pair: SplitPair) {
        sessionPair = pair
    }

    override fun getPaneOverrides(): Map<Pane, String> = paneOverrides

    @Synchronized
    override fun setPaneOverride(pane: Pane, pkg: String) {
        paneOverrides = paneOverrides + (pane to pkg)
    }

    @Synchronized
    override fun clearPaneOverrides() {
        paneOverrides = emptyMap()
    }

    override fun getSwitcherApps(): List<String> =
        prefs.getString(KEY_SWITCHER_APPS, null)
            ?.split(',')
            ?.map(String::trim)
            ?.filter(String::isNotEmpty)
            .orEmpty()

    override fun setSwitcherApps(pkgs: List<String>) {
        val csv = pkgs.map(String::trim).filter(String::isNotEmpty).joinToString(",")
        prefs.edit().putString(KEY_SWITCHER_APPS, csv).apply()
    }

    override fun getNarrowSide(): SplitSide =
        when (prefs.getString(KEY_NARROW_SIDE, DEFAULT_SIDE)) {
            "left" -> SplitSide.LEFT
            else -> SplitSide.RIGHT
        }

    override fun setNarrowSide(side: SplitSide) {
        prefs.edit().putString(KEY_NARROW_SIDE, side.name.lowercase()).apply()
    }

    override fun getSwitchButtonsEnabled(): Boolean = prefs.getBoolean(KEY_SWITCH_BUTTONS, true)

    override fun setSwitchButtonsEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SWITCH_BUTTONS, enabled).apply()
    }

    @Synchronized
    override fun saveMenuPair(pair: SplitPair) {
        sessionPair = null
        // An explicit Settings reconfiguration wins over runtime replacements: keeping a stale
        // override would make the newly configured app appear to be ignored.
        paneOverrides = emptyMap()
        writeMenuPair(pair)
    }

    override fun getMenuPair(): SplitPair? {
        val narrowPkg = prefs.getString(KEY_NARROW_PKG, null) ?: return null
        val widePkg = prefs.getString(KEY_WIDE_PKG, null) ?: return null
        return SplitPair(narrowPkg, widePkg, getNarrowSide())
    }

    private fun writeMenuPair(pair: SplitPair) {
        prefs.edit()
            .putString(KEY_NARROW_PKG, pair.narrowPkg)
            .putString(KEY_WIDE_PKG, pair.widePkg)
            .putString(KEY_NARROW_SIDE, pair.narrowSide.name.lowercase())
            .apply()
    }

    override fun clearMenuPair() {
        sessionPair = null
        paneOverrides = emptyMap()
        // KEY_NARROW_SIDE is intentionally kept: the side is a layout preference that applies to
        // the next pair the user picks, not a property of the pair being removed.
        prefs.edit()
            .remove(KEY_NARROW_PKG)
            .remove(KEY_WIDE_PKG)
            .apply()
    }

    override fun isFeatureEnabled(): Boolean =
        prefs.getBoolean(KEY_FEATURE_ENABLED, false)

    override fun setFeatureEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_FEATURE_ENABLED, enabled).apply()
    }

    override fun isNativeModeEnabled(): Boolean =
        prefs.getBoolean(KEY_NATIVE_MODE, false)

    override fun setNativeModeEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_NATIVE_MODE, enabled).apply()
    }

    override fun getPaneMode(): SplitPaneMode =
        when (prefs.getString(KEY_PANE_MODE, null)) {
            "tap_focus" -> SplitPaneMode.TAP_FOCUS
            "raise_other" -> SplitPaneMode.RAISE_OTHER
            else -> SplitPaneMode.AUTO
        }

    override fun setPaneMode(mode: SplitPaneMode) {
        val value = when (mode) {
            SplitPaneMode.AUTO -> "auto"
            SplitPaneMode.TAP_FOCUS -> "tap_focus"
            SplitPaneMode.RAISE_OTHER -> "raise_other"
        }
        prefs.edit().putString(KEY_PANE_MODE, value).apply()
    }

    override fun getNarrowFraction(): Float {
        val stored = prefs.getFloat(KEY_NARROW_FRACTION, DEFAULT_NARROW_FRACTION)
        return if (stored.isFinite()) {
            stored.coerceIn(MIN_NARROW_FRACTION, MAX_NARROW_FRACTION)
        } else {
            DEFAULT_NARROW_FRACTION
        }
    }

    override fun setNarrowFraction(fraction: Float) {
        val clamped = if (fraction.isFinite()) {
            fraction.coerceIn(MIN_NARROW_FRACTION, MAX_NARROW_FRACTION)
        } else {
            DEFAULT_NARROW_FRACTION
        }
        prefs.edit().putFloat(KEY_NARROW_FRACTION, clamped).apply()
    }

    override fun isFreeformSplitInUse(): Boolean = freeformSplitInUse(
        featureEnabled = isFeatureEnabled(),
        nativeMode = isNativeModeEnabled(),
        platformizedFirmware = Split37Engine.isPlatformizedFirmware(),
    )

    override fun getSteeringKeyCode(): Int = prefs.getInt(KEY_STEERING_KEYCODE, 0)

    override fun setSteeringKeyCode(keyCode: Int) {
        prefs.edit().putInt(KEY_STEERING_KEYCODE, keyCode).apply()
    }

    override fun getSteeringKeyCompanions(): Set<Int> =
        voiceCompanionsFromCsv(prefs.getString(KEY_STEERING_COMPANIONS, null))

    override fun setSteeringKeyCompanions(codes: Set<Int>) {
        prefs.edit().putString(KEY_STEERING_COMPANIONS, voiceCompanionsToCsv(codes)).apply()
    }

    companion object {
        const val PREFS_NAME = "bydmate_split"
        const val KEY_NARROW_PKG = "narrow_pkg"
        const val KEY_WIDE_PKG = "wide_pkg"
        const val KEY_NARROW_SIDE = "narrow_side"
        const val KEY_FEATURE_ENABLED = "feature_enabled"
        const val KEY_NATIVE_MODE = "native_mode"
        const val KEY_PANE_MODE = "pane_mode"
        const val KEY_NARROW_FRACTION = "narrow_fraction"
        const val KEY_STEERING_KEYCODE = "steering_keycode"
        const val KEY_STEERING_COMPANIONS = "steering_keycode_companions"
        const val KEY_SWITCHER_APPS = "switcher_apps"
        const val KEY_SWITCH_BUTTONS = "switch_buttons"
        const val DEFAULT_SIDE = "right"
    }
}
