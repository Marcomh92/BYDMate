package com.bydmate.app.bench

import android.util.Log
import com.bydmate.app.assistant.core.InitiativeTraceEvent
import com.bydmate.app.assistant.core.InitiativeTraceKind
import com.bydmate.app.assistant.initiative.Initiative

/**
 * Content-free state dump of the bench mode (W-01): link status, holds, pending queue and the
 * last initiative decisions, logged as `BENCH dump...` lines.
 *
 * Only identifiers, kinds, priorities, reasons and timings are printed; never an initiative's
 * text, trigger text, sender, destination or any other phone content.
 */
internal object BenchDump {
    private const val MAX_DECISIONS = 20

    fun log(entry: BenchEntryPoint) {
        val tag = BenchControlReceiver.TAG
        val link = entry.linkClient().state.value
        val pairing = entry.linkPairingManager().state.value
        val tcp = entry.linkDebugOptions().isTcpActive()
        val portNavPrompt = runCatching { entry.audioActivityPort().isNavigationPromptPlaying() }.getOrDefault(false)
        Log.i(
            tag,
            "BENCH dump link=${describeLink(link)} pairing=${describePairing(pairing)} tcp=$tcp " +
                "navPrompt=${BenchCar.isNavigationPromptPlaying()} portNavPrompt=$portNavPrompt " +
                "car=${BenchCar.snapshotDescription()}",
        )
        val queue = entry.initiativeEngine().pendingSnapshot()
        Log.i(tag, "BENCH dump_queue count=${queue.size}")
        queue.forEach { item -> logQueueItem(tag, item) }
        val events = entry.initiativeEngine().trace.initiatives.takeLast(MAX_DECISIONS)
        Log.i(tag, "BENCH dump_holds count=${events.count { it.isHold() }}")
        events.filter { it.isHold() }.forEach { event -> logHold(tag, event) }
        Log.i(tag, "BENCH dump_decisions count=${events.size}")
        events.forEach { event -> logDecision(tag, event) }
    }

    private fun logQueueItem(tag: String, item: Initiative) {
        Log.i(
            tag,
            "BENCH dump_queue_item id=${item.id} kind=${item.kind.wire} priority=${item.priority.name} " +
                "asksQuestion=${item.asksQuestion} capNavigationHold=${item.capNavigationHold} " +
                "expiresAtMs=${item.expiresAtMs ?: NO_DEADLINE}",
        )
    }

    private fun logHold(tag: String, event: InitiativeTraceEvent) {
        Log.i(
            tag,
            "BENCH dump_hold id=${event.id} kind=${event.kind.wire} reason=${event.reason.orEmpty()} " +
                "heldMs=${event.heldMs ?: NO_DEADLINE}",
        )
    }

    private fun logDecision(tag: String, event: InitiativeTraceEvent) {
        Log.i(
            tag,
            "BENCH dump_decision id=${event.id} kind=${event.kind.wire} reason=${event.reason.orEmpty()} " +
                "heldMs=${event.heldMs ?: NO_DEADLINE}",
        )
    }

    private fun InitiativeTraceEvent.isHold(): Boolean = kind == InitiativeTraceKind.HELD || heldMs != null

    private const val NO_DEADLINE = "-"
}
