package com.bydmate.app.agent.call

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.telecom.TelecomManager
import com.bydmate.app.assistant.signals.CallActivityProbe
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.Runs
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Pins the BYD Bluetooth starter's post-condition: `Started` only for a verified call, honest
 * `NeedsUserTap` otherwise — and never a broadcast into someone else's call.
 *
 * `@Config(sdk = [32])` is load-bearing: below S the starter cannot read call state and always
 * sees null, so the sampled branch is unreachable there by design.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class BydBtCallStarterTest {

    @Test fun `an already-active call before the dial yields NeedsUserTap and sends no broadcast`() = runTest {
        val telecom = mockk<TelecomManager>()
        every { telecom.isInCall } returns true
        val context = mockk<Context>()
        every { context.checkSelfPermission(any()) } returns PackageManager.PERMISSION_GRANTED
        // ContextCompat.checkSelfPermission routes through Context.checkPermission, so the
        // strict mock must stub that entry point too (same grant state as above).
        every { context.checkPermission(any(), any(), any()) } returns PackageManager.PERMISSION_GRANTED
        every { context.getSystemService(TelecomManager::class.java) } returns telecom
        every { context.startActivity(any()) } just Runs

        val outcome = BydBtCallStarter(context).start("+79161234567")

        assertTrue("an active call must never be claimed as ours: $outcome", outcome is CallOutcome.NeedsUserTap)
        verify(exactly = 1) {
            context.startActivity(
                match { it.action == Intent.ACTION_DIAL && it.dataString == "tel:+79161234567" },
            )
        }
        verify(exactly = 0) { context.sendBroadcast(any()) }
    }

    // A `#` in a dial code must be percent-encoded in the tel URI, never a fragment cut:
    // the scheme-specific part decodes back to the exact dial string, `*` included.
    @Test fun `a dial code hash is encoded in the tel uri and reaches the dialer intact`() = runTest {
        val telecom = mockk<TelecomManager>()
        every { telecom.isInCall } returns true
        val context = mockk<Context>()
        every { context.checkSelfPermission(any()) } returns PackageManager.PERMISSION_GRANTED
        every { context.checkPermission(any(), any(), any()) } returns PackageManager.PERMISSION_GRANTED
        every { context.getSystemService(TelecomManager::class.java) } returns telecom
        every { context.startActivity(any()) } just Runs

        val outcome = BydBtCallStarter(context).start("*123#")

        assertTrue("an active call must never be claimed as ours: $outcome", outcome is CallOutcome.NeedsUserTap)
        verify(exactly = 1) {
            context.startActivity(
                match {
                    it.action == Intent.ACTION_DIAL &&
                        it.dataString?.contains('#') == false &&
                        it.data?.schemeSpecificPart == "*123#"
                },
            )
        }
        verify(exactly = 0) { context.sendBroadcast(any()) }
    }

    @Test fun `no resolving receiver opens the dialer without broadcasting`() = runTest {
        val telecom = mockk<TelecomManager>()
        every { telecom.isInCall } returns false
        val packageManager = mockk<android.content.pm.PackageManager>()
        every { packageManager.queryBroadcastReceivers(any(), any<Int>()) } returns emptyList()
        val context = mockk<Context>()
        every { context.checkSelfPermission(any()) } returns PackageManager.PERMISSION_GRANTED
        // ContextCompat.checkSelfPermission routes through Context.checkPermission, so the
        // strict mock must stub that entry point too (same grant state as above).
        every { context.checkPermission(any(), any(), any()) } returns PackageManager.PERMISSION_GRANTED
        every { context.getSystemService(TelecomManager::class.java) } returns telecom
        every { context.packageManager } returns packageManager
        every { context.startActivity(any()) } just Runs

        val outcome = BydBtCallStarter(context).start("+79161234567")

        assertTrue("a broadcast nobody answers is not a placed call: $outcome", outcome is CallOutcome.NeedsUserTap)
        verify(exactly = 1) {
            context.startActivity(match { it.action == Intent.ACTION_DIAL })
        }
        verify(exactly = 0) { context.sendBroadcast(any()) }
    }

    @Test fun `a confirmed post-broadcast call reports Started`() = runTest {
        val telecom = mockk<TelecomManager>()
        // wasInCall sample, the CLL-12 post-delay re-check, then the post-broadcast
        // confirmation polls (the last value repeats for the reporting-available read).
        every { telecom.isInCall } returnsMany listOf(false, false, true)
        val packageManager = mockk<android.content.pm.PackageManager>()
        every { packageManager.queryBroadcastReceivers(any(), any<Int>()) } returns listOf(mockk<ResolveInfo>())
        val context = mockk<Context>()
        every { context.checkSelfPermission(any()) } returns PackageManager.PERMISSION_GRANTED
        // ContextCompat.checkSelfPermission routes through Context.checkPermission, so the
        // strict mock must stub that entry point too (same grant state as above).
        every { context.checkPermission(any(), any(), any()) } returns PackageManager.PERMISSION_GRANTED
        every { context.getSystemService(TelecomManager::class.java) } returns telecom
        every { context.packageManager } returns packageManager
        every { context.startActivity(any()) } just Runs
        every { context.sendBroadcast(any()) } just Runs

        val outcome = BydBtCallStarter(context).start("+79161234567")

        assertTrue("a verified call must report Started: $outcome", outcome is CallOutcome.Started)
        verify(exactly = 1) {
            context.startActivity(
                match { it.action == Intent.ACTION_DIAL && it.dataString == "tel:+79161234567" },
            )
        }
        verify(exactly = 1) {
            context.sendBroadcast(
                match {
                    it.action == BydBtCallStarter.ACTION_DIAL_HANGUP &&
                        it.`package` == BydBtCallStarter.PACKAGE
                },
            )
        }
    }

    // READ_PHONE_STATE denied on S+: the in-call guard cannot run, so the starter opens the
    // dial screen and stops there — the keycode broadcast must never reach a call it cannot
    // inspect. The receiver is deliberately present: the old code would have broadcast.
    @Test fun `denied phone-state read opens the dial screen without broadcasting`() = runTest {
        val telecom = mockk<TelecomManager>()
        val packageManager = mockk<android.content.pm.PackageManager>()
        every { packageManager.queryBroadcastReceivers(any(), any<Int>()) } returns listOf(mockk<ResolveInfo>())
        val context = mockk<Context>()
        every { context.checkSelfPermission(any()) } returns PackageManager.PERMISSION_DENIED
        // Same ContextCompat routing as above: without this stub the strict mock throws and
        // without the denial below production would see a grant it must not see.
        every { context.checkPermission(any(), any(), any()) } returns PackageManager.PERMISSION_DENIED
        every { context.getSystemService(TelecomManager::class.java) } returns telecom
        every { context.packageManager } returns packageManager
        every { context.startActivity(any()) } just Runs
        every { context.sendBroadcast(any()) } just Runs

        val outcome = BydBtCallStarter(context).start("+79161234567")

        assertTrue("without the grant there is no verified call: $outcome", outcome is CallOutcome.NeedsUserTap)
        verify(exactly = 1) {
            context.startActivity(match { it.action == Intent.ACTION_DIAL })
        }
        verify(exactly = 0) { telecom.isInCall }
        verify(exactly = 0) { context.sendBroadcast(any()) }
    }

    // CLL-12 race: the line was free when sampled, but another call became active during
    // the 300 ms auto-dial delay. The dial screen is already open; the keycode broadcast
    // must not fire into that call — the honest answer is NeedsUserTap (dial screen only).
    @Test fun `a call becoming active during the dial delay yields NeedsUserTap and sends no broadcast`() = runTest {
        val previousProbe = CallActivityProbe.inCall
        CallActivityProbe.inCall = { false }
        try {
            val telecom = mockk<TelecomManager>()
            // wasInCall sample reads false; the post-delay re-check reads true.
            every { telecom.isInCall } returnsMany listOf(false, true)
            val packageManager = mockk<android.content.pm.PackageManager>()
            every { packageManager.queryBroadcastReceivers(any(), any<Int>()) } returns listOf(mockk<ResolveInfo>())
            val context = mockk<Context>()
            every { context.checkSelfPermission(any()) } returns PackageManager.PERMISSION_GRANTED
            every { context.checkPermission(any(), any(), any()) } returns PackageManager.PERMISSION_GRANTED
            every { context.getSystemService(TelecomManager::class.java) } returns telecom
            every { context.packageManager } returns packageManager
            every { context.startActivity(any()) } just Runs
            every { context.sendBroadcast(any()) } just Runs

            val outcome = BydBtCallStarter(context).start("+79161234567")

            assertTrue("dial screen only, never into the meanwhile-active call: $outcome", outcome is CallOutcome.NeedsUserTap)
            verify(exactly = 1) {
                context.startActivity(match { it.action == Intent.ACTION_DIAL })
            }
            verify(exactly = 0) { context.sendBroadcast(any()) }
        } finally {
            CallActivityProbe.inCall = previousProbe
        }
    }
}
