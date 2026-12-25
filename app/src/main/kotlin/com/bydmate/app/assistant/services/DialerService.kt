package com.bydmate.app.assistant.services

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.telecom.TelecomManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.bydmate.app.agent.call.AndroidCallStarter
import com.bydmate.app.agent.call.BydBtCallStarter
import com.bydmate.app.agent.call.CallOutcome
import com.bydmate.app.agent.call.CallStarterResolver
import com.bydmate.app.agent.call.telUri
import com.bydmate.app.assistant.core.dialString
import com.bydmate.app.assistant.ports.DialOutcome
import com.bydmate.app.assistant.ports.DialPreflight
import com.bydmate.app.assistant.ports.DialerPort
import com.bydmate.app.assistant.signals.CallActivityProbe
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

/**
 * [DialerPort] over the kept call starters (Section 4.9; INV-311, INV-312).
 *
 * The `call` tool runs [preflight] without dialing and reports `calling` or `dial_opened`; the
 * harness then calls [dial] after the call announcement. Both methods accept the raw stored
 * number and derive the dial string through [dialString]: digits, `*` and `#`, a kept leading
 * `+`, and a leading `00` turned into `+`. A country code is never added or replaced — the
 * matching key `ContactNormalizer.normalizeNumber` is never dialed — and input without digits is
 * [DialPreflight.Failed] / [DialOutcome.Failed]. Outcomes are mapped honestly: only
 * [CallOutcome.Started] becomes [DialOutcome.CallPlaced], a dial screen waiting for the green
 * button is [DialOutcome.DialOpened], and a missing call permission is
 * [DialOutcome.PermissionDenied] — never a silent fake success.
 *
 * [preflight] predicts what the resolved starter will do without launching anything. The
 * platform starter needs `CALL_PHONE` to place or refuse a call, and `READ_PHONE_STATE` plus a
 * call-capable phone account to place it directly. The BYD Bluetooth starter places it directly
 * when the platform requires and grants `READ_PHONE_STATE` (API 31+), no call is already active
 * where call state is readable, and its dial broadcast has a resolving receiver. Where the
 * conditions do not hold, the dial screen opens and the driver taps the green button. The
 * launch intent the starter would use is resolved side-effect free; when no activity handles it
 * the dialer is unavailable and [preflight] returns [DialPreflight.Failed], so the call fails
 * in the turn instead of announcing a call that cannot happen. Logs carry static messages only;
 * the number never enters a log line.
 *
 * While a call is already active ([CallActivityProbe.inCall]), neither [preflight] nor [dial]
 * reaches a call starter: both open the dial screen only and never auto-dial into the running
 * call (plan CLL-12).
 */
@Singleton
class DialerService @Inject constructor(
    @ApplicationContext private val context: Context,
    private val starters: CallStarterResolver,
) : DialerPort {

    override suspend fun preflight(number: String): DialPreflight {
        val dialNumber = dialString(number) ?: return DialPreflight.Failed
        if (CallActivityProbe.inCall()) return preflightDialScreen(dialNumber)
        return if (starters.resolve() is BydBtCallStarter) {
            preflightByd(dialNumber)
        } else {
            preflightPlatform(dialNumber)
        }
    }

    @Suppress("TooGenericExceptionCaught") // a throwing starter must report a failed call, never fake success
    override suspend fun dial(number: String): DialOutcome {
        val dialNumber = dialString(number) ?: return DialOutcome.Failed
        if (CallActivityProbe.inCall()) return openDialScreen(dialNumber)
        val outcome = try {
            starters.resolve().start(dialNumber)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "call start failed: ${error.javaClass.simpleName}")
            return DialOutcome.Failed
        }
        return mapped(outcome)
    }

    private fun mapped(outcome: CallOutcome): DialOutcome = when (outcome) {
        CallOutcome.Started -> {
            Log.i(TAG, "call placed")
            DialOutcome.CallPlaced
        }
        is CallOutcome.NeedsUserTap -> {
            Log.i(TAG, "dial screen opened, needs user tap")
            DialOutcome.DialOpened
        }
        is CallOutcome.Failed -> {
            Log.w(TAG, "call start failed")
            if (outcome.reason == AndroidCallStarter.REASON_PERMISSION_DENIED) {
                DialOutcome.PermissionDenied
            } else {
                DialOutcome.Failed
            }
        }
    }

    /** Platform starter: `CALL_PHONE` gates placing vs. refusing; capability and the launch intent pick the path. */
    private fun preflightPlatform(dialNumber: String): DialPreflight {
        if (!context.hasPermission(Manifest.permission.CALL_PHONE)) return DialPreflight.PermissionDenied
        if (!hasCallCapableAccount()) return preflightDialScreen(dialNumber)
        val call = Intent(Intent.ACTION_CALL, telUri(dialNumber))
        return if (context.isResolvable(call)) DialPreflight.DirectCall else DialPreflight.Failed
    }

    /** Mirrors [AndroidCallStarter]: without `READ_PHONE_STATE` the capability is unknown, so the dial screen opens. */
    @SuppressLint("MissingPermission") // guarded by Context.hasPermission(READ_PHONE_STATE) above; lint cannot see through it
    private fun hasCallCapableAccount(): Boolean {
        if (!context.hasPermission(Manifest.permission.READ_PHONE_STATE)) return false
        val telecom = context.getSystemService(TelecomManager::class.java) ?: return false
        return runCatching { telecom.callCapablePhoneAccounts.isNotEmpty() }.getOrDefault(false)
    }

    /** Dial screen path of both starters; an intent nothing resolves is an unavailable dialer. */
    private fun preflightDialScreen(dialNumber: String): DialPreflight {
        val dial = Intent(Intent.ACTION_DIAL, telUri(dialNumber))
        return if (context.isResolvable(dial)) DialPreflight.DialScreenOnly else DialPreflight.Failed
    }

    /** Opens the dial screen only, for a call request while another call is already active (CLL-12). */
    private fun openDialScreen(dialNumber: String): DialOutcome {
        val dial = Intent(Intent.ACTION_DIAL, telUri(dialNumber)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val opened = runCatching {
            context.startActivity(dial)
            true
        }.onFailure { error ->
            Log.w(TAG, "dial screen launch failed: ${error.javaClass.simpleName}")
        }.getOrDefault(false)
        if (!opened) return DialOutcome.Failed
        Log.i(TAG, "dial screen opened during active call")
        return DialOutcome.DialOpened
    }

    /** BYD starter: dial screen must resolve; direct dial adds call-state, idle-line and receiver checks. */
    private fun preflightByd(dialNumber: String): DialPreflight {
        val dial = Intent(Intent.ACTION_DIAL, telUri(dialNumber))
        if (!context.isResolvable(dial)) return DialPreflight.Failed
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            !context.hasPermission(Manifest.permission.READ_PHONE_STATE)
        ) {
            return DialPreflight.DialScreenOnly
        }
        if (isCallInProgress() == true) return DialPreflight.DialScreenOnly
        if (!hasBydDialReceiver()) return DialPreflight.DialScreenOnly
        return DialPreflight.DirectCall
    }

    /** Null when the platform cannot report call state (older runtime, no telecom service, or no grant). */
    @SuppressLint("MissingPermission") // guarded by Context.hasPermission(READ_PHONE_STATE) above; lint cannot see through it
    private fun isCallInProgress(): Boolean? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        if (!context.hasPermission(Manifest.permission.READ_PHONE_STATE)) return null
        val telecom = context.getSystemService(TelecomManager::class.java) ?: return null
        return runCatching { telecom.isInCall }.getOrNull()
    }

    private fun hasBydDialReceiver(): Boolean = runCatching {
        context.packageManager
            .queryBroadcastReceivers(Intent(BydBtCallStarter.ACTION_DIAL_HANGUP).setPackage(BydBtCallStarter.PACKAGE), 0)
            .isNotEmpty()
    }.getOrDefault(false)

    private companion object {
        const val TAG = "DialerService"
    }
}

/**
 * Permission check shared by the starters' guards. Lint cannot see through this helper, so the
 * protected `callCapablePhoneAccounts` and `isInCall` reads carry `@SuppressLint("MissingPermission")`.
 */
private fun Context.hasPermission(permission: String): Boolean =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

/** True when an activity resolves [intent] the way `startActivity` would; a failed query counts as unresolvable. */
private fun Context.isResolvable(intent: Intent): Boolean =
    runCatching { intent.resolveActivity(packageManager) != null }.getOrDefault(false)
