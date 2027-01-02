package com.bydmate.app.di

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.bydmate.app.BuildConfig
import com.bydmate.app.R
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.platform.LegacyHeadUnit
import com.bydmate.app.service.TrackingService
import com.bydmate.app.voice.*
import com.bydmate.app.util.appLocalizedContext
import com.bydmate.app.voice.online.CloudTtsChirpBackend
import com.bydmate.app.voice.online.ElevenLabsTtsBackend
import com.bydmate.app.voice.online.GeminiTtsBackend
import com.bydmate.app.voice.online.GoogleAiStudioSttClient
import com.bydmate.app.voice.online.GoogleAiStudioTtsBackend
import com.bydmate.app.voice.online.MiniMaxTtsBackend
import com.bydmate.app.voice.online.OnlineProviderCatalog
import com.bydmate.app.voice.online.OnlineTtsFailureKind
import com.bydmate.app.voice.online.OnlineTtsFailureNotifier
import com.bydmate.app.voice.online.OnlineTtsFailureOutcome
import com.bydmate.app.voice.online.OnlineVoiceCatalog
import com.bydmate.app.voice.online.OpenRouterSttClient
import com.bydmate.app.voice.online.OpenRouterTtsBackend
import com.bydmate.app.voice.online.SttProviderCatalog
import com.bydmate.app.voice.online.SttProviderRuntime
import com.bydmate.app.voice.online.TtsLatencyStats
import com.bydmate.app.voice.online.TtsRouter
import com.bydmate.app.voice.online.effectiveTtsSource
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Named
import javax.inject.Singleton

/**
 * Returns the resolved TTS source, migrating legacy "openai" to "offline" at the runtime read
 * seam so that a user who speaks before ever opening Settings still gets the correct source.
 * Calls [persist] with the new value when a migration is needed (idempotent: next read will
 * see the already-written "offline" and skip this branch entirely).
 */
internal fun migrateLegacyTtsSource(stored: String, persist: (String) -> Unit): String {
    if (stored == "openai") {
        persist(TtsRouter.OFFLINE)
        return TtsRouter.OFFLINE
    }
    return stored
}

/** The toast sentence that names why the online voice failed, and the fix when the user has one. */
internal fun failureReasonRes(kind: OnlineTtsFailureKind): Int = when (kind) {
    OnlineTtsFailureKind.DATA_POLICY -> R.string.tts_online_failed_policy
    OnlineTtsFailureKind.GOOGLE_API_DISABLED -> R.string.tts_online_failed_google_api_disabled
    OnlineTtsFailureKind.GOOGLE_BILLING_DISABLED -> R.string.tts_online_failed_google_billing_disabled
    OnlineTtsFailureKind.GOOGLE_KEY_RESTRICTED -> R.string.tts_online_failed_google_key_restricted
    OnlineTtsFailureKind.GOOGLE_KEY_TYPE_UNSUPPORTED -> R.string.tts_online_failed_google_key_type
    OnlineTtsFailureKind.OTHER -> R.string.tts_online_failed_other
}

/** The toast clause that says what covered the rest of a reply the online voice failed to speak. */
internal fun failureOutcomeRes(outcome: OnlineTtsFailureOutcome): Int = when (outcome) {
    OnlineTtsFailureOutcome.LOCAL -> R.string.tts_online_failed_spoken_local
    OnlineTtsFailureOutcome.SILENT -> R.string.tts_online_failed_silent
    OnlineTtsFailureOutcome.PARTIAL -> R.string.tts_online_failed_partial
}

@Module
@InstallIn(SingletonComponent::class)
object VoiceModule {
    // Logged once if the TtsEngine binding stops being reply-tracked, so the silent fallback to
    // the raw speaking flag plus clause grace cannot happen unnoticed.
    private val replyActiveFallbackLogged = AtomicBoolean(false)

    private fun replyActiveOf(ttsEngine: TtsEngine): StateFlow<Boolean>? {
        if (ttsEngine is ReplyTrackedTtsEngine) return ttsEngine.replyActive
        if (replyActiveFallbackLogged.compareAndSet(false, true)) {
            Log.w("VoiceModule", "TtsEngine is not reply-tracked; speaking hold falls back to clause grace")
        }
        return null
    }

    @Provides @Singleton
    fun provideTtsModelManager(@ApplicationContext ctx: Context, http: OkHttpClient) =
        TtsModelManager(ctx, http)

    @Provides @Singleton
    fun provideAsrModels(@ApplicationContext ctx: Context, http: OkHttpClient): AsrModels =
        AsrModels(ctx, http)

    @Provides @Singleton
    fun provideGigaAmModelManager(models: AsrModels): GigaAmModelManager =
        models.manager(AsrModelSpec.GIGAAM_V3_RU)

    @Provides @Singleton
    fun provideOpenRouterSttClient(http: OkHttpClient, connections: LlmConnectionResolver): OpenRouterSttClient =
        OpenRouterSttClient(http, connections)

    @Provides @Singleton
    fun provideGoogleSttClient(http: OkHttpClient, connections: LlmConnectionResolver): GoogleAiStudioSttClient =
        GoogleAiStudioSttClient(http, connections)

    @Provides @Singleton
    fun provideAsrLoadGuard(@ApplicationContext ctx: Context) = AsrLoadGuard(ctx)

    @Named("ttsLoadGuard") @Provides @Singleton
    fun provideTtsLoadGuard(@ApplicationContext ctx: Context): AsrLoadGuard =
        AsrLoadGuard(ctx.getSharedPreferences("tts_load_guard", Context.MODE_PRIVATE))

    // Enabled on every Android SDK so Silero VAD's onset latency never clips the first syllable.
    private const val SPEECH_PRE_ROLL_MS = 400

    /** Direct offline-engine builder, kept as a non-Hilt entry point for the Android 10 head-unit tests. */
    fun provideContinuousAsr(
        mm: GigaAmModelManager,
        guard: AsrLoadGuard,
        silenceThresholdMs: () -> Int = { AssistantSettings.DEFAULT_SILENCE_THRESHOLD_MS },
        partialsEnabled: () -> Boolean = { false },
    ): ContinuousAsr =
        GigaAmAsrEngine(
            mm,
            loadGuard = guard,
            warmVad = LegacyHeadUnit.isAndroid10,
            preRollMs = SPEECH_PRE_ROLL_MS,
            silenceThresholdMs = silenceThresholdMs,
            partialsEnabled = partialsEnabled,
        )

    @Provides @Singleton
    fun provideContinuousAsr(
        @ApplicationContext ctx: Context,
        models: AsrModels,
        guard: AsrLoadGuard,
        stt: OpenRouterSttClient,
        googleStt: GoogleAiStudioSttClient,
    ): ContinuousAsr {
        if (BuildConfig.DEBUG) DebugVoiceSeam.recognizer?.let { return it }
        val prefs = { ctx.getSharedPreferences("voice", Context.MODE_PRIVATE) }
        val language = { VoiceLanguage.fromCode(prefs().getString(VoiceLanguage.PREF_KEY, null)) }
        // Live reads: engines are cached per SttEngineKey, so every lambda is read per session or
        // per utterance and a settings change applies without rebuilding the cached engine.
        val selection = { AssistantSettings.sttSelectionFromPrefs(prefs(), language()) }
        val silenceThresholdMs = { AssistantSettings.silenceThresholdMsFromPrefs(prefs()) }
        val liveTranscription = { AssistantSettings.liveTranscriptionEnabledFromPrefs(prefs()) }
        val isReady = { spec: AsrModelSpec -> models.manager(spec).isReady() }
        val providers = SttProviderRuntime(listOf(stt, googleStt))
        val providerConfigured: suspend (String) -> Boolean = providers::configured
        val transcribeCloud: suspend (String, String, FloatArray, VoiceLanguage) -> Result<String> =
            { providerId, model, samples, lang ->
                providers.transcribe(providerId, model, samples, GigaAmAsrEngine.SAMPLE_RATE, lang)
            }
        val boundKeys = SttBoundKeyCache(prefs())
        return LanguageRoutedAsr(
            language = language,
            runnable = { lang ->
                SttRouteResolver.resolve(
                    language = lang,
                    selection = selection(),
                    isReady = isReady,
                    providerReady = providers::ready,
                ).key
            },
            boundKey = boundKeys::key,
            engineFor = { key ->
                when (key) {
                    is SttEngineKey.Offline ->
                        provideContinuousAsr(models.manager(key.spec), guard, silenceThresholdMs, liveTranscription)
                    is SttEngineKey.Cloud -> {
                        val fallbackDecoder = LocalFallbackDecoder(models::manager, guard) { RealRecognizerHandle(it) }
                        val policy = SttDecodePolicy(
                            language = language,
                            selection = selection,
                            isLocalReady = isReady,
                            providerConfigured = providerConfigured,
                            transcribeCloud = transcribeCloud,
                            decodeLocal = fallbackDecoder::decode,
                        )
                        GigaAmAsrEngine(
                            modelManager = models.vadManager(),
                            loadGuard = guard,
                            warmVad = LegacyHeadUnit.isAndroid10,
                            preRollMs = SPEECH_PRE_ROLL_MS,
                            // Per-utterance cloud decode: the policy re-resolves the provider and
                            // model live and falls back to the ready local model on a failure.
                            cloudDecode = { samples -> policy.decode(samples) },
                            cloudReady = { SttProviderCatalog.ALL.any { provider -> providers.ready(provider.id) } },
                            silenceThresholdMs = silenceThresholdMs,
                            // Partials are local-CTC only, so the cloud engine never runs them.
                            onRelease = fallbackDecoder::release,
                            cloudPrewarm = { policy.cloudProviderId()?.let { providers.prewarm(it) } },
                        )
                    }
                }
            },
        )
    }

    @Provides @Singleton
    fun provideRuStressMarker(mm: TtsModelManager): RuStressMarker =
        RuStressMarker {
            listOf("vits-ru-multi", "supertonic-ru")
                .map { File(mm.modelDirPath(it), TtsModelManager.STRESS_DICT_FILE) }
                .firstOrNull { it.isFile }
        }

    @Provides @Singleton
    fun provideSelectedTtsVoice(@ApplicationContext ctx: Context): () -> TtsVoice = {
        val prefs = ctx.getSharedPreferences("voice", Context.MODE_PRIVATE)
        val id = prefs.getString("tts_voice", TtsModelManager.DEFAULT_VOICE_ID) ?: TtsModelManager.DEFAULT_VOICE_ID
        TtsVoiceCatalog.byId(id)
    }

    @Provides @Singleton
    fun provideSpeechStreamRecord(@ApplicationContext ctx: Context): SpeechStreamRecord {
        val prefs = { ctx.getSharedPreferences(VoiceAudioPrefs.PREFS_NAME, Context.MODE_PRIVATE) }
        return SpeechStreamRecord(
            currentRoute = { VoiceAudioPrefs.outputRoute(prefs()) },
            // A confirmed method has a volume of its own: nothing to predict, never the media stream.
            // Not one that needs the voice mode: while that is on the media volume is left alone
            // anyway.
            predict = { route ->
                val saved = VoiceAudioPrefs.savedMethod(prefs(), route)
                if (VoiceAudioPrefs.hasOwnVolume(saved, isVoiceModeActive = false)) {
                    null
                } else {
                    VoiceAudioPrefs.speechOutputStreamType(route, LegacyHeadUnit.isAndroid10)
                }
            },
        )
    }

    @Provides @Singleton
    @Suppress("LongParameterList")
    fun provideTtsEngine(
        speechStream: SpeechStreamRecord,
        mm: TtsModelManager,
        marker: RuStressMarker,
        @ApplicationContext ctx: Context,
        http: OkHttpClient,
        connections: LlmConnectionResolver,
        settings: SettingsRepository,
        selectedTtsVoice: () -> TtsVoice,
        @Named("ttsLoadGuard") ttsGuard: AsrLoadGuard,
        latencyStats: TtsLatencyStats,
        communicationMode: CommunicationSpeechMode = CommunicationSpeechMode(ctx),
        speechFocus: SpeechAudioFocus = SpeechAudioFocus(ctx),
    ): TtsEngine {
        if (BuildConfig.DEBUG) DebugVoiceSeam.ttsEngine?.let { return ReplyTrackedTtsEngine(it) }
        val prefs = { ctx.getSharedPreferences("voice", Context.MODE_PRIVATE) }
        val phraseDir = File(ctx.filesDir, "tts_phrases")
        clearOutdatedPhraseCache(prefs(), phraseDir)
        val selectedSource = selectedTtsSource(prefs)
        val offline = SherpaTtsEngine(
            mm,
            selectedVoice = selectedTtsVoice,
            rate = { prefs().getFloat("tts_rate", 1.0f) },
            liveliness = { prefs().getInt("tts_liveliness", 33) },
            marker = marker,
            loadGuard = ttsGuard,
            voiceLanguage = { VoiceLanguage.fromCode(prefs().getString(VoiceLanguage.PREF_KEY, null)) },
            gain = { VoiceAudioPrefs.gainFraction(VoiceAudioPrefs.volumePercent(prefs())) },
            route = { VoiceAudioPrefs.outputRoute(prefs()) },
            speechStream = speechStream,
            keepModelLoaded = { selectedSource() == TtsRouter.OFFLINE },
            method = { VoiceAudioPrefs.usableMethod(prefs()) },
            communicationMode = communicationMode,
            savedMethod = { VoiceAudioPrefs.savedMethod(prefs()) },
            monitorAudio = { ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager },
            speechFocus = speechFocus,
        )
        // Tells the driver why the online voice went quiet, once per voice and reason, and what
        // covered the rest of the reply.
        val failureNotifier = OnlineTtsFailureNotifier { kind, outcome ->
            Handler(Looper.getMainLooper()).post {
                runCatching {
                    val localized = ctx.appLocalizedContext()
                    val reason = localized.getString(failureReasonRes(kind))
                    val outcomeText = localized.getString(failureOutcomeRes(outcome))
                    Toast.makeText(localized, "$reason $outcomeText", Toast.LENGTH_LONG).show()
                }.onFailure { Log.w("VoiceModule", "online tts failure toast failed", it) }
            }
        }
        return ReplyTrackedTtsEngine(
            TtsRouter(
                delegate = offline,
                backends = buildOnlineBackends(prefs, http, connections, settings),
                selectedSource = selectedSource,
                selectedGender = { if (prefs().getString("agent_gender", "m") == "f") TtsGender.FEMALE else TtsGender.MALE },
                selectedLanguage = languageFor(prefs),
                precachePhrases = {
                    val p = prefs()
                    val lang = VoiceLanguage.fromCode(p.getString(VoiceLanguage.PREF_KEY, null))
                    val persona = AgentPersona.fromId(p.getString("agent_persona", null))
                    val gender = if (p.getString("agent_gender", "m") == "f") TtsGender.FEMALE else TtsGender.MALE
                    lang.outcomePhrases(persona, gender)
                },
                phraseDir = phraseDir,
                onOnlineFailure = failureNotifier::onFailure,
                latencyStats = latencyStats,
            ),
        )
    }

    /**
     * The engine of the output check: the same voices as speech, played only through
     * [OutputCheckTarget.method]. It is not the one the media policy watches.
     */
    @Provides @Singleton @Named(OutputCheck.ENGINE_NAME)
    @Suppress("LongParameterList")
    fun provideOutputCheckEngine(
        target: OutputCheckTarget,
        mm: TtsModelManager,
        marker: RuStressMarker,
        @ApplicationContext ctx: Context,
        http: OkHttpClient,
        connections: LlmConnectionResolver,
        settings: SettingsRepository,
        selectedTtsVoice: () -> TtsVoice,
        @Named("ttsLoadGuard") ttsGuard: AsrLoadGuard,
        communicationMode: CommunicationSpeechMode,
        speechFocus: SpeechAudioFocus,
    ): TtsEngine {
        val prefs = { ctx.getSharedPreferences("voice", Context.MODE_PRIVATE) }
        val offline = SherpaTtsEngine(
            mm,
            selectedVoice = selectedTtsVoice,
            rate = { prefs().getFloat("tts_rate", 1.0f) },
            liveliness = { prefs().getInt("tts_liveliness", 33) },
            marker = marker,
            loadGuard = ttsGuard,
            voiceLanguage = languageFor(prefs),
            gain = { VoiceAudioPrefs.gainFraction(VoiceAudioPrefs.volumePercent(prefs())) },
            route = { target.method?.route ?: AssistantOutputRoute.AUTO },
            keepModelLoaded = { false },
            method = { target.method },
            allowsFallback = false,
            onTrackOpened = { target.openedTrack = it },
            communicationMode = communicationMode,
            monitorAudio = { ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager },
            speechFocus = speechFocus,
        )
        return TtsRouter(
            delegate = offline,
            backends = buildOnlineBackends(prefs, http, connections, settings),
            selectedSource = selectedTtsSource(prefs),
            selectedGender = { if (prefs().getString("agent_gender", "m") == "f") TtsGender.FEMALE else TtsGender.MALE },
            selectedLanguage = languageFor(prefs),
        )
    }

    // The effective TTS source of the `voice` prefs, migrating a legacy stored value on the way.
    private fun selectedTtsSource(prefs: () -> android.content.SharedPreferences): () -> String = {
        val p = prefs()
        val stored = p.getString("tts_source", TtsRouter.OFFLINE) ?: TtsRouter.OFFLINE
        val migrated = migrateLegacyTtsSource(stored) { newVal ->
            Log.i("VoiceModule", "legacy tts_source 'openai' migrated to offline")
            p.edit().putString("tts_source", newVal).apply()
        }
        val gender = if (p.getString("agent_gender", "m") == "f") TtsGender.FEMALE else TtsGender.MALE
        val lang = VoiceLanguage.fromCode(p.getString(VoiceLanguage.PREF_KEY, null))
        effectiveTtsSource(migrated, gender, lang)
    }

    /**
     * One-time clear of the persisted online phrase cache on the first launch after update
     * (D-9, HAR-15): builds before the version flag cached names and message text up to 40
     * characters on disk. The flag lives in the `voice` prefs so the clear runs once.
     */
    private fun clearOutdatedPhraseCache(
        prefs: android.content.SharedPreferences,
        phraseDir: File,
    ) {
        if (prefs.getInt(KEY_TTS_PHRASE_CACHE_VERSION, 0) >= TtsRouter.PHRASE_CACHE_VERSION) return
        runCatching { phraseDir.deleteRecursively() }
        prefs.edit().putInt(KEY_TTS_PHRASE_CACHE_VERSION, TtsRouter.PHRASE_CACHE_VERSION).apply()
    }

    private const val KEY_TTS_PHRASE_CACHE_VERSION = "tts_phrase_cache_version"

    private fun onlineVoiceFor(
        prefs: () -> android.content.SharedPreferences,
        source: String,
    ): (TtsGender) -> String = { gender ->
        val p = prefs()
        val stored = p.getString(OnlineVoiceCatalog.prefKey(source, gender), null)
        val lang = VoiceLanguage.fromCode(p.getString(VoiceLanguage.PREF_KEY, null))
        (OnlineVoiceCatalog.resolve(source, gender, stored, lang)
            ?: OnlineVoiceCatalog.defaultVoice(source, gender)).id
    }

    // Selected online model per provider, read from the "voice" prefs (same file as
    // tts_source); an unknown stored id falls back to the catalog default.
    private fun modelFor(prefs: () -> android.content.SharedPreferences, id: String): () -> String = {
        OnlineProviderCatalog.resolveModel(
            id,
            prefs().getString(OnlineProviderCatalog.modelPref(id), null),
        )
    }

    private fun languageFor(prefs: () -> android.content.SharedPreferences): () -> VoiceLanguage = {
        VoiceLanguage.fromCode(prefs().getString(VoiceLanguage.PREF_KEY, null))
    }

    private fun buildOnlineBackends(
        prefs: () -> android.content.SharedPreferences,
        http: OkHttpClient,
        connections: LlmConnectionResolver,
        settings: SettingsRepository,
    ): List<com.bydmate.app.voice.online.OnlineTtsBackend> {
        return listOf(
            // One `gemini` source over two transports: Google AI Studio direct whenever its key
            // is set — it is the only streaming route and wins for unary, streaming and identity
            // alike — else OpenRouter. Both read the selected Gemini model from the `voice`
            // prefs; the OpenRouter transport maps the bare catalog id to the `google/`-prefixed
            // id that endpoint addresses.
            GeminiTtsBackend(
                openRouter = OpenRouterTtsBackend(
                    id = OnlineVoiceCatalog.GEMINI,
                    model = OpenRouterTtsBackend.GEMINI_MODEL,
                    voiceFor = onlineVoiceFor(prefs, OnlineVoiceCatalog.GEMINI),
                    http = http,
                    connections = connections,
                    modelFor = {
                        OpenRouterTtsBackend.openRouterModelId(modelFor(prefs, OnlineVoiceCatalog.GEMINI)())
                    },
                    languageFor = languageFor(prefs),
                ),
                google = GoogleAiStudioTtsBackend(
                    voiceFor = onlineVoiceFor(prefs, OnlineVoiceCatalog.GEMINI),
                    languageFor = languageFor(prefs),
                    http = http,
                    connections = connections,
                    modelFor = modelFor(prefs, OnlineVoiceCatalog.GEMINI),
                ),
            ),
            // Chirp 3: HD speaks the full reply text in one Cloud Text-to-Speech REST request
            // using the same Google key.
            CloudTtsChirpBackend(
                voiceFor = onlineVoiceFor(prefs, OnlineVoiceCatalog.CHIRP),
                languageFor = languageFor(prefs),
                http = http,
                connections = connections,
            ),
            OpenRouterTtsBackend(
                id = OnlineVoiceCatalog.SEED,
                model = OnlineVoiceCatalog.SEED_MODEL,
                voiceFor = onlineVoiceFor(prefs, OnlineVoiceCatalog.SEED),
                http = http,
                connections = connections,
                languageFor = languageFor(prefs),
            ),
            MiniMaxTtsBackend(
                http = http,
                settingsRepository = settings,
                languageFor = languageFor(prefs),
            ),
            ElevenLabsTtsBackend(
                http = http,
                settingsRepository = settings,
                voiceFor = onlineVoiceFor(prefs, OnlineVoiceCatalog.ELEVENLABS),
                languageFor = languageFor(prefs),
                modelFor = modelFor(prefs, OnlineVoiceCatalog.ELEVENLABS),
            ),
        )
    }

    @Provides @Singleton
    fun provideVoiceSamples(@ApplicationContext ctx: Context, ttsEngine: TtsEngine): VoiceSamples =
        AssetVoiceSamples(ctx.assets, ttsEngine)

    @Provides @Singleton
    fun provideAgentIdentity(@ApplicationContext context: Context): () -> AgentIdentity = {
        val prefs = context.getSharedPreferences("voice", Context.MODE_PRIVATE)
        AgentIdentity(
            name = prefs.getString("agent_name", "").orEmpty().trim(),
            persona = AgentPersona.fromId(prefs.getString("agent_persona", null)),
            gender = if (prefs.getString("agent_gender", "m") == "f") TtsGender.FEMALE else TtsGender.MALE,
            language = VoiceLanguage.fromCode(prefs.getString(VoiceLanguage.PREF_KEY, null)),
        )
    }

    @Provides @Singleton
    fun provideAutoVoiceDuck(
        @ApplicationContext ctx: Context,
        helper: com.bydmate.app.data.vehicle.HelperClient,
    ): AutoVoiceDuck {
        val prefs = ctx.getSharedPreferences("voice", Context.MODE_PRIVATE)
        return AutoVoiceDuck(
            helper::setAutoVoiceActive,
            prefs,
            // A confirmed method without the voice mode must not switch it on.
            allowed = { VoiceAudioPrefs.savedMethod(prefs)?.usesVoiceMode != false },
        )
    }

    @Provides @Singleton
    fun provideAudioCapture(@ApplicationContext ctx: Context, autoVoiceDuck: AutoVoiceDuck): AudioCapture {
        val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val prefs = ctx.getSharedPreferences("voice", Context.MODE_PRIVATE)
        val capture = AudioCapture(
            audioManager,
            prefs,
            autoVoiceDuck,
            useCabinMicrophones = {
                AssistantSettings.speakerSeatsEnabledFromPrefs(prefs) &&
                    audioManager.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED).toBoolean()
            },
            isSpeechFocusUsed = { VoiceAudioPrefs.usableMethod(prefs)?.usesFocus == true },
        )
        // For the life of the process: a call must be seen to end also when no audio work runs.
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch { capture.watchCarCall() }
        return capture
    }

    // One instance for speech, beeps and the output check: the mode has a single owner.
    @Provides @Singleton
    fun provideCommunicationSpeechMode(@ApplicationContext ctx: Context) = CommunicationSpeechMode(ctx)

    // One instance for speech, beeps and the output check: there is never a second focus of ours.
    @Provides @Singleton
    fun provideSpeechAudioFocus(@ApplicationContext ctx: Context) = SpeechAudioFocus(ctx)

    @Provides @Singleton
    fun provideMethodBeeper(
        @ApplicationContext ctx: Context,
        communicationMode: CommunicationSpeechMode,
        autoVoiceDuck: AutoVoiceDuck,
        speechFocus: SpeechAudioFocus,
    ): MethodBeeper {
        val prefs = { ctx.getSharedPreferences(VoiceAudioPrefs.PREFS_NAME, Context.MODE_PRIVATE) }
        return MethodBeeper(
            method = { VoiceAudioPrefs.usableMethod(prefs()) },
            gain = { VoiceAudioPrefs.gainFraction(VoiceAudioPrefs.volumePercent(prefs())) },
            communicationMode = communicationMode,
            autoVoiceDuck = autoVoiceDuck,
            speechFocus = speechFocus,
        )
    }

    @Provides @Singleton
    fun provideVoiceEarcon(@ApplicationContext ctx: Context, beeper: MethodBeeper? = null): VoiceEarcon {
        val prefs = { ctx.getSharedPreferences(VoiceAudioPrefs.PREFS_NAME, Context.MODE_PRIVATE) }
        val audioManager = runCatching { ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }.getOrNull()
        return VoiceEarcon(
            gain = { VoiceAudioPrefs.gainFraction(VoiceAudioPrefs.volumePercent(prefs())) },
            stream = {
                VoiceAudioPrefs.earconStreamType(VoiceAudioPrefs.outputRoute(prefs()), LegacyHeadUnit.isAndroid10)
            },
            streamAvailable = { stream -> audioStreamAvailable(audioManager, stream) },
            methodTone = { tone, ms -> beeper?.play(tone, ms) },
            takesFocus = { VoiceAudioPrefs.usableMethod(prefs())?.usesFocus == true },
        )
    }

    @Provides @Singleton
    @Suppress("LongParameterList") // Hilt-injected dependencies
    fun provideAssistantMediaCoordinator(
        @ApplicationContext ctx: Context,
        audioCapture: AudioCapture,
        autoVoiceDuck: AutoVoiceDuck,
        ttsEngine: TtsEngine,
        pauser: MediaSessionPauser,
        speechStream: SpeechStreamRecord,
    ): AssistantMediaCoordinator {
        val prefs = ctx.getSharedPreferences(VoiceAudioPrefs.PREFS_NAME, Context.MODE_PRIVATE)
        val coordinator = AssistantMediaCoordinator(
            listenAction = { VoiceAudioPrefs.mediaOnListen(prefs) },
            speakAction = { VoiceAudioPrefs.mediaOnSpeak(prefs) },
            audioCapture = audioCapture,
            autoVoiceDuck = autoVoiceDuck,
            pauser = pauser,
            speaking = ttsEngine.speaking,
            prefs = prefs,
            ttsStreamType = speechStream::streamType,
            replyActive = replyActiveOf(ttsEngine),
            speechFollowsMediaVolume = {
                !VoiceAudioPrefs.hasOwnVolume(VoiceAudioPrefs.usableMethod(prefs), autoVoiceDuck.isActive())
            },
        )
        // A track that opens after the speaking edge may change the stream the policy decided on.
        speechStream.onChanged = coordinator::onPrefsChanged
        return coordinator
    }

    @Provides @Singleton
    fun provideVoiceGate(@ApplicationContext ctx: Context): VoiceGate = object : VoiceGate {
        override fun isEnabled(): Boolean =
            ctx.getSharedPreferences("voice", Context.MODE_PRIVATE)
                .getBoolean("voice_enabled", false)
        override fun vehicleSnapshot(): DiParsData? = TrackingService.lastData.value
        override fun snapshotAgeMs(): Long? =
            TrackingService.lastDataAtMs.takeIf { it > 0L }?.let { System.currentTimeMillis() - it }
        override fun rangeKm(): Double? = TrackingService.lastRangeKm.value
        override fun ttsEnabled(): Boolean =
            ctx.getSharedPreferences("voice", Context.MODE_PRIVATE)
                .getBoolean("tts_enabled", false)
        override fun followUpSeconds(): Int =
            AssistantSettings.followUpSecondsFromPrefs(ctx.getSharedPreferences("voice", Context.MODE_PRIVATE))
        override fun silenceThresholdMs(): Int =
            AssistantSettings.silenceThresholdMsFromPrefs(ctx.getSharedPreferences("voice", Context.MODE_PRIVATE))
    }

    @Provides @Singleton
    fun provideSelfEchoFilter() = SelfEchoFilter()
}
