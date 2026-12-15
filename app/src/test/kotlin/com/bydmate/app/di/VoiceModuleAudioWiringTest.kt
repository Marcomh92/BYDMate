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
import com.bydmate.app.voice.AssistantOutputRoute
import com.bydmate.app.voice.AsrLoadGuard
import com.bydmate.app.voice.AudioCapture
import com.bydmate.app.voice.AutoVoiceDuck
import com.bydmate.app.voice.FakeToneGeneratorShadow
import com.bydmate.app.voice.MediaSessionPauser
import com.bydmate.app.voice.RuStressMarker
import com.bydmate.app.voice.SherpaTtsEngine
import com.bydmate.app.voice.TtsModelManager
import com.bydmate.app.voice.TtsVoiceCatalog
import com.bydmate.app.voice.online.TtsRouter
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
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

    @Test fun `voice earcon provider wires prefs volume and route into the beep`() {
        val earcon = VoiceModule.provideVoiceEarcon(voiceContext(mutableMapOf("assistant_volume" to 50)))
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
            voiceContext(mutableMapOf("assistant_output_route" to "notifications")),
        )
        routed.ok()

        // The route lambda is read from voice prefs: notifications select stream 5 at unity gain.
        assertEquals(
            listOf(FakeToneGeneratorShadow.Construction(5, 70)),
            FakeToneGeneratorShadow.constructions,
        )
    }

    @Test
    @Config(sdk = [32], shadows = [FakeToneGeneratorShadow::class])
    fun `voice earcon follows the modern auto stream above android 10`() {
        val earcon = VoiceModule.provideVoiceEarcon(voiceContext(mutableMapOf("assistant_volume" to 50)))
        earcon.ok()

        // Same prefs as the legacy test, but a modern head unit resolves AUTO to stream 17.
        assertEquals(
            listOf(FakeToneGeneratorShadow.Construction(17, 35)),
            FakeToneGeneratorShadow.constructions,
        )
    }

    @Test fun `voice earcon provider assembles with prefs-backed lambdas and never throws`() {
        val earcon = VoiceModule.provideVoiceEarcon(voiceContext(mutableMapOf("assistant_volume" to 50)))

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
            mockk<TtsModelManager>(relaxed = true),
            RuStressMarker { null },
            voiceContext(mutableMapOf("assistant_volume" to 50, "assistant_output_route" to "voice")),
            mockk<OkHttpClient>(relaxed = true),
            mockk<LlmConnectionResolver>(relaxed = true),
            mockk<SettingsRepository>(relaxed = true),
            { TtsVoiceCatalog.byId("dmitri") },
            mockk<AsrLoadGuard>(relaxed = true),
        )

        assertTrue(engine is TtsRouter)
        assertNotNull(engine.speaking)
        // The provider's gain/route lambdas close over the "voice" prefs (same pattern as the
        // cluster tests' field access): prefs 50/"voice" must surface as 0.5f/VOICE here.
        assertEquals(0.5f, providedGain(engine))
        assertEquals(AssistantOutputRoute.VOICE, providedRoute(engine))

        val defaults = VoiceModule.provideTtsEngine(
            mockk<TtsModelManager>(relaxed = true),
            RuStressMarker { null },
            voiceContext(mutableMapOf()),
            mockk<OkHttpClient>(relaxed = true),
            mockk<LlmConnectionResolver>(relaxed = true),
            mockk<SettingsRepository>(relaxed = true),
            { TtsVoiceCatalog.byId("dmitri") },
            mockk<AsrLoadGuard>(relaxed = true),
        )
        assertEquals(1f, providedGain(defaults))
        assertEquals(AssistantOutputRoute.AUTO, providedRoute(defaults))
    }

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

    private fun providedEngine(engine: com.bydmate.app.voice.TtsEngine): SherpaTtsEngine {
        val delegate = TtsRouter::class.java.getDeclaredField("delegate").apply { isAccessible = true }.get(engine)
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
