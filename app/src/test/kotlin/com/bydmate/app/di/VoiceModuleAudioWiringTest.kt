package com.bydmate.app.di

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioManager
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.split.fakeSplitSharedPrefs
import com.bydmate.app.testutil.awaitTrue
import com.bydmate.app.voice.AssistantMediaCoordinator
import com.bydmate.app.voice.audioStreamAvailable
import com.bydmate.app.voice.AssistantOutputRoute
import com.bydmate.app.voice.AsrLoadGuard
import com.bydmate.app.voice.AudioCapture
import com.bydmate.app.voice.AutoVoiceDuck
import com.bydmate.app.voice.FakeToneGeneratorShadow
import com.bydmate.app.voice.MediaSessionPauser
import com.bydmate.app.voice.ReplyTrackedTtsEngine
import com.bydmate.app.voice.RuStressMarker
import com.bydmate.app.voice.SherpaTtsEngine
import com.bydmate.app.voice.SpeechStreamRecord
import com.bydmate.app.voice.TtsEngine
import com.bydmate.app.voice.TtsModelManager
import com.bydmate.app.voice.TtsVoiceCatalog
import com.bydmate.app.voice.online.TtsLatencyStats
import com.bydmate.app.voice.online.TtsRouter
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * U4: [VoiceModule] passes prefs-backed gain/route/media-action lambdas into the audio graph.
 *
 * Style follows VoiceModuleGateTest: mock the Context prefs, build the real provider output, and
 * assert the wiring through observable behavior. Adversary angle: a provider reading the wrong
 * prefs file, the wrong key, or a stale default would silently leave the assistant on the media
 * channel at full gain — so the listen/speak actions, the TTS gain/route lambdas and the
 * earcon volume/stream are pinned end to end here.
 *
 * Robolectric (not plain JVM): the earcon assertions must observe real ToneGenerator
 * constructions through [FakeToneGeneratorShadow], which only exists under Robolectric.
 * The coordinator sub-test intentionally keeps the provider's default 400 ms release grace
 * and Dispatchers.Default scope: provider singletons own their scope in production, so the
 * test polls with generous timeouts (same style as VoiceControllerSessionTest) and the
 * coordinator's collector outlives the test JVM like it outlives any single caller.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], shadows = [FakeToneGeneratorShadow::class])
class VoiceModuleAudioWiringTest {

    @Before fun setUp() {
        FakeToneGeneratorShadow.reset()
    }

    private fun voiceContext(backing: MutableMap<String, Any?>): Context {
        val prefs: SharedPreferences = fakeSplitSharedPrefs(backing)
        return mockk {
            every { getSharedPreferences("voice", Context.MODE_PRIVATE) } returns prefs
            every { filesDir } returns File(System.getProperty("java.io.tmpdir"))
        }
    }

    /**
     * Earcon context (LIVE-1): `provideVoiceEarcon` now resolves the `AudioManager` from
     * `AUDIO_SERVICE` and checks `getStreamMaxVolume(stream) > 0` BEFORE constructing a
     * `ToneGenerator` on the requested stream. The plain [voiceContext] mock has no audio
     * service, so every non-music stream reads as absent and the provider falls back to
     * `STREAM_MUSIC` (3) — these stubs report [streamMaxVolume] for every stream instead.
     */
    private fun earconContext(
        backing: MutableMap<String, Any?>,
        streamMaxVolume: Int = 39,
    ): Context {
        val prefs: SharedPreferences = fakeSplitSharedPrefs(backing)
        val audioManager = mockk<AudioManager> {
            every { getStreamMaxVolume(any()) } returns streamMaxVolume
        }
        return mockk {
            every { getSharedPreferences("voice", Context.MODE_PRIVATE) } returns prefs
            every { filesDir } returns File(System.getProperty("java.io.tmpdir"))
            every { getSystemService(Context.AUDIO_SERVICE) } returns audioManager
        }
    }

    @Test fun `media coordinator reads listen and speak actions from voice prefs`() {
        // The provider takes the concrete MediaSessionPauser, and framework session classes
        // (MediaController/Token) cannot be faked under Robolectric's instrumented sandbox —
        // MockK's inline maker cannot retransform them, and PlaybackState.Builder has no
        // shadow. So this test pins what the provider owns (both prefs-backed action lambdas
        // plus full graph assembly) with MUTE/DUCK actions that never consult the pauser; the
        // PAUSE leg through the same coordinator is pinned on plain JVM by
        // AssistantMediaCoordinatorTest with an interface fake.
        val backing = mutableMapOf<String, Any?>(
            "media_on_listen" to "mute",
            "media_on_speak" to "mute",
            // The notifications route's primary resolves to STREAM_NOTIFICATION, a stream
            // separate from media, so the speak-phase MUTE below legitimately applies. The
            // default AUTO route is guarded instead (see the dedicated AUTO test).
            "assistant_output_route" to "notifications",
        )
        val ctx = voiceContext(backing)
        var vol = 20
        val audioManager = mockk<AudioManager>().also { am ->
            every { am.isMusicActive } returns true
            every { am.getStreamVolume(AudioManager.STREAM_MUSIC) } answers { vol }
            every { am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) } returns 39
            every { am.setStreamVolume(AudioManager.STREAM_MUSIC, any(), 0) } answers { vol = secondArg() }
        }
        // A real pauser whose framework service must never be touched by volume actions.
        val pauser = MediaSessionPauser(ctx).also {
            it.activeControllers = { error("volume actions must not consult the pauser") }
        }
        val speaking = MutableStateFlow(false)
        val ttsEngine = mockk<com.bydmate.app.voice.TtsEngine>().also { every { it.speaking } returns speaking }
        val coordinator: AssistantMediaCoordinator = VoiceModule.provideAssistantMediaCoordinator(
            ctx,
            AudioCapture(audioManager, fakeSplitSharedPrefs(backing)),
            AutoVoiceDuck.OFF,
            ttsEngine,
            pauser,
            VoiceModule.provideSpeechStreamRecord(ctx),
        )
        assertNotNull(coordinator)

        // Listen action comes from prefs ("mute"), not the DUCK default.
        coordinator.enterSession()
        assertEquals(0, vol)

        // The provider reads prefs dynamically: flipping the key re-applies without rebuild.
        backing["media_on_listen"] = "duck"
        coordinator.onPrefsChanged()
        assertEquals(1, vol)

        // Speak action comes from prefs ("mute"): the 1 -> 0 drop proves the speaking
        // collector picked the prefs value up — a DUCK default leaking in would hold 1.
        speaking.value = true
        awaitTrue { vol == 0 }

        speaking.value = false
        awaitTrue { vol == 1 }
        coordinator.leaveSession()
        assertEquals(20, vol)
    }

    @Test fun `media coordinator on the default auto route never ducks the speech stream while speaking`() {
        // SDK 29 AUTO primary is the BYD navigation stream, which the framework maps onto
        // STREAM_MUSIC here: speech shares the media stream, so the speak phase must keep
        // the stream volume untouched and take transient focus instead (A8).
        val backing = mutableMapOf<String, Any?>(
            "media_on_listen" to "mute",
            "media_on_speak" to "mute",
        )
        val ctx = voiceContext(backing)
        val audio = StatefulAudioManager(focusPausesPlayer = true)
        val pauser = MediaSessionPauser(ctx).also {
            it.activeControllers = { error("volume/focus actions must not consult the pauser") }
        }
        val speaking = MutableStateFlow(false)
        val ttsEngine = mockk<TtsEngine>().also { every { it.speaking } returns speaking }
        val coordinator = VoiceModule.provideAssistantMediaCoordinator(
            ctx,
            AudioCapture(audio.am, fakeSplitSharedPrefs(backing)),
            AutoVoiceDuck.OFF,
            ttsEngine,
            pauser,
            VoiceModule.provideSpeechStreamRecord(ctx),
        )

        coordinator.enterSession()
        assertEquals(0, audio.vol) // LISTEN mute still applies before speech starts

        speaking.value = true
        awaitTrue { audio.vol == 20 && audio.focusRequests == 1 }
        // Only the listen mute (0) and its hand-back (20) were ever written: the speak
        // phase never lowered the stream speech itself plays on.
        assertEquals(listOf(0, 20), audio.sets)

        speaking.value = false
        // The listen MUTE re-settles before the held focus is abandoned, then teardown restores.
        awaitTrue { audio.vol == 0 && audio.focusAbandons == 1 }
        coordinator.leaveSession()
        assertEquals(20, audio.vol)
        assertEquals(listOf(0, 20, 0, 20), audio.sets)
    }

    @Test fun `media coordinator reply latch follows the reply tracked engine through provider wiring`() {
        // The notifications route keeps speech off the media stream, so the speak MUTE is
        // observable as vol 0. A raw speaking dip between clauses must NOT fall back to the
        // listen action while the tracked reply (startQueue..drained) is still in flight.
        val backing = mutableMapOf<String, Any?>(
            "media_on_listen" to "duck",
            "media_on_speak" to "mute",
            "assistant_output_route" to "notifications",
        )
        val ctx = voiceContext(backing)
        val audio = StatefulAudioManager()
        val pauser = MediaSessionPauser(ctx).also {
            it.activeControllers = { error("volume actions must not consult the pauser") }
        }
        val fakeEngine = FakeQueueEngine()
        val tracked = ReplyTrackedTtsEngine(fakeEngine)
        val coordinator = VoiceModule.provideAssistantMediaCoordinator(
            ctx,
            AudioCapture(audio.am, fakeSplitSharedPrefs(backing)),
            AutoVoiceDuck.OFF,
            tracked,
            pauser,
            VoiceModule.provideSpeechStreamRecord(ctx),
        )

        coordinator.enterSession()
        assertEquals(1, audio.vol) // listen duck

        var drained = false
        val queue = tracked.startQueue()!!
        queue.setMessageListener(object : TtsEngine.SpeechQueue.MessageListener {
            override fun onDrained() {
                drained = true
            }
        })

        fakeEngine.speakingFlow.value = true
        awaitTrue { audio.vol == 0 } // speak mute

        fakeEngine.speakingFlow.value = false // clause gap inside the still-open reply
        Thread.sleep(800) // past the provider's default 400 ms release grace
        assertEquals(0, audio.vol) // latched: no fallback to the listen duck mid-reply

        fakeEngine.queue.emitDrained()
        awaitTrue { drained && audio.vol == 1 } // drained releases to the listen action after grace

        coordinator.leaveSession()
        assertEquals(20, audio.vol)
        assertEquals(listOf(1, 0, 1, 20), audio.sets)
        verify(exactly = 0) {
            audio.am.requestAudioFocus(
                any<AudioManager.OnAudioFocusChangeListener>(),
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
            )
        }
    }

    /** Stateful STREAM_MUSIC mock: [vol] follows every set (recorded in [sets]); granting
     *  transient focus optionally pauses the player, abandoning it resumes playback.
     *
     *  The provider-built coordinator reconciles on Dispatchers.Default while the test thread
     *  polls, so all state is published under one lock: a set is recorded BEFORE [vol] is
     *  assigned, and [sets] hands out a snapshot copy. A poll that observes the new [vol]
     *  therefore always observes its [sets] record too. */
    private class StatefulAudioManager(private val focusPausesPlayer: Boolean = false) {
        private val lock = Any()
        private val recordedSets = mutableListOf<Int>()

        @Volatile var vol = 20
        @Volatile var musicActive = true
        @Volatile var focusRequests = 0
        @Volatile var focusAbandons = 0

        /** Snapshot of every set level, in write order. */
        val sets: List<Int>
            get() = synchronized(lock) { recordedSets.toList() }

        val am: AudioManager

        init {
            am = mockk<AudioManager>().also { m ->
                every { m.isMusicActive } answers { this@StatefulAudioManager.musicActive }
                every { m.getStreamVolume(AudioManager.STREAM_MUSIC) } answers { this@StatefulAudioManager.vol }
                every { m.getStreamMaxVolume(AudioManager.STREAM_MUSIC) } returns 39
                every { m.setStreamVolume(AudioManager.STREAM_MUSIC, any(), 0) } answers {
                    val level: Int = secondArg()
                    synchronized(this@StatefulAudioManager.lock) {
                        this@StatefulAudioManager.recordedSets += level
                        this@StatefulAudioManager.vol = level
                    }
                }
                every {
                    m.requestAudioFocus(
                        any<AudioManager.OnAudioFocusChangeListener>(),
                        AudioManager.STREAM_MUSIC,
                        AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
                    )
                } answers {
                    synchronized(this@StatefulAudioManager.lock) {
                        this@StatefulAudioManager.focusRequests++
                        if (this@StatefulAudioManager.focusPausesPlayer) this@StatefulAudioManager.musicActive = false
                    }
                    AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                }
                every { m.abandonAudioFocus(any<AudioManager.OnAudioFocusChangeListener>()) } answers {
                    synchronized(this@StatefulAudioManager.lock) {
                        this@StatefulAudioManager.focusAbandons++
                        if (this@StatefulAudioManager.focusPausesPlayer) this@StatefulAudioManager.musicActive = true
                    }
                    AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                }
            }
        }
    }

    /** Minimal queue stub: records the installed listener so tests can deliver drained. */
    private class FakeSpeechQueue : TtsEngine.SpeechQueue {
        var listener: TtsEngine.SpeechQueue.MessageListener? = null

        override fun enqueue(text: String): Boolean = true

        override fun finish() = Unit

        override fun setMessageListener(listener: TtsEngine.SpeechQueue.MessageListener?) {
            this.listener = listener
        }

        fun emitDrained() = listener?.onDrained()
    }

    private class FakeQueueEngine : TtsEngine {
        val speakingFlow = MutableStateFlow(false)
        val queue = FakeSpeechQueue()

        override val speaking: MutableStateFlow<Boolean>
            get() = speakingFlow

        override fun isReady(): Boolean = true

        override fun speak(text: String): Boolean = true

        override fun stop() {
            speakingFlow.value = false
        }

        override fun startQueue(): TtsEngine.SpeechQueue = queue
    }

    @Test fun `voice earcon provider wires prefs volume and route into the beep`() {
        val earcon = VoiceModule.provideVoiceEarcon(earconContext(mutableMapOf("assistant_volume" to 50)))
        earcon.ok()

        // (70 * 0.5) = 35 on the legacy AUTO stream (14 at SDK 29): the gain lambda is read
        // from voice prefs, not the VoiceEarcon 70%/1f/17 defaults.
        assertEquals(
            listOf(FakeToneGeneratorShadow.Construction(14, 35)),
            FakeToneGeneratorShadow.constructions,
        )
        assertEquals(1, FakeToneGeneratorShadow.tones.size)

        FakeToneGeneratorShadow.reset()
        val routed = VoiceModule.provideVoiceEarcon(
            earconContext(mutableMapOf("assistant_output_route" to "notifications")),
        )
        routed.ok()

        // The route lambda is read from voice prefs: notifications select stream 5 at unity gain.
        assertEquals(
            listOf(FakeToneGeneratorShadow.Construction(5, 70)),
            FakeToneGeneratorShadow.constructions,
        )
    }

    @Test fun `a saved output method owns the speech volume and decides the voice mode`() {
        val backing = mutableMapOf<String, Any?>("assistant_output_route" to "voice")
        val ctx = voiceContext(backing)
        val helper = mockk<HelperClient>()
        val duck = VoiceModule.provideAutoVoiceDuck(ctx, helper)
        val record = VoiceModule.provideSpeechStreamRecord(ctx)

        assertTrue(duck.mayApply())
        assertNotNull(record.streamType())

        backing["assistant_output_method_voice"] = "stream_17"
        assertFalse(duck.mayApply())
        assertNull(record.streamType())

        backing["assistant_output_method_voice"] = "voice_mode_17"
        assertTrue(duck.mayApply())
        assertNotNull("no volume of its own until the voice mode is on", record.streamType())
    }

    @Test
    @Config(sdk = [32], shadows = [FakeToneGeneratorShadow::class])
    fun `voice earcon follows the modern auto stream above android 10`() {
        val earcon = VoiceModule.provideVoiceEarcon(earconContext(mutableMapOf("assistant_volume" to 50)))
        earcon.ok()

        // Same prefs as the legacy test, but a modern head unit resolves AUTO to stream 17.
        assertEquals(
            listOf(FakeToneGeneratorShadow.Construction(17, 35)),
            FakeToneGeneratorShadow.constructions,
        )
    }

    @Test fun `voice earcon provider falls back to the music stream when the requested stream is absent`() {
        // LIVE-1: stream 14 (SDK 29 AUTO) reports no max volume, so the provider must check
        // BEFORE constructing a ToneGenerator and use STREAM_MUSIC (3) instead — constructing
        // on an absent BYD stream crashes natively (SIGFPE) where runCatching cannot help.
        val earcon = VoiceModule.provideVoiceEarcon(earconContext(mutableMapOf(), streamMaxVolume = 0))
        earcon.ok()

        assertEquals(
            listOf(FakeToneGeneratorShadow.Construction(AudioManager.STREAM_MUSIC, 70)),
            FakeToneGeneratorShadow.constructions,
        )
    }

    @Test fun `voice earcon provider falls back to the music stream when the audio service is missing`() {
        // Null AudioManager (service absent on this unit): audioStreamAvailable counts the
        // stream unavailable, so the beep still lands on STREAM_MUSIC and never throws.
        val prefs: SharedPreferences = fakeSplitSharedPrefs(mutableMapOf())
        val ctx = mockk<Context> {
            every { getSharedPreferences("voice", Context.MODE_PRIVATE) } returns prefs
            every { filesDir } returns File(System.getProperty("java.io.tmpdir"))
            every { getSystemService(Context.AUDIO_SERVICE) } returns null
        }
        VoiceModule.provideVoiceEarcon(ctx).ok()

        assertEquals(
            listOf(FakeToneGeneratorShadow.Construction(AudioManager.STREAM_MUSIC, 70)),
            FakeToneGeneratorShadow.constructions,
        )
    }

    @Test fun `voice earcon provider falls back to the music stream when the stream query throws`() {
        // A throwing getStreamMaxVolume counts as unavailable (the documented contract), not
        // as "present": the ToneGenerator must still be built on STREAM_MUSIC only.
        val prefs: SharedPreferences = fakeSplitSharedPrefs(mutableMapOf())
        val boom = mockk<AudioManager> {
            every { getStreamMaxVolume(any()) } throws IllegalStateException("audio service gone")
        }
        val ctx = mockk<Context> {
            every { getSharedPreferences("voice", Context.MODE_PRIVATE) } returns prefs
            every { filesDir } returns File(System.getProperty("java.io.tmpdir"))
            every { getSystemService(Context.AUDIO_SERVICE) } returns boom
        }
        VoiceModule.provideVoiceEarcon(ctx).ok()

        assertEquals(
            listOf(FakeToneGeneratorShadow.Construction(AudioManager.STREAM_MUSIC, 70)),
            FakeToneGeneratorShadow.constructions,
        )
    }

    @Test
    @Config(sdk = [32], shadows = [FakeToneGeneratorShadow::class])
    fun `chimePlayback reports the stream actually used and the started result`() {
        // W-25 check 19 reads this back: a present stream 17 reports (17, started=true).
        val available = VoiceModule.provideVoiceEarcon(earconContext(mutableMapOf()))
        val played = available.chimePlayback()
        assertEquals(17, played.stream)
        assertTrue(played.started)

        FakeToneGeneratorShadow.reset()
        val absent = VoiceModule.provideVoiceEarcon(earconContext(mutableMapOf(), streamMaxVolume = 0))
        val fallback = absent.chimePlayback()
        assertEquals(AudioManager.STREAM_MUSIC, fallback.stream)
        assertTrue(fallback.started)
    }

    @Test fun `audioStreamAvailable answers from the manager max volume with music always present`() {
        // LIVE-1 unit contract behind the provider wiring above.
        assertTrue(audioStreamAvailable(null, AudioManager.STREAM_MUSIC))
        assertFalse(audioStreamAvailable(null, 17))
        val present = mockk<AudioManager> { every { getStreamMaxVolume(17) } returns 10 }
        assertTrue(audioStreamAvailable(present, 17))
        val absent = mockk<AudioManager> { every { getStreamMaxVolume(17) } returns 0 }
        assertFalse(audioStreamAvailable(absent, 17))
        val throwing = mockk<AudioManager> {
            every { getStreamMaxVolume(any()) } throws IllegalStateException("boom")
        }
        assertFalse(audioStreamAvailable(throwing, 17))
        // The music stream never consults the manager, so even a throwing one stays present.
        assertTrue(audioStreamAvailable(throwing, AudioManager.STREAM_MUSIC))
    }

    @Test fun `voice earcon provider assembles with prefs-backed lambdas and never throws`() {
        val earcon = VoiceModule.provideVoiceEarcon(earconContext(mutableMapOf("assistant_volume" to 50)))

        // All five beeps run without throwing; the wiring itself is pinned above.
        earcon.ok()
        earcon.start()
        earcon.fail()
        earcon.busy()
        earcon.off()
        assertEquals(5, FakeToneGeneratorShadow.tones.size)
    }

    @Test fun `tts engine provider passes prefs-backed gain and route lambdas`() {
        val engine = VoiceModule.provideTtsEngine(
            SpeechStreamRecord(),
            mockk<TtsModelManager>(relaxed = true),
            RuStressMarker { null },
            voiceContext(mutableMapOf("assistant_volume" to 50, "assistant_output_route" to "voice")),
            mockk<OkHttpClient>(relaxed = true),
            mockk<LlmConnectionResolver>(relaxed = true),
            mockk<SettingsRepository>(relaxed = true),
            { TtsVoiceCatalog.byId("dmitri") },
            mockk<AsrLoadGuard>(relaxed = true),
            TtsLatencyStats(),
        )

        // The provider returns the reply-tracking wrapper around the router (A8): the
        // coordinator's latch consumes its replyActive flow, so unwrap before reflecting.
        assertTrue(engine is ReplyTrackedTtsEngine)
        assertNotNull(engine.speaking)
        assertFalse((engine as ReplyTrackedTtsEngine).replyActive.value)
        // The provider's gain/route lambdas close over the "voice" prefs (same pattern as the
        // cluster tests' field access): prefs 50/"voice" must surface as 0.5f/VOICE here.
        assertEquals(0.5f, providedGain(engine))
        assertEquals(AssistantOutputRoute.VOICE, providedRoute(engine))

        val defaults = VoiceModule.provideTtsEngine(
            SpeechStreamRecord(),
            mockk<TtsModelManager>(relaxed = true),
            RuStressMarker { null },
            voiceContext(mutableMapOf()),
            mockk<OkHttpClient>(relaxed = true),
            mockk<LlmConnectionResolver>(relaxed = true),
            mockk<SettingsRepository>(relaxed = true),
            { TtsVoiceCatalog.byId("dmitri") },
            mockk<AsrLoadGuard>(relaxed = true),
            TtsLatencyStats(),
        )
        assertEquals(1f, providedGain(defaults))
        assertEquals(AssistantOutputRoute.AUTO, providedRoute(defaults))
    }

    @Test fun `tts engine provider clears the outdated phrase cache once on update`() {
        // HAR-15 / W-17: the first launch after the update wipes tts_phrases (old builds cached
        // spoken text there) and stamps the version; the clear must not repeat on later calls.
        com.bydmate.app.voice.DebugVoiceSeam.ttsEngine = null
        val root = createTempDir(prefix = "phrase-cache-clear")
        try {
            val backing = mutableMapOf<String, Any?>()
            val prefs: SharedPreferences = fakeSplitSharedPrefs(backing)
            val ctx = mockk<Context> {
                every { getSharedPreferences("voice", Context.MODE_PRIVATE) } returns prefs
                every { filesDir } returns root
            }
            val engineArgs = { lang: String ->
                provideTtsEngineForCacheTest(ctx, lang)
            }
            val phraseDir = File(root, "tts_phrases").apply { mkdirs() }
            File(phraseDir, "stale-entry").writeText("old cached phrase")
            engineArgs("mgr")
            assertFalse("outdated phrase cache is cleared on first provide", phraseDir.exists())
            assertEquals(
                TtsRouter.PHRASE_CACHE_VERSION,
                backing["tts_phrase_cache_version"],
            )

            phraseDir.mkdirs()
            File(phraseDir, "fresh-entry").writeText("current phrase")
            engineArgs("mgr")
            assertTrue(
                "cache written after the update survives later provides",
                File(phraseDir, "fresh-entry").exists(),
            )
        } finally {
            root.deleteRecursively()
        }
    }

    private fun provideTtsEngineForCacheTest(ctx: Context, @Suppress("UNUSED_PARAMETER") tag: String) =
        VoiceModule.provideTtsEngine(
            SpeechStreamRecord(),
            mockk<TtsModelManager>(relaxed = true),
            RuStressMarker { null },
            ctx,
            mockk<OkHttpClient>(relaxed = true),
            mockk<LlmConnectionResolver>(relaxed = true),
            mockk<SettingsRepository>(relaxed = true),
            { TtsVoiceCatalog.byId("dmitri") },
            mockk<AsrLoadGuard>(relaxed = true),
            TtsLatencyStats(),
        )

    @Test fun `audio capture and firmware duck providers assemble without touching the daemon`() {
        val audioManager = mockk<AudioManager>().also { every { it.isMusicActive } returns false }
        val ctx = mockk<Context> {
            every { getSharedPreferences("voice", Context.MODE_PRIVATE) } returns fakeSplitSharedPrefs(mutableMapOf())
            every { getSystemService(Context.AUDIO_SERVICE) } returns audioManager
        }

        val duck = VoiceModule.provideAutoVoiceDuck(ctx, mockk<HelperClient>())
        assertNotNull(duck)
        val capture = VoiceModule.provideAudioCapture(ctx, duck)
        assertNull(capture.duckMusic()) // nothing playing: no-op, no daemon call
    }

    private fun providedEngine(engine: TtsEngine): SherpaTtsEngine {
        // Unwrap ReplyTrackedTtsEngine -> TtsRouter -> SherpaTtsEngine.
        val tracked = engine as ReplyTrackedTtsEngine
        val routerField = ReplyTrackedTtsEngine::class.java.getDeclaredField("delegate").apply { isAccessible = true }
        val router = routerField.get(tracked) as TtsRouter
        val delegate = TtsRouter::class.java.getDeclaredField("delegate").apply { isAccessible = true }.get(router)
        return delegate as SherpaTtsEngine
    }

    @Suppress("UNCHECKED_CAST")
    private fun providedGain(engine: com.bydmate.app.voice.TtsEngine): Float {
        val gain = SherpaTtsEngine::class.java.getDeclaredField("gain").apply { isAccessible = true }
            .get(providedEngine(engine)) as () -> Float
        return gain()
    }

    @Suppress("UNCHECKED_CAST")
    private fun providedRoute(engine: com.bydmate.app.voice.TtsEngine): AssistantOutputRoute {
        val route = SherpaTtsEngine::class.java.getDeclaredField("route").apply { isAccessible = true }
            .get(providedEngine(engine)) as () -> AssistantOutputRoute
        return route()
    }
}
