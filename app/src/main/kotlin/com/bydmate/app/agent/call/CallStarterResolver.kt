package com.bydmate.app.agent.call

import android.content.Context
import android.content.Intent
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Picks the call starter by capability, never by car model or firmware.
 *
 * The BYD Bluetooth dialer wins when its `DIAL_HANGUP` broadcast resolves through the
 * `PackageManager` (the unit is wired to place calls over the paired phone); otherwise the
 * platform telecom starter handles it. Either way the tool result says honestly what happened.
 */
@Singleton
class CallStarterResolver @Inject constructor(
    @ApplicationContext private val context: Context,
    private val bydBt: BydBtCallStarter,
    private val android: AndroidCallStarter,
) {

    /** The starter to use for this head unit right now. */
    fun resolve(): CallStarter = if (isBydDialerPresent()) bydBt else android

    private fun isBydDialerPresent(): Boolean {
        val probe = Intent(BydBtCallStarter.ACTION_DIAL_HANGUP).setPackage(BydBtCallStarter.PACKAGE)
        return runCatching {
            context.packageManager.queryBroadcastReceivers(probe, 0).isNotEmpty() ||
                context.packageManager.getLaunchIntentForPackage(BydBtCallStarter.PACKAGE) != null
        }.getOrDefault(false)
    }
}
