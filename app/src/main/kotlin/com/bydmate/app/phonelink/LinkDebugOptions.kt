package com.bydmate.app.phonelink

import android.content.SharedPreferences
import com.bydmate.app.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Debug-only link options: the TCP transport of LP.2 T2 (`127.0.0.1:47820`) and the fake-phone
 * switch.
 *
 * Both exist only in debug builds: in release [useTcp] is always false and [setUseTcp] is a no-op.
 */
class LinkDebugOptions(
    private val prefs: SharedPreferences,
    private val debugEnabled: Boolean = BuildConfig.DEBUG,
) {
    private val _useTcp = MutableStateFlow(debugEnabled && prefs.getBoolean(KEY_USE_TCP, false))

    /** Whether connections should use debug TCP instead of Bluetooth RFCOMM. */
    val useTcp: StateFlow<Boolean> = _useTcp.asStateFlow()

    /** Turns the debug TCP transport on or off; ignored in release builds. */
    fun setUseTcp(enabled: Boolean) {
        if (!debugEnabled) return
        prefs.edit().putBoolean(KEY_USE_TCP, enabled).apply()
        _useTcp.value = enabled
    }

    /** Whether the next connection uses the debug TCP transport. */
    fun isTcpActive(): Boolean = debugEnabled && _useTcp.value

    companion object {
        const val PREFS_NAME = "phonelink_debug"
        const val KEY_USE_TCP = "use_tcp"
    }
}
