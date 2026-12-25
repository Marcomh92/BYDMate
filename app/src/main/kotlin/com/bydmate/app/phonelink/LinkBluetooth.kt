package com.bydmate.app.phonelink

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import com.bydmate.app.data.automation.PairedBluetoothDevice
import com.bydmate.app.data.automation.pairedBluetoothDevices
import com.bydmate.app.phonelink.protocol.ContractNames
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** One open byte-stream connection to the phone: RFCOMM (LP.2 T1) or debug TCP (LP.2 T2). */
interface LinkTransportConnection {
    /** Incoming byte stream; the reader owns it. */
    val input: InputStream

    /** Outgoing byte stream; the writer owns it. */
    val output: OutputStream

    /** Closes the socket; safe to call from another thread and more than once. */
    fun close()
}

/** The Bluetooth facts the connection manager needs; an interface so tests can substitute it. */
interface LinkBluetooth {
    /** Whether an adapter exists and is enabled. */
    fun isEnabled(): Boolean

    /** Bonded devices; pairing picks only from these (plan section 4.3.2). */
    fun bondedDevices(): List<PairedBluetoothDevice>

    /**
     * Whether the phone at [address] is probably connected to the head unit.
     *
     * Returns true when known connected (an ACL connect was seen, or a car-side audio profile is
     * connected), false when known disconnected (Bluetooth off, or an ACL disconnect was seen),
     * and null when it can't tell. The value is only a hint: null stays unknown, so the manager
     * keeps its retry schedule until Bluetooth reports the phone gone (LNK-1).
     */
    fun connectedHint(address: String): Boolean?

    /**
     * Opens an RFCOMM connection to the bonded phone at [address]; blocks until connected or failed.
     *
     * Cancels discovery first (LP.2) and uses the secure RFCOMM socket with
     * [ContractNames.RFCOMM_SERVICE_UUID].
     */
    @Throws(IOException::class)
    fun openRfcomm(address: String): LinkTransportConnection

    /** Registers for the ACL connect/disconnect broadcasts; close the result to unregister. */
    fun registerAclObserver(onConnected: (String) -> Unit, onDisconnected: (String) -> Unit): AutoCloseable

    /** Cancels any Bluetooth discovery before connecting (LP.2). */
    fun cancelDiscovery()
}

/** Debug-only TCP transport of LP.2 T2: `127.0.0.1:47820`, reached through `adb forward`. */
object TcpLinkTransport {
    /** Debug TCP endpoint of the phone (LP.2 T2). */
    const val HOST = "127.0.0.1"

    /** Debug TCP port of the phone (LP.2 T2). */
    const val PORT = 47820

    /** Connects to the phone's debug TCP listener; blocks until connected or failed. */
    @Throws(IOException::class)
    fun connect(): LinkTransportConnection = SocketTransportConnection(connectSocket())

    private fun connectSocket(): java.net.Socket {
        val socket = java.net.Socket()
        try {
            socket.connect(java.net.InetSocketAddress(HOST, PORT), CONNECT_TIMEOUT_MS)
        } catch (e: IOException) {
            runCatching { socket.close() }
            throw e
        }
        return socket
    }

    private const val CONNECT_TIMEOUT_MS = 5_000
}

/**
 * The real Bluetooth implementation over the default adapter.
 *
 * Uses only [LinkBluetooth]'s surface; `cancelDiscovery` needs the install-time `BLUETOOTH_ADMIN`
 * permission that P9-U3 adds to the manifest.
 */
@Suppress("TooManyFunctions") // the real LinkBluetooth surface: scan, connect, ACL observer and profile probes
class AndroidLinkBluetooth(private val context: Context) : LinkBluetooth {

    @Volatile
    private var connectedAddresses: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private fun adapter(): BluetoothAdapter? = BluetoothAdapter.getDefaultAdapter()

    override fun isEnabled(): Boolean = runCatching { adapter()?.isEnabled == true }.getOrDefault(false)

    override fun bondedDevices(): List<PairedBluetoothDevice> = pairedBluetoothDevices()

    /**
     * Returns true when an ACL connect was seen or a car-side audio profile is connected, false
     * when Bluetooth is off, and null when it can't tell. Null stays unknown for the manager.
     */
    override fun connectedHint(address: String): Boolean? {
        val adapter = adapter() ?: return false
        if (!adapter.isEnabled) return false
        if (normalize(address) in connectedAddresses) return true
        if (isCarAudioProfileConnected(adapter)) return true
        return null
    }

    /**
     * Checks the car's side of the phone's audio profiles (sink and headset client), not the
     * phone's own HEADSET/A2DP roles, which a head unit never takes (LNK-1). Unknown or
     * unsupported profiles read as not connected, so the hint stays null rather than false.
     */
    @SuppressLint("MissingPermission")
    private fun isCarAudioProfileConnected(adapter: BluetoothAdapter): Boolean =
        isProfileConnected(adapter, PROFILE_A2DP_SINK) || isProfileConnected(adapter, PROFILE_HEADSET_CLIENT)

    @SuppressLint("MissingPermission")
    private fun isProfileConnected(adapter: BluetoothAdapter, profile: Int): Boolean =
        runCatching { adapter.getProfileConnectionState(profile) }
            .getOrDefault(BluetoothProfile.STATE_DISCONNECTED) == BluetoothProfile.STATE_CONNECTED

    @SuppressLint("MissingPermission")
    override fun openRfcomm(address: String): LinkTransportConnection {
        val adapter = adapter() ?: throw IOException("Bluetooth unavailable")
        cancelDiscovery()
        val device = adapter.getRemoteDevice(address)
        val socket = device.createRfcommSocketToServiceRecord(UUID.fromString(ContractNames.RFCOMM_SERVICE_UUID))
        try {
            socket.connect()
        } catch (e: IOException) {
            runCatching { socket.close() }
            throw e
        }
        return RfcommTransportConnection(socket)
    }

    @SuppressLint("MissingPermission") // targetSdk 29: install-time BLUETOOTH_ADMIN covers cancelDiscovery; failures are ignored
    override fun cancelDiscovery() {
        runCatching { adapter()?.cancelDiscovery() }
    }

    override fun registerAclObserver(onConnected: (String) -> Unit, onDisconnected: (String) -> Unit): AutoCloseable {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                handleAclIntent(intent, onConnected, onDisconnected)
            }
        }
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        }
        val registered = runCatching {
            context.registerReceiver(receiver, filter)
        }.isSuccess
        return AutoCloseable {
            if (registered) runCatching { context.unregisterReceiver(receiver) }
        }
    }

    private fun handleAclIntent(intent: Intent?, onConnected: (String) -> Unit, onDisconnected: (String) -> Unit) {
        val action = intent?.action ?: return
        @Suppress("DEPRECATION")
        val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
        val address = device.address?.takeIf { it.isNotBlank() } ?: return
        when (action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> {
                connectedAddresses.add(normalize(address))
                onConnected(address)
            }
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                connectedAddresses.remove(normalize(address))
                onDisconnected(address)
            }
            else -> Log.d(TAG, "ignored ACL action")
        }
    }

    private fun normalize(address: String): String = address.uppercase(Locale.ROOT)

    companion object {
        private const val TAG = "LinkBluetooth"

        // BluetoothProfile.A2DP_SINK (11) and HEADSET_CLIENT (16) are hidden from the public SDK,
        // so the car-side profile ids are spelled out here (same values on API 29 and later).
        private const val PROFILE_A2DP_SINK = 11
        private const val PROFILE_HEADSET_CLIENT = 16
    }
}

/** RFCOMM socket wrapper; closing it unblocks any pending read. */
internal class RfcommTransportConnection(private val socket: BluetoothSocket) : LinkTransportConnection {
    override val input: InputStream = socket.inputStream
    override val output: OutputStream = socket.outputStream

    override fun close() {
        runCatching { socket.close() }
    }
}

/** TCP socket wrapper for the debug transport. */
internal class SocketTransportConnection(private val socket: java.net.Socket) : LinkTransportConnection {
    override val input: InputStream = socket.getInputStream()
    override val output: OutputStream = socket.getOutputStream()

    override fun close() {
        runCatching { socket.close() }
    }
}
