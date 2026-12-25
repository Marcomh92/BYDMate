package com.bydmate.app.agent.call

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.telecom.TelecomManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.bydmate.app.assistant.signals.CallActivityProbe
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.delay

/**
 * Starts a call through the BYD Bluetooth dialer.
 *
 * Mirrors `ActionDispatcher.dial()` exactly: opens `ACTION_DIAL` for the number, then — when the
 * BYD dialer package is present — sends the `DIAL_HANGUP` broadcast with the dial keycode so the
 * head unit places the call over the paired phone. The broadcast name and package live once, in
 * this file's companion, and [CallStarterResolver] reads [PACKAGE] from here, so the two cannot
 * drift apart. `Started` is returned only for a verified call: the broadcast reached a resolving
 * receiver and, where the platform reports it, `TelecomManager` confirms an active call — otherwise
 * the honest answer is [CallOutcome.NeedsUserTap]. A call already active before the dial, or
 * reported active again after the auto-dial delay, never gets the dial broadcast (plan CLL-12):
 * only the dial screen is opened. Its own logs carry static tags only; the agent trace redacts
 * contact tool args and results.
 */
@Singleton
class BydBtCallStarter @Inject constructor(
    @ApplicationContext private val context: Context,
) : CallStarter {

    override suspend fun start(number: String): CallOutcome {
        // Sampled before the dial: a call that was already up would satisfy the post-condition
        // below without this dial having placed anything, so it has to be part of the answer.
        val wasInCall = isCallActive()
        val dial = Intent(Intent.ACTION_DIAL, telUri(number))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val launched = runCatching {
            context.startActivity(dial)
            true
        }.onFailure { error ->
            Log.w(TAG, "byd dial launch failed: ${error.javaClass.simpleName}")
        }.getOrDefault(false)
        if (!launched) return CallOutcome.Failed(REASON_LAUNCH_FAILED)
        // `isInCall` is READ_PHONE_STATE-protected on API 31+: without the grant the in-call guard
        // cannot run, and the keycode broadcast must never fire into a call we cannot inspect.
        // Denied therefore means "tap it yourself", not a silent auto-dial.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !hasCallStatePermission()) {
            Log.i(TAG, "byd bt call state not readable, needs tap")
            return CallOutcome.NeedsUserTap(dialUri = DIAL_URI_TAG)
        }
        // Something else is already on the line: never auto-dial into it, and never call it ours.
        // CallActivityProbe covers a call the call-state port saw on API 29, where telecom is
        // not readable here without the READ_PHONE_STATE grant (plan CLL-12).
        if (wasInCall == true || CallActivityProbe.inCall()) {
            Log.i(TAG, "byd bt call already active, needs tap")
            return CallOutcome.NeedsUserTap(dialUri = DIAL_URI_TAG)
        }
        // A broadcast with no receiver places nothing: the open dial screen is the honest state.
        if (!hasBroadcastReceiver()) return CallOutcome.NeedsUserTap(dialUri = DIAL_URI_TAG)
        delay(AUTO_DIAL_DELAY_MS)
        // Re-check after the delay: a call that became active meanwhile must not receive the
        // dial keycode broadcast (plan CLL-12); the open dial screen is the only effect then.
        if (isCallActive() == true || CallActivityProbe.inCall()) {
            Log.i(TAG, "byd bt call became active before dial, needs tap")
            return CallOutcome.NeedsUserTap(dialUri = DIAL_URI_TAG)
        }
        runCatching {
            context.sendBroadcast(
                Intent(ACTION_DIAL_HANGUP).apply {
                    setPackage(PACKAGE)
                    putExtra(EXTRA_KEYCODE, KEYCODE_DIAL)
                },
            )
        }.onFailure { error ->
            Log.w(TAG, "byd auto-dial broadcast failed: ${error.javaClass.simpleName}")
        }
        // Fire-and-forget is not a placed call: confirm through telecom where the platform
        // reports it; where it cannot (older runtime, no service), the verified receiver above
        // is the post-condition, exactly as `ActionDispatcher.dial()` reports its dispatch.
        if (isCallReportingAvailable() && !awaitCallActive()) {
            Log.i(TAG, "byd bt call not active, needs tap")
            return CallOutcome.NeedsUserTap(dialUri = DIAL_URI_TAG)
        }
        Log.i(TAG, "byd bt call started")
        return CallOutcome.Started
    }

    private fun hasBroadcastReceiver(): Boolean = runCatching {
        context.packageManager
            .queryBroadcastReceivers(Intent(ACTION_DIAL_HANGUP).setPackage(PACKAGE), 0)
            .isNotEmpty()
    }.getOrDefault(false)

    /** Null when the platform cannot report call state (older runtime, no telecom service, or the
     *  READ_PHONE_STATE grant missing — `isInCall` is protected by it). */
    @SuppressLint("MissingPermission") // guarded by hasCallStatePermission() above; lint cannot see through it
    private fun isCallActive(): Boolean? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        if (!hasCallStatePermission()) return null
        val telecom = context.getSystemService(TelecomManager::class.java) ?: return null
        return runCatching { telecom.isInCall }.getOrNull()
    }

    private fun hasCallStatePermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) ==
            PackageManager.PERMISSION_GRANTED

    private fun isCallReportingAvailable(): Boolean = isCallActive() != null

    private suspend fun awaitCallActive(): Boolean {
        repeat(MAX_CALL_POLLS) {
            if (isCallActive() == true) return true
            delay(CALL_POLL_MS)
        }
        return isCallActive() == true
    }

    companion object {
        const val TAG = "BydBtCallStarter"

        /** BYD Bluetooth dialer package; also the capability probe in [CallStarterResolver]. */
        const val PACKAGE = "com.byd.bluetoothcall"

        /** The dial/hangup broadcast the BYD dialer answers; sent exactly like `dial()` does. */
        const val ACTION_DIAL_HANGUP = "com.byd.btcall.action.DIAL_HANGUP"

        private const val EXTRA_KEYCODE = "keycode"
        private const val KEYCODE_DIAL = 313
        private const val AUTO_DIAL_DELAY_MS = 300L
        private const val REASON_LAUNCH_FAILED = "call_launch_failed"

        /** Call-state poll after the broadcast: 8 × 250 ms before falling back to dial-opened. */
        private const val MAX_CALL_POLLS = 8
        private const val CALL_POLL_MS = 250L

        /** Log tag for the dial target — the number itself never goes into logs. */
        private const val DIAL_URI_TAG = "tel:contact"
    }
}
