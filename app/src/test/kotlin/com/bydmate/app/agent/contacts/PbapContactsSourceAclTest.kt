package com.bydmate.app.agent.contacts

import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config


/** U4/M4 and C-3: the ACL and bond receivers and the phonebook kept across them. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class PbapContactsSourceAclTest : PbapContactsSourceFixture() {
    @Test fun `after an acl connect only that phone is asked`() {
        val acl = aclSource(adapterOf(enabled = true, device(phoneA), device(phoneB)))

        // Lowercase on the wire: the receiver normalizes before storing.
        broadcastAcl(BluetoothDevice.ACTION_ACL_CONNECTED, device(phoneB.lowercase()))

        assertEquals(listOf("Иван PBAP"), acl.names())
        assertEquals(listOf(phoneB), attemptedDevices.toList())
    }

    @Test fun `a disconnected phone is no longer asked while another one is connected`() {
        val acl = aclSource(adapterOf(enabled = true, device(phoneA), device(phoneB)))
        broadcastAcl(BluetoothDevice.ACTION_ACL_CONNECTED, device(phoneA))
        broadcastAcl(BluetoothDevice.ACTION_ACL_CONNECTED, device(phoneB))
        broadcastAcl(BluetoothDevice.ACTION_ACL_DISCONNECTED, device(phoneA))
        obexResult = null

        acl.names()

        assertEquals(setOf(phoneB), attemptedDevices.toSet())
    }

    @Test fun `with nothing kept a disconnect is reported only when no phone is left`() {
        val acl = aclSource(adapterOf(enabled = true, device(phoneA), device(phoneB)))
        var disconnects = 0
        acl.onAclDisconnected = { disconnects++ }
        broadcastAcl(BluetoothDevice.ACTION_ACL_CONNECTED, device(phoneA))
        broadcastAcl(BluetoothDevice.ACTION_ACL_CONNECTED, device(phoneB))

        broadcastAcl(BluetoothDevice.ACTION_ACL_DISCONNECTED, device(phoneB))
        assertEquals(0, disconnects)

        broadcastAcl(BluetoothDevice.ACTION_ACL_DISCONNECTED, device(phoneA))
        assertEquals(1, disconnects)
    }

    @Test fun `expired phonebook is kept when its refresh fails and replaced by a later one`() {
        source = newSource(adapterOf(enabled = true, device("AA:00:00:00:00:01")))
        runBlocking { assertEquals(listOf("Иван PBAP"), source.contacts().map { it.name }) }

        now += PbapContactsSource.CACHE_TTL_MS + 1
        obexResult = null
        runBlocking {
            assertEquals(listOf("Иван PBAP"), source.contacts().map { it.name })
            assertEquals(listOf("Иван PBAP"), source.contacts().map { it.name })
            assertEquals("a kept, expired phonebook is not fresh", false, source.hasFreshCache())

            obexResult = byteArrayOf(1, 2, 3)
            parserContacts = listOf(stubContact("Пётр Новый"))
            source.contacts()
            assertEquals(listOf("Пётр Новый"), source.contacts().map { it.name })
        }
    }

    // -- C-3: the kept phonebook --

    @Test fun `phonebook is not served while its phone is disconnected and returns with it`() {
        val acl = keptFromPhoneA()
        var disconnects = 0
        acl.onAclDisconnected = { disconnects++ }
        obexResult = null

        broadcastAcl(BluetoothDevice.ACTION_ACL_DISCONNECTED, device(phoneA))

        assertEquals(1, disconnects)
        assertEquals(false, acl.hasFreshCache())
        assertEquals(emptyList<String>(), acl.names())

        broadcastAcl(BluetoothDevice.ACTION_ACL_CONNECTED, device(phoneA))

        assertEquals(listOf("Иван PBAP"), acl.names())
    }

    @Test fun `a second phone connecting leaves the first phone's phonebook in place`() {
        val acl = keptFromPhoneA(phoneB)
        val attempts = attemptedDevices.size
        obexResult = null

        broadcastAcl(BluetoothDevice.ACTION_ACL_CONNECTED, device(phoneB))

        assertEquals(listOf("Иван PBAP"), acl.names())
        assertEquals("nothing is read again", attempts, attemptedDevices.size)
    }

    @Test fun `a phone connecting after the first one left drops its phonebook`() {
        val acl = keptFromPhoneA(phoneB)
        obexResult = null

        broadcastAcl(BluetoothDevice.ACTION_ACL_DISCONNECTED, device(phoneA))
        broadcastAcl(BluetoothDevice.ACTION_ACL_CONNECTED, device(phoneB))

        assertEquals(emptyList<String>(), acl.names())
        assertEquals("the newcomer is the one asked", phoneB, attemptedDevices.last())
    }

    @Test fun `another phone disconnecting leaves the kept phonebook alone`() {
        val acl = keptFromPhoneA(phoneB)
        var disconnects = 0
        acl.onAclDisconnected = { disconnects++ }
        val attempts = attemptedUuids.size

        broadcastAcl(BluetoothDevice.ACTION_ACL_DISCONNECTED, device(phoneB))

        assertEquals(0, disconnects)
        assertEquals(listOf("Иван PBAP"), acl.names())
        assertEquals(attempts, attemptedUuids.size)
    }

    @Test fun `removing the bond of the phone drops its phonebook`() {
        val acl = keptFromPhoneA()
        obexResult = null
        broadcastBond(BluetoothDevice.BOND_BONDING, device(phoneA))
        broadcastBond(BluetoothDevice.BOND_NONE, device(phoneB))
        assertEquals("only the removal of its own bond counts", listOf("Иван PBAP"), acl.names())

        broadcastBond(BluetoothDevice.BOND_NONE, device(phoneA))

        assertEquals(emptyList<String>(), acl.names())
    }

    // The refusal is an IOException, so it must get past the handling of ordinary I/O failures.
    @Test fun `a phone that refuses contacts access loses its kept phonebook`() {
        val acl = keptFromPhoneA()
        obexResult = null
        accessRefused = true
        now += PbapContactsSource.CACHE_TTL_MS + 1

        acl.names() // starts the refresh that is refused

        assertEquals(emptyList<String>(), acl.names())
    }

    @Test fun `bluetooth events of a device that is not a phone change nothing`() {
        val acl = keptFromPhoneA()
        var events = 0
        acl.onAclConnected = { events++ }
        acl.onAclDisconnected = { events++ }
        val speaker = device(phoneB).also { dev ->
            every { dev.bluetoothClass } returns mockk {
                every { majorDeviceClass } returns BluetoothClass.Device.Major.AUDIO_VIDEO
            }
        }
        val attempts = attemptedUuids.size

        broadcastAcl(BluetoothDevice.ACTION_ACL_CONNECTED, speaker)
        broadcastAcl(BluetoothDevice.ACTION_ACL_DISCONNECTED, speaker)

        assertEquals(0, events)
        assertEquals(true, acl.hasFreshCache())
        assertEquals(listOf("Иван PBAP"), acl.names())
        assertEquals(attempts, attemptedUuids.size)
    }

    @Test fun `the connect event of the phone being loaded leaves the load running`() {
        val acl = loadingFromPhoneA { broadcastAcl(BluetoothDevice.ACTION_ACL_CONNECTED, device(phoneA)) }

        assertEquals(listOf("Иван PBAP"), acl.names())
        assertEquals(listOf("Иван PBAP"), acl.names())
        assertEquals("the result was cached", 1, attemptedUuids.size)
    }

    @Test fun `disconnecting the phone being loaded discards the load`() {
        var disconnect = true
        val acl = loadingFromPhoneA {
            if (disconnect) broadcastAcl(BluetoothDevice.ACTION_ACL_DISCONNECTED, device(phoneA))
        }
        runBlocking { acl.load() }
        disconnect = false
        obexResult = null

        assertEquals("nothing of the cancelled load was kept", emptyList<String>(), acl.names())
    }

    @Test fun `connected addresses are normalized before preference and cache matching`() {
        connectedNow = setOf("  aa:00:00:00:00:02 ")
        source = newSource(
            adapterOf(
                enabled = true,
                device("AA:00:00:00:00:01"),
                device("AA:00:00:00:00:02"),
            ),
        )
        runBlocking {
            source.contacts()
            assertEquals("lowercase connected address still preferred", "AA:00:00:00:00:02", attemptedDevices.first())
            val calls = attemptedDevices.size
            source.contacts()
            assertEquals("normalized cache address still matches inside the ttl", calls, attemptedDevices.size)
        }
    }

    @Test fun `connected but unbonded address is resolved through the adapter and attempted`() {
        connectedNow = setOf("AA:00:00:00:00:09")
        source = newSource(adapterOf(enabled = true, device("AA:00:00:00:00:01")))
        obexResult = null
        runBlocking { source.contacts() }
        assertEquals("AA:00:00:00:00:09", attemptedDevices.first())
    }
}
