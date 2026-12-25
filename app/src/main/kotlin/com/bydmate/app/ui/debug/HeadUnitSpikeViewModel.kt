package com.bydmate.app.ui.debug

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Process
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bydmate.app.R
import com.bydmate.app.service.BootReceiver
import com.bydmate.app.service.TrackingService
import com.bydmate.app.ui.overlay.ListeningOverlay
import com.bydmate.app.voice.ContinuousAsrEvent
import com.bydmate.app.voice.VoiceLanguage
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Debug-only view model for the head-unit spike (plan Section 6.2 P8-S2, checks 1-12, plus the
 * W-25 additions, checks 13-20).
 *
 * [pollWhileVisible] is driven by the screen lifecycle: it polls the live signals every
 * [POLL_MS] (audio mode, active playback configurations, call sources, `powerState`, TripRecorder
 * ignition, TTS readiness, GPS fix, `seatbeltFL`, clock, overlay), records transitions into the
 * persistent timeline of check 5 and mirrors the wake watch of check 10. Every check states what
 * the driver does in the screen, records by itself, and gives pass, fail or "couldn't measure";
 * results are append-only under unique ids so repeated runs never overwrite each other. All
 * probe reads, decodes and file writes run on [Dispatchers.Default] or [Dispatchers.IO], never on
 * the main thread (W-25: H2).
 *
 * Deliberately not annotated `@HiltViewModel`: that annotation binds the class into the release
 * `ViewModelComponent` regardless of `BuildConfig.DEBUG`. The screen builds it from
 * [HeadUnitSpikeEntryPoint] instead.
 */
@Suppress("TooManyFunctions", "LargeClass") // one debug screen: one probe action per check
class HeadUnitSpikeViewModel(
    private val context: Context,
    private val entryPoint: HeadUnitSpikeEntryPoint,
) : ViewModel() {

    /** Everything the spike screen renders. */
    data class UiState(
        val audio: SpikeAudioState = SpikeAudioState(),
        val configs: List<SpikePlaybackConfig> = emptyList(),
        val configsError: String? = null,
        val call: SpikeCallState = SpikeCallState(),
        val powerState: Int? = null,
        val tripIgnition: Boolean = false,
        val tripStartTs: Long? = null,
        val ttsReady: Boolean = false,
        val ttsSpeaking: Boolean = false,
        val gpsLive: Boolean = false,
        val gpsAgeMs: Long? = null,
        val gpsAccuracyM: Float? = null,
        val seatbeltFL: Int? = null,
        val seatbeltFR: Int? = null,
        val seatbeltDistinct: List<Int> = emptyList(),
        val clock: SpikeClockState = SpikeClockState(),
        val timeline: List<SpikeTimelineEvent> = emptyList(),
        val results: List<SpikeResult> = emptyList(),
        val verdicts: Map<Int, SpikeVerdict> = emptyMap(),
        val watchEvents: List<SpikeTimelineEvent> = emptyList(),
        val wake: SpikeWakeSnapshot? = null,
        val watchArmed: Boolean = false,
        val watchRunning: Boolean = false,
        val activeWatch: Int? = null,
        val bluetooth: SpikeBluetoothSnapshot? = null,
        val overlayShowing: Boolean = false,
        val overlayGeometry: String? = null,
        val languageCode: String = "",
        val asrReady: Boolean = false,
        val asrWarm: Boolean = false,
        val asrRequiresWarm: Boolean = false,
        val micLevelDbfs: Double? = null,
        val mic: SpikeMicOutcome? = null,
        val stt: SpikeSttOutcome? = null,
        val ttsProbe: SpikeTtsProbe? = null,
        val keystore: SpikeKeystoreOutcome? = null,
        val pbap: List<SpikePbapReport> = emptyList(),
        val rfcomm: SpikeRfcommReport? = null,
        val phoneConnected: Boolean = false,
        val busy: SpikeBusy = SpikeBusy.NONE,
        val status: String? = null,
    )

    private val runtime by lazy { HeadUnitSpikeRuntime(context.applicationContext, entryPoint) }
    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    // Guards the transition memory and the seatbelt samples shared between polling and actions.
    private val stateLock = Any()
    private var lastPowerState: Int? = null
    private var lastIgnition: Boolean? = null
    private var lastCallCondition: String? = null
    private var lastAudioMode: Int? = null
    private var lastTtsReady: Boolean? = null
    private var lastGpsLive: Boolean? = null
    private var lastStoreVersion = -1L
    private var firstAccessEventDone = false
    private val seatbeltSamples = ArrayDeque<Pair<Long, Int>>()

    @Volatile
    private var callWatchStopWithCall: Boolean? = null

    @Volatile
    private var activeWatchCheck: Int? = null

    /**
     * Polls the live signals while the spike screen is visible and returns when the caller
     * cancels it (lifecycle below STARTED or the screen leaves the composition). Every read runs
     * on [Dispatchers.Default]. The wake watch of check 10 runs independently of the screen.
     */
    suspend fun pollWhileVisible() {
        withContext(Dispatchers.Default) {
            observeOnEnter()
            refresh()
        }
        while (currentCoroutineContext().isActive) {
            delay(POLL_MS)
            withContext(Dispatchers.Default) { refresh() }
        }
    }

    // --- Checks 1, 2 and 12: speech, microphone and recognizer -----------------------------

    /** Starts the test phrase (checks 1 and 12); samples playback configurations while it speaks. */
    fun speakTestPhrase() {
        if (_uiState.value.busy != SpikeBusy.NONE) return
        viewModelScope.launch {
            setBusy(SpikeBusy.TTS)
            try {
                val result = withContext(Dispatchers.Default) {
                    val audio = runtime.audioProbe.read()
                    val call = callSnapshot(audio)
                    val probe = runtime.speechProbe.speakAndSample()
                    val speak = SpikeProbeReport(
                        "ready=${probe.ready} enqueued=${probe.enqueued} call[${call.condition}] ${audio.describe()}",
                        if (probe.enqueued) SpikeVerdict.PASS else SpikeVerdict.FAIL,
                    )
                    probe to speak
                }
                _uiState.update { it.copy(ttsProbe = result.first) }
                record("1 TTS speak", result.second.value, result.second.verdict)
                record("12 own-vs-guidance", result.first.describe(), result.first.verdict)
            } finally {
                setBusy(SpikeBusy.NONE)
            }
        }
    }

    /** Records whether the driver heard the last test phrase (check 1), with the current call state. */
    fun recordTtsHeard(heard: Boolean) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.Default) {
                val audio = runtime.audioProbe.read()
                val call = callSnapshot(audio)
                SpikeProbeReport(
                    "heard=${if (heard) "yes" else "no"} call[${call.condition}] ${audio.describe()}",
                    if (heard) SpikeVerdict.PASS else SpikeVerdict.FAIL,
                ) to call.condition
            }
            record("1 TTS heard ${result.second}", result.first.value, result.first.verdict)
        }
    }

    /** Measures the mic level for [MIC_MEASURE_MS] (check 2) and records it with the call state. */
    fun measureMic() {
        if (_uiState.value.busy != SpikeBusy.NONE) return
        viewModelScope.launch {
            setBusy(SpikeBusy.MIC)
            try {
                val result = withContext(Dispatchers.Default) {
                    val audio = runtime.audioProbe.read()
                    val call = callSnapshot(audio)
                    val capture = withContext(Dispatchers.IO) {
                        runtime.micProbe.capture(durationMs = MIC_MEASURE_MS, keepFrames = false) { dbfs ->
                            _uiState.update { it.copy(micLevelDbfs = dbfs) }
                        }
                    }
                    val outcome = capture.toOutcome()
                    val verdict = if (outcome.error == null && outcome.frames > 0) {
                        SpikeVerdict.PASS
                    } else {
                        SpikeVerdict.FAIL
                    }
                    outcome to SpikeProbeReport(
                        "call[${call.condition}] ${outcome.describe(audio.modeName, audio.ringerModeName)}",
                        verdict,
                    )
                }
                _uiState.update { it.copy(mic = result.first) }
                record("2 mic level", result.second.value, result.second.verdict)
            } finally {
                setBusy(SpikeBusy.NONE)
            }
        }
    }

    /** Captures speech and decodes it with the STT route of the current language (check 2). */
    fun captureAndRecognize() {
        if (_uiState.value.busy != SpikeBusy.NONE) return
        viewModelScope.launch {
            setBusy(SpikeBusy.STT)
            try {
                val result = withContext(Dispatchers.Default) {
                    val audio = runtime.audioProbe.read()
                    val call = callSnapshot(audio)
                    val language = currentLanguage()
                    val capture = withContext(Dispatchers.IO) {
                        runtime.micProbe.capture(durationMs = STT_CAPTURE_MS, keepFrames = true)
                    }
                    val ready = runCatching { runtime.continuousAsr.isReady() }.getOrDefault(false)
                    val utteranceChars = ArrayList<Int>()
                    var failures = 0
                    if (ready && capture.error == null) {
                        // The local engine loads its model and decodes inline in the collector: off main.
                        withContext(Dispatchers.Default) {
                            failures = collectRecognizerEvents(capture.frames, utteranceChars)
                        }
                    }
                    SpikeSttOutcome(
                        sourceName = capture.sourceName,
                        peakDbfs = capture.peakDbfs,
                        ready = ready,
                        language = language.code,
                        utteranceCount = utteranceChars.size,
                        utteranceChars = utteranceChars,
                        failureCount = failures,
                        modeName = audio.modeName,
                        error = capture.error,
                    ) to call.condition
                }
                val stt = result.first
                _uiState.update { it.copy(stt = stt) }
                val verdict = when {
                    stt.error != null -> SpikeVerdict.FAIL
                    !stt.ready -> SpikeVerdict.FAIL
                    stt.failureCount > 0 -> SpikeVerdict.FAIL
                    stt.utteranceCount > 0 -> SpikeVerdict.PASS
                    else -> SpikeVerdict.FAIL
                }
                record("2 stt (${stt.language}) ${result.second}", stt.describe(), verdict)
            } finally {
                setBusy(SpikeBusy.NONE)
            }
        }
    }

    // --- Checks 3, 4, 5 and 7: audio activity, audio mode, timeline, clock -----------------

    /** Records the active playback configurations as seen right now (check 3). */
    fun recordPlaybackConfigs() {
        viewModelScope.launch {
            val result = withContext(Dispatchers.Default) {
                val audio = runtime.audioProbe.read()
                val call = callSnapshot(audio)
                val (configs, error) = runtime.audioProbe.readConfigs()
                val sample = runtime.audioProbe.evaluateGuidanceSample(configs, error == null, 0L, error)
                Triple(
                    configs,
                    error,
                    SpikeProbeReport("call[${call.condition}] ${sample.value}", sample.verdict),
                )
            }
            _uiState.update { it.copy(configs = result.first, configsError = result.second) }
            record("3 playback", result.third.value, result.third.verdict)
        }
    }

    /** Samples the playback list for [NAV_SAMPLE_MS] while the navigator speaks (check 3, D-2). */
    fun samplePlaybackWhileNavigating() {
        if (_uiState.value.busy != SpikeBusy.NONE) return
        viewModelScope.launch {
            setBusy(SpikeBusy.NAV)
            try {
                val report = withContext(Dispatchers.Default) { runGuidanceSample() }
                record("3 playback sample", report.value, report.verdict)
            } finally {
                setBusy(SpikeBusy.NONE)
            }
        }
    }

    /** Records the current AudioManager mode, ringer mode, volumes and call sources (check 4). */
    fun recordAudioMode() {
        viewModelScope.launch {
            val report = withContext(Dispatchers.Default) {
                val audio = runtime.audioProbe.read()
                val call = callSnapshot(audio)
                SpikeProbeReport(
                    "audio[${audio.describe()}] call[${call.describe()}]",
                    if (audio.mode >= 0) SpikeVerdict.PASS else SpikeVerdict.CANNOT_MEASURE,
                )
            }
            record("4 audio mode", report.value, report.verdict)
        }
    }

    /** Records the start-timeline summary and the newest transition events (check 5). */
    fun recordTimelineSummary() {
        viewModelScope.launch {
            val report = withContext(Dispatchers.Default) {
                val events = runtime.store.timeline()
                val state = _uiState.value
                val bootPrefs = runtime.appContext.getSharedPreferences(BootReceiver.PREFS_NAME, Context.MODE_PRIVATE)
                val bootTs = bootPrefs.getLong(BootReceiver.KEY_LAST_BOOT_TS, 0L)
                val bootMethod = bootPrefs.getString(BootReceiver.KEY_LAST_BOOT_METHOD, null).orEmpty()
                val recent = events.takeLast(TIMELINE_SUMMARY_EVENTS).joinToString(" ; ") { event ->
                    "${formatClock(event.wallMs)} +${event.elapsedMs / 1000}s ${event.source}: ${event.detail}"
                }
                SpikeProbeReport(
                    "powerState=${state.powerState} tripIgnition=${state.tripIgnition} " +
                        "tripStartTs=${state.tripStartTs} ttsReady=${state.ttsReady} " +
                        "gpsLive=${state.gpsLive} gpsAgeMs=${state.gpsAgeMs} " +
                        "bootTs=${bootTimestamp(bootTs)} bootMethod=$bootMethod events=${events.size} " +
                        "recent=[$recent]",
                    if (events.isNotEmpty()) SpikeVerdict.PASS else SpikeVerdict.CANNOT_MEASURE,
                )
            }
            record("5 timeline", report.value, report.verdict)
        }
    }

    /** Drops the persisted timeline. */
    fun clearTimeline() {
        viewModelScope.launch {
            withContext(Dispatchers.Default) { runtime.store.clearTimeline() }
            _uiState.update { it.copy(timeline = emptyList()) }
        }
    }

    /** Records the current clock, time zone and boot-derived times (check 7). */
    fun recordClock() {
        viewModelScope.launch {
            val result = withContext(Dispatchers.Default) {
                val clock = runtime.clockProbe.read()
                val verdict = if (clock.nowMs > 0 && clock.timeZoneId.isNotBlank()) {
                    SpikeVerdict.PASS
                } else {
                    SpikeVerdict.CANNOT_MEASURE
                }
                clock to SpikeProbeReport(clock.describe(), verdict)
            }
            _uiState.update { it.copy(clock = result.first) }
            record("7 clock", result.second.value, result.second.verdict)
        }
    }

    // --- Checks 6, 8, 9 and 11: Keystore, PBAP, seat belt, RFCOMM coexistence --------------

    /** Runs the Android Keystore AES-256-GCM round trip (check 6). */
    fun runKeystoreProbe() {
        if (_uiState.value.busy != SpikeBusy.NONE) return
        viewModelScope.launch {
            setBusy(SpikeBusy.KEYSTORE)
            try {
                val outcome = withContext(Dispatchers.IO) { HeadUnitSpikeKeystoreProbe.run() }
                _uiState.update { it.copy(keystore = outcome) }
                record(
                    "6 keystore",
                    "ok=${outcome.ok} ${outcome.summary}",
                    if (outcome.ok) SpikeVerdict.PASS else SpikeVerdict.FAIL,
                )
            } finally {
                setBusy(SpikeBusy.NONE)
            }
        }
    }

    /** Pulls `mch.vcf`, `ich.vcf` and `och.vcf` from the phone over PBAP (check 8). */
    fun pullCallHistory() {
        if (_uiState.value.busy != SpikeBusy.NONE) return
        viewModelScope.launch {
            setBusy(SpikeBusy.PBAP)
            try {
                runCatching {
                    val reports = withContext(Dispatchers.Default) {
                        val device = pickPhoneDevice()
                        if (device == null) null else HeadUnitSpikePbapProbe.pullCallHistory(device)
                    }
                    if (reports == null) {
                        record("8 PBAP", "no bonded phone or Bluetooth off", SpikeVerdict.CANNOT_MEASURE)
                    } else {
                        reports.forEach { report ->
                            val verdict = when {
                                !report.ok -> SpikeVerdict.FAIL
                                report.cards > 0 -> SpikeVerdict.PASS
                                else -> SpikeVerdict.FAIL
                            }
                            record("8 PBAP ${report.path.substringAfterLast('/')}", report.describe(), verdict)
                        }
                        _uiState.update { it.copy(pbap = reports) }
                    }
                }.onFailure { error ->
                    if (error is CancellationException) throw error
                    record("8 PBAP", "failed ${error.javaClass.simpleName}: ${error.message}", SpikeVerdict.FAIL)
                }
            } finally {
                setBusy(SpikeBusy.NONE)
            }
        }
    }

    /** Records `seatbeltFL` together with the belt state the driver physically has (check 9). */
    fun recordSeatbelt(buckled: Boolean) {
        viewModelScope.launch {
            val report = withContext(Dispatchers.Default) {
                val state = _uiState.value
                val data = carData()
                val value = data?.seatbeltFL
                val expected = if (buckled) 1 else 0
                val verdict = when {
                    value == null -> SpikeVerdict.CANNOT_MEASURE
                    value == expected -> SpikeVerdict.PASS
                    else -> SpikeVerdict.FAIL
                }
                SpikeProbeReport(
                    "state=${if (buckled) "buckled" else "unbuckled"} value=$value expected=$expected " +
                        "seatbeltFR=${data?.seatbeltFR} distinctLast5s=${state.seatbeltDistinct} " +
                        "powerState=${data?.powerState}",
                    verdict,
                )
            }
            record("9 seatbeltFL ${if (buckled) "buckled" else "unbuckled"}", report.value, report.verdict)
        }
    }

    /** Opens a second RFCOMM channel next to an open pull to the same phone (check 11). */
    fun runRfcommCoexistence() {
        if (_uiState.value.busy != SpikeBusy.NONE) return
        viewModelScope.launch {
            setBusy(SpikeBusy.RFCOMM)
            try {
                runCatching {
                    val report = withContext(Dispatchers.Default) {
                        val device = pickPhoneDevice()
                        if (device == null) null else HeadUnitSpikePbapProbe.coexistence(device)
                    }
                    if (report == null) {
                        record("11 rfcomm", "no bonded phone or Bluetooth off", SpikeVerdict.CANNOT_MEASURE)
                    } else {
                        _uiState.update { it.copy(rfcomm = report) }
                        val bothConnected = report.aConnected && report.bConnected
                        val bothPulled = report.aPullOk && report.bPullOk
                        val verdict = if (bothConnected && bothPulled) SpikeVerdict.PASS else SpikeVerdict.FAIL
                        record("11 rfcomm", report.describe(), verdict)
                    }
                }.onFailure { error ->
                    if (error is CancellationException) throw error
                    record("11 rfcomm", "failed ${error.javaClass.simpleName}: ${error.message}", SpikeVerdict.FAIL)
                }
            } finally {
                setBusy(SpikeBusy.NONE)
            }
        }
    }

    // --- Check 10: wake watch --------------------------------------------------------------

    /** Arms the persistent wake watch (check 10) and starts it in this process. */
    fun armWakeWatch() {
        viewModelScope.launch {
            withContext(Dispatchers.Default) {
                HeadUnitSpikeWakeWatch.arm(runtime.appContext, entryPoint)
            }
            _uiState.update { it.copy(watchArmed = true, watchRunning = true) }
        }
    }

    /** Disarms the wake watch; the last observation and event log stay. */
    fun disarmWakeWatch() {
        viewModelScope.launch {
            withContext(Dispatchers.Default) { HeadUnitSpikeWakeWatch.disarm(runtime.appContext) }
            _uiState.update { it.copy(watchArmed = false, watchRunning = false) }
        }
    }

    /** Drops the wake watch's anchor, event log and last observation; the armed flag stays. */
    fun clearWakeWatchData() {
        viewModelScope.launch {
            withContext(Dispatchers.Default) {
                runtime.store.clearWatchData()
                refresh()
            }
        }
    }

    /** Records the last wake observation the watch saved (check 10). */
    fun recordSleep() {
        viewModelScope.launch {
            val report = withContext(Dispatchers.Default) {
                val wake = runtime.store.lastWake()
                if (wake == null) {
                    SpikeProbeReport(
                        "no wake observation yet; arm the wake watch and switch the car off",
                        SpikeVerdict.CANNOT_MEASURE,
                    )
                } else {
                    SpikeProbeReport(
                        "verdict=${wake.verdict.name} detected=${formatDateTime(wake.wallMs)} ${wake.text}",
                        wake.verdict,
                    )
                }
            }
            record("10 wake", report.value, report.verdict)
        }
    }

    // --- Checks 13 and 14: call detection, Bluetooth profiles and events -------------------

    /** Starts the call-detection watch of check 13; stop it with [stopCallDetectionWatch]. */
    fun startCallDetectionWatch() {
        if (_uiState.value.busy != SpikeBusy.NONE) return
        viewModelScope.launch {
            setBusy(SpikeBusy.WATCH)
            callWatchStopWithCall = null
            activeWatchCheck = CHECK_CALL_DETECT
            _uiState.update { it.copy(activeWatch = CHECK_CALL_DETECT) }
            try {
                val report = withContext(Dispatchers.Default) { runCallDetectionWatch() }
                record("13 call detection", report.value, report.verdict)
            } finally {
                activeWatchCheck = null
                _uiState.update { it.copy(activeWatch = null) }
                setBusy(SpikeBusy.NONE)
            }
        }
    }

    /** Stops the check-13 watch; [withCall] says whether a call really happened in the window. */
    fun stopCallDetectionWatch(withCall: Boolean) {
        if (activeWatchCheck == CHECK_CALL_DETECT) callWatchStopWithCall = withCall
    }

    /** Records the Bluetooth profile snapshot of check 14 (profiles 1, 2, 11 and 16). */
    fun recordBluetoothProfiles() {
        viewModelScope.launch {
            val result = withContext(Dispatchers.Default) {
                val snapshot = runtime.bluetoothProbe.snapshot()
                snapshot to runtime.bluetoothProbe.evaluateProfiles(snapshot)
            }
            _uiState.update { it.copy(bluetooth = result.first) }
            record("14 bluetooth profiles", result.second.value, result.second.verdict)
        }
    }

    /** Watches Bluetooth connection events with their transport for [BLUETOOTH_WATCH_MS] (check 14). */
    fun watchBluetoothEvents() {
        if (_uiState.value.busy != SpikeBusy.NONE) return
        viewModelScope.launch {
            setBusy(SpikeBusy.WATCH)
            activeWatchCheck = CHECK_BLUETOOTH
            _uiState.update { it.copy(activeWatch = CHECK_BLUETOOTH) }
            try {
                val report = withContext(Dispatchers.Default) {
                    val before = runtime.bluetoothProbe.snapshot()
                    val events = runtime.bluetoothProbe.watchEvents(BLUETOOTH_WATCH_MS) { event ->
                        appendEvent("bluetooth", event)
                    }
                    val after = runtime.bluetoothProbe.snapshot()
                    val eval = runtime.bluetoothProbe.evaluateEvents(events)
                    SpikeProbeReport(
                        "before[${runtime.bluetoothProbe.evaluateProfilesValue(before)}] " +
                            "after[${runtime.bluetoothProbe.evaluateProfilesValue(after)}] ${eval.value}",
                        eval.verdict,
                    )
                }
                _uiState.update { it.copy(bluetooth = withContext(Dispatchers.Default) { runtime.bluetoothProbe.snapshot() }) }
                record("14 bluetooth events", report.value, report.verdict)
            } finally {
                activeWatchCheck = null
                _uiState.update { it.copy(activeWatch = null) }
                setBusy(SpikeBusy.NONE)
            }
        }
    }

    // --- Check 15: announce-then-listen during a ringing call ------------------------------

    /** Watches a ringing call for [RING_WATCH_MAX_MS] and records the announce-then-listen order (check 15). */
    fun startRingAnnounceWatch() {
        if (_uiState.value.busy != SpikeBusy.NONE) return
        viewModelScope.launch {
            setBusy(SpikeBusy.WATCH)
            activeWatchCheck = CHECK_ANNOUNCE
            _uiState.update { it.copy(activeWatch = CHECK_ANNOUNCE) }
            try {
                val report = withContext(Dispatchers.Default) { runRingAnnounceWatch() }
                record("15 announce-listen", report.value, report.verdict)
            } finally {
                activeWatchCheck = null
                _uiState.update { it.copy(activeWatch = null) }
                setBusy(SpikeBusy.NONE)
            }
        }
    }

    // --- Check 16: ringtone interference and overlay over the car's call screen ------------

    /** Speaks the test phrase while the phone rings and measures whether the ringtone changes (check 16). */
    fun sampleRingtoneDuringSpeech() {
        if (_uiState.value.busy != SpikeBusy.NONE) return
        viewModelScope.launch {
            setBusy(SpikeBusy.TTS)
            try {
                val report = withContext(Dispatchers.Default) { runtime.speechProbe.sampleRingtoneDuringSpeech() }
                record("16 ringtone during speech", report.value, report.verdict)
            } finally {
                setBusy(SpikeBusy.NONE)
            }
        }
    }

    /** Records the driver's ear: did the car's ringtone stay clean while our speech played (check 16). */
    fun recordRingtoneHeard(clean: Boolean) {
        viewModelScope.launch {
            val report = withContext(Dispatchers.Default) {
                val audio = runtime.audioProbe.read()
                val call = callSnapshot(audio)
                SpikeProbeReport(
                    "clean=$clean call[${call.condition}] audio[${audio.describe()}]",
                    if (clean) SpikeVerdict.PASS else SpikeVerdict.FAIL,
                )
            }
            record("16 ringtone heard", report.value, report.verdict)
        }
    }

    /** Records whether our overlay covered the car's call screen; [covered] null means couldn't tell (check 16). */
    fun recordOverlayOverCallScreen(covered: Boolean?) {
        viewModelScope.launch {
            val report = withContext(Dispatchers.Default) {
                val (showing, geometry) = overlayState()
                val audio = runtime.audioProbe.read()
                val call = callSnapshot(audio)
                val verdict = when (covered) {
                    true -> SpikeVerdict.FAIL
                    false -> SpikeVerdict.PASS
                    null -> SpikeVerdict.CANNOT_MEASURE
                }
                SpikeProbeReport(
                    "covered=${when (covered) { true -> "yes"; false -> "no"; null -> "couldnt-tell" }} " +
                        "overlayShowing=$showing geometry=${geometry ?: "-"} call[${call.describe()}]",
                    verdict,
                )
            }
            record("16 overlay vs call screen", report.value, report.verdict)
        }
    }

    // --- Check 17: call waiting ------------------------------------------------------------

    /** Watches an active call for a second ring and records whether the assistant stayed quiet (check 17). */
    fun startCallWaitingWatch() {
        if (_uiState.value.busy != SpikeBusy.NONE) return
        viewModelScope.launch {
            setBusy(SpikeBusy.WATCH)
            activeWatchCheck = CHECK_WAITING
            _uiState.update { it.copy(activeWatch = CHECK_WAITING) }
            try {
                val report = withContext(Dispatchers.Default) { runCallWaitingWatch() }
                record("17 call waiting", report.value, report.verdict)
            } finally {
                activeWatchCheck = null
                _uiState.update { it.copy(activeWatch = null) }
                setBusy(SpikeBusy.NONE)
            }
        }
    }

    // --- Check 18: opening our microphone during a call -----------------------------------

    /** Opens the spike microphone for [MIC_MEASURE_MS] during a call (check 18). */
    fun measureMicOnCall() {
        if (_uiState.value.busy != SpikeBusy.NONE) return
        viewModelScope.launch {
            setBusy(SpikeBusy.MIC)
            try {
                val report = withContext(Dispatchers.Default) { runMicOnCall() }
                record("18 mic on call", report.value, report.verdict)
            } finally {
                setBusy(SpikeBusy.NONE)
            }
        }
    }

    /** Records what the other person heard while our microphone was open; null means unknown (check 18). */
    fun recordOtherPartyHeard(heard: Boolean?) {
        viewModelScope.launch {
            val report = withContext(Dispatchers.Default) {
                val audio = runtime.audioProbe.read()
                val call = callSnapshot(audio)
                val verdict = when (heard) {
                    true -> SpikeVerdict.PASS
                    false -> SpikeVerdict.FAIL
                    null -> SpikeVerdict.CANNOT_MEASURE
                }
                SpikeProbeReport(
                    "otherPartyHeard=${when (heard) { true -> "yes"; false -> "no"; null -> "couldnt-tell" }} " +
                        "call[${call.describe()}] audio[${audio.describe()}]",
                    verdict,
                )
            }
            record("18 mic on call other-party", report.value, report.verdict)
        }
    }

    // --- Checks 19 and 20: chime on stream 17, app start-up time ---------------------------

    /** Plays the app chime on the BYD voice stream 17 (check 19); skipped when the stream is absent. */
    fun runChime() {
        if (_uiState.value.busy != SpikeBusy.NONE) return
        viewModelScope.launch {
            setBusy(SpikeBusy.CHIME)
            try {
                val report = withContext(Dispatchers.Default) { runtime.speechProbe.runChime() }
                record("19 chime", report.value, report.verdict)
            } finally {
                setBusy(SpikeBusy.NONE)
            }
        }
    }

    /** Records whether the driver heard the chime (check 19). */
    fun recordChimeHeard(heard: Boolean) {
        viewModelScope.launch {
            val report = withContext(Dispatchers.Default) {
                val stream = HeadUnitSpikeSpeechProbe.CHIME_STREAM
                val maxVolume = runCatching { runtime.audioManager.getStreamMaxVolume(stream) }.getOrNull() ?: -1
                val verdict = when {
                    maxVolume <= 0 -> SpikeVerdict.CANNOT_MEASURE
                    heard -> SpikeVerdict.PASS
                    else -> SpikeVerdict.FAIL
                }
                SpikeProbeReport("stream=$stream maxVolume=$maxVolume heard=$heard", verdict)
            }
            record("19 chime heard", report.value, report.verdict)
        }
    }

    /** Records app start-up time from the diagnostics trace and the process start times (check 20). */
    fun recordStartupTime() {
        if (_uiState.value.busy != SpikeBusy.NONE) return
        viewModelScope.launch {
            setBusy(SpikeBusy.STARTUP)
            try {
                val report = withContext(Dispatchers.Default) { runtime.speechProbe.readStartupTime() }
                record("20 startup", report.value, report.verdict)
            } finally {
                setBusy(SpikeBusy.NONE)
            }
        }
    }

    // --- Export and clearing ---------------------------------------------------------------

    /** Writes the single content-free export file and shows its path in the status line. */
    fun exportToFile() {
        if (_uiState.value.busy != SpikeBusy.NONE) return
        viewModelScope.launch {
            setBusy(SpikeBusy.EXPORT)
            try {
                val outcome = withContext(Dispatchers.IO) {
                    runCatching {
                        val text = withContext(Dispatchers.Default) {
                            HeadUnitSpikeExport.buildText(runtime.store, runtime.clockProbe.read())
                        }
                        HeadUnitSpikeExport.write(runtime.appContext, text)
                    }
                }
                outcome.fold(
                    onSuccess = { file ->
                        _uiState.update {
                            it.copy(status = runtime.appContext.getString(R.string.spike_status_exported, file.absolutePath))
                        }
                    },
                    onFailure = { error ->
                        if (error is CancellationException) throw error
                        _uiState.update {
                            it.copy(
                                status = runtime.appContext.getString(
                                    R.string.spike_status_export_failed,
                                    "${error.javaClass.simpleName}: ${error.message}",
                                ),
                            )
                        }
                    },
                )
            } finally {
                setBusy(SpikeBusy.NONE)
            }
        }
    }

    /** Copies the same content-free export block to the clipboard for plan Section 11. */
    fun copyResults() {
        viewModelScope.launch {
            val pair = withContext(Dispatchers.Default) {
                HeadUnitSpikeExport.buildText(runtime.store, runtime.clockProbe.read()) to runtime.store.results().size
            }
            runCatching {
                val clipboard = runtime.appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Head-unit spike results", pair.first))
            }
            _uiState.update {
                it.copy(status = runtime.appContext.getString(R.string.spike_status_copied, pair.second))
            }
        }
    }

    /** Drops every recorded result and the in-memory verdicts. */
    fun clearResults() {
        viewModelScope.launch {
            withContext(Dispatchers.Default) {
                runtime.store.clearResults()
                refresh()
            }
            _uiState.update {
                it.copy(verdicts = emptyMap(), status = runtime.appContext.getString(R.string.spike_status_cleared))
            }
        }
    }

    // --- Polling internals -----------------------------------------------------------------

    private fun observeOnEnter() {
        val clock = runtime.clockProbe.read()
        val processStartElapsed = runCatching { Process.getStartElapsedRealtime() }.getOrNull()
        val processStartUptime = runCatching { Process.getStartUptimeMillis() }.getOrNull()
        if (firstAccessEventDone) return
        firstAccessEventDone = true
        val alreadyLogged = runtime.store.timeline().any {
            it.source == "process" && it.detail.contains("processStartElapsedMs=$processStartElapsed")
        }
        if (alreadyLogged) return
        appendEvent(
            "process",
            "process start: processStartElapsedMs=$processStartElapsed processStartUptimeMs=$processStartUptime " +
                "wall=${formatDateTime(clock.nowMs)}",
        )
        appendEvent("boot", "deviceBootWall=${formatDateTime(clock.nowMs - clock.elapsedMs)} elapsedMs=${clock.elapsedMs}")
        val bootPrefs = runtime.appContext.getSharedPreferences(BootReceiver.PREFS_NAME, Context.MODE_PRIVATE)
        val bootTs = bootPrefs.getLong(BootReceiver.KEY_LAST_BOOT_TS, 0L)
        val bootMethod = bootPrefs.getString(BootReceiver.KEY_LAST_BOOT_METHOD, null).orEmpty()
        val chain = bootPrefs.getString(BootReceiver.KEY_CHAIN_LOG, "").orEmpty().lines().takeLast(3).joinToString(" / ")
        appendEvent("boot_log", "lastBoot=${bootTimestamp(bootTs)} method=$bootMethod chain=[$chain]")
    }

    /** Signals read by one polling pass; [refresh] writes them and the store snapshot into the state. */
    private data class LiveSignals(
        val audio: SpikeAudioState,
        val configs: List<SpikePlaybackConfig>,
        val configsError: String?,
        val call: SpikeCallState,
        val powerState: Int?,
        val tripIgnition: Boolean,
        val tripStartTs: Long?,
        val ttsReady: Boolean,
        val ttsSpeaking: Boolean,
        val gpsLive: Boolean,
        val gpsAgeMs: Long?,
        val gpsAccuracyM: Float?,
        val seatbeltFL: Int?,
        val seatbeltFR: Int?,
        val seatbeltDistinct: List<Int>,
        val clock: SpikeClockState,
        val overlayShowing: Boolean,
        val overlayGeometry: String?,
        val watchArmed: Boolean,
        val watchRunning: Boolean,
        val languageCode: String,
        val asrReady: Boolean,
        val asrWarm: Boolean,
        val asrRequiresWarm: Boolean,
        val phoneConnected: Boolean,
    )

    private fun refresh() {
        val signals = readLiveSignals()
        val store = runtime.store
        val version = HeadUnitSpikeStore.changeVersion
        val storeChanged = version != lastStoreVersion
        val results = if (storeChanged) store.results() else null
        val timeline = if (storeChanged) store.timeline().reversed() else null
        val watchEvents = if (storeChanged) store.watchEvents().reversed() else null
        val wake = if (storeChanged) store.lastWake() else null
        if (storeChanged) lastStoreVersion = version
        _uiState.update { state ->
            state.withSignals(signals).copy(
                timeline = timeline ?: state.timeline,
                results = results ?: state.results,
                verdicts = if (results != null) verdictsFrom(results) else state.verdicts,
                watchEvents = watchEvents ?: state.watchEvents,
                wake = if (storeChanged) wake else state.wake,
            )
        }
    }

    /** Reads every live signal once and records the transitions of check 5. Runs off main. */
    private fun readLiveSignals(): LiveSignals {
        val audio = runtime.audioProbe.read()
        val call = callSnapshot(audio)
        val (configs, configsError) = runtime.audioProbe.readConfigs()
        val data = carData()
        val openTrip = runCatching { runtime.tripRecorder.open }.getOrNull()
        val ttsReady = runCatching { runtime.ttsEngine.isReady() }.getOrDefault(false)
        val ttsSpeaking = runCatching { runtime.ttsEngine.speaking.value || runtime.ttsEngine.audible() }.getOrDefault(false)
        val fix = TrackingService.lastLocationFix
        val location = fix?.location
        val clock = runtime.clockProbe.read()
        val distinctSeatbelts = sampleSeatbelt(data?.seatbeltFL, clock.elapsedMs)
        trackPower(data?.powerState)
        trackIgnition(openTrip != null)
        trackAudioMode(audio.mode)
        trackTtsReady(ttsReady)
        trackGps(fix?.isLive == true, location?.accuracy)
        trackCall(call)
        val (overlayShowing, overlayGeometry) = overlayState()
        return LiveSignals(
            audio = audio,
            configs = configs,
            configsError = configsError,
            call = call,
            powerState = data?.powerState,
            tripIgnition = openTrip != null,
            tripStartTs = openTrip?.startTs,
            ttsReady = ttsReady,
            ttsSpeaking = ttsSpeaking,
            gpsLive = fix?.isLive == true,
            gpsAgeMs = location?.let { (clock.nowMs - it.time).coerceAtLeast(0L) },
            gpsAccuracyM = location?.accuracy,
            seatbeltFL = data?.seatbeltFL,
            seatbeltFR = data?.seatbeltFR,
            seatbeltDistinct = distinctSeatbelts,
            clock = clock,
            overlayShowing = overlayShowing,
            overlayGeometry = overlayGeometry,
            watchArmed = runtime.store.watchArmed(),
            watchRunning = HeadUnitSpikeWakeWatch.isRunning(),
            languageCode = currentLanguage().code,
            asrReady = runCatching { runtime.continuousAsr.isReady() }.getOrDefault(false),
            asrWarm = runCatching { runtime.continuousAsr.isWarm() }.getOrDefault(false),
            asrRequiresWarm = runCatching { runtime.continuousAsr.requiresWarmBeforeListening() }.getOrDefault(false),
            phoneConnected = runCatching { runtime.pbapContactsSource.isPhoneConnected() }.getOrDefault(false),
        )
    }

    /** Writes the live signals of one [readLiveSignals] pass into the screen state. */
    private fun UiState.withSignals(signals: LiveSignals): UiState = copy(
        audio = signals.audio,
        configs = signals.configs,
        configsError = signals.configsError,
        call = signals.call,
        powerState = signals.powerState,
        tripIgnition = signals.tripIgnition,
        tripStartTs = signals.tripStartTs,
        ttsReady = signals.ttsReady,
        ttsSpeaking = signals.ttsSpeaking,
        gpsLive = signals.gpsLive,
        gpsAgeMs = signals.gpsAgeMs,
        gpsAccuracyM = signals.gpsAccuracyM,
        seatbeltFL = signals.seatbeltFL,
        seatbeltFR = signals.seatbeltFR,
        seatbeltDistinct = signals.seatbeltDistinct,
        clock = signals.clock,
        overlayShowing = signals.overlayShowing,
        overlayGeometry = signals.overlayGeometry,
        watchArmed = signals.watchArmed,
        watchRunning = signals.watchRunning,
        languageCode = signals.languageCode,
        asrReady = signals.asrReady,
        asrWarm = signals.asrWarm,
        asrRequiresWarm = signals.asrRequiresWarm,
        phoneConnected = signals.phoneConnected,
    )

    /** The current car data: the signal feed first (bench and car), TrackingService as fallback. */
    private fun carData() = runtime.carSignalsFeed.latest.value?.data ?: TrackingService.lastData.value

    /** Call snapshot from an already-read audio state. */
    private fun callSnapshot(audio: SpikeAudioState): SpikeCallState =
        runtime.callProbe.snapshot(audio, runtime.callStatePort, runtime.linkCallState, runtime.linkClient)

    private fun sampleSeatbelt(value: Int?, nowElapsed: Long): List<Int> = synchronized(stateLock) {
        if (value != null) {
            seatbeltSamples.addLast(nowElapsed to value)
            while (seatbeltSamples.isNotEmpty() && nowElapsed - seatbeltSamples.first().first > SEATBELT_WINDOW_MS) {
                seatbeltSamples.removeFirst()
            }
        }
        seatbeltSamples.map { it.second }.distinct()
    }

    private fun trackPower(value: Int?) {
        synchronized(stateLock) {
            if (value == lastPowerState) return@synchronized
            val previous = lastPowerState
            lastPowerState = value
            appendEvent("powerState", transition(previous, value))
        }
    }

    private fun trackIgnition(on: Boolean) {
        synchronized(stateLock) {
            if (on == lastIgnition) return@synchronized
            val previous = lastIgnition
            lastIgnition = on
            appendEvent("ignition", transition(previous, on))
        }
    }

    private fun trackAudioMode(mode: Int) {
        synchronized(stateLock) {
            if (mode == lastAudioMode) return@synchronized
            val previous = lastAudioMode
            lastAudioMode = mode
            appendEvent("audioMode", transition(previous, audioModeName(mode)))
        }
    }

    private fun trackTtsReady(ready: Boolean) {
        synchronized(stateLock) {
            if (ready == lastTtsReady) return@synchronized
            val previous = lastTtsReady
            lastTtsReady = ready
            appendEvent("ttsReady", transition(previous, ready))
        }
    }

    private fun trackGps(live: Boolean, accuracyM: Float?) {
        synchronized(stateLock) {
            if (live == lastGpsLive) return@synchronized
            val previous = lastGpsLive
            lastGpsLive = live
            val accuracy = accuracyM?.let { String.format(Locale.US, "%.1f", it) }?.let { " accuracy=${it}m" }.orEmpty()
            appendEvent("gps", transition(previous, live) + accuracy)
        }
    }

    private fun trackCall(call: SpikeCallState) {
        synchronized(stateLock) {
            val condition = "${call.condition}|mode=${call.audioMode}|telecom=${call.telecomInCall}|link=${call.linkState}"
            if (condition == lastCallCondition) return@synchronized
            val previous = lastCallCondition
            lastCallCondition = condition
            appendEvent("call", if (previous == null) "first $condition" else "$previous -> $condition")
        }
    }

    private fun transition(previous: Any?, current: Any?): String =
        if (previous == null) "first seen=$current" else "$previous -> $current"

    private fun appendEvent(source: String, detail: String) {
        runtime.store.appendEvent(
            SpikeTimelineEvent(
                wallMs = System.currentTimeMillis(),
                elapsedMs = SystemClock.elapsedRealtime(),
                source = source,
                detail = detail.oneLine(),
            ),
        )
    }

    private fun overlayState(): Pair<Boolean, String?> {
        val showing = runCatching { ListeningOverlay.isShowing() }.getOrDefault(false)
        val geometry = runCatching { ListeningOverlay.overlayGeometry.value }.getOrNull()
        val text = geometry?.let { g ->
            "x=${g.x} pillBottomY=${g.pillBottomY} dialogBottomY=${g.dialogBottomY} " +
                "screen=${g.screenWidthPx}x${g.screenHeightPx} density=${g.density} " +
                "pill=[${g.pillRect.x},${g.pillRect.y} ${g.pillRect.width}x${g.pillRect.height}] " +
                "dialog=[${g.dialogRect.x},${g.dialogRect.y} ${g.dialogRect.width}x${g.dialogRect.height}]"
        }
        return showing to text
    }

    // --- Watch loops -----------------------------------------------------------------------

    private suspend fun runCallDetectionWatch(): SpikeDetectionReport {
        val tracker = SpikeCallDetectionTracker()
        val startedAt = SystemClock.elapsedRealtime()
        tracker.start(0L, snapshotNow())
        while (currentCoroutineContext().isActive) {
            delay(CALL_WATCH_SAMPLE_MS)
            val elapsed = SystemClock.elapsedRealtime() - startedAt
            tracker.sample(elapsed, snapshotNow())
            val stop = callWatchStopWithCall
            if (stop != null) return tracker.summary(stop, elapsed)
            if (elapsed >= CALL_WATCH_MAX_MS) return tracker.summary(false, elapsed)
        }
        return tracker.summary(callWatchStopWithCall ?: false, SystemClock.elapsedRealtime() - startedAt)
    }

    private suspend fun runRingAnnounceWatch(): SpikeDetectionReport {
        val tracker = SpikeRingingTracker()
        val startedAt = SystemClock.elapsedRealtime()
        while (currentCoroutineContext().isActive) {
            val elapsed = SystemClock.elapsedRealtime() - startedAt
            val audio = runtime.audioProbe.read()
            val call = callSnapshot(audio)
            val speaking = runCatching { runtime.stage.isSpeaking() || runtime.ttsEngine.speaking.value }
                .getOrDefault(false)
            val windowOpen = runCatching { runtime.stage.isListeningWindowOpen() }.getOrDefault(false)
            val sessionOpen = runCatching { runtime.voiceController.isSessionOpen || runtime.voiceController.sessionActive() }
                .getOrDefault(false)
            val listening = runCatching { runtime.voiceController.listening.value }.getOrDefault(false)
            val overlay = runCatching { ListeningOverlay.isShowing() }.getOrDefault(false)
            val event = tracker.sample(elapsed, call, speaking, windowOpen, sessionOpen, listening, overlay)
            if (event != null) {
                appendEvent("ring", "${elapsed}ms $event mode=${audio.modeName} port=${call.portActive}/${call.portRinging} link=${call.linkState}")
            }
            if (elapsed >= RING_WATCH_MAX_MS) break
            delay(RING_WATCH_SAMPLE_MS)
        }
        val canControl = runCatching { runtime.callControl.canControl() }.getOrDefault(false)
        val voiceAnswer = runCatching { runtime.assistantSettings.callsVoiceAnswer() }.getOrDefault(false)
        return tracker.summary(canControl, voiceAnswer)
    }

    private suspend fun runCallWaitingWatch(): SpikeDetectionReport {
        val tracker = SpikeCallWaitingTracker()
        val startedAt = SystemClock.elapsedRealtime()
        val firstAudio = runtime.audioProbe.read()
        tracker.start(0L, callSnapshot(firstAudio))
        while (currentCoroutineContext().isActive) {
            val elapsed = SystemClock.elapsedRealtime() - startedAt
            val audio = runtime.audioProbe.read()
            val call = callSnapshot(audio)
            val speaking = runCatching { runtime.stage.isSpeaking() || runtime.ttsEngine.speaking.value }
                .getOrDefault(false)
            val windowOpen = runCatching { runtime.stage.isListeningWindowOpen() }.getOrDefault(false)
            val sessionOpen = runCatching { runtime.voiceController.isSessionOpen || runtime.voiceController.sessionActive() }
                .getOrDefault(false)
            val listening = runCatching { runtime.voiceController.listening.value }.getOrDefault(false)
            val overlay = runCatching { ListeningOverlay.isShowing() }.getOrDefault(false)
            val event = tracker.sample(elapsed, call, speaking, windowOpen, sessionOpen, listening, overlay)
            if (event != null) appendEvent("waiting", event)
            if (elapsed >= CALL_WAIT_WATCH_MAX_MS) break
            delay(CALL_WAIT_SAMPLE_MS)
        }
        return tracker.summary()
    }

    private suspend fun runMicOnCall(): SpikeProbeReport = coroutineScope {
        val beforeAudio = runtime.audioProbe.read()
        val beforeCall = callSnapshot(beforeAudio)
        val duringCalls = LinkedHashSet<String>()
        val captureJob = async(Dispatchers.IO) {
            runtime.micProbe.capture(durationMs = MIC_MEASURE_MS, keepFrames = false) { dbfs ->
                _uiState.update { it.copy(micLevelDbfs = dbfs) }
            }
        }
        while (captureJob.isActive) {
            val audio = runtime.audioProbe.read()
            val call = callSnapshot(audio)
            duringCalls += "${audio.modeName}/${call.condition}"
            delay(MIC_ON_CALL_SAMPLE_MS)
        }
        val capture = captureJob.await()
        val afterAudio = runtime.audioProbe.read()
        val afterCall = callSnapshot(afterAudio)
        val outcome = capture.toOutcome()
        val duringCall = duringCalls.any { it.endsWith("/call") || it.endsWith("/ringing+call") }
        val captureOk = capture.error == null && capture.frameCount > 0
        val verdict = when {
            !captureOk -> SpikeVerdict.FAIL
            !duringCall && beforeCall.condition == "idle" && afterCall.condition == "idle" -> SpikeVerdict.CANNOT_MEASURE
            else -> SpikeVerdict.PASS
        }
        _uiState.update { it.copy(mic = outcome) }
        SpikeProbeReport(
            "before[${beforeCall.describe()}] during=[${duringCalls.joinToString(",")}] " +
                "after[${afterCall.describe()}] capture[${outcome.describe(beforeAudio.modeName, beforeAudio.ringerModeName)}]",
            verdict,
        )
    }

    private suspend fun runGuidanceSample(): SpikeProbeReport {
        val startedAt = SystemClock.elapsedRealtime()
        val seen = LinkedHashMap<String, SpikePlaybackConfig>()
        var readable = true
        var error: String? = null
        while (SystemClock.elapsedRealtime() - startedAt < NAV_SAMPLE_MS) {
            val (configs, readError) = runtime.audioProbe.readConfigs()
            if (readError != null) {
                readable = false
                error = readError
            }
            for (config in configs) {
                seen.putIfAbsent("${config.clientUid}/${config.audioSessionId}/${config.usage}/${config.isActive}", config)
            }
            delay(NAV_SAMPLE_INTERVAL_MS)
        }
        val configs = seen.values.toList()
        if (configs.isNotEmpty()) _uiState.update { it.copy(configs = configs) }
        return runtime.audioProbe.evaluateGuidanceSample(configs, readable, NAV_SAMPLE_MS, error)
    }

    private fun snapshotNow(): SpikeCallState = callSnapshot(runtime.audioProbe.read())

    /**
     * Decodes [frames] and records only non-content metadata: each utterance's character
     * length is appended to [utteranceChars] and the returned count is the number of decode
     * failures, timeouts or transcription errors. Recognized text is never kept.
     */
    private suspend fun collectRecognizerEvents(
        frames: List<ShortArray>,
        utteranceChars: MutableList<Int>,
    ): Int {
        var failures = 0
        runCatching {
            withTimeoutOrNull(STT_DECODE_TIMEOUT_MS) {
                runtime.continuousAsr.transcribe(pcmFlow(frames)).collect { event ->
                    when (event) {
                        is ContinuousAsrEvent.Utterance -> utteranceChars += event.text.length
                        is ContinuousAsrEvent.DecodeFailed -> failures++
                        else -> Unit
                    }
                }
            }
        }.onFailure { error ->
            if (error is CancellationException) throw error
            failures++
        }.onSuccess { completed ->
            // A null result is the timeout: say so, otherwise it reads like "no utterance".
            if (completed == null) failures++
        }
        return failures
    }

    private fun pcmFlow(frames: List<ShortArray>) = flow {
        frames.forEach { emit(it) }
        // Trailing silence closes the VAD phrase: collectFrames does not flush on completion.
        repeat(TRAILING_SILENCE_FRAMES) { emit(ShortArray(HeadUnitSpikeMicProbe.FRAME_SAMPLES)) }
    }

    private fun currentLanguage(): VoiceLanguage =
        VoiceLanguage.fromCode(runtime.voicePrefs.getString(VoiceLanguage.PREF_KEY, null))

    @SuppressLint("MissingPermission") // BLUETOOTH is declared; targetSdk 29 legacy permission covers these calls
    private fun pickPhoneDevice(): BluetoothDevice? {
        val adapter = runCatching { BluetoothAdapter.getDefaultAdapter() }.getOrNull() ?: return null
        if (!runCatching { adapter.isEnabled }.getOrDefault(false)) return null
        val bonded = runCatching { adapter.bondedDevices.orEmpty() }.getOrDefault(emptySet())
        if (bonded.isEmpty()) return null
        val connected = runCatching { runtime.pbapContactsSource.connectedAddresses() }.getOrDefault(emptySet())
        val connectedDevice = bonded.firstOrNull { device ->
            val address = runCatching { device.address }.getOrNull()?.uppercase(Locale.ROOT)
            address != null && address in connected
        }
        return connectedDevice ?: bonded.first()
    }

    private fun bootTimestamp(bootTs: Long): String = if (bootTs > 0L) formatDateTime(bootTs) else "none"

    /** Appends one result under a fresh id and mirrors the updated list and verdicts into the screen. */
    private suspend fun record(item: String, value: String, verdict: SpikeVerdict? = null) {
        val updated = withContext(Dispatchers.Default) { runtime.store.addResult(item, value, verdict) }
        _uiState.update { it.copy(results = updated, verdicts = verdictsFrom(updated)) }
    }

    /**
     * Verdict per check, keyed by the number that starts each result's item: the worst among the
     * latest verdicts of the check's items, so one passing sub-item cannot hide another's failure.
     */
    private fun verdictsFrom(results: List<SpikeResult>): Map<Int, SpikeVerdict> =
        results.filter { it.verdict != null }
            .associateBy { it.item.trim() }
            .values
            .groupBy { it.item.trim().substringBefore(' ').toIntOrNull() }
            .mapNotNull { (check, latest) ->
                val worst = latest.mapNotNull { it.verdict }.maxByOrNull(::severity)
                if (check == null || worst == null) null else check to worst
            }
            .toMap()

    private fun severity(verdict: SpikeVerdict): Int = when (verdict) {
        SpikeVerdict.PASS -> 0
        SpikeVerdict.CANNOT_MEASURE -> 1
        SpikeVerdict.FAIL -> 2
    }

    private fun setBusy(busy: SpikeBusy) {
        _uiState.update { it.copy(busy = busy) }
    }

    private companion object {
        const val POLL_MS = 500L
        const val MIC_MEASURE_MS = 3_000L
        const val MIC_ON_CALL_SAMPLE_MS = 200L
        const val STT_CAPTURE_MS = 5_000L
        const val STT_DECODE_TIMEOUT_MS = 20_000L
        const val TRAILING_SILENCE_FRAMES = 20
        const val SEATBELT_WINDOW_MS = 5_000L
        const val TIMELINE_SUMMARY_EVENTS = 24
        const val NAV_SAMPLE_MS = 10_000L
        const val NAV_SAMPLE_INTERVAL_MS = 250L
        const val CALL_WATCH_SAMPLE_MS = 200L
        const val CALL_WATCH_MAX_MS = 120_000L
        const val RING_WATCH_SAMPLE_MS = 100L
        const val RING_WATCH_MAX_MS = 30_000L
        const val CALL_WAIT_SAMPLE_MS = 200L
        const val CALL_WAIT_WATCH_MAX_MS = 45_000L
        const val BLUETOOTH_WATCH_MS = 30_000L
        const val CHECK_CALL_DETECT = 13
        const val CHECK_BLUETOOTH = 14
        const val CHECK_ANNOUNCE = 15
        const val CHECK_WAITING = 17
    }
}
