package com.bydmate.app.ui.debug

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.media.AudioManager
import android.os.Process
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bydmate.app.R
import com.bydmate.app.agent.contacts.PbapContactsSource
import com.bydmate.app.data.trips.TripRecorder
import com.bydmate.app.service.BootReceiver
import com.bydmate.app.service.TrackingService
import com.bydmate.app.voice.ContinuousAsr
import com.bydmate.app.voice.ContinuousAsrEvent
import com.bydmate.app.voice.TtsEngine
import com.bydmate.app.voice.VoiceLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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
import java.util.Locale

/**
 * Debug-only view model for the head-unit spike (plan Section 6.2 P8-S2, checks 1-12).
 *
 * [pollWhileVisible] is driven by the screen lifecycle: it polls the live signals every
 * [POLL_MS] (audio mode, active playback configurations, `powerState`, TripRecorder ignition,
 * TTS readiness, GPS fix, `seatbeltFL`, clock), records transitions into the persistent timeline
 * of check 5 and computes the check-10 sleep observation on each screen entry. Each check has one
 * action that appends a copyable result line; callers put the condition in the item key so paired
 * recordings (ringing vs call, buckled vs unbuckled) stay separate. Nothing here is wired into a
 * production feature.
 *
 * Deliberately not annotated `@HiltViewModel`: that annotation binds the class into the release
 * `ViewModelComponent` regardless of `BuildConfig.DEBUG`. The screen builds it from
 * [HeadUnitSpikeEntryPoint] instead.
 */
@Suppress("TooManyFunctions") // one debug screen: one probe action per check of Section 6.2 P8-S2
class HeadUnitSpikeViewModel(
    private val context: Context,
    private val ttsEngine: TtsEngine,
    private val continuousAsr: ContinuousAsr,
    private val tripRecorder: TripRecorder,
    private val pbapContactsSource: PbapContactsSource,
) : ViewModel() {

    /** Everything the spike screen renders. */
    data class UiState(
        val audio: SpikeAudioState = SpikeAudioState(),
        val configs: List<SpikePlaybackConfig> = emptyList(),
        val configsError: String? = null,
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
        val sleep: SpikeSleepObservation? = null,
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

    private val store = HeadUnitSpikeStore(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val audioProbe = HeadUnitSpikeAudioProbe(audioManager, Process.myUid())
    private val micProbe = HeadUnitSpikeMicProbe()
    private val clockProbe = HeadUnitSpikeClockProbe(context)
    private val voicePrefs = context.getSharedPreferences(VOICE_PREFS, Context.MODE_PRIVATE)

    private var results: List<SpikeResult> = store.results()
    private var timeline: List<SpikeTimelineEvent> = store.timeline()

    private val _uiState = MutableStateFlow(UiState(results = results, timeline = timeline.reversed()))
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    // Guards the plain fields shared between the poll coroutine (Dispatchers.Default) and the
    // main-thread actions: results, timeline, the transition memory, the seatbelt samples and the
    // last-seen anchor. _uiState and SharedPreferences are thread-safe on their own.
    private val stateLock = Any()

    private var lastPowerState: Int? = null
    private var lastIgnition: Boolean? = null
    private var lastAudioMode: Int? = null
    private var lastTtsReady: Boolean? = null
    private var lastGpsLive: Boolean? = null
    private var lastSeenSavedElapsed = 0L
    private var firstObservationDone = false
    private val seatbeltSamples = ArrayDeque<Pair<Long, Int>>()

    /**
     * Polls the live signals while the spike screen is visible and returns when the caller
     * cancels it (lifecycle below STARTED or the screen leaves the composition).
     *
     * Each call re-reads the previous last-seen anchor and computes the sleep observation of
     * check 10, then stores a fresh anchor; the `finally` block stores the anchor again at the
     * moment the screen goes away, so the next open measures the time the car was off. The reads
     * run on [Dispatchers.Default]: they hit binders, preferences, reflection and the recognizer
     * route, which must not run on the main thread.
     */
    suspend fun pollWhileVisible() {
        observePreviousSeen()
        try {
            while (currentCoroutineContext().isActive) {
                withContext(Dispatchers.Default) { refresh() }
                delay(POLL_MS)
            }
        } finally {
            saveSeenNow()
        }
    }

    /** Starts the TTS probe (check 1) and samples playback configurations while it speaks (12). */
    fun speakTestPhrase() {
        if (_uiState.value.busy != SpikeBusy.NONE) return
        viewModelScope.launch {
            setBusy(SpikeBusy.TTS)
            val audio = audioProbe.read()
            val ready = runCatching { ttsEngine.isReady() }.getOrDefault(false)
            val enqueued = runCatching { ttsEngine.speak(TTS_TEST_PHRASE) }.getOrDefault(false)
            record("1 TTS speak ${audio.modeName}", "ready=$ready enqueued=$enqueued ${audio.describe()}")
            // Nothing was enqueued: sampling would only spin until the deadline.
            val seen = if (enqueued) sampleDuringSpeech() else emptyList()
            val own = seen.filter { it.isOwnUid }
            val guidance = seen.filter { it.isNavigationGuidance && !it.isOwnUid }
            val probe = SpikeTtsProbe(
                ready = ready,
                enqueued = enqueued,
                ownConfigSeen = own.isNotEmpty(),
                ownUids = own.map { it.clientUid }.distinct(),
                ownUsages = own.map { it.usageName }.distinct(),
                ownSessions = own.map { it.audioSessionId }.distinct(),
                guidanceSeen = guidance.isNotEmpty(),
                guidanceUids = guidance.map { it.clientUid }.distinct(),
                guidanceSessions = guidance.map { it.audioSessionId }.distinct(),
            )
            _uiState.update { it.copy(ttsProbe = probe) }
            record("12 own-vs-guidance guidance=${probe.guidanceSeen}", probe.describe())
            setBusy(SpikeBusy.NONE)
        }
    }

    /** Records whether the user heard the last test phrase, stamped with the current audio mode. */
    fun recordTtsHeard(heard: Boolean) {
        val audio = audioProbe.read()
        record("1 TTS heard ${audio.modeName}", "heard=${if (heard) "yes" else "no"} ${audio.describe()}")
    }

    /** Measures the mic level for [MIC_MEASURE_MS] (check 2) and records it with the audio mode. */
    fun measureMic() {
        if (_uiState.value.busy != SpikeBusy.NONE) return
        viewModelScope.launch {
            setBusy(SpikeBusy.MIC)
            val capture = withContext(Dispatchers.IO) {
                micProbe.capture(durationMs = MIC_MEASURE_MS, keepFrames = false) { dbfs ->
                    _uiState.update { it.copy(micLevelDbfs = dbfs) }
                }
            }
            val audio = audioProbe.read()
            val outcome = capture.toOutcome()
            _uiState.update { it.copy(mic = outcome) }
            record("2 mic level ${audio.modeName}", outcome.describe(audio.modeName, audio.ringerModeName))
            setBusy(SpikeBusy.NONE)
        }
    }

    /** Captures speech and runs it through the STT route picked for the current language (check 2). */
    fun captureAndRecognize() {
        if (_uiState.value.busy != SpikeBusy.NONE) return
        viewModelScope.launch {
            setBusy(SpikeBusy.STT)
            val audio = audioProbe.read()
            val language = currentLanguage()
            val capture = withContext(Dispatchers.IO) {
                micProbe.capture(durationMs = STT_CAPTURE_MS, keepFrames = true)
            }
            val ready = runCatching { continuousAsr.isReady() }.getOrDefault(false)
            val utterances = ArrayList<String>()
            val failures = ArrayList<String>()
            if (ready && capture.error == null) {
                // The local engine loads its model and decodes inline in the collector: keep it off main.
                withContext(Dispatchers.Default) {
                    collectRecognizerEvents(capture.frames, utterances, failures)
                }
            }
            val outcome = SpikeSttOutcome(
                sourceName = capture.sourceName,
                peakDbfs = capture.peakDbfs,
                ready = ready,
                language = language.code,
                utterances = utterances,
                failures = failures,
                modeName = audio.modeName,
                error = capture.error,
            )
            _uiState.update { it.copy(stt = outcome) }
            record("2 stt (${language.code}) ${audio.modeName}", outcome.describe())
            setBusy(SpikeBusy.NONE)
        }
    }

    /** Records the active playback configurations as seen right now (check 3). */
    fun recordPlaybackConfigs() {
        val audio = audioProbe.read()
        val (configs, error) = audioProbe.readConfigs()
        val nav = configs.filter { it.isNavigationGuidance }
        val item = "3 playback nav=${nav.isNotEmpty()} ${audio.modeName}"
        val value = if (error != null) {
            "configsError=$error ${audio.describe()}"
        } else {
            "count=${configs.size} navGuidance=${nav.size} navGuidanceOwn=${nav.count { it.isOwnUid }} " +
                "${audio.describe()} entries=[${configs.joinToString("; ") { it.short() }}]"
        }
        record(item, value)
    }

    /** Records the current AudioManager mode, ringer mode and flags (check 4). */
    fun recordAudioMode() {
        val audio = audioProbe.read()
        record("4 audio mode ${audio.modeName}", audio.describe())
    }

    /** Records the current start-timeline summary and the newest transition events (check 5). */
    fun recordTimelineSummary() {
        val state = _uiState.value
        val bootPrefs = context.getSharedPreferences(BootReceiver.PREFS_NAME, Context.MODE_PRIVATE)
        val bootTs = bootPrefs.getLong(BootReceiver.KEY_LAST_BOOT_TS, 0L)
        val bootMethod = bootPrefs.getString(BootReceiver.KEY_LAST_BOOT_METHOD, null).orEmpty()
        val events = synchronized(stateLock) { timeline }
        val recent = events.takeLast(TIMELINE_SUMMARY_EVENTS).joinToString(" ; ") { event ->
            "${formatClock(event.wallMs)} +${event.elapsedMs / 1000}s ${event.source}: ${event.detail}"
        }
        record(
            "5 timeline",
            "powerState=${state.powerState} tripIgnition=${state.tripIgnition} tripStartTs=${state.tripStartTs} " +
                "ttsReady=${state.ttsReady} gpsLive=${state.gpsLive} gpsAgeMs=${state.gpsAgeMs} " +
                "bootTs=${bootTimestamp(bootTs)} bootMethod=$bootMethod events=${events.size} recent=[$recent]",
        )
    }

    /** Drops the persisted timeline. */
    fun clearTimeline() {
        synchronized(stateLock) {
            timeline = emptyList()
            store.clearTimeline()
        }
        _uiState.update { it.copy(timeline = emptyList()) }
    }

    /** Runs the Android Keystore AES-256-GCM round trip (check 6). */
    fun runKeystoreProbe() {
        if (_uiState.value.busy != SpikeBusy.NONE) return
        viewModelScope.launch {
            setBusy(SpikeBusy.KEYSTORE)
            val outcome = withContext(Dispatchers.IO) { HeadUnitSpikeKeystoreProbe.run() }
            _uiState.update { it.copy(keystore = outcome) }
            record("6 keystore", "ok=${outcome.ok} ${outcome.summary}")
            setBusy(SpikeBusy.NONE)
        }
    }

    /** Records the current clock, time zone and boot-derived times (check 7). */
    fun recordClock() {
        val clock = clockProbe.read()
        _uiState.update { it.copy(clock = clock) }
        record("7 clock", clock.describe())
    }

    /** Pulls `mch.vcf`, `ich.vcf` and `och.vcf` from the phone over PBAP (check 8). */
    fun pullCallHistory() {
        if (_uiState.value.busy != SpikeBusy.NONE) return
        viewModelScope.launch {
            setBusy(SpikeBusy.PBAP)
            try {
                runCatching {
                    val device = pickPhoneDevice()
                    if (device == null) {
                        record("8 PBAP", "no bonded phone or Bluetooth off")
                    } else {
                        val reports = HeadUnitSpikePbapProbe.pullCallHistory(device)
                        reports.forEach { report ->
                            record("8 PBAP ${report.path.substringAfterLast('/')}", report.describe())
                        }
                        _uiState.update { it.copy(pbap = reports) }
                    }
                }.onFailure { error ->
                    if (error is CancellationException) throw error
                    record("8 PBAP", "failed ${error.javaClass.simpleName}: ${error.message}")
                }
            } finally {
                setBusy(SpikeBusy.NONE)
            }
        }
    }

    /** Records `seatbeltFL` together with the belt state the user physically has (check 9). */
    fun recordSeatbelt(buckled: Boolean) {
        val state = _uiState.value
        val data = TrackingService.lastData.value
        record(
            "9 seatbeltFL ${if (buckled) "buckled" else "unbuckled"}",
            "state=${if (buckled) "buckled" else "unbuckled"} value=${data?.seatbeltFL} " +
                "seatbeltFR=${data?.seatbeltFR} distinctLast5s=${state.seatbeltDistinct} " +
                "powerState=${data?.powerState}",
        )
    }

    /** Records the sleep observation between the previous spike open and now (check 10). */
    fun recordSleep() {
        val sleep = _uiState.value.sleep
        record("10 sleep", sleep?.describe() ?: "no previous observation; reopen after the car was off")
    }

    /** Opens a second RFCOMM channel next to an open pull to the same phone (check 11). */
    fun runRfcommCoexistence() {
        if (_uiState.value.busy != SpikeBusy.NONE) return
        viewModelScope.launch {
            setBusy(SpikeBusy.RFCOMM)
            try {
                runCatching {
                    val device = pickPhoneDevice()
                    if (device == null) {
                        record("11 rfcomm", "no bonded phone or Bluetooth off")
                    } else {
                        val report = HeadUnitSpikePbapProbe.coexistence(device)
                        _uiState.update { it.copy(rfcomm = report) }
                        record("11 rfcomm", report.describe())
                    }
                }.onFailure { error ->
                    if (error is CancellationException) throw error
                    record("11 rfcomm", "failed ${error.javaClass.simpleName}: ${error.message}")
                }
            } finally {
                setBusy(SpikeBusy.NONE)
            }
        }
    }

    /** Copies the compact results block to the clipboard for plan Section 11. */
    fun copyResults() {
        val snapshot = synchronized(stateLock) { results }
        val lines = snapshot.joinToString("\n") { "${it.item}: ${it.value}" }
        val text = "Head-unit spike results (P8-S2)\n$lines"
        runCatching {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Head-unit spike results", text))
        }
        _uiState.update {
            it.copy(status = context.getString(R.string.spike_status_copied, snapshot.size))
        }
    }

    /** Drops every recorded result. */
    fun clearResults() {
        synchronized(stateLock) {
            results = emptyList()
            store.clearResults()
        }
        _uiState.update {
            it.copy(results = emptyList(), status = context.getString(R.string.spike_status_cleared))
        }
    }

    private fun observePreviousSeen() {
        val nowWall = System.currentTimeMillis()
        val nowElapsed = SystemClock.elapsedRealtime()
        val nowUptime = SystemClock.uptimeMillis()
        val (previous, isFirst) = synchronized(stateLock) {
            val seenBefore = store.lastSeen()
            store.saveSeen(SpikeSeen(nowWall, nowElapsed, nowUptime))
            lastSeenSavedElapsed = nowElapsed
            val first = !firstObservationDone
            firstObservationDone = true
            seenBefore to first
        }
        val sleep = previous?.let { seen ->
            val elapsedDelta = nowElapsed - seen.elapsedMs
            val rebooted = elapsedDelta < 0
            val uptimeDelta = nowUptime - seen.uptimeMs
            SpikeSleepObservation(
                previousWallMs = seen.wallMs,
                previousElapsedMs = seen.elapsedMs,
                previousUptimeMs = seen.uptimeMs,
                wallDeltaMs = nowWall - seen.wallMs,
                elapsedDeltaMs = elapsedDelta,
                uptimeDeltaMs = uptimeDelta,
                sleepMs = if (rebooted) 0L else (elapsedDelta - uptimeDelta).coerceAtLeast(0L),
                rebooted = rebooted,
            )
        }
        _uiState.update { it.copy(sleep = sleep) }
        if (!isFirst) return
        appendEvent(
            "process",
            "first spike access: elapsedMs=${SpikeProcessClock.startedElapsedMs} " +
                "uptimeMs=${SpikeProcessClock.startedUptimeMs} wall=${formatDateTime(SpikeProcessClock.startedWallMs)}",
        )
        appendEvent("boot", "deviceBootWall=${formatDateTime(nowWall - nowElapsed)} elapsedMs=$nowElapsed")
        val bootPrefs = context.getSharedPreferences(BootReceiver.PREFS_NAME, Context.MODE_PRIVATE)
        val bootTs = bootPrefs.getLong(BootReceiver.KEY_LAST_BOOT_TS, 0L)
        val bootMethod = bootPrefs.getString(BootReceiver.KEY_LAST_BOOT_METHOD, null).orEmpty()
        val chain = bootPrefs.getString(BootReceiver.KEY_CHAIN_LOG, "").orEmpty().lines().takeLast(3).joinToString(" / ")
        appendEvent("boot_log", "lastBoot=${bootTimestamp(bootTs)} method=$bootMethod chain=[$chain]")
    }

    /** Formats a recorded boot timestamp, or `none` when the boot log has none yet. */
    private fun bootTimestamp(bootTs: Long): String = if (bootTs > 0L) formatDateTime(bootTs) else "none"

    private fun refresh() {
        val audio = audioProbe.read()
        val (configs, configsError) = audioProbe.readConfigs()
        val data = TrackingService.lastData.value
        val openTrip = tripRecorder.open
        val ttsReady = runCatching { ttsEngine.isReady() }.getOrDefault(false)
        val ttsSpeaking = runCatching { ttsEngine.speaking.value || ttsEngine.audible() }.getOrDefault(false)
        val fix = TrackingService.lastLocationFix
        val location = fix?.location
        val clock = clockProbe.read()
        val distinctSeatbelts = sampleSeatbelt(data?.seatbeltFL, clock.elapsedMs)
        trackPower(data?.powerState)
        trackIgnition(openTrip != null)
        trackAudioMode(audio.mode)
        trackTtsReady(ttsReady)
        trackGps(fix?.isLive == true, location?.accuracy)
        saveSeenPeriodically(clock)
        val timelineView = synchronized(stateLock) { timeline.reversed() }
        _uiState.update { state ->
            state.copy(
                audio = audio,
                configs = configs,
                configsError = configsError,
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
                timeline = timelineView,
                languageCode = currentLanguage().code,
                asrReady = runCatching { continuousAsr.isReady() }.getOrDefault(false),
                asrWarm = runCatching { continuousAsr.isWarm() }.getOrDefault(false),
                asrRequiresWarm = runCatching { continuousAsr.requiresWarmBeforeListening() }.getOrDefault(false),
                phoneConnected = runCatching { pbapContactsSource.isPhoneConnected() }.getOrDefault(false),
            )
        }
    }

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

    private fun transition(previous: Any?, current: Any?): String =
        if (previous == null) "first seen=$current" else "$previous -> $current"

    private fun appendEvent(source: String, detail: String) {
        val event = SpikeTimelineEvent(
            wallMs = System.currentTimeMillis(),
            elapsedMs = SystemClock.elapsedRealtime(),
            source = source,
            detail = detail,
        )
        synchronized(stateLock) {
            timeline = store.appendEvent(event)
        }
    }

    private fun saveSeenNow() {
        saveSeen(clockProbe.read())
    }

    private fun saveSeenPeriodically(clock: SpikeClockState) {
        synchronized(stateLock) {
            if (clock.elapsedMs - lastSeenSavedElapsed < SEEN_SAVE_INTERVAL_MS) return@synchronized
            saveSeen(clock)
        }
    }

    private fun saveSeen(clock: SpikeClockState) {
        synchronized(stateLock) {
            lastSeenSavedElapsed = clock.elapsedMs
            store.saveSeen(SpikeSeen(clock.nowMs, clock.elapsedMs, clock.uptimeMs))
        }
    }

    private suspend fun sampleDuringSpeech(): List<SpikePlaybackConfig> {
        val seen = LinkedHashMap<String, SpikePlaybackConfig>()
        val deadline = SystemClock.elapsedRealtime() + TTS_SAMPLE_MAX_MS
        var sawSpeaking = false
        var quietSince: Long? = null
        while (SystemClock.elapsedRealtime() < deadline) {
            val speaking = runCatching { ttsEngine.speaking.value || ttsEngine.audible() }.getOrDefault(false)
            if (speaking) {
                sawSpeaking = true
                quietSince = null
            } else if (sawSpeaking) {
                val quiet = quietSince
                if (quiet == null) quietSince = SystemClock.elapsedRealtime()
                else if (SystemClock.elapsedRealtime() - quiet >= TTS_QUIET_GRACE_MS) break
            }
            audioProbe.readConfigs().first.forEach { config ->
                val key = "${config.clientUid}|${config.audioSessionId}|${config.usage}|${config.isActive}"
                if (!seen.containsKey(key)) seen[key] = config
            }
            delay(TTS_SAMPLE_INTERVAL_MS)
        }
        return seen.values.toList()
    }

    private suspend fun collectRecognizerEvents(
        frames: List<ShortArray>,
        utterances: MutableList<String>,
        failures: MutableList<String>,
    ) {
        runCatching {
            withTimeoutOrNull(STT_DECODE_TIMEOUT_MS) {
                continuousAsr.transcribe(pcmFlow(frames)).collect { event ->
                    when (event) {
                        is ContinuousAsrEvent.Utterance -> utterances += event.text
                        is ContinuousAsrEvent.DecodeFailed -> failures += event.reason
                        else -> Unit
                    }
                }
            }
        }.onFailure { error ->
            if (error is CancellationException) throw error
            failures += "transcribe: ${error.javaClass.simpleName}"
        }.onSuccess { completed ->
            // A null result is the timeout: say so, otherwise it reads like "no utterance".
            if (completed == null) failures += "decode timeout ${STT_DECODE_TIMEOUT_MS}ms"
        }
    }

    private fun pcmFlow(frames: List<ShortArray>) = flow {
        frames.forEach { emit(it) }
        // Trailing silence closes the VAD phrase: collectFrames does not flush on completion.
        repeat(TRAILING_SILENCE_FRAMES) { emit(ShortArray(HeadUnitSpikeMicProbe.FRAME_SAMPLES)) }
    }

    private fun currentLanguage(): VoiceLanguage =
        VoiceLanguage.fromCode(voicePrefs.getString(VoiceLanguage.PREF_KEY, null))

    @SuppressLint("MissingPermission") // BLUETOOTH is declared; targetSdk 29 legacy permission covers these calls
    private fun pickPhoneDevice(): BluetoothDevice? {
        val adapter = runCatching { BluetoothAdapter.getDefaultAdapter() }.getOrNull() ?: return null
        if (!runCatching { adapter.isEnabled }.getOrDefault(false)) return null
        val bonded = runCatching { adapter.bondedDevices.orEmpty() }.getOrDefault(emptySet())
        if (bonded.isEmpty()) return null
        val connected = runCatching { pbapContactsSource.connectedAddresses() }.getOrDefault(emptySet())
        val connectedDevice = bonded.firstOrNull { device ->
            val address = runCatching { device.address }.getOrNull()?.uppercase(Locale.ROOT)
            address != null && address in connected
        }
        return connectedDevice ?: bonded.first()
    }

    private fun record(item: String, value: String) {
        val updated = synchronized(stateLock) {
            store.addResult(SpikeResult(item, value)).also { results = it }
        }
        _uiState.update { it.copy(results = updated) }
    }

    private fun setBusy(busy: SpikeBusy) {
        _uiState.update { it.copy(busy = busy) }
    }

    private companion object {
        const val PREFS_NAME = "spike_head_unit"
        const val VOICE_PREFS = "voice"
        const val POLL_MS = 500L
        const val MIC_MEASURE_MS = 3_000L
        const val STT_CAPTURE_MS = 5_000L
        const val STT_DECODE_TIMEOUT_MS = 20_000L
        const val TRAILING_SILENCE_FRAMES = 20
        const val TTS_TEST_PHRASE = "Head-unit spike test. One, two, three."
        const val TTS_SAMPLE_MAX_MS = 10_000L
        const val TTS_SAMPLE_INTERVAL_MS = 250L
        const val TTS_QUIET_GRACE_MS = 1_000L
        const val SEATBELT_WINDOW_MS = 5_000L
        const val SEEN_SAVE_INTERVAL_MS = 10_000L
        const val TIMELINE_SUMMARY_EVENTS = 24
    }
}
