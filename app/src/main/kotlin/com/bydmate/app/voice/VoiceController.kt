package com.bydmate.app.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.bydmate.app.R
import com.bydmate.app.agent.LlmConnectionPrewarmer
import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.memory.MemoryStore
import com.bydmate.app.assistant.ports.NavigatorAppsPort
import com.bydmate.app.assistant.ports.RouteLaunchFailure
import com.bydmate.app.assistant.ports.RouteLaunchOutcome
import com.bydmate.app.assistant.services.ContactsPrewarmer
import com.bydmate.app.assistant.services.HomeWorkSlot
import com.bydmate.app.assistant.services.RouteStarter
import com.bydmate.app.assistant.signals.CallActivityProbe
import com.bydmate.app.assistant.stage.ListeningMode
import com.bydmate.app.assistant.stage.ListeningOutput
import com.bydmate.app.assistant.stage.StripCallSignals
import com.bydmate.app.assistant.voice.AnswerMatcher
import com.bydmate.app.assistant.voice.AssistantVoiceBridge
import com.bydmate.app.assistant.voice.SessionOpenResult
import com.bydmate.app.assistant.voice.VoiceSessionPort
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.VoiceFireResult
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.diagnostics.AudioMonitor
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.ui.overlay.ListeningOverlay
import com.bydmate.app.util.AppStrings
import com.bydmate.app.util.appLocalizedContext
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
@Suppress("LargeClass", "TooManyFunctions") // the whole voice session: capture marks, ASR events, routing, Stage listening port
class VoiceController @Inject @Suppress("LongParameterList") constructor( // Hilt-injected dependencies
    private val audioCapture: AudioCapture,
    private val actionDispatcher: ActionDispatcher,
    private val earcon: VoiceEarcon,
    private val gate: VoiceGate,
    private val automationEngine: AutomationEngine,
    private val automationResolver: VoiceAutomationResolver,
    @ApplicationContext private val context: Context,
    private val ttsEngine: TtsEngine,
    private val journal: VoiceJournal,
    private val continuousAsr: ContinuousAsr,
    private val agentIdentity: () -> AgentIdentity,
    private val ttsModelManager: TtsModelManager,
    private val ruStressMarker: RuStressMarker,
    private val selectedTtsVoice: () -> TtsVoice,
    private val appStrings: AppStrings,
    private val echoFilter: SelfEchoFilter = SelfEchoFilter(),
    private val autoVoiceDuck: AutoVoiceDuck = AutoVoiceDuck.OFF,
) : VoiceSessionPort {
    // Method injection too; null in tests that do not care, so the session start just skips it.
    @Volatile private var voiceModelDownloads: VoiceModelDownloads? = null

    @Inject
    internal fun injectVoiceModelDownloads(downloads: VoiceModelDownloads) {
        voiceModelDownloads = downloads
    }

    @Volatile private var voiceSamples: VoiceSamples? = null

    @Inject
    internal fun injectVoiceSamples(samples: VoiceSamples) {
        voiceSamples = samples
    }

    // Method injection too; null in tests that do not care, so offline commands keep their
    // generic command without a saved comfort preference.
    @Volatile private var memoryStore: MemoryStore? = null

    @Inject
    internal fun injectMemoryStore(store: MemoryStore) {
        memoryStore = store
    }

    // v2 route-start and navigator-app services (Section 4.13, Section 4.17); null in tests that
    // do not inject them, where the offline navigation commands report a failure instead.
    @Volatile private var routeStarter: RouteStarter? = null

    @Inject
    internal fun injectRouteStarter(starter: RouteStarter) {
        routeStarter = starter
    }

    @Volatile private var navigatorApps: NavigatorAppsPort? = null

    @Inject
    internal fun injectNavigatorApps(apps: NavigatorAppsPort) {
        navigatorApps = apps
    }

    // Method injection too; null in tests that do not care, which keeps the media policy dormant
    // there and leaves every existing constructor call intact.
    @Volatile private var mediaCoordinator: AssistantMediaCoordinator? = null

    @Inject
    internal fun injectAssistantMediaCoordinator(coordinator: AssistantMediaCoordinator) {
        mediaCoordinator = coordinator
    }

    // Method injection too; null in tests that do not inject it, where offline commands skip the
    // `local command` event for the next live turn (Section 4.17).
    @Volatile private var assistantEngine: AssistantEngine? = null

    @Inject
    internal fun injectAssistantEngine(engine: AssistantEngine) {
        assistantEngine = engine
    }

    // Method injection: attaches this controller's VoiceSessionPort to the bridge once, here, at
    // construction, and keeps the bridge so routing can ask whether a ringing call owns the
    // utterance (CLL-02). Tests construct the controller directly and simply never attach a bridge.
    @Volatile
    private var assistantBridge: AssistantVoiceBridge? = null

    @Inject
    internal fun injectAssistantVoiceBridge(bridge: AssistantVoiceBridge) {
        assistantBridge = bridge
        bridge.attachSession(this)
    }

    // Method injection too; null in tests that do not inject it, where push-to-talk skips the
    // LLM connection prewarm so unit tests make no network call.
    @Volatile private var llmConnectionPrewarmer: LlmConnectionPrewarmer? = null

    @Inject
    internal fun injectLlmConnectionPrewarmer(prewarmer: LlmConnectionPrewarmer) {
        llmConnectionPrewarmer = prewarmer
    }

    // Method injection; null in tests that do not inject it, where a session start skips the
    // Bluetooth phonebook prewarm (D1.5).
    @Volatile private var contactsPrewarmer: ContactsPrewarmer? = null

    @Inject
    internal fun injectContactsPrewarmer(prewarmer: ContactsPrewarmer) {
        contactsPrewarmer = prewarmer
    }

    // Test seam: dispatcher of the controller's process-lifetime scope. The scope is created
    // lazily on first use so tests can swap in a virtual-time dispatcher right after construction;
    // a later write has no effect. Production keeps the default.
    internal var coroutineDispatcher: CoroutineDispatcher = Dispatchers.Default

    /** Closed-vocabulary matcher: an accepted answer outranks the prompt's words in the echo filter (CLL-07). */
    private val answerMatcher = AnswerMatcher()

    // Process-lifetime scope (@Singleton): intentionally never cancelled.
    private val scope: CoroutineScope by lazy { CoroutineScope(SupervisorJob() + coroutineDispatcher) }
    private val _state = MutableStateFlow<VoiceUiState>(VoiceUiState.Idle)
    val state: StateFlow<VoiceUiState> = _state.asStateFlow()

    // Continuous session indicator (Wave B), consumed by the listening-widget UI. Distinct from
    // [state], which flashes each utterance's terminal outcome and resets independently.
    private val _listening = MutableStateFlow(false)
    val listening: StateFlow<Boolean> = _listening.asStateFlow()

    // --- VoiceSessionPort: streams the attached AssistantVoiceBridge collects (Section 4.10) ---

    private val _utterances = MutableSharedFlow<String>(extraBufferCapacity = PORT_BUFFER)
    /** Final utterances no local resolver claimed, one per v2 turn request. */
    override val utterances: SharedFlow<String> = _utterances.asSharedFlow()

    private val _bargeIns = MutableSharedFlow<Unit>(extraBufferCapacity = PORT_BUFFER)
    /** PTT pressed while our own TTS is audible: the bridge cancels the turn and interrupts the Stage. */
    override val bargeIns: SharedFlow<Unit> = _bargeIns.asSharedFlow()

    private val _localUtterances = MutableSharedFlow<Unit>(extraBufferCapacity = PORT_BUFFER)
    /** An utterance an offline command claimed: the bridge drops the Stage's window it would truncate. */
    override val localUtterances: Flow<Unit> = _localUtterances.asSharedFlow()

    override val isSessionOpen: Boolean get() = sessionJob != null

    private val _sessionEnded = MutableSharedFlow<Unit>(extraBufferCapacity = PORT_BUFFER)
    /** Emitted once per continuous session, before the teardown cancels its jobs. */
    override val sessionEnded: SharedFlow<Unit> = _sessionEnded.asSharedFlow()

    private val _driverSpeaking = MutableStateFlow(false)
    /** True from speech start until the segment's utterance or silence tick. */
    override val driverSpeaking: StateFlow<Boolean> = _driverSpeaking.asStateFlow()

    private val busy = AtomicBoolean(false)
    @Volatile private var sessionJob: Job? = null
    // Android 10 head units: the press is waiting for the ASR warm-up (startContinuousSessionWhenWarm).
    @Volatile private var warmupJob: Job? = null
    @Volatile private var routingJob: Job? = null
    // Parent of the session's routing jobs: cancelling its children cancels the whole chain.
    @Volatile private var routingParent: Job? = null
    // Makes "is this still the last routing job" and the reset that follows one step.
    private val routingLock = Any()

    /** The utterance being routed: when routing started (dispatch latency in the journal) and its
     *  trace event, the cause of everything the turn does. [heardId] is set by [heard]. */
    private data class Turn(val startedAtMs: Long = 0L, val heardId: Long = 0L)
    @Volatile private var turn = Turn()

    // Trace event of the running continuous session, and why it is being stopped.
    @Volatile private var sessionTraceId = 0L
    @Volatile private var stopReason: String? = null

    /**
     * Returns true when any voice session is active: the continuous GigaAM session (sets both
     * _listening and busy for its whole duration), or the brief window the "model not ready"
     * branch of onPttPressed() holds busy while it journals and announces the failure.
     * Used by VoiceAutomationActions to gate speak/agent_query actions.
     */
    fun sessionActive(): Boolean = listening.value || busy.get()

    /** Test seams, same rationale as [lastSpeakingSeenMs]: deterministic await conditions
     *  instead of fixed sleeps, no public API surface added. */
    internal fun routingJobForTest(): Job? = routingJob
    internal fun warmupJobForTest(): Job? = warmupJob
    // Hard-stop contract: orb press (stopContinuousSession) cancels routingJob immediately.
    // A vehicle-write unit that has already started runs to completion regardless — VehicleApiImpl
    // wraps composite (window fan-out, fridge preset) and seat (switch+level) write sequences in
    // withContext(NonCancellable), so a cancellation mid-sequence can never leave the car
    // half-commanded. The flag also keeps SpeechStart from clobbering the Thinking state while a
    // routing child is in flight.
    @Volatile private var processingUtterance = false
    private val stopRequested = AtomicBoolean(false)
    // Guards the one sessionEnded emission per session: stopContinuousSession, the session's
    // finally and the never-entered teardown all pass through it.
    @Volatile private var sessionEndedOnce: AtomicBoolean? = null
    // Stage listening window (applyListening(Listen)): the generation invalidates an older
    // window's scheduled close; listenWindowJob closes the session when the current window runs
    // out; silenceResetPending makes the capture coroutine restart its silence auto-stop.
    // listenMode is the mode of the open window: an agent question (QUESTION, or a visible list
    // or confirmation card: CARD) outranks the local resolvers in routeUtterance.
    // listenLock serialises these fields between the Stage thread (applyListening), the capture
    // thread (ASR SpeechStart / our TTS audible start) and the routing coroutine (routeUtterance).
    private val listenLock = Any()
    private val listenGeneration = AtomicLong(0L)
    @Volatile private var listenWindowJob: Job? = null
    @Volatile private var silenceResetPending = false
    @Volatile private var listenMode: ListeningMode? = null
    // Length of the open window, and of a window held by ASR SpeechStart that no utterance has
    // replaced yet (0 = none): the silence tick that follows a noise segment restarts it
    // (resumeSuspendedListeningWindow). Guarded by listenLock.
    private var listenWindowMs = 0L
    private var suspendedWindowMs = 0L
    // Pending arm of the follow-up window after a spoken offline-command reply (see
    // armFollowUpWindow). Guarded by listenLock; deliberately NOT cancelled by
    // clearListenWindow, because our own TTS starting clears any open window while this arm
    // still has to wait for that same playback to end. Every other path that replaces the
    // listening state clears it together with the window (clearListenWindowAndArm,
    // startListeningWindow) or replaces it with a newer arm.
    private var followUpArmJob: Job? = null
    // Playback window of the continuous session: while our own TTS is audible and for
    // TTS_ECHO_GRACE_MS after it, the mic hears the agent's voice too, and the car has no working
    // echo cancellation. Frames captured in the window never reach the recognizer: the echo would
    // open a VAD segment, and a driver answering without a pause would be glued into it and lost
    // with it. Stamped two ways:
    // (1) at call time, right after ttsEngine.speak() returns true (announce()/agent answer) --
    // this is the floor, since we always know when we start our own TTS, and it also covers a
    // short utterance that starts AND ends entirely between two mic frames, which would otherwise
    // never be observed. speak() returning false (blank text, or engine not ready -- e.g. voice
    // not downloaded) means no audio was actually enqueued, so no stamp: a playback window for a
    // no-op would swallow the start of the user's next phrase for nothing.
    // (2) in the capture-time frame mark for every frame where ttsEngine.audible() reads
    // true, which extends the stamp across longer utterances (no collect()-based watcher --
    // collecting a StateFlow can conflate a fast true->false->true transition away, silently
    // missing a window; reading .value per frame always reflects that exact instant).
    // inPlaybackWindow() stays true for TTS_ECHO_GRACE_MS after this timestamp.
    // 0 outside a continuous session -- inPlaybackWindow() then always reports false, so the legacy
    // one-shot path (whose mic already closed before it speaks) is never affected.
    // internal (not private): lets tests await the exact moment either stamp fires as a
    // deterministic condition, instead of a fixed sleep -- no public API surface added.
    @Volatile internal var lastSpeakingSeenMs: Long = 0L

    // Test seam: the clock of the playback window.
    internal var clock: () -> Long = System::currentTimeMillis

    /**
     * Monotonic clock for the utterance start evidence (D-5), on the same elapsed basis as the
     * Stage's and the safety gate's monotonic clock; replaceable in tests like [clock].
     */
    internal var elapsedClock: () -> Long = { System.nanoTime() / 1_000_000L }

    /**
     * Elapsed milliseconds at which the speech of the utterance being routed started, reported to
     * the bridge with it so an answer is judged by when it started rather than when `confirm` runs
     * (D-5). Set when routing starts, so speech heard since does not replace it.
     */
    @Volatile
    private var utteranceStartedAtMs: Long? = null

    override fun utteranceStartedAtElapsedMs(): Long? = utteranceStartedAtMs

    /** Who spoke the utterance being routed; set together with [utteranceStartedAtMs]. */
    @Volatile
    private var utteranceSpeakerSeat: SpeakerSeat? = null

    override fun utteranceSpeaker(): SpeakerSeat? = utteranceSpeakerSeat

    /** How both front seats sound in this car; what it learns serves the next sessions too. */
    private val seatAcoustics = SeatAcoustics()

    /** Who may talk to the assistant in the running session; replaced at every session start. */
    @Volatile
    private var speakerClaim = SpeakerClaim()

    // Session auto-close waiting for the reply to end (play_music, the close-after-command toggle,
    // the driver's own request); a new phrase cancels all but play_music.
    // One pending close at a time: reason and job live in one holder.
    private class PendingClose(val reason: String, val job: Job)
    @Volatile private var pendingClose: PendingClose? = null

    // After a terminal state (Done/NotUnderstood/Blocked) the voice UI state auto-returns to Idle
    // so it never sticks (the red not-understood state used to stay forever). Kept short so it
    // feels instant. resetGen invalidates a pending reset once a newer session owns the state
    // machine; the busy check stops a stale reset from firing mid-session.
    @Volatile private var resetJob: Job? = null
    private val resetGen = AtomicInteger(0)
    // Test seam — overridable so unit tests need not wait the full delay.
    internal var idleResetDelayMs: Long = IDLE_RESET_DELAY_MS

    // Wave D2: the orb dialog block ("You: …" / "Agent: …") is cleared this long after the spoken
    // answer finishes (or after it is shown, if TTS is off). Overridable so unit tests need not wait
    // the full 6s -- mirrors idleResetDelayMs above.
    internal var dialogClearDelayMs: Long = DIALOG_CLEAR_MS

    // Pending orb-dialog clear scheduled after a terminal answer; cancelled by a new utterance so the
    // block never collapses mid-conversation. Only ever touched from scheduleClear/cancelScheduledClear.
    @Volatile private var clearJob: Job? = null

    // Test seams — real impl shows/updates/hides the persistent listening/thinking pill
    // ([R.string.voice_listening] / [R.string.voice_thinking]) for the whole continuous-session
    // lifetime (Wave B indication).
    internal var showListeningOverlay: suspend (String) -> Unit = { text -> ListeningOverlay.show(context, text) }
    internal var updateListeningOverlay: (String) -> Unit = { text -> ListeningOverlay.update(text) }
    internal var hideListeningOverlay: () -> Unit = { ListeningOverlay.hide() }

    // Test seams — the running orb dialog block (Wave D2): the recognized user phrase of an
    // offline command ("You: …"), the single answer shortcut, and clearing. A v2 turn shows both
    // lines through AssistantModule.OverlayTranscriptSink (Stage transcript). All of them are
    // no-op-safe when the orb is not shown (they only mutate state the dialog window observes).
    // Mirror the overlay seams.
    internal var showHeardHook: (String) -> Unit = { text -> ListeningOverlay.showHeard(text) }
    internal var showAnswerHook: (String) -> Unit = { text -> ListeningOverlay.showAnswer(text) }
    internal var clearDialogHook: () -> Unit = { ListeningOverlay.clearDialog() }

    // Test seam — interim ("live") transcript of the phrase in progress shown in the "You:" row
    // while the driver speaks; null clears it. No-op-safe when the orb is not shown.
    internal var showPartialHook: (String?) -> Unit = { text -> ListeningOverlay.showPartial(text) }

    /** Speak a short phrase for every session outcome (not only agent answers).
     *  Overlay text stays detailed; the spoken phrase is terse for the road. */
    private suspend fun announce(overlay: String, spoken: String, done: Boolean = false) {
        // Hard stop gate: never start a new announcement after the orb went off — the callers'
        // runCatching wrappers swallow the cancellation that would otherwise stop this path.
        // coroutineContext.isActive is the per-turn mark: a cancelled routing turn stays
        // cancelled even after a following session has reset the global stopRequested flag.
        if (stopRequested.get() || !currentCoroutineContext().isActive) return
        var didSpeak = false
        if (gate.ttsEnabled()) {
            // Stamp at the moment we ourselves start TTS, not only from the mic filter's
            // per-frame read of ttsEngine.speaking: a short utterance that starts AND ends
            // entirely between two mic frames (see lastSpeakingSeenMs above) would otherwise
            // never get stamped at all, since speaking never reads true on any frame. Only
            // stamp when speak() actually enqueued playback -- see lastSpeakingSeenMs above.
            val identity = agentIdentity()
            val phrase = if (identity.language == VoiceLanguage.RU) {
                identity.persona.spokenPhrase(spoken, gender = identity.gender)
            } else {
                identity.language.outcome(spoken) ?: spoken
            }
            if (runCatching { ttsEngine.speak(phrase) }.getOrDefault(false)) {
                noteOwnSpeech(phrase)
                didSpeak = true
            }
        }
        // Orb dialog: mirror the detailed overlay text into the "Agent: …" row, then arm the clear.
        // Placed here so every announce() terminal (command outcomes and failures) feeds the orb.
        showAnswerHook(overlay)
        scheduleClear(overlay, didSpeak)
        if (done) followUpAfterCommand(overlay, didSpeak)
    }

    /** The listening pill's text: it names whom the session listens to once somebody claimed it. */
    private fun listeningText(): String = appStrings.get(
        when (speakerClaim.owner) {
            SpeakerSeat.DRIVER -> R.string.voice_listening_driver
            SpeakerSeat.PASSENGER -> R.string.voice_listening_passenger
            null -> R.string.voice_listening
        },
    )

    /** The controller's own announcements speak through this: the echo filter's memory and the
     *  playback-window stamp (see [lastSpeakingSeenMs]). Stage speech primes the same filter when
     *  one of its messages actually starts audio. */
    private fun noteOwnSpeech(text: String) {
        echoFilter.noteSpoken(text)
        lastSpeakingSeenMs = clock()
    }

    /** Records one journal entry + matching logcat lines for a terminal voice-session outcome.
     *  The Chinese command string (if any) belongs only in [logMsg], never in the entry — its
     *  fields stay user-displayable for the debug journal screen. [logMsg] reaches the log file,
     *  so it carries codes and lengths only, never recognised or spoken text. An entry with
     *  [asrMs] belongs to a routed utterance and gets its dispatch latency stamped here. */
    private fun record(entry: VoiceJournalEntry, logMsg: String) {
        val startedAt = turn.startedAtMs
        val e = if (entry.asrMs != null && startedAt > 0L) entry.copy(dispatchMs = entry.timestampMs - startedAt) else entry
        journal.add(e)
        Log.i(TAG, logLine(e))
        Log.i(TAG, logDetail(logMsg))
        AudioMonitor.event("session", "result") {
            listOf(
                "route" to e.route.code, "outcome" to e.outcome, "reason" to e.refusal,
                "len" to e.transcript.length, "asr_ms" to e.asrMs,
            )
        }
        Trace.event(TraceArea.VOICE, "result", "route" to e.route.code, "outcome" to e.outcome, "reason" to e.refusal,
            by = if (e.asrMs != null) turn.heardId else null)
    }

    /** Supertonic voices need a side-loaded dictionary for uppercase stress marking. This runs
     *  out-of-band so a missing network/dict never blocks recognition; [TtsModelManager] itself
     *  no-ops when the file is already present and fails soft when it cannot be fetched. */
    private fun ensureSupertonicStressDict() {
        val voice = runCatching { selectedTtsVoice() }.getOrDefault(TtsVoiceCatalog.byId(TtsModelManager.DEFAULT_VOICE_ID))
        if (voice.engine != TtsVoiceEngine.SUPERTONIC) return
        scope.launch {
            if (ttsModelManager.ensureStressDict(voice)) ruStressMarker.preload()
        }
    }

    /** PTT toggle (Wave B): no session running -> start one (continuous GigaAM session when the
     *  model is ready, whatever the app language: voice is always Russian), else report the
     *  missing model without starting a session (#87); a continuous session already listening
     *  -> stop it immediately (barge-in stops TTS too). */
    fun onPttPressed() {
        val ptt = Trace.event(TraceArea.USER, "ptt", "listening" to _listening.value)
        if (!gate.isEnabled()) {
            Trace.event(TraceArea.VOICE, "ptt-ignored", "reason" to "voice-off", by = ptt)
            return
        }
        // Android 10 head units: the warm-up job starts the session off the main thread. Until it
        // is done a press is dropped: the session may already be listening while its job is not
        // assigned yet, and a stop would miss it.
        if (warmupJob?.isActive == true) {
            Trace.event(TraceArea.VOICE, "ptt-ignored", "reason" to "warming", by = ptt)
            return
        }
        if (_listening.value) {
            if (runCatching { ttsEngine.audible() }.getOrDefault(false)) {
                bargeInPlayback(ptt)
            } else {
                stopContinuousSession("ptt")
            }
            return
        }
        if (continuousAsr.isReady()) {
            startSession(ptt)
        } else {
            // ASR not ready (offline model missing for RU/EN, or cloud key / VAD missing for
            // online languages): preserve the degraded UX -- overlay + journal ERROR.
            if (!busy.compareAndSet(false, true)) return
            // A prior continuous-session hard stop (stopContinuousSession()) leaves stopRequested
            // set; only startContinuousSession() used to clear it. Without this reset, announce()
            // below would silently suppress this branch's overlay+speech forever for a user who
            // can never start a continuous session again to reset the flag (I-1).
            stopRequested.set(false)
            val identity = agentIdentity()
            val msgRes = if (identity.language.offline) {
                R.string.voice_error_model_missing
            } else {
                R.string.voice_error_cloud_stt_missing
            }
            val msg = appStrings.get(msgRes)
            // The message is in the UI language; only Russian speaks it verbatim, other voice
            // languages speak their own terse failed phrase.
            val spoken = if (identity.language == VoiceLanguage.RU) msg else identity.language.failed
            _state.value = VoiceUiState.NotUnderstood("")
            record(
                VoiceJournalEntry(transcript = "", route = VoiceJournalEntry.Route.REFUSED, detail = "",
                    outcome = VoiceJournalEntry.Outcome.ERROR, reason = msg, refusal = VoiceRefusal.MODEL_MISSING),
                if (identity.language.offline) "GigaAM model not ready" else "Cloud STT not ready"
            )
            busy.set(false)
            scheduleIdleReset()
            if (!callSpeechSuppressed()) scope.launch { announce(msg, spoken) }
        }
    }

    /** The first listening window of a session a card tap opened (see [openSession]). */
    private class OpeningWindow(val mode: ListeningMode, val windowMs: Long)

    /**
     * First window of the session being started; installed on its first forwarded capture frame,
     * so the recognizer build time does not eat the driver's answer time. Reset at every start.
     */
    @Volatile private var pendingOpeningWindow: OpeningWindow? = null

    /**
     * Starts a continuous session, after the warm-up on the head units that need one. Returns
     * [SessionOpenResult.REFUSED] when a session start lost the [busy] gate, [SessionOpenResult.WARMING_UP]
     * when a warm-up was started first (it may still open the session or never do so), and
     * [SessionOpenResult.OPENED] when the session opened. [stopSpeech] is true for a driver
     * push-to-talk start (barge-in stops TTS); a programmatic start ([openSession]) never stops
     * speech so a queued announcement plays to its end (CLL-01).
     */
    private fun startSession(
        cause: Long,
        openingWindow: OpeningWindow? = null,
        stopSpeech: Boolean = true,
    ): SessionOpenResult {
        if (continuousAsr.requiresWarmBeforeListening() && !continuousAsr.isWarm()) {
            val started = startContinuousSessionWhenWarm(cause, openingWindow, stopSpeech)
            return if (started) SessionOpenResult.WARMING_UP else SessionOpenResult.REFUSED
        }
        return if (startContinuousSession(cause, openingWindow, stopSpeech)) {
            SessionOpenResult.OPENED
        } else {
            SessionOpenResult.REFUSED
        }
    }

    /**
     * Opens a session for the answer to a question a card tap raised after the previous session
     * closed (the PTT conditions apply: voice on, recognizer ready, nothing running). The
     * session starts with a [mode] window of [windowMs]. Refused while a call is active (CLL-04:
     * only the driver's button may open a session during a call) and starts without stopping
     * speech (CLL-01: an announcement must play to its end before the answer window opens).
     */
    override fun openSession(mode: ListeningMode, windowMs: Long): SessionOpenResult {
        val canStart = gate.isEnabled() && !busy.get() && warmupJob?.isActive != true &&
            continuousAsr.isReady() && !CallActivityProbe.inCall()
        if (!canStart) return SessionOpenResult.REFUSED
        val cause = Trace.event(TraceArea.USER, "card-answer", "mode" to mode.name)
        return startSession(cause, OpeningWindow(mode, windowMs), stopSpeech = false)
    }

    /**
     * True when the microphone can really be opened now (plan CLL-09): voice on, microphone
     * permission granted, recognizer ready, no call active and no other session or warm-up in
     * the way; an already open session reports true.
     */
    override fun canListen(): Boolean {
        if (isSessionOpen) return true
        val micGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!micGranted || CallActivityProbe.inCall()) return false
        return gate.isEnabled() && !busy.get() && warmupJob?.isActive != true && continuousAsr.isReady()
    }

    /** Android 10 head units (see [ContinuousAsr.requiresWarmBeforeListening]): the start cue and
     *  the mic wait until the recognizer and the VAD are built, or the driver's first words go
     *  to a mic that is not open yet. The pill answers the press at once in its "Thinking" look.
     *  A warm-up that could not finish still starts the session: its own build then either
     *  works or reports the failure the usual way. A close during the warm-up cancels it, so the
     *  session never opens (plan CLL-04). Returns true when a warm-up was started; false when one
     *  was already active (no second warm-up is launched). */
    private fun startContinuousSessionWhenWarm(
        cause: Long,
        openingWindow: OpeningWindow? = null,
        stopSpeech: Boolean = true,
    ): Boolean {
        if (warmupJob?.isActive == true) return false
        warmupJob = scope.launch(Dispatchers.IO) {
            runCatching { showListeningOverlay(appStrings.get(R.string.voice_thinking)) }
            val startedMs = System.currentTimeMillis()
            runCatching { continuousAsr.warmUp() }
            val waitedMs = System.currentTimeMillis() - startedMs
            val warm = continuousAsr.isWarm()
            Log.i(TAG, "warm-up before listening: ${waitedMs}ms warm=$warm")
            Trace.event(TraceArea.VOICE, "warm-wait", "ms" to waitedMs, "warm" to warm, by = cause)
            if (!isActive) return@launch
            if (gate.isEnabled()) {
                runCatching { updateListeningOverlay(listeningText()) }
                if (isActive) startContinuousSession(cause, openingWindow, stopSpeech)
            } else {
                runCatching { hideListeningOverlay() }
            }
        }
        return true
    }

    /** Continuous PTT-toggled session (Wave B): one long-lived mic capture feeds VAD-segmented
     *  utterances into the local router (routeUtterance); phrases it cannot claim go to the v2
     *  assistant through the bridge, so a follow-up question keeps listening for free — the loop
     *  just collects again. Auto-stops after [silenceAutoStopMs] of continuous silence (Wave P: no
     *  session cap) or when the Stage's listening window runs out. [openingWindow], when given,
     *  is the session's first listening window. [stopSpeech] false is the programmatic card/answer
     *  session, which starts after the prompt finished and must not cut a queued announcement
     *  (plan CLL-01). Returns false when another session holds [busy]. */
    @Suppress("LongMethod", "CyclomaticComplexMethod", "ThrowsCount") // one continuous session: capture, ASR events, routing and teardown share its local state
    private fun startContinuousSession(
        cause: Long,
        openingWindow: OpeningWindow? = null,
        stopSpeech: Boolean = true,
    ): Boolean {
        if (!busy.compareAndSet(false, true)) {
            Trace.event(TraceArea.VOICE, "ptt-ignored", "reason" to "busy", by = cause)
            return false
        }
        pendingOpeningWindow = openingWindow
        val traceId = Trace.event(TraceArea.VOICE, "session-start", by = cause)
        sessionTraceId = traceId
        stopReason = null
        sessionEndedOnce = AtomicBoolean(false)
        clearListenWindowAndArm()
        ensureSupertonicStressDict()
        // A voice archive that moved on (TtsVoice.archiveRevision) is fetched out-of-band, like
        // the stress dictionary above: the old voice keeps speaking until the new one lands.
        voiceModelDownloads?.updateOutdatedTts()
        voiceModelDownloads?.migrateRussianAsr()
        // Cancel any preview sample still queued or decoding before barge-in stops TTS.
        if (stopSpeech) runCatching { voiceSamples?.stop() }
        // Barge-in: a driver push-to-talk start kills ongoing TTS so it neither talks over the
        // user nor bleeds into capture. A programmatic start never stops speech: the answer window
        // opens after the announcement finished and a queued announcement must play to its end.
        if (stopSpeech) runCatching { ttsEngine.stop() }
        lastSpeakingSeenMs = 0L
        utteranceStartedAtMs = null
        utteranceSpeakerSeat = null
        val claim = SpeakerClaim(seatAcoustics, isOpenToAll = ::ringingCallOpen)
        speakerClaim = claim
        processingUtterance = false
        routingJob = null
        stopRequested.set(false)
        _driverSpeaking.value = false
        _state.value = VoiceUiState.Listening
        // A cue that takes audio focus waits for the media handling below, see VoiceEarcon.stopsPlayers.
        val isCueAfterMedia = earcon.stopsPlayers
        if (!isCueAfterMedia) earcon.ok()
        // Duck the music the instant the orb appears -- captureSession's own duck fires only after
        // the GigaAM recognizer is constructed (~1.3 s, field defect APK 337). duckMusic() is
        // idempotent (volume already at the duck target returns null), so the inner call becomes
        // a no-op and this early saved volume is the one restored at session teardown.
        // #353: first ask the firmware to duck the stock assistant's way (session coroutine
        // below); once a car is known not to take it, the duck stays right here.
        val askFirmwareDuck = autoVoiceDuck.mayApply()
        AudioMonitor.event("session", "start") {
            listOf("stop_speech" to stopSpeech, "window" to openingWindow?.mode, "firmware_duck" to askFirmwareDuck)
        }
        // Media handling for the listening phase starts with the session (before the recognizer
        // warm-up); when the firmware duck may apply, volume is deferred until the lease settles
        // and PAUSE still applies at once. syncDuck stays the fallback for the no-coordinator path
        // (unit tests) and for PAUSE, where the coordinator pauses but does not lower the volume.
        runCatching { mediaCoordinator?.enterSession() }
        val syncDuck = if (askFirmwareDuck) null else runCatching { audioCapture.duckMusic() }.getOrNull()
        if (isCueAfterMedia) earcon.ok()
        // Warm the TTS model, the online-voice connections and the LLM host while the driver is
        // still speaking: a cold turn otherwise pays DNS + TLS on the voice and LLM hosts inside
        // the reply latency.
        runCatching { if (gate.ttsEnabled()) ttsEngine.prewarmNetwork() }
        llmConnectionPrewarmer?.let { prewarmer -> scope.launch { prewarmer.prewarm() } }
        // Best effort on its own coroutine: the session neither waits for it nor fails with it.
        scope.launch { runCatching { continuousAsr.prewarmConnection() } }
        // Warm a cold Bluetooth phonebook when the session starts listening (D1.5).
        contactsPrewarmer?.onSessionListening()
        // Session-scoped: the configured endpoint silence decides when a suspended Stage window
        // resumes (see WINDOW_RESUME_SILENCE_MS); read once per session like the VAD config.
        val resumeSilenceMs = windowResumeSilenceMs(silenceThresholdMs())
        val entered = AtomicBoolean(false)
        val launchedJob = scope.launch(start = CoroutineStart.LAZY) {
            entered.set(true)
            val session = coroutineContext[Job]
            var duckLease: AutoVoiceDuck.Lease? = null
            var lastEventMs = System.currentTimeMillis()
            var wasAudible = false   // capture thread only
            var sawFirstFrame = false // capture thread only
            var micGated = false     // capture thread only
            val echoTail = EchoTailMeter() // capture thread only
            // Silence for the auto-stop: the agent's turn does not count (routing here, playback
            // never reaches the recognizer at all), and the countdown starts over once the turn
            // is over, so neither a long thinking phase nor a long answer eats the driver's
            // waiting time after it. Derived from GigaAM's cumulative SilenceTick, which restarts
            // at every SpeechStart.
            var silentMs = 0L
            var lastTickSilentMs = 0L
            var inAgentTurn = false
            // A session that heard speech but never got a phrase out of it is journaled, so the
            // road-noise case ("nothing happened") shows up in the voice history.
            var heardSpeech = false
            var utterances = 0
            var decodeFailures = 0
            var ignoredPhrases = 0
            val captureTimes = CaptureTimes()
            // The latest speech start, for a recognizer that does not say where its phrase sat.
            var speechStartCapturedAtMs: Long? = null
            var speechStartElapsedMs: Long? = null
            val speech = SpeechActivity(_driverSpeaking)
            // Phrases are handed off in the order spoken.
            var previousRouting: Job? = null
            val routing = Job(session)
            routingParent = routing
            try {
                // Bail straight into finally if stopContinuousSession() cancelled this job before
                // it entered, so firmware duck and overlay are not touched on a dead session.
                ensureActive()
                // Before the orb: the duck must not wait for the overlay (bounded by the duck's
                // budget). Applied = STREAM_MUSIC is left alone (its volume is the amp's); otherwise
                // the duck runs the media duck as before and gives it back on deactivate.
                duckLease = if (askFirmwareDuck) {
                    runCatching {
                        autoVoiceDuck.activate(audioCapture::duckMusic) { saved ->
                            audioCapture.restoreMusic(saved)
                            mediaCoordinator?.onSessionLeaseRestore()
                        }
                    }.getOrNull()
                } else null
                runCatching { mediaCoordinator?.onLeaseSettled() }
                ensureActive()
                runCatching { showListeningOverlay(appStrings.get(R.string.voice_listening)) }
                // Wave P: no session cap; silence auto-stop below is the only auto-exit.
                // The mark runs on the capture thread when the frame is read, not when it is
                // processed: frames pile up in the capture channel while GigaAM decodes, and a
                // frame the agent's voice was captured in must stay gated however late it comes.
                val pcm = audioCapture.captureSession(maxMs = Long.MAX_VALUE) { samples ->
                    // Read the real, physical playback signal each frame (see
                    // lastSpeakingSeenMs above for why not a collect()-based watcher):
                    // audible(), not the logical speaking flag, which is deliberately held
                    // true across a whole streamed reply (including silent tool rounds) so
                    // this gate would otherwise deafen the mic while the agent "thinks".
                    val audible = ttsEngine.audible()
                    val now = clock()
                    if (!sawFirstFrame) {
                        sawFirstFrame = true
                        // A prompt that already finished before this session started never raised
                        // the audible-to-silent edge below, so an open echo-filter phrase would
                        // stay open and weaken the accepted-answer exemption (CLL-07, L-4). Close
                        // open phrases off this frame's existing audible() read — the per-frame
                        // read count stays one per frame.
                        if (!audible) echoFilter.closeOpenPhrases()
                    }
                    if (audible) lastSpeakingSeenMs = now
                    else if (wasAudible) {
                        // Transition from audible to silent: notify echo filter
                        echoFilter.onPlaybackEnd()
                    }
                    if (audible != wasAudible) {
                        AudioMonitor.event("session", "playback") { listOf("audible" to audible) }
                        Trace.event(TraceArea.VOICE, if (audible) "tts-start" else "tts-end")
                        // Speech start replaces any open listening window: its scheduled close
                        // must not cut off the speech that just started.
                        if (audible) clearListenWindow()
                    }
                    wasAudible = audible
                    val gated = inPlaybackWindow(now, lastSpeakingSeenMs + TTS_ECHO_GRACE_MS, audible)
                    if (gated != micGated) {
                        micGated = gated
                        AudioMonitor.event("session", "mic-gate") { listOf("gated" to gated) }
                        Log.i(TAG, if (gated) "mic gated: playback" else "mic open: playback ended +${now - lastSpeakingSeenMs}ms")
                        if (gated) Trace.event(TraceArea.VOICE, "mic-gated")
                        else Trace.event(TraceArea.VOICE, "mic-open", "after_ms" to now - lastSpeakingSeenMs)
                    }
                    echoTail.onFrame(now, audible, samples)?.let {
                        Log.i(TAG, it)
                        Trace.event(TraceArea.VOICE, "echo-tail", "result" to it.removePrefix("echo tail: "))
                    }
                    FrameMark(gated, now)
                }
                    .filter { frame ->
                        // Once a stop has been requested (see stopContinuousSession()) no further
                        // frames are forwarded to the recognizer, even while an in-flight utterance
                        // started before the stop is still being routed.
                        if (stopRequested.get()) return@filter false
                        !frame.mark.gated
                    }
                    .map { frame ->
                        pendingOpeningWindow?.let {
                            pendingOpeningWindow = null
                            startListeningWindow(it.mode, it.windowMs)
                        }
                        captureTimes.add(frame.mark.capturedAtMs)
                        claim.onFrame(frame.cabin) ?: frame.pcm
                    }
                val onSpeechActivity: (Boolean) -> Unit = { isHeard ->
                    speech.onHeard(isHeard)
                    if (isHeard) suspendListeningWindow()
                }
                continuousAsr.transcribe(pcm, claim, onSpeechActivity).collect { ev ->
                    when (ev) {
                        is ContinuousAsrEvent.SpeechStart -> {
                            heardSpeech = true
                            speechStartCapturedAtMs = captureTimes.latest()
                            speechStartElapsedMs = elapsedClock()
                            _driverSpeaking.value = true
                            lastEventMs = System.currentTimeMillis()
                            lastTickSilentMs = 0L
                            // Online-only cloud sessions can emit SpeechStart on noise segments
                            // that transcribe to empty text; only a non-empty Utterance resets
                            // their silence auto-stop countdown.
                            if (agentIdentity().language.offline) silentMs = 0L
                            // The live VAD may detect speech while the routing child of the
                            // previous utterance is still running; leave that child's state alone.
                            if (!processingUtterance) _state.value = VoiceUiState.Listening
                            // The driver started speaking: hold the listening window's scheduled
                            // close until the utterance is routed and the Stage reports its next
                            // window (the window's mode stays for routing the answer).
                            suspendListeningWindow()
                            // A new phrase starts: drop the previous phrase's interim text.
                            runCatching { showPartialHook(null) }
                        }
                        // Display-only interim text: never touches timers, state, the journal or
                        // the utterance flow; the final Utterance (or PartialCleared for a blank
                        // or empty phrase) clears it.
                        is ContinuousAsrEvent.Partial -> runCatching { showPartialHook(ev.text) }
                        is ContinuousAsrEvent.PartialCleared -> runCatching { showPartialHook(null) }
                        // The other front seat spoke in a claimed session: nothing starts, stops
                        // or waits for it. The first one is journaled, so the voice history shows
                        // why a phrase had no effect.
                        is ContinuousAsrEvent.PhraseIgnored -> if (ignoredPhrases++ == 0) recordIgnoredPhrase()
                        is ContinuousAsrEvent.SilenceTick -> {
                            lastEventMs = System.currentTimeMillis()
                            speech.onPhraseEvent()
                            if (silenceResetPending) {
                                // A Stage listening window opened: give the driver its full
                                // window instead of the silence that accrued while the turn ran.
                                silenceResetPending = false
                                silentMs = 0L
                                inAgentTurn = false
                                lastTickSilentMs = ev.silentMs
                            }
                            val tickMs = if (ev.silentMs >= lastTickSilentMs) ev.silentMs - lastTickSilentMs else ev.silentMs
                            lastTickSilentMs = ev.silentMs
                            // Never auto-stop while the agent is still working on the answer.
                            val agentTurn = processingUtterance
                            if (agentTurn) {
                                inAgentTurn = true
                            } else {
                                // An old tick must not restart the window under the driver's words.
                                if (ev.silentMs >= resumeSilenceMs && !speech.isHeard) resumeSuspendedListeningWindow()
                                if (inAgentTurn) {
                                    inAgentTurn = false
                                    silentMs = 0L
                                    Log.i(TAG, "Silence auto-stop countdown restarted: the agent's turn is over")
                                }
                                silentMs += tickMs
                            }
                            if (silentMs >= silenceAutoStopMs() && !agentTurn) throw StopSession
                        }
                        is ContinuousAsrEvent.DecodeFailed -> {
                            decodeFailures++
                            lastEventMs = System.currentTimeMillis()
                            earcon.fail()
                            Log.w(TAG, "Cloud STT decode failed: ${ev.reason}")
                            record(
                                VoiceJournalEntry(
                                    transcript = "",
                                    route = VoiceJournalEntry.Route.REFUSED,
                                    detail = "",
                                    outcome = VoiceJournalEntry.Outcome.ERROR,
                                    reason = ev.reason,
                                    refusal = VoiceRefusal.CLOUD_STT_FAILED,
                                ),
                                "Cloud STT decode failed: ${ev.reason}",
                            )
                        }
                        is ContinuousAsrEvent.Utterance -> {
                            utterances++
                            speech.onPhraseEvent()
                            // The final transcript replaces the interim text on screen.
                            runCatching { showPartialHook(null) }
                            if (ev.text.isNotBlank()) silentMs = 0L
                            val timing = ev.timing
                            val decodeMs = timing?.let { (System.nanoTime() - it.closedAtNs) / NANOS_PER_MS }
                                ?: (System.currentTimeMillis() - lastEventMs)
                            // The phrase's own frames: later audio may already have been read.
                            val capturedAtMs = timing?.let { captureTimes.at(it.lastFrame) }
                                ?: captureTimes.latest()
                            val ownStartMs = timing?.let { captureTimes.at(it.firstFrame) }
                            val speechStartedAtMs = ownStartMs ?: speechStartCapturedAtMs
                            val startedElapsedMs = ownStartMs?.let { elapsedClock() - (clock() - it) }
                                ?: speechStartElapsedMs
                            speechStartCapturedAtMs = null
                            val speaker = timing?.let { claim.speakerOf(it.firstFrame) }
                            AudioMonitor.event("session", "utterance") {
                                listOf(
                                    "len" to ev.text.length, "decode_ms" to decodeMs, "speaker" to speaker,
                                    "first" to timing?.firstFrame, "last" to timing?.lastFrame,
                                )
                            }
                            val previous = previousRouting
                            val job = launch(routing, start = CoroutineStart.LAZY) {
                                try {
                                    // Two results can arrive together: the older phrase is handed off
                                    // first. Bounded, so a slow local dispatch does not hold this one.
                                    withTimeoutOrNull(ROUTING_ORDER_WAIT_MS) { previous?.join() }
                                    utteranceStartedAtMs = startedElapsedMs
                                    utteranceSpeakerSeat = speaker
                                    runCatching { updateListeningOverlay(appStrings.get(R.string.voice_thinking)) }
                                    val isAddressed = routeUtterance(
                                        ev.text, decodeMs, capturedAtMs, speechStartedAtMs, speaker,
                                    )
                                    if (!isAddressed && timing != null) claim.dismiss(timing.firstFrame)
                                } catch (t: Throwable) {
                                    // A single utterance's routing crashed. Only capture/ASR failures
                                    // (caught below) tear the session down -- this one just gets
                                    // journaled as an error, and the session keeps listening.
                                    if (t is CancellationException) throw t
                                    earcon.fail()
                                    _state.value = VoiceUiState.NotUnderstood(ev.text)
                                    record(VoiceJournalEntry(transcript = ev.text, route = VoiceJournalEntry.Route.REFUSED,
                                        detail = withDecodeMs(ev.text, decodeMs), outcome = VoiceJournalEntry.Outcome.ERROR,
                                        reason = t.message, refusal = VoiceRefusal.INTERNAL_ERROR, asrMs = decodeMs),
                                        "Continuous session utterance failed: decodeMs=$decodeMs ${t.message}")
                                    val lang = agentIdentity().language
                                    val reason = t.message?.let { VoiceOverlayText.localizeKnownError(lang, it) }
                                        ?: VoiceOverlayText.internalError(lang)
                                    if (!callSpeechSuppressed()) {
                                        announce(VoiceOverlayText.error(lang, reason), VoiceOverlayText.OUTCOME_ERROR)
                                    }
                                } finally {
                                    val own = coroutineContext[Job]
                                    val isLast = synchronized(routingLock) {
                                        (routingJob === own).also {
                                            if (it) {
                                                routingJob = null
                                                processingUtterance = false
                                            }
                                        }
                                    }
                                    if (isLast) {
                                        runCatching { updateListeningOverlay(listeningText()) }
                                    }
                                    if (stopRequested.get()) session?.cancel()
                                }
                            }
                            synchronized(routingLock) {
                                processingUtterance = true
                                routingJob = job
                            }
                            previousRouting = job
                            job.start()
                            lastEventMs = System.currentTimeMillis()
                        }
                    }
                }
            } catch (e: StopSession) {
                // Expected silence auto-stop. Deferred PTT-stop after an in-flight utterance uses
                // session cancellation from the routing child so the session finally still runs.
                stopReason = "silence"
            } catch (t: Throwable) {
                // A real coroutine cancellation (e.g. stopContinuousSession() cancelling sessionJob
                // while idle) must propagate. Anything else is a genuine capture/ASR failure (e.g.
                // GigaAM's transcribe() throwing) -- unlike a single utterance's routing crash
                // (caught above, session stays open), this tears the whole session down.
                if (t is CancellationException) throw t
                stopReason = "error:${t.javaClass.simpleName}"
                Log.w(TAG, "Continuous session failed: ${t.message}")
                record(VoiceJournalEntry(transcript = "", route = VoiceJournalEntry.Route.REFUSED, detail = "",
                    outcome = VoiceJournalEntry.Outcome.ERROR, reason = t.message, refusal = VoiceRefusal.ASR_FAILED),
                    "Continuous session failed: ${t.message}")
                val lang = agentIdentity().language
                val reason = t.message?.let { VoiceOverlayText.localizeKnownError(lang, it) }
                    ?: VoiceOverlayText.internalError(lang)
                // A microphone/capture error must never be spoken over a ringing phone or into a call (CLL-09).
                if (!callSpeechSuppressed()) {
                    announce(VoiceOverlayText.error(lang, reason), VoiceOverlayText.OUTCOME_ERROR)
                }
            } finally {
                // Cancel the in-flight routing children before busy is released: the next session
                // takes the busy gate as proof that no earlier routing turn is still alive.
                routing.cancel()
                routingJob = null
                processingUtterance = false
                runCatching { audioCapture.restoreMusic(syncDuck) }
                duckLease?.let { runCatching { autoVoiceDuck.deactivate(it) } }
                // Distinct off-cue so the driver can tell session start (ok) and stop apart by ear.
                // One that takes audio focus comes first, or it would stop the resumed player.
                val isCueBeforeResume = earcon.stopsPlayers
                if (isCueBeforeResume) earcon.off()
                // After restore/deactivate: leaving a paused phase resumes with the user's own
                // volume already back in place.
                runCatching { mediaCoordinator?.leaveSession() }
                _listening.value = false
                _driverSpeaking.value = false
                clearListenWindowAndArm()
                _state.value = VoiceUiState.Idle
                if (!isCueBeforeResume) earcon.off()
                runCatching { showPartialHook(null) }
                runCatching { hideListeningOverlay() }
                sessionJob = null
                // Before busy is released: a new session resets the reason.
                val noDecodedPhrase = utterances == 0 && decodeFailures == 0 && ignoredPhrases == 0
                if (heardSpeech && noDecodedPhrase && stopReason?.startsWith("error") != true) {
                    record(VoiceJournalEntry(transcript = "", route = VoiceJournalEntry.Route.REFUSED, detail = "",
                        outcome = VoiceJournalEntry.Outcome.NOT_UNDERSTOOD,
                        reason = appStrings.get(R.string.voice_journal_reason_no_speech), refusal = VoiceRefusal.NO_SEGMENT),
                        "Continuous session heard speech but no phrase: stop=${stopReason ?: "cancel"}")
                }
                Trace.event(TraceArea.VOICE, "session-stop", "reason" to (stopReason ?: "cancel"), by = traceId)
                AudioMonitor.event("session", "stop") {
                    listOf(
                        "reason" to (stopReason ?: "cancel"), "heard_speech" to heardSpeech,
                        "utterances" to utterances, "decode_failures" to decodeFailures, "ignored" to ignoredPhrases,
                    )
                }
                AudioMonitor.event("speaker", "claim-ended") { listOf("owner" to claim.owner) }
                emitSessionEndedOnce()
                speakerClaim = SpeakerClaim()
                busy.set(false)
            }
        }
        launchedJob.invokeOnCompletion {
            // Cancelled before the coroutine body ever ran on its dispatcher: run the minimal
            // teardown so _listening, overlay, syncDuck, and busy never stay wedged.
            if (!entered.get()) {
                runCatching { audioCapture.restoreMusic(syncDuck) }
                val isCueBeforeResume = earcon.stopsPlayers
                if (isCueBeforeResume) earcon.off()
                runCatching { mediaCoordinator?.leaveSession() }
                _listening.value = false
                _driverSpeaking.value = false
                clearListenWindowAndArm()
                _state.value = VoiceUiState.Idle
                if (!isCueBeforeResume) earcon.off()
                runCatching { showPartialHook(null) }
                runCatching { hideListeningOverlay() }
                if (sessionJob === launchedJob) sessionJob = null
                Trace.event(TraceArea.VOICE, "session-stop", "reason" to (stopReason ?: "cancel"), by = traceId)
                AudioMonitor.event("session", "stop") {
                    listOf("reason" to (stopReason ?: "cancel"), "entered" to false)
                }
                emitSessionEndedOnce()
                busy.set(false)
            }
        }
        sessionJob = launchedJob
        _listening.value = true
        launchedJob.start()
        return true
    }

    private fun recordIgnoredPhrase() = record(
        VoiceJournalEntry(transcript = "", route = VoiceJournalEntry.Route.REFUSED, detail = "",
            outcome = VoiceJournalEntry.Outcome.NOT_UNDERSTOOD,
            reason = appStrings.get(R.string.voice_journal_reason_other_speaker), refusal = VoiceRefusal.OTHER_SPEAKER),
        "Phrase of the other front seat ignored",
    )

    /** Cancels the routing in flight and every phrase still waiting behind it. */
    private fun cancelRouting() {
        routingParent?.cancelChildren()
    }

    /** Manual PTT barge-in: cuts audible TTS, drops the listening window (the driver's new
     *  utterance or the bridge's new turn arms the next one) and any still-streaming turn without
     *  tearing down the continuous listening session, then cues the driver that the mic is open.
     *  The bridge cancels the running v2 turn and interrupts the Stage speech off [bargeIns]. */
    private fun bargeInPlayback(cause: Long) {
        Trace.event(TraceArea.VOICE, "barge-in", "by" to "ptt", by = cause)
        AudioMonitor.event("session", "barge-in")
        _bargeIns.tryEmit(Unit)
        runCatching { ttsEngine.stop() }
        lastSpeakingSeenMs = 0L
        clearListenWindowAndArm()
        pendingClose?.takeIf { it.job.isActive }?.job?.cancel()
        cancelRouting()
        routingJob = null
        processingUtterance = false
        _state.value = VoiceUiState.Listening
        earcon.start()
        runCatching { updateListeningOverlay(listeningText()) }
    }

    /** User contract: orb button is a hard OFF switch, and the Stage's listening close arrives
     *  here too. Cancels everything immediately, regardless of whether an utterance is
     *  mid-routing; a call with no session running is a no-op (the bridge and the Stage's own
     *  window timer may both ask to close). Order: (1) tell the bridge the session ended, so the
     *  running turn and the Stage speech are interrupted first; (2) set the stop flag FIRST so
     *  every continuation path (pcm filter, routing finally) sees it before any job is cancelled;
     *  (3) stop TTS; (4) cancel the routing job; (5) cancel the session.
     *
     *  Vehicle-write safety: a single binder.transact() is a blocking native call that completes
     *  even when the coroutine is cancelled mid-call, but compound commands (seat switch→level,
     *  fridge mode→temp, composite sequences) issue several writes. VehicleApiImpl wraps one
     *  command's write unit in withContext(NonCancellable), so a started sequence always runs to
     *  completion and cancellation lands between commands; dispatch wrappers rethrow
     *  CancellationException so a cancelled turn is never announced as a failure. */
    private fun stopContinuousSession(reason: String) {
        val warmup = warmupJob
        if (sessionJob == null) {
            // A session still warming up is closed too (plan CLL-04): the warm-up coroutine
            // sees the cancelled job and never starts the session.
            if (warmup?.isActive == true) {
                warmupJob = null
                warmup.cancel()
                pendingOpeningWindow = null
                runCatching { hideListeningOverlay() }
                Log.i(TAG, "stopContinuousSession: warm-up cancelled; reason=$reason")
            }
            return
        }
        stopReason = reason
        emitSessionEndedOnce()    // (1) the bridge cancels the turn and closes Stage surfaces/speech
        stopRequested.set(true)   // (2) gate every continuation before cancelling anything
        clearListenWindowAndArm()
        runCatching { ttsEngine.stop() }
        // The half-streamed answer would otherwise flash again when the next session opens.
        runCatching { clearDialogHook() }
        Log.i(TAG, "stopContinuousSession: hard stop; routingActive=${routingJob?.isActive}")
        cancelRouting()              // (3) cancel in-flight routing (NLU dispatch or agent hand-off)
        sessionJob?.cancel()         // (4) full teardown; routing finally also cancels session
                                     //     via stopRequested, but we do it here too so idle-
                                     //     session stops are instant and not deferred to finally
    }

    /**
     * Stage microphone guidance (Section 4.10), called on the Stage's thread while it holds its
     * lock: never blocks and never calls back into the Stage.
     * - [ListeningOutput.Listen]: remember the window's mode (an agent question outranks the
     *   local resolvers, see [agentQuestionOpen]), restart the silence auto-stop countdown and
     *   close the session after the window, capped at [AssistantBudgets.MAX_LISTEN_MS]. A pending
     *   follow-up arm of an offline command is dropped: this window replaces it.
     * - [ListeningOutput.Cancel]: drop the window (timer, pending silence reset and mode) and a
     *   pending follow-up arm without closing the session: new speech, a new turn, a pick, a
     *   confirmation, a barge-in or the session end replaced the reason the window existed.
     * - [ListeningOutput.Close]: close the session, a no-op when it is already closed.
     */
    override fun applyListening(output: ListeningOutput) {
        when (output) {
            is ListeningOutput.Listen -> startListeningWindow(output.mode, output.windowMs)
            ListeningOutput.Cancel -> clearListenWindowAndArm()
            ListeningOutput.Close -> stopContinuousSession(REASON_STAGE_CLOSE)
        }
    }

    /** Soft double-beep cue for a second tap ignored while another turn still runs. */
    override fun onTapIgnored() {
        earcon.busy()
    }

    /** Opens a Stage listening window in [mode]: resets the silence countdown and schedules the
     *  session close for when the window runs out. An older window's scheduled close is
     *  invalidated, and a pending follow-up arm ([armFollowUpWindow]) is cancelled. A reply the
     *  Stage speaks before opening the window resolves the local [VoiceUiState.Thinking] of a
     *  handed-off turn back to [VoiceUiState.Listening].
     *
     *  [expectedArm], when given, is the follow-up arm opening this window: the window opens
     *  only while that arm is still the current one. The check and the clearing of
     *  [followUpArmJob] happen under the same [listenLock] acquisition as the generation bump,
     *  so a concurrent utterance, cancel or Stage window that already ran can never be overtaken
     *  by an orphan FOLLOW_UP window. */
    private fun startListeningWindow(mode: ListeningMode, windowMs: Long, expectedArm: Job? = null) {
        if (sessionJob == null) return
        val generation: Long
        val window = windowMs.coerceIn(0L, AssistantBudgets.MAX_LISTEN_MS)
        synchronized(listenLock) {
            if (expectedArm != null) {
                if (followUpArmJob !== expectedArm) return
                followUpArmJob = null
            } else {
                dropFollowUpArmLocked()
            }
            listenMode = mode
            listenWindowMs = window
            suspendedWindowMs = 0L
            if (_state.value is VoiceUiState.Thinking) _state.value = VoiceUiState.Listening
            generation = listenGeneration.incrementAndGet()
            silenceResetPending = true
            listenWindowJob?.cancel()
            listenWindowJob = null
        }
        // Created LAZY and started outside listenLock so the timer coroutine never runs while the
        // lock is held (a zero-length delay would otherwise run stopContinuousSession inline
        // under the lock and reach the Stage through the session-end collector). The second lock
        // re-checks the generation so a concurrent clearListenWindow/suspend invalidates this
        // not-yet-started job instead of leaking a live timer.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            delay(window)
            if (listenGeneration.get() == generation) stopContinuousSession(REASON_LISTENING_WINDOW)
        }
        val live = synchronized(listenLock) {
            if (listenGeneration.get() == generation) {
                listenWindowJob = job
                true
            } else {
                false
            }
        }
        if (live) job.start() else job.cancel()
    }

    /**
     * Continuous silence that ends the session: [SILENCE_AUTOSTOP_MS], or the open listening
     * window when that is longer.
     */
    private fun silenceAutoStopMs(): Long =
        if (listenMode == null) SILENCE_AUTOSTOP_MS else maxOf(SILENCE_AUTOSTOP_MS, listenWindowMs)

    /**
     * Drops any listening window: invalidates its scheduled close, its pending reset and its mode.
     * Used where only the window no longer applies — our own TTS starting clears the open window
     * while a follow-up arm still waits for that playback to end. Events that replace the
     * listening state drop the follow-up arm as well through [clearListenWindowAndArm].
     */
    private fun clearListenWindow() {
        synchronized(listenLock) {
            dropListenWindowLocked()
        }
    }

    /**
     * Drops the listening window and any pending follow-up arm in one [listenLock] acquisition:
     * a new utterance, PTT barge-in, hard stop, Stage [ListeningOutput.Cancel] or session end
     * replaces both, so an arm that was about to open its window cannot outlive the event that
     * cancelled it.
     */
    private fun clearListenWindowAndArm() {
        synchronized(listenLock) {
            dropListenWindowLocked()
            dropFollowUpArmLocked()
        }
    }

    /** Invalidates the window fields; callers hold [listenLock]. */
    private fun dropListenWindowLocked() {
        listenGeneration.incrementAndGet()
        listenWindowJob?.cancel()
        listenWindowJob = null
        silenceResetPending = false
        listenMode = null
        suspendedWindowMs = 0L
    }

    /** Cancels and clears the pending follow-up arm; callers hold [listenLock]. */
    private fun dropFollowUpArmLocked() {
        followUpArmJob?.cancel()
        followUpArmJob = null
    }

    /**
     * Holds the open listening window while the driver speaks (ASR SpeechStart): its scheduled
     * close is invalidated, but the mode and pending silence reset stay so the utterance is still
     * routed as the answer to an open agent question. [routeUtterance] then clears the window;
     * when no utterance follows (a noise segment), [resumeSuspendedListeningWindow] restarts it
     * once a silence tick shows the configured window-resume silence ([windowResumeSilenceMs])
     * of real silence.
     */
    private fun suspendListeningWindow() {
        synchronized(listenLock) {
            if (listenMode != null) suspendedWindowMs = listenWindowMs
            listenGeneration.incrementAndGet()
            listenWindowJob?.cancel()
            listenWindowJob = null
        }
    }

    /**
     * Restarts the window [suspendListeningWindow] held once the driver went silent again, so a
     * noise segment that produced no utterance cannot leave a controller-only window (the
     * follow-up of an offline command) without its close timer. An utterance, a Stage window or
     * the session end drops the suspended state first and makes this a no-op.
     */
    private fun resumeSuspendedListeningWindow() {
        val mode: ListeningMode
        val windowMs: Long
        synchronized(listenLock) {
            mode = listenMode ?: return
            windowMs = suspendedWindowMs.takeIf { it > 0L } ?: return
            suspendedWindowMs = 0L
        }
        startListeningWindow(mode, windowMs)
    }

    /**
     * True while the Stage holds the microphone open for an agent question: [ListeningMode.QUESTION]
     * after a reply that asked something, or [ListeningMode.CARD] while a list or confirmation
     * card the driver must answer is visible. A plain follow-up window after a statement
     * ([ListeningMode.FOLLOW_UP]) is not an open question and leaves the offline fast path on.
     */
    private fun agentQuestionOpen(): Boolean =
        listenMode == ListeningMode.QUESTION || listenMode == ListeningMode.CARD

    /** Emits [sessionEnded] once per session; a later call for the same session is a no-op. */
    private fun emitSessionEndedOnce() {
        val guard = sessionEndedOnce ?: return
        if (guard.compareAndSet(false, true)) _sessionEnded.tryEmit(Unit)
    }

    /** Reports a successfully handled offline command as a `local command` event for the next
     *  live turn (Section 4.17); a no-op when no engine is attached (unit tests). */
    private fun reportLocalCommand(transcript: String) {
        assistantEngine?.recordLocalCommand(transcript, LOCAL_COMMAND_DONE)
    }

    /** True when [transcript] is a closed-vocabulary answer (general or ringing), e.g. "yes", "opnemen" (CLL-07). */
    private fun isAcceptedAnswer(transcript: String): Boolean {
        val language = agentIdentity().language
        return answerMatcher.match(language, transcript) != null ||
            answerMatcher.matchRinging(language, transcript) != null
    }

    /** True while a call is ringing or active: the assistant never talks errors into a call or over the ringtone (CLL-09). */
    private fun callSpeechSuppressed(): Boolean =
        CallActivityProbe.active() || CallActivityProbe.inCall() || StripCallSignals.isCallActive()

    /**
     * True while a ringing call owns utterance routing (CLL-02/D-16): the bridge's ringing
     * answer handler decides when the bridge is attached (so calls off never blocks local
     * commands); without a bridge the call probe's ringing state (busy, not in a call) applies.
     */
    private fun ringingCallOpen(): Boolean {
        val bridge = assistantBridge
        if (bridge != null) return runCatching { bridge.isRingingCall() }.getOrDefault(false)
        return CallActivityProbe.active() && !CallActivityProbe.inCall()
    }

    /** Routes one continuous-session utterance: a phrase the local resolvers claim is dispatched
     *  as before (VoiceJournal writes, announce), while any other phrase is handed off through
     *  [utterances] to the v2 assistant. While the Stage holds an agent question open
     *  ([agentQuestionOpen]) the local resolvers are skipped, so the driver's answer ("yes", a
     *  choice or a command that doubles as an answer) reaches the model verbatim; a plain
     *  follow-up window after a statement still uses the offline fast path. While a call rings
     *  the local resolvers are skipped for the whole ring too (CLL-02/D-16): the phrase reaches
     *  the bridge, which consumes only the ringing vocabulary and ignores the rest, so a ringing
     *  prompt never runs music, volume, navigation or vehicle commands. decodeMs is also
     *  logged for RTF measurement on the car, and threaded into the VoiceJournal detail for each
     *  utterance. The utterance replaces the listening window it answers: after the echo and
     *  pending-close checks the window's mode is sampled for the routing decision and the window
     *  is cleared, so its scheduled close cannot end the session while the answer is routed or
     *  spoken. [speaker] is who said it, when known: "my window" is that person's. Returns false
     *  when the phrase was the assistant's own voice, so nobody addressed it. */
    private suspend fun routeUtterance(
        transcript: String,
        decodeMs: Long,
        capturedAtMs: Long?,
        speechStartedAtMs: Long?,
        speaker: SpeakerSeat?,
    ): Boolean {
        // A fresh turn: cancel a pending orb-dialog clear so the block stays visible (a v2 turn
        // shows "You: <phrase>" through the Stage transcript, a local command through showHeardHook
        // below). The pill has already flipped to "Thinking" at the call site.
        turn = Turn(startedAtMs = System.currentTimeMillis())
        val command = AgentNameMatcher.stripLeadingName(transcript, agentIdentity().name)
        cancelScheduledClear()
        Log.i(TAG, "Continuous session utterance: decodeMs=$decodeMs")

        // Echo filter: skip when the transcript had a leading agent name (stripLeadingName returned
        // a shorter command), since a driver addressing the agent by name is not self-echo.
        // A silent drop: no earcon, no state change, no spoken not-understood phrase -- speaking it
        // would itself be noteSpoken'd and risk being echo-caught again, looping the agent's own voice.
        // The age is taken here, at the check: a late start of this turn must not age the phrase.
        // An accepted closed-vocabulary answer captured after the prompt ended is the driver, not
        // the prompt's echo (plan CLL-07); echo captured during the prompt is still dropped.
        val captureAgeMs = capturedAtMs?.let { (clock() - it).coerceAtLeast(0L) } ?: 0L
        val acceptedAnswer = isAcceptedAnswer(transcript)
        val speechStartedAgeMs = speechStartedAtMs?.let { (clock() - it).coerceAtLeast(0L) }
        if (transcript == command &&
            echoFilter.isEcho(transcript, captureAgeMs, acceptedAnswer, speechStartedAgeMs)
        ) {
            heard(decodeMs, "echo")
            // An echo is the assistant's own speech, possibly a message being read out, and starts
            // no turn: it stays held, so the file never gets its words.
            record(VoiceJournalEntry(transcript = transcript, route = VoiceJournalEntry.Route.REFUSED,
                detail = withDecodeMs(transcript, decodeMs), outcome = VoiceJournalEntry.Outcome.NOT_UNDERSTOOD,
                reason = appStrings.get(R.string.voice_journal_reason_echo), refusal = VoiceRefusal.ECHO, asrMs = decodeMs,
                held = true),
                "Echo filtered: len=${transcript.length}")
            return false
        }
        // The driver goes on talking: a pending close stays off. After the echo check, or our own
        // voice heard back would cancel it; the play_music close is left as it always was.
        pendingClose?.takeIf { it.job.isActive && it.reason != REASON_PLAY_MUSIC }?.let {
            it.job.cancel()
            Log.i(TAG, "${it.reason} auto-close cancelled by a new phrase")
        }

        // An open agent question outranks every local resolver: the phrase is the driver's answer
        // or choice and must reach the model verbatim, as in v1's follow-up window. Sample the
        // window first, then drop it: the utterance answers the question, so the window's own
        // timer must not close the session while the answer is routed and answered.
        val questionOpen = agentQuestionOpen()
        val ringing = ringingCallOpen()
        clearListenWindowAndArm()
        val res = when {
            ringing -> Resolution.None(VoiceRefusal.RINGING_CALL)
            questionOpen -> Resolution.None(VoiceRefusal.AGENT_FOLLOWUP_WINDOW)
            else -> resolve(command, speaker)
        }
        if (res !is Resolution.None) _localUtterances.tryEmit(Unit)
        heard(decodeMs, res.route, (res as? Resolution.None)?.reason)
        _state.value = VoiceUiState.Thinking
        if (res is Resolution.None) {
            handOffToAgent(transcript, command, decodeMs, res.reason)
        } else {
            showHeardHook(transcript)
            apply(res, command, decodeMs)
        }
        return true
    }

    /**
     * Hands a phrase no local resolver claimed to the v2 assistant: the journal records the
     * hand-off and [utterances] carries it to the bridge, which cancels any turn in flight and
     * starts the new one (Stage transcript, speech and cards follow from there). A blank command
     * never leaves the voice layer.
     *
     * The journal entry carries `Outcome.OK` and [why] ([VoiceRefusal.AGENT_FOLLOWUP_WINDOW] for
     * an answer to an open agent question): `OK` marks the hand-off, not an answered turn - the
     * turn's own outcome and failures live in its v2 `TurnTrace`.
     */
    private suspend fun handOffToAgent(transcript: String, command: String, decodeMs: Long, why: String) {
        if (command.isBlank()) {
            earcon.fail()
            _state.value = VoiceUiState.NotUnderstood(transcript)
            record(VoiceJournalEntry(transcript = transcript, route = VoiceJournalEntry.Route.REFUSED,
                detail = withDecodeMs(transcript, decodeMs), outcome = VoiceJournalEntry.Outcome.NOT_UNDERSTOOD,
                refusal = VoiceRefusal.ASR_EMPTY, asrMs = decodeMs), "Agent skipped: blank transcript")
            announce(VoiceOverlayText.notUnderstoodBlank(agentIdentity().language), VoiceOverlayText.OUTCOME_NOT_UNDERSTOOD)
            return
        }
        // Held back from the file until the turn commits. A closed-vocabulary answer is not
        // dictation and may be handled without a turn; a ringing call's words and a phrase nobody
        // listens for start none. Nothing would release those, so they are not held.
        val held = !isAcceptedAnswer(command) && !ringingCallOpen() && _utterances.subscriptionCount.value > 0
        record(VoiceJournalEntry(transcript = transcript, route = VoiceJournalEntry.Route.AGENT,
            detail = withDecodeMs(command, decodeMs), outcome = VoiceJournalEntry.Outcome.OK,
            refusal = why, asrMs = decodeMs, held = held), "Agent turn: len=${command.length}")
        if (!_utterances.tryEmit(command)) {
            Log.w(TAG, "Agent utterance dropped: voice bridge buffer full")
            journal.release()
        }
    }

    /** Trace event of the phrase: where it went (never what was said); the cause of the turn. */
    private fun heard(decodeMs: Long, route: String, why: String? = null) {
        val id = Trace.event(TraceArea.VOICE, "heard", "route" to route, "why" to why, "asr_ms" to decodeMs,
            by = sessionTraceId)
        turn = turn.copy(heardId = id)
    }

    /** Appends the continuous-session decode latency to a journal detail string. */
    private fun withDecodeMs(text: String, decodeMs: Long): String =
        "$text decodeMs=$decodeMs"

    /** Side-effect-free resolution of a transcript to a local command; the caller ([routeUtterance])
     *  skips it while an agent question is open ([agentQuestionOpen]). Precedence:
     *  1. an automation phrase equal to the whole utterance, word for word after normalization;
     *  2. the built-in NluParser on the full utterance;
     *  3. the agent (Resolution.None, with the parser's reason).
     *  An automation phrase goes first so the user can take over a phrase the parser gets wrong;
     *  it never fires from inside a longer utterance, so "open the window" never swallows
     *  "open the window halfway", "do not open the window" or "open the window a crack". */
    private suspend fun resolve(text: String, speaker: SpeakerSeat?): Resolution {
        automationResolver.match(text)?.let { return Resolution.Auto(it) }
        return parse(text, speaker ?: SpeakerSeat.DRIVER)
    }

    private fun parse(text: String, speaker: SpeakerSeat): Resolution {
        val language = agentIdentity().language
        return when (val o = NluOutcome.of(NluParser.parse(text, language, speaker))) {
            is NluOutcome.Refused -> Resolution.None(o.reason)
            is NluOutcome.Understood -> when (val r = o.result) {
                is ParseResult.Command -> Resolution.Cmd(r.commands, VoiceCommandLabels.of(r.commands))
                is ParseResult.RelativeTemp -> Resolution.RelTemp(r.sign)
                is ParseResult.Volume -> Resolution.Vol(r.payload)
                ParseResult.Music -> Resolution.Music
                is ParseResult.Navigate -> Resolution.Navigate(r.shortcut, r.go)
                ParseResult.OpenNavigator -> Resolution.OpenNavigator
                // A value the car does not report goes to the agent, never a made-up answer; so does
                // every question while the snapshot is not live: it is never cleared on transport
                // loss, and the range, kept elsewhere, would be just as old.
                is ParseResult.Ask -> r.question
                    .takeIf { gate.snapshotAgeMs()?.let { it <= ASK_MAX_SNAPSHOT_AGE_MS } == true }
                    ?.answer(gate.vehicleSnapshot(), gate.rangeKm(), language)
                    ?.let { Resolution.Answer(r.question, it) } ?: Resolution.None(VoiceRefusal.VALUE_UNKNOWN)
                ParseResult.Unrecognized -> Resolution.None(VoiceRefusal.UNRECOGNIZED)
            }
        }
    }

    /** Execute a resolved command and set the terminal voice UI state. */
    private suspend fun apply(res: Resolution, transcript: String, decodeMs: Long) {
        when (res) {
            is Resolution.Cmd -> execute(res.commands, transcript, decodeMs, res.label)
            is Resolution.RelTemp -> dispatchRelativeTemp(res.sign, transcript, decodeMs)
            is Resolution.Vol -> dispatchVolume(res.payload, transcript, decodeMs)
            Resolution.Music -> dispatchMusic(transcript, decodeMs)
            is Resolution.Navigate -> dispatchHomeWork(res.shortcut, res.go, transcript, decodeMs)
            Resolution.OpenNavigator -> dispatchOpenNavigator(transcript, decodeMs)
            is Resolution.Answer -> answer(res, transcript, decodeMs)
            is Resolution.Auto -> fireAutomation(res.match, transcript, decodeMs)
            is Resolution.None -> handOffToAgent(transcript, transcript, decodeMs, res.reason)
        }
    }

    /** Schedule the voice UI state's fall-back to Idle after a terminal state. Cancels any prior pending
     *  reset; the generation token + busy check guarantee a newer session's state is never
     *  clobbered (a reset only fires if its generation is still current and no session is active). */
    private fun scheduleIdleReset() {
        val gen = resetGen.incrementAndGet()
        resetJob?.cancel()
        resetJob = scope.launch {
            delay(idleResetDelayMs)
            if (resetGen.get() == gen && !busy.get()) {
                _state.value = VoiceUiState.Idle
            }
        }
    }

    /** Arms the orb-dialog clear after a terminal answer: waits out the spoken answer (immediate if
     *  TTS is off/idle, since speaking is already false), then hides the dialog block after a dwell.
     *  Cancels any previously armed clear so only the latest answer's timer runs.
     *
     *  A driver who only hears the answer needs the fixed dwell after it is spoken; a driver who
     *  has to READ it needs time proportional to its length, so an unspoken long answer stays up
     *  until it can be read (bounded by [DIALOG_READ_MAX_MS] — the orb must not sit there forever). */
    private fun scheduleClear(text: String, spoken: Boolean) {
        clearJob?.cancel()
        clearJob = scope.launch {
            ttsEngine.speaking.first { !it }   // wait out the spoken answer (immediate if TTS off)
            delay(readingDwellMs(text, spoken))
            clearDialogHook()
        }
    }

    /** How long the dialog block stays after the answer is on screen. */
    private fun readingDwellMs(text: String, spoken: Boolean): Long =
        if (spoken) dialogClearDelayMs
        else (text.length * DIALOG_READ_MS_PER_CHAR).coerceIn(dialogClearDelayMs, DIALOG_READ_MAX_MS)

    /** Cancels a pending orb-dialog clear so a new utterance keeps the block on screen. */
    private fun cancelScheduledClear() {
        clearJob?.cancel()
    }

    /** Configured end-of-phrase silence threshold in ms; guarded so strict test mocks without a
     *  stub fall back to the default 800 ms, like [followUpAfterCommand]'s follow-up setting. */
    private fun silenceThresholdMs(): Int =
        runCatching { gate.silenceThresholdMs() }.getOrDefault(AssistantSettings.DEFAULT_SILENCE_THRESHOLD_MS)

    /**
     * Applies the follow-up listening setting (`assistant_follow_up_sec`) after a done local
     * command: 0 s closes the session once the reply is heard, or, when nothing was said aloud,
     * once the text had time to be read ([closeAfterCommandReply]); a positive value keeps the
     * session listening for that many seconds after the reply and closes it on silence — the
     * same FOLLOW_UP window the Stage opens after an agent reply. The gate read is guarded: a
     * gate that cannot report the follow-up seconds falls back to the legacy close flag, and a
     * failed read keeps the session open, as before.
     */
    private fun followUpAfterCommand(text: String, spoken: Boolean) {
        if (sessionJob == null) return
        val seconds = runCatching { gate.followUpSeconds() }.getOrNull()
        if (seconds == null) {
            if (runCatching { gate.closeAfterCommand() }.getOrDefault(false)) {
                closeAfterCommandReply(text, spoken)
            }
            return
        }
        when {
            seconds <= 0 -> closeAfterCommandReply(text, spoken)
            spoken -> armFollowUpWindow(seconds)
            else -> startListeningWindow(ListeningMode.FOLLOW_UP, seconds * SECOND_MS)
        }
    }

    /** Closes the session after a done command's reply when the follow-up listening window is off. */
    private fun closeAfterCommandReply(text: String, spoken: Boolean) {
        scheduleSessionClose(REASON_AUTO_CLOSE, waitForSpeech = spoken, dwellMs = readingDwellMs(text, spoken = false))
    }

    /**
     * Arms the follow-up listening window after a spoken offline-command reply: waits for the
     * reply's playback to end (bounded start wait, like [scheduleSessionClose]), then opens a
     * [ListeningMode.FOLLOW_UP] window of [seconds]. Kept apart from the listening-window job
     * ([clearListenWindow]) on purpose: our own TTS starting clears any open window, and this
     * arm still has to run until that playback ends. A new utterance, barge-in, Stage window
     * or session end clears it ([clearListenWindowAndArm], [startListeningWindow]); the arm
     * hands its own job to [startListeningWindow] so the still-current check and the window
     * registration are one atomic step under [listenLock].
     */
    private fun armFollowUpWindow(seconds: Int) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            withTimeoutOrNull(SPEAK_START_GRACE_MS) { ttsEngine.speaking.first { it } }
            ttsEngine.speaking.first { !it }
            startListeningWindow(ListeningMode.FOLLOW_UP, seconds * SECOND_MS, expectedArm = coroutineContext[Job])
        }
        synchronized(listenLock) {
            followUpArmJob?.cancel()
            followUpArmJob = job
        }
        job.start()
    }

    /** Closes the running session after the reply: with [waitForSpeech] once playback began and
     *  ended, else after [dwellMs]. [reason] goes to the session-stop trace. A newer close
     *  replaces a pending one. */
    private fun scheduleSessionClose(reason: String, waitForSpeech: Boolean, dwellMs: Long = 0L) {
        val closingJob = sessionJob ?: return
        Log.i(TAG, "$reason auto-close armed: waitForSpeech=$waitForSpeech dwellMs=$dwellMs")
        pendingClose?.job?.cancel()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            if (waitForSpeech) {
                // speak()/enqueue() returns before the TTS worker flips speaking=true, so waiting
                // for !speaking alone completes immediately and would cut the reply before it
                // starts. Wait (bounded) for playback to begin, then for it to end; if it never
                // begins (TTS off, synth failed), the grace elapses and the session still closes.
                withTimeoutOrNull(SPEAK_START_GRACE_MS) { ttsEngine.speaking.first { it } }
                ttsEngine.speaking.first { !it }   // let the reply finish first
            } else {
                delay(dwellMs)
            }
            ensureActive()   // a cancel that landed right as the wait ended still wins
            // PTT restarting a session stops TTS -- the very signal this coroutine waits for --
            // so only close the session this reply belongs to, never a newer one the user has
            // already started.
            if (sessionJob === closingJob) stopContinuousSession(reason)
        }
        pendingClose = PendingClose(reason, job)
        job.start()
    }

    private suspend fun execute(
        commands: List<String>,
        transcript: String,
        decodeMs: Long,
        label: String = VoiceCommandLabels.of(commands),
    ) {
        val resolvedCommands = memoryStore?.let { mem ->
            commands.flatMap { cmd -> DriverPreferenceResolver.applyToOfflineCommand(cmd, mem, transcript).split("+") }
        } ?: commands
        val snapshot = gate.vehicleSnapshot()
        val cmdLog = resolvedCommands.joinToString("+")
        // Fail CLOSED on unknown speed for window- and sunroof-open commands (both speed-gated
        // predicates after the T12 split): ActionDispatcher.safetyBlockReason() returns null
        // (no block) when data == null, so without this guard a voice "open the windows" /
        // "open the sunroof" at unknown speed would dispatch unchecked. Sunshade needs no speed
        // and is not held.
        // Automations keep the fail-soft data==null semantics untouched.
        if (snapshot == null && resolvedCommands.any {
                ActionDispatcher.isWindowOpenCommand(it) || ActionDispatcher.isSunroofOpenCommand(it)
            }) {
            earcon.fail()
            val reason = ActionDispatcher.BlockReason.SpeedUnknown.toText(context)
            _state.value = VoiceUiState.Blocked(reason)
            record(nluEntry(transcript, decodeMs, label, VoiceJournalEntry.Outcome.BLOCKED)
                .copy(reason = reason, refusal = VoiceRefusal.gate("speed_unknown")), "NLU blocked (speed unknown): cmd=$cmdLog")
            announce(VoiceOverlayText.refused(agentIdentity().language, transcript, reason), VoiceOverlayText.OUTCOME_FAILED)
            return
        }
        // The live snapshot is passed through so ActionDispatcher's safety gates
        // (>80 km/h window-open block, frunk standstill block) apply to voice
        // commands exactly as they do to automations (voice-agent spec invariant).
        // DispatchResult.reason holds the error string (not .message — real field name is `reason`).
        // Plural seats resolve to several commands: dispatch in order, stop at the first
        // failure so the announce never claims success for a half-done utterance (#98).
        var failReason: String? = null
        for (command in resolvedCommands) {
            val result = actionDispatcher.dispatch(
                ActionDef(command = command, displayName = command, kind = "param"),
                data = snapshot
            )
            if (!result.success) {
                failReason = result.reason ?: transcript
                break
            }
        }
        if (failReason == null) {
            earcon.ok()
            _state.value = VoiceUiState.Done(transcript)
            record(nluEntry(transcript, decodeMs, label, VoiceJournalEntry.Outcome.OK),
                "NLU dispatched: cmd=$cmdLog")
            announce(VoiceOverlayText.done(agentIdentity().language, transcript), VoiceOverlayText.OUTCOME_DONE, done = true)
            reportLocalCommand(transcript)
        } else {
            earcon.fail()
            _state.value = VoiceUiState.Blocked(failReason)
            record(nluEntry(transcript, decodeMs, label, VoiceJournalEntry.Outcome.BLOCKED)
                .copy(reason = failReason, refusal = VoiceRefusal.DISPATCH_FAILED), "NLU blocked: cmd=$cmdLog")
            announce(VoiceOverlayText.refused(agentIdentity().language, transcript, failReason), VoiceOverlayText.OUTCOME_FAILED)
        }
    }

    /** Relative temperature: read the live AC setpoint, step +-1, clamp 16..33,
     *  then dispatch as an absolute set. Fail-soft if the setpoint is unknown. */
    private suspend fun dispatchRelativeTemp(sign: Int, transcript: String, decodeMs: Long) {
        val acTemp = gate.vehicleSnapshot()?.acTemp
        if (acTemp == null) {
            earcon.fail()
            val lang = agentIdentity().language
            val reason = VoiceOverlayText.tempUnknown(lang)
            _state.value = VoiceUiState.Blocked(reason)
            record(nluEntry(transcript, decodeMs, "ac_temp_step=$sign", VoiceJournalEntry.Outcome.BLOCKED)
                .copy(
                    reason = VoiceOverlayText.tempUnknown(VoiceLanguage.RU),
                    refusal = VoiceRefusal.gate("ac_temp_unknown"),
                ), "NLU blocked (acTemp unknown)")
            announce(VoiceOverlayText.refused(lang, transcript, reason), VoiceOverlayText.OUTCOME_FAILED)
            return
        }
        val target = (acTemp + sign).coerceIn(16, 33)
        execute(listOf("设置温度$target"), transcript, decodeMs)
    }

    /** Media volume is not speed-gated (not a window op). Dispatch as a
     *  media_volume action; the dispatcher's AudioManager applies it. */
    private suspend fun dispatchVolume(payload: String, transcript: String, decodeMs: Long) {
        dispatchMedia(ActionDef(command = "media_volume", displayName = transcript, kind = "media_volume", payload = payload),
            "media_volume=$payload", transcript, decodeMs)
    }

    /** Yandex Music's personal mix: the very action the agent's play_music dispatches with no
     *  query, and the same session close after the reply, or the orb would duck the music. */
    private suspend fun dispatchMusic(transcript: String, decodeMs: Long) {
        val action = ActionDef(command = "", displayName = appStrings.get(R.string.voice_local_command_music), kind = "yandex_music",
            payload = JSONObject().put("mode", "mybeat").toString())
        if (dispatchMedia(action, "yandex_music=mybeat", transcript, decodeMs)) {
            scheduleSessionClose(REASON_PLAY_MUSIC, waitForSpeech = true)
        }
    }

    /** "let's go home / to work": the stored Home/Work slot or, without one, the configured
     *  navigator's saved shortcut through [RouteStarter.launchHomeWork] (Section 4.13, Section
     *  4.17, AV-10). [go] is the "let's go" flag: false builds the route for the driver, true also
     *  starts guidance where the navigator needs its own start button (Yandex Navigator). */
    private suspend fun dispatchHomeWork(shortcut: String, go: Boolean, transcript: String, decodeMs: Long) {
        val slot = if (shortcut == "work") HomeWorkSlot.WORK else HomeWorkSlot.HOME
        val lang = agentIdentity().language
        val outcome = routeStarter?.launchHomeWork(slot, go)
            ?: RouteLaunchOutcome.Failure(RouteLaunchFailure.UNAVAILABLE)
        val failure = when (outcome) {
            is RouteLaunchOutcome.Failure -> {
                val localized = when (outcome.reason) {
                    RouteLaunchFailure.NAVIGATOR_NOT_INSTALLED -> VoiceOverlayText.noNavigator(lang)
                    RouteLaunchFailure.NOT_FOUND -> VoiceOverlayText.addressNotFound(
                        lang, VoiceOverlayText.homeWorkPlaceName(lang, shortcut) ?: shortcut,
                    )
                    else -> VoiceOverlayText.routeFailed(lang)
                }
                // RouteStarter failure reasons are model-facing; the overlay and journal stay localized.
                Failure(localized, localized)
            }
            else -> null
        }
        // RouteStarter owns the slot-or-shortcut choice and does not report which one it used.
        report("navigate=$shortcut", "cmd=navigate shortcut=$shortcut go=$go via=route", failure, transcript, decodeMs)
    }

    /** "open the navigator": the configured navigator's first launch package installed here
     *  through [NavigatorAppsPort.configuredPackages] (Section 4.13, Section 4.17). */
    private suspend fun dispatchOpenNavigator(transcript: String, decodeMs: Long) {
        val pkg = installedNavigator()
        if (pkg == null) {
            report("app_launch=navigator", "cmd=app_launch package=none",
                Failure("no navigator package installed", VoiceOverlayText.noNavigator(agentIdentity().language)),
                transcript, decodeMs)
            return
        }
        dispatchMedia(ActionDef(command = "", displayName = appStrings.get(R.string.voice_local_command_open_navigator), kind = "app_launch",
            payload = JSONObject().put("packageName", pkg).toString()), "app_launch=$pkg", transcript, decodeMs)
    }

    /** The first configured navigator package that has a launcher entry here (the check
     *  app_launch itself makes), or null when none has. */
    private suspend fun installedNavigator(): String? = navigatorApps?.configuredPackages().orEmpty()
        .firstOrNull { context.packageManager.getLaunchIntentForPackage(it) != null }

    /** Runs a dictionary media [action] (never speed-gated) and reports it like any command;
     *  [label] is its journal command. True when it ran. */
    private suspend fun dispatchMedia(action: ActionDef, label: String, transcript: String, decodeMs: Long): Boolean {
        val result = actionDispatcher.dispatch(action, data = gate.vehicleSnapshot())
        report(label, "cmd=${action.kind} payload=${action.payload}",
            if (result.success) null else Failure(result.reason ?: transcript), transcript, decodeMs)
        return result.success
    }

    /** Why a dictionary action did not run: [reason] is journaled and logged; [plain], when set,
     *  is shown and said instead of [reason] and [VoiceOverlayText.OUTCOME_FAILED]. */
    private class Failure(val reason: String, val plain: String? = null)

    /** Reports a dictionary action like any command; [label] is its journal command, [what]
     *  names it in the log line, [failure] is null when it ran. */
    private suspend fun report(label: String, what: String, failure: Failure?, transcript: String, decodeMs: Long) {
        val lang = agentIdentity().language
        if (failure == null) {
            earcon.ok()
            _state.value = VoiceUiState.Done(transcript)
            record(nluEntry(transcript, decodeMs, label, VoiceJournalEntry.Outcome.OK),
                "NLU dispatched: $what")
            announce(VoiceOverlayText.done(lang, transcript), VoiceOverlayText.OUTCOME_DONE, done = true)
            reportLocalCommand(transcript)
        } else {
            val shown = failure.plain ?: failure.reason
            earcon.fail()
            _state.value = VoiceUiState.Blocked(shown)
            record(nluEntry(transcript, decodeMs, label, VoiceJournalEntry.Outcome.BLOCKED)
                .copy(reason = failure.reason, refusal = VoiceRefusal.DISPATCH_FAILED),
                "NLU blocked: $what")
            val spoken = if (lang == VoiceLanguage.RU) {
                failure.plain ?: VoiceOverlayText.OUTCOME_FAILED
            } else {
                VoiceOverlayText.OUTCOME_FAILED
            }
            announce(VoiceOverlayText.refused(lang, transcript, shown), spoken)
        }
    }

    /** A dictionary question answered from the car's readings: said and shown like any other
     *  outcome, journaled as a built-in command with the answer, so a log tells it from the agent. */
    private suspend fun answer(res: Resolution.Answer, transcript: String, decodeMs: Long) {
        earcon.ok()
        _state.value = VoiceUiState.Done(transcript)
        record(nluEntry(transcript, decodeMs, res.label, VoiceJournalEntry.Outcome.OK).copy(answer = res.text),
            "NLU answered: cmd=${res.label} answerLen=${res.text.length}")
        announce(res.text, res.text, done = true)
    }

    private suspend fun fireAutomation(match: VoiceAutomationMatch, transcript: String, decodeMs: Long) {
        val lang = agentIdentity().language
        val ruleId = match.ruleId
        fun entry(outcome: VoiceJournalEntry.Outcome, reason: String? = null, refusal: String? = null) =
            VoiceJournalEntry(transcript = transcript, route = VoiceJournalEntry.Route.AUTOMATION,
                detail = withDecodeMs(transcript, decodeMs), outcome = outcome, reason = reason,
                command = match.ruleName, refusal = refusal, asrMs = decodeMs)
        when (automationEngine.fireVoiceRule(ruleId, gate.vehicleSnapshot())) {
            VoiceFireResult.Fired -> {
                // Fired means the rule's actions were handed off to the engine's own
                // scope, not that they already finished (they may still contain a delay);
                // say the running key ([VoiceOverlayText.OUTCOME_RUNNING]), not the done one.
                earcon.ok(); _state.value = VoiceUiState.Done(transcript)
                record(entry(VoiceJournalEntry.Outcome.OK),
                    "NLU automation fired: ruleId=$ruleId")
                announce(VoiceOverlayText.running(lang, transcript), VoiceOverlayText.OUTCOME_RUNNING, done = true)
                reportLocalCommand(transcript)
            }
            VoiceFireResult.Confirming -> {
                earcon.ok(); _state.value = VoiceUiState.Done(transcript)
                record(entry(VoiceJournalEntry.Outcome.OK),
                    "NLU automation confirming: ruleId=$ruleId")
                announce(VoiceOverlayText.done(lang, transcript), VoiceOverlayText.OUTCOME_DONE, done = true)
                reportLocalCommand(transcript)
            }
            VoiceFireResult.ParkRequired -> {
                // Same app-locale resolution as BlockReason.toText — the application
                // context follows the head unit's system locale, not the app language (#162).
                val reason = context.appLocalizedContext().getString(R.string.voice_block_park_required)
                earcon.fail(); _state.value = VoiceUiState.Blocked(reason)
                record(entry(VoiceJournalEntry.Outcome.BLOCKED, reason, VoiceRefusal.gate("park_required")),
                    "NLU automation blocked (park required): ruleId=$ruleId")
                announce(VoiceOverlayText.refused(lang, transcript, reason), VoiceOverlayText.OUTCOME_FAILED)
            }
            VoiceFireResult.SpeedUnknown -> {
                val reason = ActionDispatcher.BlockReason.SpeedUnknown.toText(context)
                earcon.fail(); _state.value = VoiceUiState.Blocked(reason)
                record(entry(VoiceJournalEntry.Outcome.BLOCKED, reason, VoiceRefusal.gate("speed_unknown")),
                    "NLU automation blocked (speed unknown): ruleId=$ruleId")
                announce(VoiceOverlayText.refused(lang, transcript, reason), VoiceOverlayText.OUTCOME_FAILED)
            }
            VoiceFireResult.NotFound -> {
                earcon.fail(); _state.value = VoiceUiState.NotUnderstood(transcript)
                record(entry(VoiceJournalEntry.Outcome.NOT_UNDERSTOOD, refusal = VoiceRefusal.RULE_NOT_FOUND),
                    "NLU automation rule not found: ruleId=$ruleId")
                if (transcript.isNotBlank()) {
                    announce(VoiceOverlayText.notUnderstood(lang, transcript), VoiceOverlayText.OUTCOME_NOT_UNDERSTOOD)
                }
            }
        }
    }

    /** A resolved, actionable command. Decoupled from ParseResult/automation so a transcript can be
     *  resolved once (side-effect-free) and applied later — the basis of early-fire vs final routing. */
    private sealed interface Resolution {
        /** [label] is the readable command for the journal ("phrase:<id>" for a user phrase). */
        data class Cmd(val commands: List<String>, val label: String) : Resolution
        data class RelTemp(val sign: Int) : Resolution
        data class Vol(val payload: String) : Resolution
        data object Music : Resolution
        data class Navigate(val shortcut: String, val go: Boolean) : Resolution
        data object OpenNavigator : Resolution
        /** A dictionary question with the value known: [text] is said, nothing is dispatched. */
        data class Answer(val question: VehicleQuestion, val text: String) : Resolution {
            val label: String get() = "ask:${question.id}"
        }
        data class Auto(val match: VoiceAutomationMatch) : Resolution
        /** Nothing local claimed the phrase: it goes to the agent; [reason] is a VoiceRefusal code. */
        data class None(val reason: String) : Resolution

        /** The route code of the trace. */
        val route: String get() = when (this) {
            is Cmd -> if (label.startsWith("phrase:")) "phrase" else "nlu"
            is RelTemp, is Vol, Music, is Navigate, OpenNavigator, is Answer -> "nlu"
            is Auto -> "automation"
            is None -> "agent"
        }
    }

    /** Journal entry of a built-in command (parser or user phrase) outcome. */
    private fun nluEntry(transcript: String, decodeMs: Long, command: String, outcome: VoiceJournalEntry.Outcome) =
        VoiceJournalEntry(transcript = transcript, route = VoiceJournalEntry.Route.NLU,
            detail = withDecodeMs(transcript, decodeMs), outcome = outcome, command = command, asrMs = decodeMs)

    companion object {
        private const val TAG = "VoiceController"

        // Longest value one logcat summary field may carry (an automation name).
        private const val LOG_FIELD_CHARS = 200

        /** The one-line logcat summary of a journal entry: every value flattened to one line,
         *  quotes escaped and capped, so a name with a newline or a quote cannot break it.
         *  Of what was heard only the length is written: the log file can be shared. */
        internal fun logLine(e: VoiceJournalEntry): String {
            fun v(s: String?) = s?.let { TurnTrace.sanitize(VoiceJournalDump.oneLine(it), LOG_FIELD_CHARS) } ?: "-"
            return "heard_len=${e.transcript.length} route=${e.route.code} cmd=${v(e.command)} reason=${v(e.refusal)}"
        }

        /** The detail line next to [logLine], flattened and capped the same way. */
        internal fun logDetail(msg: String): String =
            TurnTrace.sanitize(VoiceJournalDump.oneLine(msg), LOG_DETAIL_CHARS)

        private const val LOG_DETAIL_CHARS = 500

        // Dwell on a terminal state before auto-returning to Idle. Short on purpose —
        // long enough to read the not-understood state, short enough to feel instant.
        private const val IDLE_RESET_DELAY_MS = 1200L

        // Wave D2: dwell before the orb dialog block ("You: …"/"Agent: …") is cleared, measured from
        // when the spoken answer finishes (or from when it is shown, if TTS is off).
        private const val DIALOG_CLEAR_MS = 6_000L

        // Reading dwell for an answer nobody spoke aloud: rough Russian reading speed, ~1000
        // characters per minute, with a hard cap so the block never squats on the screen.
        private const val DIALOG_READ_MS_PER_CHAR = 60L
        private const val DIALOG_READ_MAX_MS = 30_000L

        // Oldest vehicle snapshot a dictionary question is answered from; an older one goes to the agent.
        private const val ASK_MAX_SNAPSHOT_AGE_MS = 30_000L

        // Continuous session (Wave B): silence auto-stop. Wave P removed the hard session cap --
        // long conversations must never be cut off; silence is the only automatic exit.
        private const val SILENCE_AUTOSTOP_MS = 30_000L

        // Cumulative silence that tells post-speech silence from the closing tick the ASR emits
        // just before it decodes a segment: that tick carries about the VAD's minimum silence
        // (assistant_silence_threshold_ms, 0.8 s by default) plus one frame, so stay well above
        // the configured threshold ([windowResumeSilenceMs] raises this floor when needed).
        private const val WINDOW_RESUME_SILENCE_MS = 1_500L

        // Margin above the configured VAD min-silence: one 32 ms VAD frame plus scheduling slack.
        private const val WINDOW_RESUME_MARGIN_MS = 200L

        /** Silence after which a suspended Stage window resumes: the 1.5 s floor, raised above the
         *  configured VAD min-silence plus one frame so a long threshold never resumes mid-endpoint. */
        internal fun windowResumeSilenceMs(silenceThresholdMs: Int): Long =
            maxOf(WINDOW_RESUME_SILENCE_MS, silenceThresholdMs + WINDOW_RESUME_MARGIN_MS)

        // One second in milliseconds; converts the follow-up listening setting to a window.
        private const val SECOND_MS = 1_000L
        private const val NANOS_PER_MS = 1_000_000L

        // Longest a phrase waits for the previous one's hand-off, which normally takes milliseconds.
        private const val ROUTING_ORDER_WAIT_MS = 1_500L

        // Wave P play_music auto-close: how long to wait for the reply's playback to actually
        // begin (speaking=false -> true) before giving up and closing anyway. Covers offline
        // synth latency and the online 2 s per-sentence timeout with margin.
        private const val SPEAK_START_GRACE_MS = 5_000L

        // Session-stop reason of a done offline command's close when follow-up listening is off.
        private const val REASON_AUTO_CLOSE = "auto-close"

        // Session-stop reason of the play_music close; a new phrase never cancels that one.
        private const val REASON_PLAY_MUSIC = "play_music"

        // Session-stop reasons of the Stage listening close and of the listening-window expiry.
        private const val REASON_STAGE_CLOSE = "stage-close"
        private const val REASON_LISTENING_WINDOW = "listening-window"

        // Buffer of the VoiceSessionPort flows; the bridge's collectors are always ready.
        private const val PORT_BUFFER = 8

        // Outcome reported in a `local command` event for a successful offline command.
        private const val LOCAL_COMMAND_DONE = "done"

        // Playback window grace period after our own audio was last audible (or enqueued): the
        // tail of the agent's voice can still reach the mic (see lastSpeakingSeenMs). Not measured
        // yet (500 ms before 28.09); the "echo tail:" line logs the real tail after every reply.
        private const val TTS_ECHO_GRACE_MS = 200L

        /** Pure so it is unit-testable without a real clock/session: whether the mic currently
         *  hears our own playback -- either TTS is audible right now, or we're still inside the
         *  post-speech grace window. */
        internal fun inPlaybackWindow(nowMs: Long, windowEndMs: Long, audible: Boolean): Boolean =
            audible || nowMs < windowEndMs
    }
}

/** Capture-thread mark attached to each mic frame: whether playback gated it and when it was read. */
internal data class FrameMark(val gated: Boolean, val capturedAtMs: Long)

/**
 * The driver-speaking [flag] of one session, fed by the frame loop as speech is heard and by the
 * ordered recognizer events, which can trail it by a whole recognition. Thread-safe.
 */
private class SpeechActivity(private val flag: MutableStateFlow<Boolean>) {
    /** True while the frame loop hears speech; always false for a recognizer that does not report it. */
    @Volatile var isHeard = false
        private set

    /** The end of speech leaves [flag] to the phrase's own events: it is still being recognised. */
    @Synchronized
    fun onHeard(heard: Boolean) {
        isHeard = heard
        if (heard) flag.value = true
    }

    /** An utterance or silence tick: clears [flag] unless newer speech is being heard. */
    @Synchronized
    fun onPhraseEvent() {
        flag.value = isHeard
    }
}

/**
 * Capture times of the frames forwarded to the recognizer, by their zero-based index in that
 * flow. Keeps the last [MAX_FRAMES]. Thread-safe: frames are forwarded on another coroutine than
 * the one reading the recognizer's events.
 */
private class CaptureTimes {
    private val times = ArrayDeque<Long>()
    private var dropped = 0

    @Synchronized
    fun add(capturedAtMs: Long) {
        times.addLast(capturedAtMs)
        if (times.size <= MAX_FRAMES) return
        times.removeFirst()
        dropped++
    }

    /** Null when frame [index] was never forwarded or is no longer kept. */
    @Synchronized
    fun at(index: Int): Long? = times.getOrNull(index - dropped)

    @Synchronized
    fun latest(): Long? = times.lastOrNull()

    private companion object {
        // About two minutes of 100 ms reads: longer than the longest phrase plus its requests.
        const val MAX_FRAMES = 1_200
    }
}

/** Control-flow signal to auto-stop the continuous session on prolonged silence. A
 *  CancellationException so it tears down the collect chain (mic, VAD, recognizer) cleanly. */
private object StopSession : CancellationException("voice-session-silence-timeout")
