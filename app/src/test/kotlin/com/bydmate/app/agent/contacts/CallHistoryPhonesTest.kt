package com.bydmate.app.agent.contacts

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import com.bydmate.app.assistant.services.AndroidPbapCallHistorySource
import com.bydmate.app.assistant.services.PbapCallHistoryRead
import com.bydmate.app.phonelink.BtChannelArbiter
import com.bydmate.app.phonelink.PhoneCallType
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The PBAP call log asks only the phone the contacts rule allows: the real
 * [AndroidPbapCallHistorySource] wired to [PbapContactsSource.phonesToAsk] as in production.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class CallHistoryPhonesTest : PbapContactsSourceFixture() {

    private val asked = mutableListOf<String>()

    private fun connect(address: String) = broadcastAcl(BluetoothDevice.ACTION_ACL_CONNECTED, device(address))

    /** Reads the missed calls while every phone fails, so any phone allowed a turn gets it. */
    private fun read(adapter: BluetoothAdapter): PbapCallHistoryRead {
        lateinit var result: PbapCallHistoryRead
        runTest {
            val history = AndroidPbapCallHistorySource(
                io = UnconfinedTestDispatcher(testScheduler),
                channelArbiter = BtChannelArbiter(),
                wallClock = { now },
                monotonicMs = { now },
                phones = source::phonesToAsk,
            )
            history.adapterProvider = { adapter }
            history.socketFactory = { device, _ ->
                asked += device.address
                FakeSocket(device.address).mock
            }
            history.obexClientFactory = {
                mockk { every { fetchPhonebook(any(), any(), any()) } returns null }
            }
            result = history.read(listOf(PhoneCallType.MISSED), 10_000L)
        }
        return result
    }

    private fun sourceOn(vararg devices: BluetoothDevice): BluetoothAdapter =
        adapterOf(enabled = true, *devices).also { source = aclSource(it) }

    @Test fun `a failing paired phone is the only one asked while a passenger is connected`() {
        val adapter = sourceOn(device(phoneA), device(phoneB))
        source.pairedAddress = { phoneA }
        connect(phoneB)

        assertEquals(PbapCallHistoryRead.Unavailable, read(adapter))
        assertEquals(listOf(phoneA), asked.distinct())
    }

    @Test fun `without a pairing only the phone that connected first is asked`() {
        val adapter = sourceOn(device(phoneA), device(phoneB))
        connect(phoneB)
        connect(phoneA)

        read(adapter)

        assertEquals(listOf(phoneB), asked.distinct())
    }

    @Test fun `with no known connection and no pairing the only bonded phone is asked`() {
        val adapter = sourceOn(device(phoneA), notAPhone(phoneB))

        read(adapter)

        assertEquals(listOf(phoneA), asked.distinct())
    }

    @Test fun `with two bonded phones and none known nobody is asked and the log is unavailable`() {
        val adapter = sourceOn(device(phoneA), device(phoneB))

        assertEquals(PbapCallHistoryRead.Unavailable, read(adapter))
        assertTrue("$asked", asked.isEmpty())
    }

    @Test fun `a device that is not a phone is never asked, even connected and paired`() {
        val adapter = sourceOn(notAPhone(phoneA))
        source.pairedAddress = { phoneA }
        source.connectedAddresses = { setOf(phoneA) }

        assertEquals(PbapCallHistoryRead.Unavailable, read(adapter))
        assertTrue("$asked", asked.isEmpty())
    }
}
