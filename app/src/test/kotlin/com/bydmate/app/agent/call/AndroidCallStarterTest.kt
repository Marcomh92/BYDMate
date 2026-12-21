package com.bydmate.app.agent.call

import android.app.Application
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.Runs
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Pins the platform starter's decision map. The no-grant case runs against the real application
 * (Robolectric grants no runtime permissions by default, so the stock context is already the
 * denied state); the account gate and the launch-failure mapping use a mock context so no
 * shadow telecom API is needed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class AndroidCallStarterTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test fun `missing CALL_PHONE grant fails with the stable permission-denied reason`() = runTest {
        val outcome = AndroidCallStarter(app).start("+79161234567")

        assertTrue(outcome is CallOutcome.Failed)
        assertEquals(AndroidCallStarter.REASON_PERMISSION_DENIED, (outcome as CallOutcome.Failed).reason)
    }

    @Test fun `granted without a call-capable account opens the dialer`() = runTest {
        val telecom = mockk<TelecomManager>()
        every { telecom.callCapablePhoneAccounts } returns emptyList()
        val context = grantedContext(telecom)

        val outcome = AndroidCallStarter(context).start("+79161234567")

        assertTrue("expected a dial screen, not a placed call: $outcome", outcome is CallOutcome.NeedsUserTap)
        verify(exactly = 1) {
            context.startActivity(
                match { it.action == Intent.ACTION_DIAL && it.dataString == "tel:+79161234567" },
            )
        }
    }

    // A `#` in a dial code must be percent-encoded in the tel URI, never a fragment cut:
    // the scheme-specific part decodes back to the exact dial string, `*` included.
    @Test fun `a dial code hash is encoded in the tel uri and reaches the dialer intact`() = runTest {
        val telecom = mockk<TelecomManager>()
        every { telecom.callCapablePhoneAccounts } returns emptyList()
        val context = grantedContext(telecom)

        val outcome = AndroidCallStarter(context).start("*123#")

        assertTrue("expected a dial screen, not a placed call: $outcome", outcome is CallOutcome.NeedsUserTap)
        verify(exactly = 1) {
            context.startActivity(
                match {
                    it.action == Intent.ACTION_DIAL &&
                        it.dataString?.contains('#') == false &&
                        it.data?.schemeSpecificPart == "*123#"
                },
            )
        }
    }

    @Test fun `granted with a call-capable account places the call`() = runTest {
        val telecom = mockk<TelecomManager>()
        every { telecom.callCapablePhoneAccounts } returns listOf(mockk<PhoneAccountHandle>())
        val context = grantedContext(telecom)

        val outcome = AndroidCallStarter(context).start("+79161234567")

        assertTrue("expected a placed call: $outcome", outcome is CallOutcome.Started)
        verify(exactly = 1) {
            context.startActivity(
                match { it.action == Intent.ACTION_CALL && it.dataString == "tel:+79161234567" },
            )
        }
    }

    @Test fun `a blocked dialer launch fails without blaming permissions`() = runTest {
        val telecom = mockk<TelecomManager>()
        every { telecom.callCapablePhoneAccounts } returns emptyList()
        val context = grantedContext(telecom, throwOnLaunch = true)

        val outcome = AndroidCallStarter(context).start("+79161234567")

        assertTrue(outcome is CallOutcome.Failed)
        assertNotEquals(
            AndroidCallStarter.REASON_PERMISSION_DENIED,
            (outcome as CallOutcome.Failed).reason,
        )
    }

    // READ_PHONE_STATE denied: the account capability is unknown, so even with a capable
    // account present the starter must open the dial screen instead of placing the call.
    @Test fun `denied phone-state read opens the dialer instead of placing the call`() = runTest {
        val telecom = mockk<TelecomManager>()
        every { telecom.callCapablePhoneAccounts } returns listOf(mockk<PhoneAccountHandle>())
        val context = grantedContext(telecom, phoneStateGranted = false)

        val outcome = AndroidCallStarter(context).start("+79161234567")

        assertTrue("unknown capability must never place the call: $outcome", outcome is CallOutcome.NeedsUserTap)
        verify(exactly = 1) {
            context.startActivity(
                match { it.action == Intent.ACTION_DIAL && it.dataString == "tel:+79161234567" },
            )
        }
        verify(exactly = 0) {
            context.startActivity(match { it.action == Intent.ACTION_CALL })
        }
    }

    private fun grantedContext(
        telecom: TelecomManager,
        throwOnLaunch: Boolean = false,
        phoneStateGranted: Boolean = true,
    ): Context {
        val context = mockk<Context>()
        // ContextCompat.checkSelfPermission routes through Context.checkPermission: stub it per
        // permission, otherwise a blanket grant would hide the READ_PHONE_STATE denial.
        every { context.checkPermission(Manifest.permission.READ_PHONE_STATE, any(), any()) } returns
            if (phoneStateGranted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
        every { context.checkPermission(Manifest.permission.CALL_PHONE, any(), any()) } returns
            PackageManager.PERMISSION_GRANTED
        every { context.checkSelfPermission(Manifest.permission.CALL_PHONE) } returns PackageManager.PERMISSION_GRANTED
        every { context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) } returns
            if (phoneStateGranted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
        every { context.getSystemService(TelecomManager::class.java) } returns telecom
        if (throwOnLaunch) {
            every { context.startActivity(any()) } throws SecurityException("blocked")
        } else {
            every { context.startActivity(any()) } just Runs
        }
        return context
    }
}
