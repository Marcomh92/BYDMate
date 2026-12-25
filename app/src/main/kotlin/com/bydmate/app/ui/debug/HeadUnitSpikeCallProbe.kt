package com.bydmate.app.ui.debug

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.telecom.TelecomManager
import com.bydmate.app.assistant.signals.CallState
import com.bydmate.app.assistant.signals.CallStatePort
import com.bydmate.app.phonelink.LinkCallStateSource
import com.bydmate.app.phonelink.LinkClient
import com.bydmate.app.phonelink.LinkState

/** One tracker's report: the content-free value, its verdict and the one-line reason. */
internal data class SpikeDetectionReport(
    val value: String,
    val verdict: SpikeVerdict,
    val reason: String,
)

/**
 * Reads the call-detection sources for checks 4, 13 and 18: the raw `TelecomManager.isInCall`
 * answer, the `CallStatePort` state, the link's call push state and the audio mode.
 *
 * `TelecomManager.isInCall` exists since API 21 but needs READ_PHONE_STATE; a missing permission
 * or service reports null instead of failing the screen. (The production `AndroidCallStatePort`
 * ignores it below API 31 — CLL-06; this probe always calls it so G5 can see whether the unit
 * actually reports it on Android 10.)
 */
internal class HeadUnitSpikeCallProbe(private val context: Context) {

    /** True when READ_PHONE_STATE is granted, so `TelecomManager.isInCall` may be called. */
    fun hasTelecomPermission(): Boolean = context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) ==
        PackageManager.PERMISSION_GRANTED

    /** The raw `TelecomManager.isInCall` value; null when the permission or service is unavailable. */
    @Suppress("MissingPermission")
    fun telecomInCall(): Boolean? {
        if (!hasTelecomPermission()) return null
        return runCatching {
            (context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager)?.isInCall
        }.getOrNull()
    }

    /** Snapshot of every call source right now, for the screen, the records and the trackers. */
    fun snapshot(
        audio: SpikeAudioState,
        port: CallStatePort,
        linkCallState: LinkCallStateSource,
        linkClient: LinkClient,
    ): SpikeCallState {
        val state = runCatching { port.current() }.getOrNull() ?: CallState()
        return SpikeCallState(
            portActive = state.active,
            portRinging = state.ringing,
            linkState = runCatching { linkCallState.state.value.state.wire }.getOrDefault("?"),
            audioMode = audio.mode,
            telecomInCall = telecomInCall(),
            telecomPermission = hasTelecomPermission(),
            linkConnected = runCatching { linkClient.state.value is LinkState.Connected }.getOrDefault(false),
        )
    }
}

/**
 * Check 13 tracker: records which of the call sources saw anything while the driver made or
 * answered a call (before, ringing, during, after). The verdict separates "no call happened"
 * from "a call happened but nothing detected it".
 */
internal class SpikeCallDetectionTracker {
    private val transitions = ArrayList<String>()
    private var previous: SpikeCallState? = null
    private var startElapsedMs = 0L
    private var first: SpikeCallState? = null
    private var last: SpikeCallState? = null
    var sawTelecomInCall = false
        private set
    var sawAudioModeRinging = false
        private set
    var sawAudioModeCall = false
        private set
    var sawPortRinging = false
        private set
    var sawPortActive = false
        private set
    var sawLinkRinging = false
        private set
    var sawLinkOffhook = false
        private set

    /** Starts the watch from the current state; it counts as the "before the call" sample. */
    fun start(elapsedMs: Long, state: SpikeCallState) {
        startElapsedMs = elapsedMs
        first = state
        last = state
        previous = state
        observe(state)
    }

    /** Samples one state; returns a transition line when any source changed. */
    fun sample(elapsedMs: Long, state: SpikeCallState): String? {
        observe(state)
        last = state
        val before = previous
        previous = state
        if (before != null && before.signature() == state.signature()) return null
        val detail = "${elapsedMs - startElapsedMs}ms telecom=${state.telecomInCall} " +
            "mode=${audioModeName(state.audioMode)} port=${portLabel(state)} link=${state.linkState}"
        if (transitions.size < MAX_TRANSITIONS) transitions += detail
        return detail
    }

    /** Report for the finished watch; [withCall] is the driver's confirmation that a call happened. */
    fun summary(withCall: Boolean, elapsedMs: Long): SpikeDetectionReport {
        val detected = sawTelecomInCall || sawAudioModeRinging || sawAudioModeCall || sawPortRinging ||
            sawPortActive || sawLinkRinging || sawLinkOffhook
        val value = "durationMs=${elapsedMs - startElapsedMs} withCall=$withCall " +
            "sawTelecomInCall=$sawTelecomInCall sawAudioRinging=$sawAudioModeRinging " +
            "sawAudioCall=$sawAudioModeCall sawPortRinging=$sawPortRinging sawPortActive=$sawPortActive " +
            "sawLinkRinging=$sawLinkRinging sawLinkOffhook=$sawLinkOffhook " +
            "first[${first?.describe() ?: "-"}] last[${last?.describe() ?: "-"}] " +
            "transitions=[${transitions.joinToString(" ; ")}]"
        val (verdict, reason) = when {
            !withCall -> SpikeVerdict.CANNOT_MEASURE to "the driver did not confirm a call in the window"
            detected -> SpikeVerdict.PASS to "at least one call source saw the call"
            else -> SpikeVerdict.FAIL to "a call happened but no source detected it"
        }
        return SpikeDetectionReport(value, verdict, reason)
    }

    private fun observe(state: SpikeCallState) {
        if (state.telecomInCall == true) sawTelecomInCall = true
        if (state.audioMode == AudioManager.MODE_RINGTONE) sawAudioModeRinging = true
        if (state.audioMode == AudioManager.MODE_IN_CALL || state.audioMode == AudioManager.MODE_IN_COMMUNICATION) {
            sawAudioModeCall = true
        }
        if (state.portRinging) sawPortRinging = true
        if (state.portActive) sawPortActive = true
        if (state.linkState == PHONE_STATE_RINGING) sawLinkRinging = true
        if (state.linkState == PHONE_STATE_OFFHOOK) sawLinkOffhook = true
    }

    private fun SpikeCallState.signature(): String =
        "$portActive/$portRinging/$linkState/$audioMode/$telecomInCall/$telecomPermission/$linkConnected"

    private fun portLabel(state: SpikeCallState): String = when {
        state.portActive -> "active"
        state.portRinging -> "ringing"
        else -> "idle"
    }

    private companion object {
        const val MAX_TRANSITIONS = 20
        const val PHONE_STATE_RINGING = "ringing"
        const val PHONE_STATE_OFFHOOK = "offhook"
    }
}

/**
 * Check 15 tracker: watches a ringing call and records whether the announcement finished before
 * the listening window opened (the announce-then-listen path, CLL-01 / W-15).
 *
 * Times are elapsed milliseconds since the first ringing sample, so the record stays readable
 * (`ttsStart=120ms ttsEnd=4200ms listenStart=4250ms`).
 */
internal class SpikeRingingTracker {
    private var ringStartMs: Long? = null
    private var ringEndMs: Long? = null
    private var ttsStartMs: Long? = null
    private var ttsEndMs: Long? = null
    private var listenStartMs: Long? = null
    private var listenEndMs: Long? = null
    private var listenKind: String? = null
    private var sawSpeaking = false
    private var sawListen = false
    var ringSeen = false
        private set
    var overlaySeen = false
        private set

    /**
     * Samples one moment; returns a one-line event when something worth recording started or
     * ended. Speech and listening are tracked only from the first ringing sample on.
     */
    @Suppress("LongParameterList") // one sample snapshot: clock, call state and speech/listening/overlay flags
    fun sample(
        elapsedMs: Long,
        call: SpikeCallState,
        speaking: Boolean,
        windowOpen: Boolean,
        sessionOpen: Boolean,
        listening: Boolean,
        overlayShowing: Boolean,
    ): String? {
        val events = StringBuilder()
        val ringing = call.portRinging || call.linkState == PHONE_STATE_RINGING ||
            call.audioMode == AudioManager.MODE_RINGTONE
        if (ringing && !ringSeen) {
            ringSeen = true
            ringStartMs = elapsedMs
            events.append("ring-start ")
        }
        val ringEnded = !ringing && ringSeen
        if (ringEnded && ringEndMs == null && ringStartMs != elapsedMs) {
            ringEndMs = elapsedMs
            events.append("ring-end ")
        }
        if (ringSeen) {
            trackSpeech(elapsedMs, speaking, events)
            val open = windowOpen || sessionOpen || listening
            val kind = listenKindName(overlayShowing, windowOpen, sessionOpen, listening)
            trackListen(elapsedMs, open, kind, overlayShowing, events)
        }
        return events.toString().trim().ifEmpty { null }
    }

    private fun trackSpeech(elapsedMs: Long, speaking: Boolean, events: StringBuilder) {
        if (speaking) {
            if (!sawSpeaking) {
                sawSpeaking = true
                ttsStartMs = elapsedMs
                events.append("tts-start ")
            }
        } else if (sawSpeaking && ttsEndMs == null) {
            ttsEndMs = elapsedMs
            events.append("tts-end ")
        }
    }

    private fun trackListen(
        elapsedMs: Long,
        open: Boolean,
        kind: String,
        overlayShowing: Boolean,
        events: StringBuilder,
    ) {
        if (open) {
            if (!sawListen) {
                sawListen = true
                listenStartMs = elapsedMs
                listenKind = kind
                events.append("listen-start($listenKind) ")
            }
        } else if (sawListen && listenEndMs == null) {
            listenEndMs = elapsedMs
            events.append("listen-end ")
        }
        if (overlayShowing && !overlaySeen) {
            overlaySeen = true
            events.append("overlay ")
        }
    }

    private fun listenKindName(
        overlayShowing: Boolean,
        windowOpen: Boolean,
        sessionOpen: Boolean,
        listening: Boolean,
    ): String = when {
        overlayShowing && windowOpen -> "overlay+window"
        sessionOpen -> "session"
        listening -> "listening"
        else -> "window"
    }

    /**
     * Report for the finished watch. [canControl] is `CallControlService.canControl()` (link and
     * call-control capability; without it the answer window is skipped by design) and
     * [voiceAnswerEnabled] is the `calls_voice_answer` setting.
     */
    fun summary(canControl: Boolean, voiceAnswerEnabled: Boolean): SpikeDetectionReport {
        val origin = ringStartMs ?: 0L
        fun rel(ms: Long?): String = ms?.let { "${it - origin}ms" } ?: "-"
        val value = "ringSeen=$ringSeen ringEnd=${rel(ringEndMs)} ttsStart=${rel(ttsStartMs)} " +
            "ttsEnd=${rel(ttsEndMs)} listenStart=${rel(listenStartMs)} listenEnd=${rel(listenEndMs)} " +
            "listenKind=${listenKind ?: "-"} overlaySeen=$overlaySeen canControl=$canControl " +
            "voiceAnswer=$voiceAnswerEnabled"
        val (verdict, reason) = summaryVerdict(canControl, voiceAnswerEnabled)
        return SpikeDetectionReport(value, verdict, reason)
    }

    private fun summaryVerdict(canControl: Boolean, voiceAnswerEnabled: Boolean): Pair<SpikeVerdict, String> {
        if (!ringSeen) return SpikeVerdict.CANNOT_MEASURE to "no ringing seen in the window"
        if (!canControl) return SpikeVerdict.CANNOT_MEASURE to "call control is not available (no link or call capability)"
        if (!voiceAnswerEnabled) return SpikeVerdict.CANNOT_MEASURE to "answer by voice is off; enable it and repeat"
        return timelineVerdict()
    }

    private fun timelineVerdict(): Pair<SpikeVerdict, String> {
        if (ttsStartMs == null) return SpikeVerdict.FAIL to "ringing seen but no announcement spoke"
        val ttsEnd = ttsEndMs ?: return SpikeVerdict.CANNOT_MEASURE to
            "the announcement was still speaking when the window ended"
        val listenStart = listenStartMs ?: return SpikeVerdict.FAIL to
            "the announcement ended but no listening window opened"
        return if (listenStart + ORDER_TOLERANCE_MS >= ttsEnd) {
            SpikeVerdict.PASS to "the listening window opened after the announcement finished"
        } else {
            SpikeVerdict.FAIL to "the listening window opened before the announcement finished"
        }
    }

    private companion object {
        const val ORDER_TOLERANCE_MS = 150L
        const val PHONE_STATE_RINGING = "ringing"
    }
}

/**
 * Check 17 tracker: watches a second call arriving during an active call (call waiting). The
 * good outcome is silence: no speech, no listening window, no overlay, and the active call stays
 * reported as active (CLL-03).
 */
internal class SpikeCallWaitingTracker {
    private var startElapsedMs = 0L
    private var activeSeenAtMs: Long? = null
    private var waitingSeenAtMs: Long? = null
    var sawActive = false
        private set
    var sawWaiting = false
        private set
    var speechDuringWait = false
        private set
    var windowDuringWait = false
        private set
    var overlayDuringWait = false
        private set
    var portActiveDroppedDuringWait = false
        private set
    private var idleSeenSinceActive = true

    /** Starts the watch; records whether the first sample already shows an active call. */
    fun start(elapsedMs: Long, call: SpikeCallState) {
        startElapsedMs = elapsedMs
        update(call, elapsedMs, speaking = false, windowOpen = false, sessionOpen = false, listening = false, overlay = false)
    }

    /** Samples one moment; returns a transition line or null. */
    @Suppress("LongParameterList") // one sample snapshot: clock, call state and speech/listening/overlay flags
    fun sample(
        elapsedMs: Long,
        call: SpikeCallState,
        speaking: Boolean,
        windowOpen: Boolean,
        sessionOpen: Boolean,
        listening: Boolean,
        overlay: Boolean,
    ): String? {
        val before = WaitingFlags(sawActive, sawWaiting, speechDuringWait, windowDuringWait, overlayDuringWait, portActiveDroppedDuringWait)
        update(call, elapsedMs, speaking, windowOpen, sessionOpen, listening, overlay)
        val after = WaitingFlags(sawActive, sawWaiting, speechDuringWait, windowDuringWait, overlayDuringWait, portActiveDroppedDuringWait)
        if (before == after) return null
        return "${elapsedMs - startElapsedMs}ms active=${call.portActive || call.linkState == PHONE_STATE_OFFHOOK} " +
            "ringing=${call.portRinging || call.linkState == PHONE_STATE_RINGING || call.audioMode == AudioManager.MODE_RINGTONE} " +
            "speaking=$speaking listen=${windowOpen || sessionOpen || listening} overlay=$overlay link=${call.linkState} " +
            "mode=${audioModeName(call.audioMode)} portActive=${call.portActive}"
    }

    /** Report for the finished watch. */
    fun summary(): SpikeDetectionReport {
        val value = "durationMs=${waitingSeenAtMs?.let { it - startElapsedMs } ?: -1} sawActive=$sawActive " +
            "sawWaiting=$sawWaiting activeSeenAt=${activeSeenAtMs?.let { "${it - startElapsedMs}ms" } ?: "-"} " +
            "waitingSeenAt=${waitingSeenAtMs?.let { "${it - startElapsedMs}ms" } ?: "-"} " +
            "speechDuringWait=$speechDuringWait windowDuringWait=$windowDuringWait " +
            "overlayDuringWait=$overlayDuringWait portActiveDroppedDuringWait=$portActiveDroppedDuringWait"
        val (verdict, reason) = waitingSummaryVerdict()
        return SpikeDetectionReport(value, verdict, reason)
    }

    /** Verdict and reason of the waiting watch: assistant noise or a dropped active call fails it. */
    private fun waitingSummaryVerdict(): Pair<SpikeVerdict, String> {
        val noisy = speechDuringWait || windowDuringWait || overlayDuringWait
        return when {
            !sawActive -> SpikeVerdict.CANNOT_MEASURE to "no active call was seen before a second ring"
            !sawWaiting -> SpikeVerdict.CANNOT_MEASURE to "no second call arrived during the active call"
            noisy && portActiveDroppedDuringWait -> SpikeVerdict.FAIL to
                "the assistant spoke or opened listening while call waiting and the active call was dropped"
            noisy -> SpikeVerdict.FAIL to "the assistant spoke or opened listening during call waiting"
            portActiveDroppedDuringWait -> SpikeVerdict.FAIL to "the active call stopped being reported while the second call rang"
            else -> SpikeVerdict.PASS to "call waiting stayed silent and the active call stayed active"
        }
    }

    @Suppress("LongParameterList") // one sample snapshot: clock, call state and speech/listening/overlay flags
    private fun update(
        call: SpikeCallState,
        elapsedMs: Long,
        speaking: Boolean,
        windowOpen: Boolean,
        sessionOpen: Boolean,
        listening: Boolean,
        overlay: Boolean,
    ) {
        val active = isActiveCall(call)
        val ringing = isRingingCall(call)
        if (active) {
            if (!sawActive) activeSeenAtMs = elapsedMs
            sawActive = true
            idleSeenSinceActive = false
            if (ringing) markWaiting(call, elapsedMs, speaking, windowOpen, sessionOpen, listening, overlay)
        } else if (ringing) {
            // Ringing right after an active call without an idle in between is call waiting; a
            // new call after idle/hang-up is a normal ringing call and resets the watch.
            if (sawActive && !idleSeenSinceActive) {
                markWaiting(call, elapsedMs, speaking, windowOpen, sessionOpen, listening, overlay)
            }
        } else {
            if (sawActive && !sawWaiting) sawActive = false
            idleSeenSinceActive = true
        }
        if (sawWaiting) {
            markWaitingSignals(speaking, windowOpen || sessionOpen || listening, overlay, call.portActive)
        }
    }

    private fun isActiveCall(call: SpikeCallState): Boolean {
        if (call.portActive) return true
        if (call.linkState == PHONE_STATE_OFFHOOK) return true
        val mode = call.audioMode
        return mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION
    }

    private fun isRingingCall(call: SpikeCallState): Boolean =
        call.portRinging || call.linkState == PHONE_STATE_RINGING ||
            call.audioMode == AudioManager.MODE_RINGTONE

    @Suppress("LongParameterList") // one sample snapshot, recorded while call waiting is active
    private fun markWaiting(
        call: SpikeCallState,
        elapsedMs: Long,
        speaking: Boolean,
        windowOpen: Boolean,
        sessionOpen: Boolean,
        listening: Boolean,
        overlay: Boolean,
    ) {
        if (!sawWaiting) waitingSeenAtMs = elapsedMs
        sawWaiting = true
        markWaitingSignals(speaking, windowOpen || sessionOpen || listening, overlay, call.portActive)
    }

    private fun markWaitingSignals(speaking: Boolean, anyListen: Boolean, overlay: Boolean, portActive: Boolean) {
        if (speaking) speechDuringWait = true
        if (anyListen) windowDuringWait = true
        if (overlay) overlayDuringWait = true
        if (!portActive) portActiveDroppedDuringWait = true
    }

    private data class WaitingFlags(
        val active: Boolean,
        val waiting: Boolean,
        val speech: Boolean,
        val window: Boolean,
        val overlay: Boolean,
        val dropped: Boolean,
    )

    private companion object {
        const val PHONE_STATE_OFFHOOK = "offhook"
        const val PHONE_STATE_RINGING = "ringing"
    }
}
