package com.bydmate.app.ui.debug

import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import kotlinx.coroutines.delay

/**
 * Check 14: reads the four Bluetooth profiles the car link depends on (LNK-1) and records
 * connection events with their transport.
 *
 * Profiles 1 (HEADSET), 2 (A2DP), 11 (A2DP_SINK) and 16 (HEADSET_CLIENT) are the ones the car side
 * uses; `LinkBluetooth.connectedHint` asks 11 and 16, while 1 and 2 are the phone side. 11 and 16
 * are hidden constants, so they are literals here (same as `AndroidLinkBluetooth`).
 */
@Suppress("TooManyFunctions") // debug probe: snapshot, event watch and per-action description helpers
internal class HeadUnitSpikeBluetoothProbe(private val context: Context) {

    @Volatile
    private var startElapsedMs: Long = 0L

    /** Reads the adapter, the bonded device types and the four profile states. */
    @SuppressLint("MissingPermission")
    fun snapshot(): SpikeBluetoothSnapshot {
        val adapter = runCatching { BluetoothAdapter.getDefaultAdapter() }.getOrNull()
            ?: return SpikeBluetoothSnapshot()
        val enabled = runCatching { adapter.isEnabled }.getOrDefault(false)
        val bonded = runCatching { adapter.bondedDevices.orEmpty() }.getOrDefault(emptySet())
        return SpikeBluetoothSnapshot(
            adapterAvailable = true,
            enabled = enabled,
            bondedCount = bonded.size,
            deviceTypes = bonded.map { runCatching { it.type }.getOrDefault(BluetoothDevice.DEVICE_TYPE_UNKNOWN) }
                .sorted(),
            headset = profileState(adapter, BluetoothProfile.HEADSET),
            a2dp = profileState(adapter, BluetoothProfile.A2DP),
            a2dpSink = profileState(adapter, PROFILE_A2DP_SINK),
            headsetClient = profileState(adapter, PROFILE_HEADSET_CLIENT),
        )
    }

    /**
     * The verdict for one profile snapshot: pass when at least one LNK-1 profile reports
     * connected, fail when a phone is bonded but none does, couldn't measure without an adapter,
     * Bluetooth or a bonded phone.
     */
    fun evaluateProfiles(snapshot: SpikeBluetoothSnapshot): SpikeProbeReport {
        val verdict = when {
            !snapshot.adapterAvailable -> SpikeVerdict.CANNOT_MEASURE
            !snapshot.enabled -> SpikeVerdict.CANNOT_MEASURE
            snapshot.bondedCount == 0 -> SpikeVerdict.CANNOT_MEASURE
            snapshot.anyConnected -> SpikeVerdict.PASS
            else -> SpikeVerdict.FAIL
        }
        return SpikeProbeReport(evaluateProfilesValue(snapshot), verdict)
    }

    /** Human-readable value for [evaluateProfiles], including the car-side hint the profile 11/16 pair implies. */
    fun evaluateProfilesValue(snapshot: SpikeBluetoothSnapshot): String {
        val carHint = snapshot.a2dpSink == PROFILE_STATE_CONNECTED || snapshot.headsetClient == PROFILE_STATE_CONNECTED
        return "${snapshot.describe()} connectedHintCarSide=$carHint"
    }

    /**
     * Listens to adapter, ACL and profile connection broadcasts for [durationMs], calling
     * [onEvent] for every event. Returns the recorded content-free event lines (transport, device
     * type and states only — no device name or address). Events are delivered on a dedicated
     * background looper thread, so an [onEvent] that persists to the spike store stays off the
     * main thread (W-25: H2).
     */
    suspend fun watchEvents(durationMs: Long, onEvent: (String) -> Unit): List<String> {
        val events = ArrayList<String>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val line = describe(intent, SystemClock.elapsedRealtime() - startElapsedMs) ?: return
                synchronized(events) { if (events.size < MAX_EVENTS) events += line }
                onEvent(line)
            }
        }
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
        }
        val thread = HandlerThread("spike-bt-watch").also { it.start() }
        val registered = runCatching {
            context.registerReceiver(receiver, filter, null, Handler(thread.looper))
        }.isSuccess
        if (!registered) {
            thread.quitSafely()
            return emptyList()
        }
        try {
            startElapsedMs = SystemClock.elapsedRealtime()
            delay(durationMs)
        } finally {
            runCatching { context.unregisterReceiver(receiver) }
            thread.quitSafely()
        }
        return synchronized(events) { events.toList() }
    }

    /** Verdict for an event watch: pass when at least one event arrived, couldn't measure when none did. */
    fun evaluateEvents(events: List<String>): SpikeProbeReport {
        val value = "events=${events.size} [${events.joinToString(" ; ")}]"
        val verdict = if (events.isEmpty()) SpikeVerdict.CANNOT_MEASURE else SpikeVerdict.PASS
        return SpikeProbeReport(value, verdict)
    }

    @SuppressLint("MissingPermission") // debug probe: guarded by the debug UI; profile state failures are ignored
    private fun profileState(adapter: BluetoothAdapter, profile: Int): Int =
        runCatching { adapter.getProfileConnectionState(profile) }.getOrDefault(-1)

    @SuppressLint("MissingPermission") // debug probe: guarded by the debug UI; the device type read is wrapped in runCatching
    private fun describe(intent: Intent?, elapsedMs: Long): String? {
        val event = intent ?: return null
        val action = event.action ?: return null
        val device = runCatching { event.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) }.getOrNull()
        val transport = runCatching { event.getIntExtra(BluetoothDevice.EXTRA_TRANSPORT, -1) }.getOrDefault(-1)
        val type = device?.let { runCatching { it.type }.getOrNull() }
        return "${elapsedMs}ms ${describeKind(action)} transport=${transportName(transport)} " +
            "deviceType=${type?.let(::deviceTypeName) ?: "?"} ${describeDetail(event, action)}"
    }

    /** Wire name of a Bluetooth broadcast [action]; unknown actions keep their raw name. */
    private fun describeKind(action: String): String = when (action) {
        BluetoothDevice.ACTION_ACL_CONNECTED -> "acl-connected"
        BluetoothDevice.ACTION_ACL_DISCONNECTED -> "acl-disconnected"
        BluetoothAdapter.ACTION_STATE_CHANGED -> "adapter-state"
        BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED -> "connection-state"
        BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED -> "headset-profile(1)"
        BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> "a2dp-profile(2)"
        else -> action
    }

    private fun describeDetail(event: Intent, action: String): String = when (action) {
        BluetoothAdapter.ACTION_STATE_CHANGED -> {
            val state = event.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)
            val previous = event.getIntExtra(BluetoothAdapter.EXTRA_PREVIOUS_STATE, -1)
            "state=${adapterStateName(state)} prev=${adapterStateName(previous)}"
        }
        BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED -> {
            val state = event.getIntExtra(BluetoothAdapter.EXTRA_CONNECTION_STATE, -1)
            val previous = event.getIntExtra(BluetoothAdapter.EXTRA_PREVIOUS_CONNECTION_STATE, -1)
            "state=${profileStateName(state)} prev=${profileStateName(previous)}"
        }
        BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED,
        BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED,
        -> {
            val state = event.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
            val previous = event.getIntExtra(BluetoothProfile.EXTRA_PREVIOUS_STATE, -1)
            "state=${profileStateName(state)} prev=${profileStateName(previous)}"
        }
        else -> "acl"
    }

    private fun transportName(transport: Int): String = when (transport) {
        BluetoothDevice.TRANSPORT_AUTO -> "AUTO(0)"
        BluetoothDevice.TRANSPORT_BREDR -> "BREDR(1)"
        BluetoothDevice.TRANSPORT_LE -> "LE(2)"
        else -> "?(?)"
    }

    private fun adapterStateName(state: Int): String = when (state) {
        BluetoothAdapter.STATE_OFF -> "OFF(10)"
        BluetoothAdapter.STATE_TURNING_ON -> "TURNING_ON(11)"
        BluetoothAdapter.STATE_ON -> "ON(12)"
        BluetoothAdapter.STATE_TURNING_OFF -> "TURNING_OFF(13)"
        else -> "STATE($state)"
    }

    private companion object {
        // BluetoothProfile.A2DP_SINK / HEADSET_CLIENT are hidden constants: literals as in LinkBluetooth.
        const val PROFILE_A2DP_SINK = 11
        const val PROFILE_HEADSET_CLIENT = 16
        const val MAX_EVENTS = 30
    }
}
