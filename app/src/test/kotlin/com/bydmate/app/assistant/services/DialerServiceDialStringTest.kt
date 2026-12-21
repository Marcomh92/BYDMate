package com.bydmate.app.assistant.services

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import com.bydmate.app.agent.call.CallOutcome
import com.bydmate.app.agent.call.CallStarter
import com.bydmate.app.agent.call.CallStarterResolver
import com.bydmate.app.assistant.ports.DialOutcome
import com.bydmate.app.assistant.ports.DialPreflight
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * U2/D6: [DialerService] dials the raw stored number through `PhoneNumbers.dialString` — never
 * a rewritten country code — and digit-less input fails before any starter or intent is touched.
 * The preflight intent is captured at the package manager, so its `tel:` URI scheme-specific
 * part must decode back to the exact dial string (`#` encoded, `+` literal).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DialerServiceDialStringTest {

    private class RecordingStarter : CallStarter {
        val started = mutableListOf<String>()

        override suspend fun start(number: String): CallOutcome {
            started += number
            return CallOutcome.Started
        }
    }

    /**
     * A [DialerService] whose platform preflight always resolves: CALL_PHONE and
     * READ_PHONE_STATE granted, a call-capable account present, and every launch intent
     * resolvable. The intent handed to the package manager is captured in [resolvedIntent].
     */
    private class Fixture {
        val starter = RecordingStarter()
        val resolvedIntent = slot<Intent>()
        val service: DialerService

        init {
            val telecom = mockk<TelecomManager> {
                every { callCapablePhoneAccounts } returns listOf(mockk<PhoneAccountHandle>())
            }
            // A real ResolveInfo: Intent.resolveActivity dereferences
            // activityInfo.applicationInfo.packageName (and activityInfo.name), so both
            // applicationInfo and the component fields must be populated, not just activityInfo.
            val resolveInfo = ResolveInfo().apply {
                activityInfo = ActivityInfo().apply {
                    applicationInfo = ApplicationInfo().apply {
                        packageName = "com.android.dialer"
                    }
                    packageName = "com.android.dialer"
                    name = "com.android.dialer.DialActivity"
                }
            }
            val fakePackageManager = mockk<PackageManager> {
                every { resolveActivity(capture(resolvedIntent), any<Int>()) } returns resolveInfo
            }
            val context = mockk<Context> {
                // ContextCompat.checkSelfPermission routes through Context.checkPermission.
                every { checkPermission(any(), any(), any()) } returns PackageManager.PERMISSION_GRANTED
                every { checkSelfPermission(any()) } returns PackageManager.PERMISSION_GRANTED
                every { getSystemService(TelecomManager::class.java) } returns telecom
                every { packageManager } returns fakePackageManager
            }
            val resolver = mockk<CallStarterResolver> {
                every { resolve() } returns starter
            }
            service = DialerService(context, resolver)
        }
    }

    private companion object {
        /** Raw stored number -> string the call starter must receive (plan U2 table). */
        val TABLE = listOf(
            "06-12345678" to "0612345678",
            "+31 6 1234 5678" to "+31612345678",
            "0031 6 1234 5678" to "+31612345678",
            "8 (916) 123-45-67" to "89161234567",
            "+7 916 123-45-67" to "+79161234567",
            "*123#" to "*123#",
        )

        val DIGITLESS = listOf("no digits", "", "   ", "---", "+", "*#")
    }

    @Test
    fun `dial hands the starter the dialString of every raw stored table row`() =
        runTest(StandardTestDispatcher()) {
            for ((raw, expected) in TABLE) {
                val fixture = Fixture()

                val outcome = fixture.service.dial(raw)

                assertEquals("raw stored number $raw", DialOutcome.CallPlaced, outcome)
                assertEquals("raw stored number $raw", listOf(expected), fixture.starter.started)
            }
        }

    @Test
    fun `dial with a digitless raw number fails without touching the starter`() =
        runTest(StandardTestDispatcher()) {
            for (raw in DIGITLESS) {
                val fixture = Fixture()

                assertEquals("raw stored number '$raw'", DialOutcome.Failed, fixture.service.dial(raw))
                assertTrue("raw stored number '$raw'", fixture.starter.started.isEmpty())
            }
        }

    @Test
    fun `preflight of a dialable raw number resolves a tel intent for its dialString and never starts the starter`() =
        runTest(StandardTestDispatcher()) {
            for ((raw, expected) in TABLE) {
                val fixture = Fixture()

                val outcome = fixture.service.preflight(raw)

                assertEquals("raw stored number $raw", DialPreflight.DirectCall, outcome)
                assertTrue("preflight must be side-effect free for $raw", fixture.starter.started.isEmpty())
                assertTrue("preflight of $raw must resolve a launch intent", fixture.resolvedIntent.isCaptured)
                val intent = fixture.resolvedIntent.captured
                assertEquals("raw stored number $raw", Intent.ACTION_CALL, intent.action)
                assertEquals(
                    "the tel URI of $raw must decode back to the dial string",
                    expected,
                    intent.data?.schemeSpecificPart,
                )
                assertFalse(
                    "the tel URI of $raw must not carry a literal # fragment",
                    intent.dataString?.contains('#') == true,
                )
            }
        }

    @Test
    fun `preflight with a digitless raw number fails without resolving an intent or touching the starter`() =
        runTest(StandardTestDispatcher()) {
            for (raw in DIGITLESS) {
                val fixture = Fixture()

                assertEquals(
                    "raw stored number '$raw'",
                    DialPreflight.Failed,
                    fixture.service.preflight(raw),
                )
                assertTrue("raw stored number '$raw'", fixture.starter.started.isEmpty())
                assertFalse("raw stored number '$raw'", fixture.resolvedIntent.isCaptured)
            }
        }
}
