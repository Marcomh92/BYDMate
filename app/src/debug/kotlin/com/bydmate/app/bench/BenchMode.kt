package com.bydmate.app.bench

import android.content.Context

/**
 * The persisted switch that turns a debug build into a bench target (W-01). The lab arms it with
 * the `bench-arm` broadcast and restarts the app; [BenchVoiceInstaller] reads it at process start.
 * Clearing the app's data disarms it.
 */
internal object BenchMode {
    private const val PREFS_NAME = "bench"
    private const val KEY_ARMED = "armed"

    fun isArmed(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_ARMED, false)

    /** Persists synchronously, so a force-stop right after the call keeps the value. */
    fun setArmed(context: Context, armed: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_ARMED, armed).commit()
    }
}
