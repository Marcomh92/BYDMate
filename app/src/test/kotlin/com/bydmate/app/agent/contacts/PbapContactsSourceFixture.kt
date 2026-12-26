package com.bydmate.app.agent.contacts

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config


/** Scripted adapter, sockets and OBEX client shared by the [PbapContactsSource] tests. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
abstract class PbapContactsSourceFixture {
    protected val context: Context get() = ApplicationProvider.getApplicationContext()
    protected var now = 1_000_000L

    // Written from IO fetch threads and read from the test thread: synchronized lists.
    protected val attemptedDevices = Collections.synchronizedList(mutableListOf<String>())
    protected val attemptedUuids = Collections.synchronizedList(mutableListOf<UUID>())

    // D1 latch coordination: counted down by the socket factory / blocking OBEX mock on
    // the fetch thread, awaited (bounded) by the test thread — no sleep-based sync.
    protected var attemptStarted = CountDownLatch(1)
    protected var exchangeArmed = CountDownLatch(1)
    protected val sockets = mutableListOf<FakeSocket>()
    protected var obexResult: ByteArray? = byteArrayOf(1, 2, 3)
    protected var obexError: Throwable? = null
    protected var accessRefused = false
    protected var parserContacts: List<Contact> = listOf(stubContact("Иван PBAP"))

    protected fun stubContact(name: String) = Contact(
        0, name,
        listOf(ContactPhone("+79161234567", "+79161234567", 2)),
    )

    protected inner class FakeSocket(val address: String, var connectError: Throwable? = null) {
        val closed = AtomicBoolean(false)
        val input = ByteArrayInputStream(byteArrayOf(9))
        val output = ByteArrayOutputStream()
        val mock: BluetoothSocket = mockk {
            every { connect() } answers { connectError?.let { throw it }; Unit }
            // A real socket close unblocks a stuck read; emulate that for the latch-blocked fetch.
            every { close() } answers { closed.set(true); exchangeLatch.countDown(); Unit }
            every { inputStream } returns input
            every { outputStream } returns output
        }
    }

    protected fun device(address: String): BluetoothDevice = mockk {
        every { this@mockk.address } returns address
    }

    protected lateinit var source: PbapContactsSource

    protected fun newSource(adapter: BluetoothAdapter?, io: kotlinx.coroutines.CoroutineDispatcher = UnconfinedTestDispatcher()): PbapContactsSource {
        val created = PbapContactsSource(context, io)
        created.adapterProvider = { adapter }
        created.connectedAddresses = { connectedNow }
        created.socketFactory = { dev, uuid ->
            attemptedDevices += dev.address
            attemptedUuids += uuid
            attemptStarted.countDown()
            val socket = socketFor(dev.address)
            socket.mock
        }
        created.obexClientFactory = {
            mockk {
                every { this@mockk.accessRefused } returns this@PbapContactsSourceFixture.accessRefused
                every { fetchPhonebook(any(), any()) } answers {
                    obexError?.let { throw it }
                    if (blocking.get()) {
                        // Fresh latch per attempt: this attempt's socket close releases it,
                        // the next uuid attempt blocks on its own latch and times out too.
                        val latch = CountDownLatch(1)
                        exchangeLatch = latch
                        exchangeArmed.countDown()
                        latch.await(10, TimeUnit.SECONDS)
                        byteArrayOf(7)
                    } else {
                        obexResult
                    }
                }
            }
        }
        created.vCardParser = { parserContacts }
        created.nowMs = { now }
        return created
    }

    protected var connectedNow: Set<String> = emptySet()
    protected val socketOverrides = mutableMapOf<String, FakeSocket>()
    protected val blocking = AtomicBoolean(false)

    // Assigned on the fetch thread, counted down from the socket close / test thread;
    // volatile plus the exchangeArmed latch give the happens-before the tests rely on.
    @Volatile protected var exchangeLatch = CountDownLatch(1)

    protected fun socketFor(address: String): FakeSocket =
        socketOverrides.getOrPut(address) { FakeSocket(address) }.also { sockets += it }

    protected fun adapterOf(enabled: Boolean = true, vararg devices: BluetoothDevice): BluetoothAdapter = mockk {
        every { isEnabled } returns enabled
        every { bondedDevices } returns devices.toSet()
        every { cancelDiscovery() } returns true
        every { getRemoteDevice(any<String>()) } answers { device(firstArg()) }
    }


    @Before fun resetState() {
        now = 1_000_000L
        attemptedDevices.clear()
        attemptedUuids.clear()
        sockets.clear()
        socketOverrides.clear()
        connectedNow = emptySet()
        obexResult = byteArrayOf(1, 2, 3)
        obexError = null
        accessRefused = false
        parserContacts = listOf(stubContact("Иван PBAP"))
        blocking.set(false)
        exchangeLatch = CountDownLatch(1)
        attemptStarted = CountDownLatch(1)
        exchangeArmed = CountDownLatch(1)
    }

    protected fun notAPhone(address: String): BluetoothDevice = device(address).also { dev ->
        every { dev.bluetoothClass } returns mockk {
            every { majorDeviceClass } returns BluetoothClass.Device.Major.AUDIO_VIDEO
        }
    }

    protected fun aclSource(adapter: BluetoothAdapter): PbapContactsSource {
        // Like newSource but the connectedAddresses seam keeps its production default,
        // which reads the receiver-maintained connected set.
        val created = PbapContactsSource(context, UnconfinedTestDispatcher())
        created.adapterProvider = { adapter }
        created.socketFactory = { dev, uuid ->
            attemptedUuids += uuid
            attemptedDevices += dev.address
            attemptStarted.countDown()
            socketFor(dev.address).mock
        }
        created.obexClientFactory = {
            mockk {
                every { this@mockk.accessRefused } returns this@PbapContactsSourceFixture.accessRefused
                every { fetchPhonebook(any(), any()) } answers { obexResult }
            }
        }
        created.vCardParser = { parserContacts }
        created.nowMs = { now }
        return created
    }

    protected fun broadcastAcl(action: String, dev: BluetoothDevice) {
        context.sendBroadcast(
            Intent(action).putExtra(BluetoothDevice.EXTRA_DEVICE, dev),
        )
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    protected fun ContactsLayerOutcome.names() = (this as ContactsLayerOutcome.Loaded).contacts.map { it.name }

    protected val phoneA = "AA:00:00:00:00:01"
    protected val phoneB = "AA:00:00:00:00:02"

    /** A source fed by ACL broadcasts that already holds phone A's phonebook. */
    protected fun keptFromPhoneA(vararg alsoBonded: String): PbapContactsSource {
        val bonded = (listOf(phoneA) + alsoBonded).map { device(it) }.toTypedArray()
        val acl = aclSource(adapterOf(enabled = true, *bonded))
        broadcastAcl(BluetoothDevice.ACTION_ACL_CONNECTED, device(phoneA))
        assertEquals(listOf("Иван PBAP"), runBlocking { acl.contacts() }.map { it.name })
        return acl
    }

    protected fun PbapContactsSource.names() = runBlocking { contacts() }.map { it.name }

    protected fun broadcastBond(state: Int, dev: BluetoothDevice) {
        context.sendBroadcast(
            Intent(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                .putExtra(BluetoothDevice.EXTRA_DEVICE, dev)
                .putExtra(BluetoothDevice.EXTRA_BOND_STATE, state),
        )
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    /** Runs [duringExchange] while the phonebook of phone A is being pulled. */
    protected fun loadingFromPhoneA(duringExchange: () -> Unit): PbapContactsSource {
        val acl = aclSource(adapterOf(enabled = true, device(phoneA)))
        acl.obexClientFactory = {
            mockk {
                every { this@mockk.accessRefused } returns false
                every { fetchPhonebook(any(), any()) } answers {
                    duringExchange()
                    obexResult
                }
            }
        }
        return acl
    }

    protected fun awaitFetchBlocked() {
        assertTrue("pbap attempt started", attemptStarted.await(5, TimeUnit.SECONDS))
        assertTrue("blocking exchange latch armed", exchangeArmed.await(5, TimeUnit.SECONDS))
    }
}
