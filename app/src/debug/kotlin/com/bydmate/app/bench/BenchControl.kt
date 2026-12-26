package com.bydmate.app.bench

import android.content.Intent
import android.util.Log
import com.bydmate.app.assistant.signals.AndroidCallStatePort
import com.bydmate.app.data.automation.PairedBluetoothDevice
import com.bydmate.app.phonelink.PhoneCallState
import com.bydmate.app.phonelink.PhoneCallStateEvent
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Executes one bench command (W-01) against the app's real production singletons and logs the
 * outcome as `BENCH ...` lines tagged [BenchControlReceiver.TAG].
 *
 * Commands (`--es cmd <name>`):
 * - `bench-arm` / `bench-disarm` (handled by [BenchControlReceiver] itself): switch the scripted
 *   voice, recognizer and navigation seam on or off for the next app start ([BenchMode]).
 * - `signals` with any of `power` (0 off, 1 on, 2 drive), `gear` (1 P, 2 R, 3 N, 4 D),
 *   `speed` (km/h), `soc` (%), `belt` (0 unbuckled, 1 buckled), `lat`, `lon`, `acc` (metres),
 *   `nav` (0/1), `maneuver`, `navDist` (m), `dest`, `eta` (s), `navTotal` (m),
 *   `navPromptMs` (navigation prompt playing for that long through the production audio
 *   activity seam, `0` stops it), `gapMs` (advance the bench elapsed clock by that much,
 *   simulating deep sleep). Every call emits a snapshot at once and keeps a one-second ticker
 *   running.
 * - `tcp-on` / `tcp-off`: the debug TCP transport of the phone link.
 * - `pair-list`: bonded Bluetooth devices plus the synthetic TCP pairing target.
 * - `pair-start`: start pairing over the current transport; optional `address`, `name`.
 * - `pair-confirm`, `pair-cancel`, `pair-reset`: answer the pairing prompt.
 * - `reconnect`: ask the connection manager to drop and redial.
 * - `unpair`: forget the pairing.
 * - `dump`: content-free state dump (link status, holds, queue, last initiative decisions).
 * - `messages-off` / `messages-on`: both assistant message switches ("Use the phone for messages"
 *   and "Messages"), for the off-means-off scenario (D-1).
 * - `say` with `text`: the line the scripted recognizer returns next.
 * - `ptt`: the driver's push-to-talk button.
 * - `llm-on`: route the assistant's model requests to the scripted model in this process ([BenchLlm]).
 * - `llm-reply` with `text`, or `tool` and `args` (JSON), and optional `delayMs`: its next answer.
 * - `llm-watch` with `words` (separated by `|`): name these words when a model request contains them.
 * - `call` with `state` (`ringing`, `offhook`, `idle`, `other`): a simulated phone call push and
 *   the matching call-state port update, so call checks run on the bench without a phone.
 * - `reset`: clear the fake car, queued recognizer lines and model answers, the simulated call and the navigation hub.
 */
internal class BenchControl(private val entry: BenchEntryPoint) {
    fun execute(command: String, intent: Intent) {
        BenchObserver.start(entry)
        when (command) {
            CMD_SIGNALS -> BenchCar.onSignals(intent, entry.carSignalsFeed())
            CMD_TCP_ON -> setTcp(true)
            CMD_TCP_OFF -> setTcp(false)
            CMD_PAIR_LIST -> pairList()
            CMD_PAIR_START -> pairStart(intent)
            CMD_PAIR_CONFIRM -> confirmPairing()
            CMD_PAIR_CANCEL -> cancelPairing()
            CMD_PAIR_RESET -> resetPairing()
            CMD_RECONNECT -> reconnect()
            CMD_UNPAIR -> unpair()
            CMD_DUMP -> BenchDump.log(entry)
            CMD_MESSAGES_OFF -> setMessages(false)
            CMD_MESSAGES_ON -> setMessages(true)
            CMD_SAY -> say(intent)
            CMD_PTT -> pushToTalk()
            CMD_LLM_ON -> scope.launch { BenchLlm.enable(entry.settingsRepository()) }
            CMD_LLM_REPLY -> llmReply(intent)
            CMD_LLM_WATCH -> BenchLlm.watch(intent.getStringExtra(EXTRA_WORDS).orEmpty().split('|').filter { it.isNotBlank() })
            CMD_CALL -> call(intent)
            CMD_RESET -> reset()
            else -> Log.w(TAG, "BENCH error unknown-command=${command.ifEmpty { NO_COMMAND }}")
        }
    }

    private fun setTcp(enabled: Boolean) {
        entry.linkDebugOptions().setUseTcp(enabled)
        Log.i(TAG, "BENCH tcp active=${entry.linkDebugOptions().isTcpActive()}")
    }

    private fun pairList() {
        val bluetooth = entry.linkBluetooth()
        val bonded = runCatching { bluetooth.bondedDevices() }.getOrDefault(emptyList())
        val adapterEnabled = runCatching { bluetooth.isEnabled() }.getOrDefault(false)
        val tcp = entry.linkDebugOptions().isTcpActive()
        val pairState = describePairing(entry.linkPairingManager().state.value)
        Log.i(
            TAG,
            "BENCH pair_list tcp=$tcp adapterEnabled=$adapterEnabled bonded=${bonded.size} pair_state=$pairState",
        )
        bonded.forEach { device -> Log.i(TAG, "BENCH pair_list_item name=${device.name} address=${device.address}") }
        if (tcp) Log.i(TAG, "BENCH pair_list_item name=$DEFAULT_TCP_NAME address=$DEFAULT_TCP_ADDRESS transport=tcp")
    }

    private fun pairStart(intent: Intent) {
        val tcp = entry.linkDebugOptions().isTcpActive()
        val address = intent.getStringExtra(EXTRA_ADDRESS)?.takeIf { it.isNotBlank() } ?: DEFAULT_TCP_ADDRESS
        val name = intent.getStringExtra(EXTRA_NAME)?.takeIf { it.isNotBlank() } ?: DEFAULT_TCP_NAME
        entry.linkPairingManager().start(PairedBluetoothDevice(name, address))
        Log.i(TAG, "BENCH pair_start name=$name address=$address tcp=$tcp")
    }

    private fun confirmPairing() {
        entry.linkPairingManager().confirm()
        Log.i(TAG, "BENCH pair_confirm sent state=${describePairing(entry.linkPairingManager().state.value)}")
    }

    private fun cancelPairing() {
        entry.linkPairingManager().cancel()
        Log.i(TAG, "BENCH pair_cancel sent state=${describePairing(entry.linkPairingManager().state.value)}")
    }

    private fun resetPairing() {
        entry.linkPairingManager().reset()
        Log.i(TAG, "BENCH pair_reset sent state=${describePairing(entry.linkPairingManager().state.value)}")
    }

    private fun reconnect() {
        entry.linkConnectionManager().requestReconnect()
        Log.i(TAG, "BENCH reconnect_requested")
    }

    private fun unpair() {
        scope.launch {
            val outcome = runCatching { entry.linkConnectionManager().unpair() }
            val text = outcome.fold(
                onSuccess = { it.name },
                onFailure = { "error:${it.javaClass.simpleName}" },
            )
            Log.i(TAG, "BENCH unpair outcome=$text")
        }
    }

    private fun setMessages(enabled: Boolean) {
        val settings = entry.assistantSettings()
        settings.setLinkUseMessages(enabled)
        settings.setMessagesEnabled(enabled)
        Log.i(TAG, "BENCH messages enabled=${settings.linkUseMessages()}/${settings.messagesEnabled()}")
    }

    private fun say(intent: Intent) {
        val text = intent.getStringExtra(EXTRA_TEXT)?.trim().orEmpty()
        if (text.isEmpty()) {
            Log.w(TAG, "BENCH say queued=false reason=no-text")
            return
        }
        val queued = BenchVoice.recognizer.say(text)
        Log.i(TAG, "BENCH say queued=$queued text=$text")
    }

    private fun pushToTalk() {
        entry.voiceController().onPttPressed()
        Log.i(TAG, "BENCH ptt listening=${entry.voiceController().listening.value}")
    }

    private fun llmReply(intent: Intent) {
        BenchLlm.queue(
            BenchLlm.Reply(
                text = intent.getStringExtra(EXTRA_TEXT),
                tool = intent.getStringExtra(EXTRA_TOOL),
                args = intent.getStringExtra(EXTRA_ARGS) ?: "{}",
                delayMs = intent.getStringExtra(EXTRA_DELAY_MS)?.toLongOrNull() ?: 0L,
            ),
        )
    }

    private fun call(intent: Intent) {
        val state = when (intent.getStringExtra(EXTRA_STATE)?.lowercase(Locale.ROOT)) {
            "ringing" -> PhoneCallState.RINGING
            "offhook" -> PhoneCallState.OFFHOOK
            "other" -> PhoneCallState.OTHER
            else -> PhoneCallState.IDLE
        }
        val caller = if (state == PhoneCallState.RINGING || state == PhoneCallState.OFFHOOK) BENCH_CALLER else null
        entry.linkPushBus().publishCallState(PhoneCallStateEvent(state = state, tsMs = System.currentTimeMillis(), name = caller))
        val port = entry.callStatePort() as? AndroidCallStatePort
        when (state) {
            PhoneCallState.RINGING -> port?.onLinkState(active = false, ringing = true)
            PhoneCallState.OFFHOOK -> port?.onLinkState(active = true, ringing = false)
            PhoneCallState.IDLE -> port?.onLinkState(active = false, ringing = false)
            PhoneCallState.OTHER -> port?.clearLinkState()
        }
        Log.i(TAG, "BENCH call state=${state.wire} port=${port?.current()}")
    }

    private fun clearCall() {
        entry.linkPushBus().publishCallState(PhoneCallStateEvent(PhoneCallState.IDLE, System.currentTimeMillis()))
        (entry.callStatePort() as? AndroidCallStatePort)?.onLinkState(active = false, ringing = false)
    }

    private fun reset() {
        BenchCar.reset()
        BenchVoice.recognizer.clearPending()
        BenchLlm.clear()
        clearCall()
        Log.i(TAG, "BENCH reset")
    }

    private companion object {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        const val TAG = BenchControlReceiver.TAG
        const val CMD_SIGNALS = "signals"
        const val CMD_TCP_ON = "tcp-on"
        const val CMD_TCP_OFF = "tcp-off"
        const val CMD_PAIR_LIST = "pair-list"
        const val CMD_PAIR_START = "pair-start"
        const val CMD_PAIR_CONFIRM = "pair-confirm"
        const val CMD_PAIR_CANCEL = "pair-cancel"
        const val CMD_PAIR_RESET = "pair-reset"
        const val CMD_RECONNECT = "reconnect"
        const val CMD_UNPAIR = "unpair"
        const val CMD_DUMP = "dump"
        const val CMD_MESSAGES_OFF = "messages-off"
        const val CMD_MESSAGES_ON = "messages-on"
        const val CMD_SAY = "say"
        const val CMD_PTT = "ptt"
        const val CMD_LLM_ON = "llm-on"
        const val CMD_LLM_REPLY = "llm-reply"
        const val CMD_LLM_WATCH = "llm-watch"
        const val CMD_CALL = "call"
        const val CMD_RESET = "reset"
        const val EXTRA_ADDRESS = "address"
        const val EXTRA_NAME = "name"
        const val EXTRA_TEXT = "text"
        const val EXTRA_STATE = "state"
        const val EXTRA_TOOL = "tool"
        const val EXTRA_ARGS = "args"
        const val EXTRA_DELAY_MS = "delayMs"
        const val EXTRA_WORDS = "words"
        const val BENCH_CALLER = "Bench caller"
        const val DEFAULT_TCP_ADDRESS = "02:00:00:00:00:01"
        const val DEFAULT_TCP_NAME = "Bench phone"
        const val NO_COMMAND = "<none>"
    }
}
