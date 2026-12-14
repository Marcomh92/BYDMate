package com.bydmate.app.agent.call

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.telecom.TelecomManager
import android.util.Log
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Starts a call through the platform telecom stack.
 *
 * `ACTION_CALL` goes out only when three things hold at once: the `CALL_PHONE` runtime grant, the
 * `READ_PHONE_STATE` grant that `callCapablePhoneAccounts` is protected by, and at least one
 * call-capable `PhoneAccount` reported by `TelecomManager`. Otherwise the driver may have no route
 * for an immediate call (e.g. no SIM, Bluetooth-only audio), so the starter opens `ACTION_DIAL`
 * and reports [CallOutcome.NeedsUserTap] — the driver presses the green button.
 * A denied permission or a failed launch is [CallOutcome.Failed], never a crash.
 */
@Singleton
class AndroidCallStarter @Inject constructor(
    @ApplicationContext private val context: Context,
) : CallStarter {

    override suspend fun start(normalizedNumber: String): CallOutcome {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return CallOutcome.Failed(REASON_PERMISSION_DENIED)
        }
        if (!hasCallCapableAccount()) {
            if (!openDialer(normalizedNumber)) return CallOutcome.Failed(REASON_LAUNCH_FAILED)
            return CallOutcome.NeedsUserTap(dialUri = DIAL_URI_TAG)
        }
        val call = Intent(Intent.ACTION_CALL, Uri.parse("tel:$normalizedNumber"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val launched = runCatching {
            context.startActivity(call)
            true
        }.onFailure { error ->
            Log.w(TAG, "platform call failed: ${error.javaClass.simpleName}")
        }.getOrDefault(false)
        if (!launched) return CallOutcome.Failed(REASON_LAUNCH_FAILED)
        Log.i(TAG, "platform call started")
        return CallOutcome.Started
    }

    private fun hasCallCapableAccount(): Boolean {
        // `callCapablePhoneAccounts` is a READ_PHONE_STATE-protected read. Without the grant the
        // capability is unknown, so fail to the dial screen instead of guessing (DPP-003).
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val telecom = context.getSystemService(TelecomManager::class.java) ?: return false
        return runCatching { telecom.callCapablePhoneAccounts.isNotEmpty() }
            .onFailure { error -> Log.w(TAG, "phone accounts check failed: ${error.javaClass.simpleName}") }
            .getOrDefault(false)
    }

    /**
     * Opens the dial screen without placing a call. True only when the screen actually launched —
     * a failure here must surface as [CallOutcome.Failed], never as a `dial_opened` claim.
     */
    private fun openDialer(normalizedNumber: String): Boolean = runCatching {
        context.startActivity(
            Intent(Intent.ACTION_DIAL, Uri.parse("tel:$normalizedNumber"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        true
    }.onFailure { error ->
        Log.w(TAG, "dialer open failed: ${error.javaClass.simpleName}")
    }.getOrDefault(false)

    companion object {
        const val TAG = "AndroidCallStarter"

        /** Stable reason when the `CALL_PHONE` grant is missing. */
        const val REASON_PERMISSION_DENIED = "call_permission_denied"

        private const val REASON_LAUNCH_FAILED = "call_launch_failed"

        /** Log tag for the dial target — the number itself never goes into logs. */
        private const val DIAL_URI_TAG = "tel:contact"
    }
}
