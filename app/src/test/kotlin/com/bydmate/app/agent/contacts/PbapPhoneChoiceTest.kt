package com.bydmate.app.agent.contacts

import android.bluetooth.BluetoothDevice
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Which phone's phonebook is read. A phone paired with the link and still bonded is the only one
 * ever asked; without a pairing it is the single connected phone, or the one that connected first
 * in this session, and never a second one after a failure.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class PbapPhoneChoiceTest : PbapContactsSourceFixture() {

    private fun connect(address: String) = broadcastAcl(BluetoothDevice.ACTION_ACL_CONNECTED, device(address))

    private fun disconnect(address: String) = broadcastAcl(BluetoothDevice.ACTION_ACL_DISCONNECTED, device(address))

    private fun failSocketsOf(source: PbapContactsSource, address: String) {
        val open = source.socketFactory
        source.socketFactory = { device, uuid ->
            if (device.address == address) {
                attemptedDevices += device.address
                throw IOException("refused")
            }
            open(device, uuid)
        }
    }

    private fun load(source: PbapContactsSource) = runBlocking { source.load() }

    // Phone A is the driver's, already connected before the app started: no connect event for it.
    @Test fun `a passenger connecting later never takes the place of the paired phone`() {
        source = aclSource(adapterOf(enabled = true, device(phoneA), device(phoneB)))
        source.pairedAddress = { phoneA.lowercase() }
        connect(phoneB)

        assertEquals(listOf("Иван PBAP"), source.names())
        assertEquals(listOf(phoneA), attemptedDevices.distinct())
    }

    @Test fun `another phone's connect and disconnect keep the paired phone's phonebook`() {
        source = aclSource(adapterOf(enabled = true, device(phoneA), device(phoneB)))
        source.pairedAddress = { phoneA }
        connect(phoneA)
        source.names()
        val attempts = attemptedDevices.size
        parserContacts = listOf(stubContact("Passenger"))

        connect(phoneB)
        assertEquals(listOf("Иван PBAP"), source.names())
        disconnect(phoneB)

        assertEquals(listOf("Иван PBAP"), source.names())
        assertEquals("nothing was read again", attempts, attemptedDevices.size)
    }

    @Test fun `a failing paired phone never yields a connected passenger's phonebook`() {
        source = aclSource(adapterOf(enabled = true, device(phoneA), device(phoneB)))
        source.pairedAddress = { phoneA }
        failSocketsOf(source, phoneA)
        connect(phoneB)

        val outcome = load(source)

        assertTrue("$outcome", (outcome as ContactsLayerOutcome.Failed).error is PhonebookUnavailable)
        assertEquals(listOf(phoneA), attemptedDevices.distinct())
    }

    @Test fun `a pairing whose phone is no longer bonded leaves the connected phone to be asked`() {
        source = aclSource(adapterOf(enabled = true, device(phoneB)))
        source.pairedAddress = { phoneA }
        connect(phoneB)

        assertEquals(listOf("Иван PBAP"), source.names())
        assertEquals(listOf(phoneB), attemptedDevices.distinct())
    }

    // B connects first although A sorts before it.
    @Test fun `without a pairing only the phone that connected first is asked`() {
        source = aclSource(adapterOf(enabled = true, device(phoneA), device(phoneB)))
        connect(phoneB)
        connect(phoneA)

        source.names()

        assertEquals(listOf(phoneB), attemptedDevices.distinct())
    }

    @Test fun `without a pairing a failing first phone is not replaced by the second`() {
        source = aclSource(adapterOf(enabled = true, device(phoneA), device(phoneB)))
        failSocketsOf(source, phoneB)
        connect(phoneB)
        connect(phoneA)

        val outcome = load(source)

        assertTrue("$outcome", outcome is ContactsLayerOutcome.Failed)
        assertEquals(listOf(phoneB), attemptedDevices.distinct())
    }

    @Test fun `once the first phone leaves the one still connected is asked`() {
        source = aclSource(adapterOf(enabled = true, device(phoneA), device(phoneB)))
        connect(phoneB)
        connect(phoneA)
        disconnect(phoneB)

        source.names()

        assertEquals(listOf(phoneA), attemptedDevices.distinct())
    }
}
