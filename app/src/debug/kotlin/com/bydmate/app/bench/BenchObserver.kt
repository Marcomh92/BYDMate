package com.bydmate.app.bench

import android.util.Log
import com.bydmate.app.assistant.stage.StripSurfaces
import com.bydmate.app.phonelink.LinkPairingState
import com.bydmate.app.phonelink.LinkState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Content-free description of a pairing state, shared by the observer log and the dump. */
internal fun describePairing(state: LinkPairingState): String = when (state) {
    LinkPairingState.Idle -> "Idle"
    is LinkPairingState.Connecting -> "Connecting device=${state.device.name}"
    is LinkPairingState.ShowCode -> "ShowCode code=\"${state.code}\" peer=${state.peerName}"
    LinkPairingState.WaitingForPhone -> "WaitingForPhone"
    is LinkPairingState.Paired -> "Paired phone=${state.phoneName}"
    is LinkPairingState.Failed -> "Failed reason=${state.reason.name}"
}

/** Content-free description of a link state, shared by the observer log and the dump. */
internal fun describeLink(state: LinkState): String = when (state) {
    LinkState.Unpaired -> "Unpaired"
    LinkState.Disconnected -> "Disconnected"
    LinkState.Connecting -> "Connecting"
    is LinkState.Connected -> "Connected phone=${state.phoneName.orEmpty()}"
    is LinkState.Error -> "Error reason=${state.reason.name}"
}

/**
 * Debug-only bench observer: logs every pairing-state, link-state, notification-strip, card and
 * listening change as a `BENCH ...` logcat line so the lab script can assert on them without reading message text.
 *
 * Started lazily by the first bench command and lives for the process; it holds no content (the
 * strip line carries only the strip kind and its model-facing ref, never the sender or text).
 */
internal object BenchObserver {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var started = false

    fun start(entry: BenchEntryPoint) {
        synchronized(this) {
            if (started) return
            started = true
        }
        val tag = BenchControlReceiver.TAG
        scope.launch {
            entry.linkPairingManager().state.collect { state ->
                Log.i(tag, "BENCH pair_state ${describePairing(state)}")
            }
        }
        scope.launch {
            entry.linkClient().state.collect { state ->
                Log.i(tag, "BENCH link_state ${describeLink(state)}")
            }
        }
        scope.launch {
            var last = ""
            while (isActive) {
                val strip = StripSurfaces.visibleStrip()
                val current = strip?.let { "${it.kind.wire} ref=${it.ref.orEmpty()}" } ?: ""
                if (current != last) {
                    last = current
                    if (strip == null) {
                        Log.i(tag, "BENCH strip hidden")
                    } else {
                        Log.i(tag, "BENCH strip shown kind=${strip.kind.wire} ref=${strip.ref.orEmpty()}")
                    }
                }
                delay(STRIP_POLL_MS)
            }
        }
        scope.launch { logCards(entry, tag) }
        scope.launch {
            entry.voiceController().listening.collect { isOpen -> Log.i(tag, "BENCH listening open=$isOpen") }
        }
    }

    private suspend fun logCards(entry: BenchEntryPoint, tag: String) {
        var last: String? = null
        while (true) {
            val current = entry.stage().visibleCard()?.let { "${it.kind.wire} ref=${it.ref?.value.orEmpty()} id=${it.id}" }
            if (current != last) {
                last = current
                Log.i(tag, if (current == null) "BENCH card hidden" else "BENCH card shown kind=$current")
            }
            delay(STRIP_POLL_MS)
        }
    }

    private const val STRIP_POLL_MS = 200L
}
