package com.bydmate.app.voice

import android.media.AudioTrack
import android.os.SystemClock
import com.bydmate.app.assistant.capabilities.DialRequest
import com.bydmate.app.assistant.cards.CardSpec
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.stage.CardCountdown
import com.bydmate.app.assistant.stage.CardSurface
import com.bydmate.app.assistant.stage.CardSurfaceEvent
import com.bydmate.app.assistant.stage.CallDialer
import com.bydmate.app.assistant.stage.ListeningOutput
import com.bydmate.app.assistant.stage.ListeningOutputSink
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.stage.SurfaceEvent
import com.bydmate.app.assistant.testkit.FakeCardSurface
import com.bydmate.app.assistant.testkit.RecordingTranscript
import com.bydmate.app.assistant.voice.AssistantVoiceBridge
import com.bydmate.app.di.AssistantModule
import com.bydmate.app.voice.online.FakeOnlineTtsBackend
import com.bydmate.app.voice.online.TtsPcm
import com.bydmate.app.voice.online.TtsRouter
import com.bydmate.app.voice.online.ioTestScope
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.util.Collections
import java.util.concurrent.BlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Provider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertTrue

/**
 * The production speech chain around a [Stage] for the voice-change tests: [SpeechSink] and the
 * Stage built by [AssistantModule] > [ReplyTrackedTtsEngine] > [TtsRouter] > [SherpaTtsEngine],
 * with the real media coordinator. Scripted: the audio track, the online provider and the local
 * model (whose synthesis never yields sound on the JVM).
 */
internal class ReloadRig {
    /** While true the track's head stands still, so written audio keeps sounding. */
    @Volatile var isAudioSounding = false

    /** Holds the next track write until [releaseWrite]. */
    @Volatile var isWriteHeld = false
    val writing = CountDownLatch(1)
    private val writeGate = CountDownLatch(1)

    /** Holds the local synthesis on the engine's worker until [releaseSynthesis]. */
    @Volatile var isSynthesisHeld = false
    val synthesizing = CountDownLatch(1)
    private val synthesisGate = CountDownLatch(1)

    private val head = AtomicLong()
    private val track: AudioTrack = mockk(relaxed = true) {
        every { sampleRate } returns RATE
        every { playState } returns AudioTrack.PLAYSTATE_STOPPED
        every { write(any<FloatArray>(), any(), any(), any()) } answers {
            if (isWriteHeld) {
                writing.countDown()
                writeGate.await(AWAIT_S, TimeUnit.SECONDS)
            }
            if (!isAudioSounding) head.addAndGet(thirdArg<Int>().toLong())
            thirdArg()
        }
        every { playbackHeadPosition } answers { head.toInt() }
    }

    private val scopes = mutableListOf<CoroutineScope>()

    init {
        // The stub clock stands still; the engine waits for earlier audio on it.
        val now = AtomicLong()
        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } answers { now.addAndGet(100L) }
    }

    private val models: TtsModelManager = mockk(relaxed = true) {
        every { isReady(any()) } returns true
        every { modelDirPath(any()) } answers {
            if (isSynthesisHeld) {
                synthesizing.countDown()
                synthesisGate.await(AWAIT_S, TimeUnit.SECONDS)
            }
            ""
        }
    }

    val engine = SherpaTtsEngine(models, recordingDecoder = RecordingDecoder { Stream() })
    val backend = FakeOnlineTtsBackend(capabilities = null).also {
        it.synthesizeBehavior = { TtsPcm(FloatArray(SPEECH_FRAMES) { 0.1f }, RATE) }
    }

    @Volatile var isOnline = false

    val tracked = ReplyTrackedTtsEngine(
        TtsRouter(
            delegate = engine,
            backends = listOf(backend),
            selectedSource = { if (isOnline) backend.id else TtsRouter.OFFLINE },
            scope = ioTestScope().also { scopes += it },
            onOnlineFailure = {},
        ),
    )

    /** "pause" and "resume" calls of the media coordinator, in order. */
    val media: MutableList<String> = Collections.synchronizedList(mutableListOf<String>())
    val listening: MutableList<ListeningOutput> = Collections.synchronizedList(mutableListOf<ListeningOutput>())
    private val listeningSignals = LinkedBlockingQueue<ListeningOutput>()
    val surfaceEvents: MutableList<SurfaceEvent> = Collections.synchronizedList(mutableListOf<SurfaceEvent>())
    val dialled: MutableList<DialRequest> = Collections.synchronizedList(mutableListOf<DialRequest>())
    val transcript = RecordingTranscript()
    val cards = FakeCardSurface()
    val cardShown = CountDownLatch(1)

    /** How often the engine reported a dropped queue to the Stage's wiring. */
    val interruptions = AtomicInteger()

    /** Virtual time of the Stage's timers. */
    val time = TestCoroutineScheduler()

    val settings = AssistantSettings(FakeSharedPreferences()).also {
        it.setVoiceLanguage(VoiceLanguage.EN)
        it.setMessagesOfflineVoice(false)
    }

    val stage: Stage

    init {
        primeTrack()
        val mediaScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined).also { scopes += it }
        AssistantMediaCoordinator(
            listenAction = { MediaAction.PAUSE },
            speakAction = { MediaAction.PAUSE },
            audioCapture = mockk(relaxed = true),
            autoVoiceDuck = mockk(relaxed = true),
            pauser = object : MediaPauseController {
                override fun pause(): Boolean {
                    media += "pause"
                    return true
                }

                override fun resume() {
                    media += "resume"
                }
            },
            speaking = tracked.speaking,
            scope = mediaScope,
            speakReleaseGraceMs = 0L,
            replyActive = tracked.replyActive,
        )
        lateinit var built: Stage
        val speech = AssistantModule.provideStageSpeech(
            tts = tracked,
            echoFilter = mockk(relaxed = true),
            gate = mockk { every { ttsEnabled() } returns true },
            stage = Provider {
                interruptions.incrementAndGet()
                built
            },
        )
        val surface = object : CardSurface by cards {
            override fun showCard(
                card: CardSpec,
                countdown: CardCountdown,
                onEvent: (CardSurfaceEvent) -> Unit,
            ): Boolean = cards.showCard(card, countdown, onEvent).also { cardShown.countDown() }
        }
        val bridge = mockk<AssistantVoiceBridge>(relaxed = true) {
            every { onSurfaceEvent(any()) } answers { surfaceEvents += firstArg<SurfaceEvent>() }
        }
        val stageScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(time)).also { scopes += it }
        built = AssistantModule.provideStage(
            settings = settings,
            speech = speech,
            cardSurface = surface,
            scope = stageScope,
            transcript = transcript,
            listeningOutput = object : ListeningOutputSink {
                override fun onListeningOutput(output: ListeningOutput) {
                    listening += output
                    listeningSignals.add(output)
                }
            },
            callDialer = CallDialer { dialled += it },
            liveContext = com.bydmate.app.assistant.core.LiveContextProvider.Empty,
            bridge = Provider { bridge },
        )
        stage = built
    }

    /** Stands in for the track the engine would open next: the JVM cannot create one. */
    fun primeTrack() = engine.primeAudibleStateForTest(track = track, speaking = false, pendingTargetFrames = -1L)

    /** An earlier sentence of the local voice sounds, which the JVM cannot synthesize. */
    fun soundLocally() {
        assertTrue("local synthesis never started", synthesizing.await(AWAIT_S, TimeUnit.SECONDS))
        engine.primeAudibleStateForTest(track = track, speaking = true, pendingTargetFrames = -1L)
    }

    /** Waits until media is paused, which the coordinator does on the first sound. */
    fun awaitSound() = com.bydmate.app.voice.online.awaitTrue { "pause" in media }

    fun releaseWrite() = writeGate.countDown()

    fun releaseSynthesis() = synthesisGate.countDown()

    fun awaitListening(): ListeningOutput =
        requireNotNull(listeningSignals.poll(AWAIT_S, TimeUnit.SECONDS)) { "no listening output" }

    fun advance(ms: Long) {
        time.advanceTimeBy(ms)
        time.runCurrent()
    }

    /** "your reply was interrupted" lines queued for the next turn. */
    fun interruptedLines(): List<String> =
        stage.drainEvents().map { it.text }.filter { it.startsWith("your reply was interrupted") }

    fun close() {
        releaseWrite()
        releaseSynthesis()
        scopes.forEach { it.cancel() }
        unmockkStatic(SystemClock::class)
    }

    private class Stream : RecordingStream {
        override val sampleRate = RATE
        override val isFailed = false
        override val chunks: BlockingQueue<FloatArray> = LinkedBlockingQueue<FloatArray>().apply {
            add(FloatArray(RECORDING_FRAMES) { 0.5f })
            add(FloatArray(0))
        }

        override fun close() = Unit
    }

    companion object {
        const val RATE = 8_000
        const val RECORDING_FRAMES = 3_000

        /** 15 s of audio: while the head stands still it outlasts any test step. */
        const val SPEECH_FRAMES = 15 * RATE
        const val AWAIT_S = 20L
    }
}
