package com.bydmate.app.voice

import android.content.SharedPreferences
import android.media.AudioManager
import com.bydmate.app.data.vehicle.AutoVoiceReply
import com.bydmate.app.helper.HelperBinderProtocol
import com.bydmate.app.split.fakeSplitSharedPrefs
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// Shared rig for the coordinator test classes below (file-private, moved out of the first
// class so each class stays under detekt's LargeClass threshold; behavior unchanged).
private class FakePauser(
    val events: MutableList<String>,
    var pauseResult: Boolean = true,
) : MediaPauseController {
    /** Set by the cases whose player falls silent the moment it is paused. */
    var onPause: () -> Unit = {}

    override fun pause(): Boolean {
        events += "pause"
        if (pauseResult) onPause()
        return pauseResult
    }

    override fun resume() {
        events += "resume"
    }
}

/** Mutable stream state behind the AudioManager mock: [vol] follows every set, and
 *  [driverSetVol] moves it without AudioCapture, simulating the driver's knob. */
private class AudioState(var vol: Int = 20, var musicActive: Boolean = true, var focusPausesPlayer: Boolean = false)

@Suppress("LongParameterList") // test rig: one field per collaborator the cases inspect
private class Rig(
    val events: MutableList<String>,
    val pauser: FakePauser,
    val speaking: MutableStateFlow<Boolean>,
    val coordinator: AssistantMediaCoordinator,
    var listenAction: MediaAction,
    var speakAction: MediaAction,
    val audioState: AudioState = AudioState(),
    val replyActive: MutableStateFlow<Boolean>? = null,
    var firmwareActive: Boolean = false,
    val audioCapture: AudioCapture,
) {
    /** Latest seated stream level, or the user's 20 when nothing was ever set. */
    fun currentVol(): Int = events.lastOrNull { it.startsWith("set:") }
        ?.substringAfter("set:")?.toInt() ?: 20

    /** Live STREAM_MUSIC level, including driver hand-sets no "set:" event recorded. */
    fun streamVol(): Int = audioState.vol

    fun driverSetVol(level: Int) {
        audioState.vol = level
    }
}

@Suppress("LongParameterList") // test factory: every collaborator is an overridable default
private fun TestScope.rig(
    listen: MediaAction = MediaAction.DUCK,
    speak: MediaAction = MediaAction.DUCK,
    graceMs: Long = 0L,
    mayApply: Boolean = false,
    firmwareActive: Boolean = false,
    pauseResult: Boolean = true,
    prefs: SharedPreferences? = null,
    ttsStreamType: () -> Int? = { null },
    replyActive: MutableStateFlow<Boolean>? = null,
    focusPausesPlayer: Boolean = false,
    batchGapGraceMs: Long = 1_500L,
    realDuck: AutoVoiceDuck? = null,
    coordinatorScope: CoroutineScope? = null,
): Rig {
    val events = mutableListOf<String>()
    val audioState = AudioState(focusPausesPlayer = focusPausesPlayer)
    val audioManager = mockk<AudioManager>().also { am ->
        every { am.isMusicActive } answers { audioState.musicActive }
        every { am.getStreamVolume(AudioManager.STREAM_MUSIC) } answers { audioState.vol }
        every { am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) } returns 39
        every { am.setStreamVolume(AudioManager.STREAM_MUSIC, any(), 0) } answers {
            val level: Int = secondArg()
            events += "set:$level"
            audioState.vol = level
        }
        // Transient-focus substitute: granting focus pauses the focused player
        // (isMusicActive drops) when focusPausesPlayer is set, abandoning resumes it.
        every {
            am.requestAudioFocus(
                any<AudioManager.OnAudioFocusChangeListener>(),
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
            )
        } answers {
            events += "focus"
            if (audioState.focusPausesPlayer) audioState.musicActive = false
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
        every { am.abandonAudioFocus(any<AudioManager.OnAudioFocusChangeListener>()) } answers {
            events += "abandonFocus"
            if (audioState.focusPausesPlayer) audioState.musicActive = true
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }
    val pauser = FakePauser(events, pauseResult)
    val speaking = MutableStateFlow(false)
    lateinit var rig: Rig
    val duck = mockk<AutoVoiceDuck>().also {
        every { it.mayApply() } returns mayApply
        every { it.isActive() } answers { rig.firmwareActive }
        // The speaking phase's own lease; its effect on the duck is steered by rig.firmwareActive.
        coEvery { it.activate(any(), any()) } returns AutoVoiceDuck.Lease(level = true) {}
        every { it.deactivate(any()) } just Runs
    }
    val audioCapture = AudioCapture(audioManager, fakeSplitSharedPrefs(mutableMapOf()))
    val coordinator = AssistantMediaCoordinator(
        listenAction = { rig.listenAction },
        speakAction = { rig.speakAction },
        audioCapture = audioCapture,
        autoVoiceDuck = realDuck ?: duck,
        pauser = pauser,
        speaking = speaking,
        prefs = prefs ?: fakeSplitSharedPrefs(mutableMapOf()),
        scope = coordinatorScope ?: backgroundScope,
        speakReleaseGraceMs = graceMs,
        ttsStreamType = ttsStreamType,
        replyActive = replyActive,
        batchGapGraceMs = batchGapGraceMs,
    )
    rig = Rig(events, pauser, speaking, coordinator, listen, speak, audioState, replyActive, firmwareActive, audioCapture)
    return rig
}

/**
 * U3: [AssistantMediaCoordinator] — LISTEN/SPEAK/IDLE reconciliation across DUCK/MUTE/PAUSE.
 *
 * Adversary angles: a phase flap must never restore-then-reduck (audible pumping) or resume
 * before the next duck is seated (a full-volume blast); the firmware duck must suppress only
 * volume actions (never PAUSE); a deferred lease must not duck early; and leaving a session
 * must be idempotent so a double teardown cannot restore twice or resume twice.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AssistantMediaCoordinatorTest {

    @Test fun `listen duck applies on enter and restores on leave`() = runTest {
        val rig = rig()

        rig.coordinator.enterSession()
        assertEquals(1, rig.currentVol())

        rig.coordinator.leaveSession()
        assertEquals(20, rig.currentVol())
        assertTrue(rig.events.none { it == "pause" || it == "resume" })
        assertEquals(listOf("set:1", "set:20"), rig.events)
    }

    @Test fun `listen mute silences the stream and restores the user level`() = runTest {
        val rig = rig(listen = MediaAction.MUTE)

        rig.coordinator.enterSession()
        assertEquals(0, rig.currentVol())

        rig.coordinator.leaveSession()
        assertEquals(20, rig.currentVol())
        assertEquals(listOf("set:0", "set:20"), rig.events)
    }

    @Test fun `speaking without a session applies the speak action and releases to idle`() = runTest {
        val rig = rig(speak = MediaAction.MUTE)

        rig.speaking.value = true
        runCurrent()
        assertEquals(0, rig.currentVol())

        rig.speaking.value = false
        runCurrent()
        assertEquals(20, rig.currentVol())
        assertEquals(listOf("set:0", "set:20"), rig.events)
    }

    @Test fun `speak flap inside the release grace never touches the volume`() = runTest {
        val rig = rig(listen = MediaAction.DUCK, speak = MediaAction.MUTE, graceMs = 100L)

        rig.coordinator.enterSession() // set:1
        rig.speaking.value = true
        runCurrent() // set:0
        rig.speaking.value = false
        runCurrent()
        advanceTimeBy(50)
        runCurrent()
        assertEquals(0, rig.currentVol()) // still speaking: grace has not expired
        rig.speaking.value = true // clause gap, not the end of speech
        runCurrent()
        advanceTimeBy(150)
        runCurrent()
        assertEquals(0, rig.currentVol()) // re-asserted speaking cancels the release

        rig.speaking.value = false
        runCurrent()
        advanceTimeBy(150)
        runCurrent()
        assertEquals(1, rig.currentVol()) // back to the listen action, same hold
        rig.coordinator.leaveSession()
        assertEquals(listOf("set:1", "set:0", "set:1", "set:20"), rig.events)
    }

    @Test fun `zero grace returns to the listen action at once`() = runTest {
        val rig = rig(listen = MediaAction.DUCK, speak = MediaAction.MUTE, graceMs = 0L)

        rig.coordinator.enterSession()
        rig.speaking.value = true
        runCurrent()
        assertEquals(0, rig.currentVol())
        rig.speaking.value = false
        runCurrent()
        assertEquals(1, rig.currentVol())
    }

    @Test fun `pause releases the volume hold and resumes only after the next duck is seated`() = runTest {
        val rig = rig(listen = MediaAction.DUCK, speak = MediaAction.PAUSE)
        rig.pauser.onPause = { rig.audioState.musicActive = false }

        rig.coordinator.enterSession() // set:1, own hold 20
        rig.speaking.value = true
        runCurrent()
        // Paused: the own hold is handed back (set:20) so nothing is ducked under the pause.
        assertEquals(20, rig.currentVol())
        rig.speaking.value = false
        runCurrent()
        // Leaving the pause seats the listen duck BEFORE the player resumes: no full-volume blast.
        assertEquals(listOf("set:1", "pause", "set:20", "set:1", "resume"), rig.events)

        rig.coordinator.leaveSession()
        assertEquals(listOf("set:1", "pause", "set:20", "set:1", "resume", "set:20"), rig.events)
    }

    @Test fun `pause failure never ducks the pause phase and never resumes what it did not pause`() = runTest {
        val rig = rig(
            listen = MediaAction.DUCK,
            speak = MediaAction.PAUSE,
            pauseResult = false,
            focusPausesPlayer = true,
        )

        rig.coordinator.enterSession() // set:1, the listen duck
        rig.speaking.value = true
        runCurrent()
        // Nothing could be paused: focus asks the player to stop and the listen duck is undone.
        assertEquals(listOf("set:1", "pause", "focus", "set:20"), rig.events)
        rig.speaking.value = false
        runCurrent()
        rig.coordinator.leaveSession()

        assertEquals(listOf("set:1", "pause", "focus", "set:20", "set:1", "abandonFocus", "set:20"), rig.events)
    }

    @Test fun `duck mute switches adjust the live hold without a restore`() = runTest {
        val rig = rig(listen = MediaAction.DUCK)

        rig.coordinator.enterSession() // set:1
        rig.listenAction = MediaAction.MUTE
        rig.coordinator.onPrefsChanged() // set:0, same hold
        rig.listenAction = MediaAction.DUCK
        rig.coordinator.onPrefsChanged() // set:1, same hold
        rig.coordinator.leaveSession() // one restore to the user's 20

        assertEquals(listOf("set:1", "set:0", "set:1", "set:20"), rig.events)
        assertTrue(rig.events.none { it == "pause" || it == "resume" })
    }

    @Test fun `firmware duck suppresses volume actions but never pause`() = runTest {
        val rig = rig(listen = MediaAction.DUCK, speak = MediaAction.PAUSE, firmwareActive = true)

        rig.coordinator.enterSession()
        assertTrue(rig.events.isEmpty()) // no volume action while the firmware owns the duck

        rig.speaking.value = true
        runCurrent()
        assertEquals(listOf("pause"), rig.events) // PAUSE still applies independently

        rig.speaking.value = false
        runCurrent()
        rig.coordinator.leaveSession()
        assertEquals(listOf("pause", "resume"), rig.events)
        assertEquals(20, rig.currentVol())
    }

    @Test fun `deferred lease holds volume until the firmware duck settles`() = runTest {
        val rig = rig(listen = MediaAction.DUCK, mayApply = true)

        rig.coordinator.enterSession()
        assertTrue(rig.events.isEmpty()) // deferred: the firmware answer is still in flight

        rig.coordinator.onLeaseSettled()
        assertEquals(1, rig.currentVol())

        rig.coordinator.leaveSession()
        assertEquals(listOf("set:1", "set:20"), rig.events)
    }

    @Test fun `leaveSession is idempotent and never drives the depth negative`() = runTest {
        val rig = rig()

        rig.coordinator.enterSession()
        rig.coordinator.leaveSession()
        rig.coordinator.leaveSession()
        rig.coordinator.leaveSession()

        assertEquals(listOf("set:1", "set:20"), rig.events)
    }

    @Test fun `prefs change while idle applies nothing`() = runTest {
        val rig = rig(listen = MediaAction.MUTE)

        rig.coordinator.onPrefsChanged()

        assertTrue(rig.events.isEmpty())
    }

    @Test fun `speak action switches apply dynamically mid-speech`() = runTest {
        val rig = rig(listen = MediaAction.DUCK, speak = MediaAction.MUTE)

        rig.coordinator.enterSession() // set:1
        rig.speaking.value = true
        runCurrent() // set:0
        rig.speakAction = MediaAction.DUCK
        rig.coordinator.onPrefsChanged() // set:1
        rig.speaking.value = false
        runCurrent()
        rig.coordinator.leaveSession()

        assertEquals(listOf("set:1", "set:0", "set:1", "set:20"), rig.events)
    }

    @Test fun `leaving the session while paused keeps the pause until speech ends`() = runTest {
        val rig = rig(listen = MediaAction.DUCK, speak = MediaAction.PAUSE)
        rig.pauser.onPause = { rig.audioState.musicActive = false }

        rig.coordinator.enterSession() // set:1
        rig.speaking.value = true
        runCurrent() // pause + set:20
        assertEquals(listOf("set:1", "pause", "set:20"), rig.events)

        // The session ends but speech continues: the pause must survive the leave, and the
        // player resumes only once speech ends — never mid-sentence at full volume.
        rig.coordinator.leaveSession()
        runCurrent()
        assertEquals(listOf("set:1", "pause", "set:20"), rig.events)

        rig.speaking.value = false
        runCurrent()
        assertEquals(listOf("set:1", "pause", "set:20", "resume"), rig.events)
        assertEquals(20, rig.currentVol())
    }

    @Test fun `listen pause pauses the session without touching the volume`() = runTest {
        val rig = rig(listen = MediaAction.PAUSE, speak = MediaAction.DUCK)

        rig.coordinator.enterSession()
        assertEquals(listOf("pause"), rig.events)
        assertEquals(20, rig.currentVol())

        rig.coordinator.leaveSession()
        assertEquals(listOf("pause", "resume"), rig.events)
        assertEquals(20, rig.currentVol())
    }

    @Test fun `switching to pause mid-speech pauses and switching back ducks before resuming`() = runTest {
        val rig = rig(listen = MediaAction.DUCK, speak = MediaAction.MUTE)

        rig.coordinator.enterSession() // set:1
        rig.speaking.value = true
        runCurrent() // set:0
        rig.speakAction = MediaAction.PAUSE
        rig.coordinator.onPrefsChanged() // pause + set:20
        rig.speakAction = MediaAction.DUCK
        rig.coordinator.onPrefsChanged() // set:1, then resume — never a full-volume blast
        assertEquals(listOf("set:1", "set:0", "pause", "set:20", "set:1", "resume"), rig.events)

        rig.speaking.value = false
        runCurrent()
        rig.coordinator.leaveSession()
        assertEquals(20, rig.currentVol())
        assertEquals("set:20", rig.events.last())
    }

    @Test fun `reconciling an already-seated pause never re-pauses the transport`() = runTest {
        val rig = rig(listen = MediaAction.DUCK, speak = MediaAction.PAUSE)
        rig.pauser.onPause = { rig.audioState.musicActive = false }

        rig.coordinator.enterSession()
        rig.speaking.value = true
        runCurrent()
        rig.coordinator.onPrefsChanged() // same actions: a pure no-op
        rig.coordinator.onPrefsChanged()
        runCurrent()

        assertEquals(listOf("set:1", "pause", "set:20"), rig.events)
        rig.coordinator.leaveSession()
    }

    @Test fun `prefs listener re-applies only on media keys`() = runTest {
        val prefs = mockk<SharedPreferences>(relaxed = true)
        var registered: SharedPreferences.OnSharedPreferenceChangeListener? = null
        every { prefs.registerOnSharedPreferenceChangeListener(any()) } answers {
            registered = firstArg()
        }
        val rig = rig(listen = MediaAction.DUCK, prefs = prefs)
        verify { prefs.registerOnSharedPreferenceChangeListener(any()) }
        val listener = registered ?: error("coordinator must register a prefs listener")

        rig.coordinator.enterSession() // set:1
        rig.listenAction = MediaAction.MUTE
        // The listener posts to the coordinator scope, so it lands on runCurrent — exactly
        // like a Settings write arriving from the main thread in production.
        listener.onSharedPreferenceChanged(prefs, VoiceAudioPrefs.KEY_MEDIA_ON_LISTEN)
        runCurrent()
        assertEquals(listOf("set:1", "set:0"), rig.events)

        // Unknown keys and key-less broadcasts (some OEM prefs impls send null on clear)
        // must not re-apply: no restore-then-reduck pumping from unrelated writes.
        listener.onSharedPreferenceChanged(prefs, "unrelated_key")
        listener.onSharedPreferenceChanged(prefs, null)
        runCurrent()
        assertEquals(listOf("set:1", "set:0"), rig.events)

        rig.coordinator.leaveSession()
        assertEquals(listOf("set:1", "set:0", "set:20"), rig.events)
    }
}

/**
 * A8: speech-stream guard, reply latch, manual volume, firmware gating.
 * Split from [AssistantMediaCoordinatorTest] for detekt LargeClass; cases unchanged.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AssistantMediaCoordinatorSharedStreamTest {

    // --- A8: speech-stream guard, reply latch, manual volume, firmware gating ---

    @Test fun `shared speech stream is never volume ducked by the speak phase`() = runTest {
        val rig = rig(
            listen = MediaAction.DUCK,
            speak = MediaAction.MUTE,
            ttsStreamType = { AudioManager.STREAM_MUSIC },
            focusPausesPlayer = true,
        )

        rig.coordinator.enterSession() // set:1 listen duck
        rig.speaking.value = true
        runCurrent()
        // Speak phase on the shared stream: transient focus replaces the volume hold, the
        // listen hold is handed back to the driver's level, and the stream is never set to 0.
        assertEquals(listOf("set:1", "focus", "set:20"), rig.events)
        assertEquals(20, rig.streamVol())
        assertTrue(rig.events.none { it == "set:0" })

        rig.speaking.value = false
        runCurrent()
        // Listen DUCK still applies after the shared-stream reply: it is seated (set:1)
        // BEFORE the held focus is abandoned, even though the focused player is paused.
        assertEquals(listOf("set:1", "focus", "set:20", "set:1", "abandonFocus"), rig.events)
        assertEquals(1, rig.streamVol())

        rig.coordinator.leaveSession()
        assertEquals(20, rig.streamVol())
        assertEquals("set:20", rig.events.last())
    }

    @Test fun `shared speech stream listen mute still applies after focus is released`() = runTest {
        val rig = rig(
            listen = MediaAction.MUTE,
            speak = MediaAction.MUTE,
            ttsStreamType = { AudioManager.STREAM_MUSIC },
            focusPausesPlayer = true,
        )

        rig.coordinator.enterSession() // set:0 listen mute
        rig.speaking.value = true
        runCurrent() // focus + hand the hold back, never a speak-phase set:0
        assertEquals(listOf("set:0", "focus", "set:20"), rig.events)

        rig.speaking.value = false
        runCurrent()
        assertEquals(listOf("set:0", "focus", "set:20", "set:0", "abandonFocus"), rig.events)
        assertEquals(0, rig.streamVol())

        rig.coordinator.leaveSession()
        assertEquals("set:20", rig.events.last())
    }

    @Test fun `separate speech stream keeps the full speak volume policy and requests no focus`() = runTest {
        val rig = rig(
            listen = MediaAction.DUCK,
            speak = MediaAction.MUTE,
            ttsStreamType = { AudioManager.STREAM_NOTIFICATION },
        )

        rig.coordinator.enterSession()
        rig.speaking.value = true
        runCurrent()
        assertEquals(listOf("set:1", "set:0"), rig.events)

        rig.speaking.value = false
        runCurrent()
        rig.coordinator.leaveSession()
        assertEquals(listOf("set:1", "set:0", "set:1", "set:20"), rig.events)
        assertTrue(rig.events.none { it == "focus" || it == "abandonFocus" })
    }

    @Test fun `shared speech stream still pauses for a pause speak action without focus`() = runTest {
        val rig = rig(
            listen = MediaAction.DUCK,
            speak = MediaAction.PAUSE,
            ttsStreamType = { AudioManager.STREAM_MUSIC },
        )

        rig.coordinator.enterSession() // set:1
        rig.speaking.value = true
        runCurrent()
        assertEquals(listOf("set:1", "pause", "set:20"), rig.events)

        rig.speaking.value = false
        runCurrent()
        assertEquals(listOf("set:1", "pause", "set:20", "set:1", "resume"), rig.events)
        assertTrue(rig.events.none { it == "focus" || it == "abandonFocus" })

        rig.coordinator.leaveSession()
        assertEquals("set:20", rig.events.last())
    }

    @Test fun `shared speech stream pause failure falls back to focus not duck`() = runTest {
        val rig = rig(
            listen = MediaAction.DUCK,
            speak = MediaAction.PAUSE,
            pauseResult = false,
            ttsStreamType = { AudioManager.STREAM_MUSIC },
            focusPausesPlayer = true,
        )

        rig.coordinator.enterSession() // set:1
        rig.speaking.value = true
        runCurrent()
        // Pause failed: the honest degradation on the shared stream is release + transient
        // focus, never a DUCK volume write to the stream speech plays on.
        assertEquals(listOf("set:1", "pause", "focus", "set:20"), rig.events)
        assertEquals(20, rig.streamVol())

        rig.speaking.value = false
        runCurrent()
        // Listen DUCK settles with includePaused while our focus still holds the player,
        // seated before the focus is abandoned.
        assertEquals(listOf("set:1", "pause", "focus", "set:20", "set:1", "abandonFocus"), rig.events)

        rig.coordinator.leaveSession()
        assertEquals("set:20", rig.events.last())
    }

    @Test fun `manual raise during listen hold ends the hold and survives speaking edges`() = runTest {
        val rig = rig(listen = MediaAction.DUCK, speak = MediaAction.MUTE)

        rig.coordinator.enterSession() // set:1, restore target 20
        rig.driverSetVol(12)
        rig.speaking.value = true
        runCurrent()
        // The next reconcile adopts 12 as the restore level and ends the volume hold;
        // the speak edge must not drag the stream back to 0/1.
        assertEquals(listOf("set:1", "set:12"), rig.events)
        assertEquals(12, rig.streamVol())

        rig.speaking.value = false
        runCurrent()
        rig.speaking.value = true
        runCurrent()
        rig.coordinator.onPrefsChanged()
        runCurrent()
        assertEquals(listOf("set:1", "set:12"), rig.events) // driver level never overwritten
        assertEquals(12, rig.streamVol())

        rig.speaking.value = false
        runCurrent()
        rig.coordinator.leaveSession()
        assertEquals(12, rig.streamVol()) // restored level is the driver's, not the stale 20
        assertEquals(listOf("set:1", "set:12"), rig.events)

        // The override clears at idle: a new session ducks again from the driver's level.
        rig.coordinator.enterSession()
        assertEquals(1, rig.streamVol())
        rig.coordinator.leaveSession()
        assertEquals(listOf("set:1", "set:12", "set:1", "set:12"), rig.events)
    }

    @Test fun `manual raise during speak hold blocks the listen re-duck`() = runTest {
        val rig = rig(listen = MediaAction.DUCK, speak = MediaAction.MUTE)

        rig.coordinator.enterSession() // set:1
        rig.speaking.value = true
        runCurrent() // set:0
        rig.driverSetVol(9)

        rig.speaking.value = false
        runCurrent()
        // Adopted at the speak-to-listen reconcile: no listen duck re-seats over the driver's 9.
        assertEquals(listOf("set:1", "set:0", "set:9"), rig.events)
        assertEquals(9, rig.streamVol())

        rig.speaking.value = true
        runCurrent()
        rig.speaking.value = false
        runCurrent()
        rig.coordinator.leaveSession()
        assertEquals(listOf("set:1", "set:0", "set:9"), rig.events)
        assertEquals(9, rig.streamVol())
    }

    @Test fun `reply latch holds one speaking phase across clause gaps beyond the grace`() = runTest {
        val replyActive = MutableStateFlow(false)
        val rig = rig(
            listen = MediaAction.DUCK,
            speak = MediaAction.MUTE,
            graceMs = 100L,
            replyActive = replyActive,
        )

        rig.coordinator.enterSession() // set:1
        replyActive.value = true
        runCurrent()
        // Reply alone never latches: the phase still starts at the first raw speaking edge.
        assertEquals(listOf("set:1"), rig.events)

        rig.speaking.value = true
        runCurrent() // set:0
        rig.speaking.value = false // clause gap: raw flag dips, the queue is still open
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        // Far past the 100 ms grace the speak hold is untouched: no LISTEN duck, no flap.
        assertEquals(listOf("set:1", "set:0"), rig.events)
        assertEquals(0, rig.streamVol())

        rig.speaking.value = true // next clause while latched: a pure no-op
        runCurrent()
        rig.speaking.value = false
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf("set:1", "set:0"), rig.events)

        replyActive.value = false // drained: grace runs from here, once both inputs are false
        runCurrent()
        advanceTimeBy(50)
        runCurrent()
        assertEquals(0, rig.streamVol())
        advanceTimeBy(150)
        runCurrent()
        assertEquals(listOf("set:1", "set:0", "set:1"), rig.events)

        rig.coordinator.leaveSession()
        assertEquals(listOf("set:1", "set:0", "set:1", "set:20"), rig.events)
    }

    @Test fun `shared stream reply latch keeps focus across clause gaps and seats listen duck on drain`() = runTest {
        // The field shape: streamed clauses on the stream speech itself plays on. A raw
        // speaking dip beyond the grace must neither abandon the held transient focus nor
        // fall back to the LISTEN duck while the reply is still open.
        val replyActive = MutableStateFlow(false)
        val rig = rig(
            listen = MediaAction.DUCK,
            speak = MediaAction.MUTE,
            graceMs = 100L,
            ttsStreamType = { AudioManager.STREAM_MUSIC },
            replyActive = replyActive,
            focusPausesPlayer = true,
        )

        rig.coordinator.enterSession() // set:1 listen duck
        replyActive.value = true // startQueue opened the reply before any audio
        runCurrent()
        rig.speaking.value = true
        runCurrent() // shared stream: focus substitute, hold handed back, never set:0
        assertEquals(listOf("set:1", "focus", "set:20"), rig.events)
        assertEquals(20, rig.streamVol())

        rig.speaking.value = false // clause gap: raw flag dips while the queue stays open
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        // Far past the grace the speak phase is still latched: focus held, no LISTEN duck.
        assertEquals(listOf("set:1", "focus", "set:20"), rig.events)
        assertEquals(20, rig.streamVol())

        rig.speaking.value = true // next clause while latched: a pure no-op
        runCurrent()
        rig.speaking.value = false
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf("set:1", "focus", "set:20"), rig.events)

        replyActive.value = false // drained: grace runs from here, once both inputs are false
        runCurrent()
        // On the shared stream inside a session the release grace is the 1.5 s batch grace,
        // not the 100 ms base grace: still latched 1 s after the drain.
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf("set:1", "focus", "set:20"), rig.events)
        advanceTimeBy(600)
        runCurrent()
        // Listen DUCK settles (set:1) BEFORE the held focus is abandoned, even though the
        // focused player is paused (isMusicActive=false) throughout the gap.
        assertEquals(listOf("set:1", "focus", "set:20", "set:1", "abandonFocus"), rig.events)
        assertEquals(1, rig.streamVol())

        rig.coordinator.leaveSession()
        assertEquals("set:20", rig.events.last())
    }

    @Test fun `firmware awaiting gates the shared stream focus until the lease settles`() = runTest {
        val rig = rig(
            listen = MediaAction.DUCK,
            speak = MediaAction.MUTE,
            mayApply = true,
            ttsStreamType = { AudioManager.STREAM_MUSIC },
        )

        rig.coordinator.enterSession() // awaiting settlement: no volume, no focus
        rig.speaking.value = true
        runCurrent()
        assertTrue(rig.events.isEmpty())

        rig.coordinator.onLeaseSettled()
        assertEquals(listOf("focus"), rig.events) // only now may the focus substitute fire

        rig.speaking.value = false
        runCurrent()
        assertEquals(listOf("focus", "set:1", "abandonFocus"), rig.events)

        rig.coordinator.leaveSession()
        assertEquals("set:20", rig.events.last())
    }

    @Test fun `firmware taking over abandons a held transient focus`() = runTest {
        val rig = rig(
            listen = MediaAction.DUCK,
            speak = MediaAction.MUTE,
            ttsStreamType = { AudioManager.STREAM_MUSIC },
        )

        rig.coordinator.enterSession() // set:1
        rig.speaking.value = true
        runCurrent() // focus, set:20
        assertEquals(listOf("set:1", "focus", "set:20"), rig.events)

        rig.firmwareActive = true
        rig.coordinator.onPrefsChanged()
        // Firmware now owns the duck: our focus is handed back, no volume is touched.
        assertEquals(listOf("set:1", "focus", "set:20", "abandonFocus"), rig.events)
        assertEquals(20, rig.streamVol())

        rig.firmwareActive = false
        rig.coordinator.onPrefsChanged()
        assertEquals("focus", rig.events.last()) // focus substitute resumes with the lease gone

        rig.speaking.value = false
        runCurrent()
        rig.coordinator.leaveSession()
        assertEquals("set:20", rig.events.last())
    }

    @Test fun `firmware active blocks shared stream focus and duck fallback on pause failure`() = runTest {
        val rig = rig(
            listen = MediaAction.DUCK,
            speak = MediaAction.PAUSE,
            pauseResult = false,
            firmwareActive = true,
            ttsStreamType = { AudioManager.STREAM_MUSIC },
        )

        rig.coordinator.enterSession()
        rig.speaking.value = true
        runCurrent()
        // PAUSE is still attempted independently, but the failed-pause degradation must
        // neither duck the speech stream nor request transient focus under the firmware duck.
        assertEquals(listOf("pause"), rig.events)
        assertEquals(20, rig.streamVol())

        rig.speaking.value = false
        runCurrent()
        rig.coordinator.leaveSession()
        assertEquals(listOf("pause"), rig.events)
    }

    @Test fun `reconciling an already seated volume hold never re-applies it`() = runTest {
        val rig = rig(
            listen = MediaAction.DUCK,
            speak = MediaAction.MUTE,
            ttsStreamType = { AudioManager.STREAM_NOTIFICATION },
        )

        rig.coordinator.enterSession() // set:1
        rig.coordinator.onPrefsChanged()
        rig.coordinator.onPrefsChanged()
        rig.speaking.value = true
        runCurrent() // set:0
        rig.coordinator.onPrefsChanged()
        rig.coordinator.onPrefsChanged()
        runCurrent()
        assertEquals(listOf("set:1", "set:0"), rig.events)

        rig.speaking.value = false
        runCurrent()
        rig.coordinator.leaveSession()
        assertEquals(listOf("set:1", "set:0", "set:1", "set:20"), rig.events)
    }

    @Test fun `prefs listener also reconciles on the output route key`() = runTest {
        val prefs = mockk<SharedPreferences>(relaxed = true)
        var registered: SharedPreferences.OnSharedPreferenceChangeListener? = null
        every { prefs.registerOnSharedPreferenceChangeListener(any()) } answers {
            registered = firstArg()
        }
        val rig = rig(listen = MediaAction.DUCK, prefs = prefs)
        val listener = registered ?: error("coordinator must register a prefs listener")

        rig.coordinator.enterSession() // set:1
        rig.listenAction = MediaAction.MUTE
        // The output route selects the speech stream, so its writes reconcile too.
        listener.onSharedPreferenceChanged(prefs, VoiceAudioPrefs.KEY_ASSISTANT_OUTPUT_ROUTE)
        runCurrent()
        assertEquals(listOf("set:1", "set:0"), rig.events)

        rig.coordinator.leaveSession()
    }

}

/**
 * Round-3 follow-ups: batch grace, stuck latch, resume gating, foreign holds, stream publish.
 * Split from [AssistantMediaCoordinatorTest] for detekt LargeClass; cases unchanged.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AssistantMediaCoordinatorRound3Test {

    // --- Round-3 follow-ups: batch grace, stuck latch, resume gating, foreign holds ---

    @Test fun `batch grace keeps the shared-stream speak phase past the base grace while a session is open`() = runTest {
        val rig = rig(
            listen = MediaAction.DUCK,
            speak = MediaAction.MUTE,
            graceMs = 100L,
            ttsStreamType = { AudioManager.STREAM_MUSIC },
            focusPausesPlayer = true,
        )

        rig.coordinator.enterSession() // set:1 listen duck
        rig.speaking.value = true
        runCurrent() // focus + hold handed back: set:20
        assertEquals(listOf("set:1", "focus", "set:20"), rig.events)

        rig.speaking.value = false
        runCurrent()
        // Past the 100 ms base grace but inside the 1.5 s batch grace the latch must hold:
        // a Stage tool round between batches must not abandon and re-request focus.
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf("set:1", "focus", "set:20"), rig.events)
        assertEquals(20, rig.streamVol())

        advanceTimeBy(600)
        runCurrent()
        assertEquals(listOf("set:1", "focus", "set:20", "set:1", "abandonFocus"), rig.events)

        rig.coordinator.leaveSession()
        assertEquals("set:20", rig.events.last())
    }

    @Test fun `base grace releases on a separate stream inside a session`() = runTest {
        val rig = rig(
            listen = MediaAction.DUCK,
            speak = MediaAction.MUTE,
            graceMs = 100L,
            ttsStreamType = { AudioManager.STREAM_NOTIFICATION },
        )

        rig.coordinator.enterSession() // set:1
        rig.speaking.value = true
        runCurrent() // set:0
        rig.speaking.value = false
        runCurrent()
        advanceTimeBy(200)
        runCurrent()
        // The batch grace is shared-stream only: a separate stream releases at the base grace.
        assertEquals(listOf("set:1", "set:0", "set:1"), rig.events)

        rig.coordinator.leaveSession()
        assertEquals(listOf("set:1", "set:0", "set:1", "set:20"), rig.events)
    }

    @Test fun `batch grace does not extend a shared-stream release outside a session`() = runTest {
        val rig = rig(
            listen = MediaAction.DUCK,
            speak = MediaAction.MUTE,
            graceMs = 100L,
            ttsStreamType = { AudioManager.STREAM_MUSIC },
        )

        rig.speaking.value = true
        runCurrent() // focus substitute, no session
        assertEquals(listOf("focus"), rig.events)

        rig.speaking.value = false
        runCurrent()
        advanceTimeBy(50)
        runCurrent()
        assertEquals(listOf("focus"), rig.events)
        advanceTimeBy(200)
        runCurrent()
        // No session open: the 1.5 s batch grace must not apply, the base grace releases.
        assertEquals(listOf("focus", "abandonFocus"), rig.events)
    }

    @Test fun `leaveSession releases a stuck reply latch at once when raw speaking is false`() = runTest {
        val replyActive = MutableStateFlow(false)
        val rig = rig(
            listen = MediaAction.DUCK,
            speak = MediaAction.MUTE,
            graceMs = 100L,
            replyActive = replyActive,
        )

        rig.coordinator.enterSession() // set:1
        replyActive.value = true
        runCurrent()
        rig.speaking.value = true
        runCurrent() // set:0
        rig.speaking.value = false
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf("set:1", "set:0"), rig.events) // stuck reply holds the latch

        rig.coordinator.leaveSession()
        // Session end with raw speaking false releases immediately, no 12 s wait.
        assertEquals(listOf("set:1", "set:0", "set:20"), rig.events)

        advanceTimeBy(12_500)
        runCurrent()
        assertEquals(listOf("set:1", "set:0", "set:20"), rig.events) // the pending release is dead
    }

    @Test fun `reply latch stuck true releases 12 s after raw speaking goes false, never while raw stays true`() = runTest {
        val replyActive = MutableStateFlow(false)
        val rig = rig(
            listen = MediaAction.DUCK,
            speak = MediaAction.MUTE,
            graceMs = 100L,
            replyActive = replyActive,
        )

        rig.coordinator.enterSession() // set:1
        replyActive.value = true
        runCurrent()
        rig.speaking.value = true
        runCurrent() // set:0
        advanceTimeBy(13_000)
        runCurrent()
        assertEquals(listOf("set:1", "set:0"), rig.events) // raw still true: no stuck release

        rig.speaking.value = false
        runCurrent()
        advanceTimeBy(11_500)
        runCurrent()
        assertEquals(listOf("set:1", "set:0"), rig.events) // inside the 12 s bound
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf("set:1", "set:0", "set:1"), rig.events) // released back to listen

        rig.coordinator.leaveSession()
        assertEquals(listOf("set:1", "set:0", "set:1", "set:20"), rig.events)
    }

    @Test fun `reply latch re-latches on the next raw edge after the stuck timeout released it`() = runTest {
        val replyActive = MutableStateFlow(false)
        val rig = rig(
            listen = MediaAction.DUCK,
            speak = MediaAction.MUTE,
            graceMs = 100L,
            replyActive = replyActive,
        )

        rig.coordinator.enterSession() // set:1
        replyActive.value = true
        runCurrent()
        rig.speaking.value = true
        runCurrent() // set:0
        rig.speaking.value = false
        runCurrent()
        advanceTimeBy(12_500)
        runCurrent()
        assertEquals(listOf("set:1", "set:0", "set:1"), rig.events) // stuck release fired

        rig.speaking.value = true // next reply clause latches again despite the still-stuck flag
        runCurrent()
        assertEquals(listOf("set:1", "set:0", "set:1", "set:0"), rig.events)

        rig.speaking.value = false
        runCurrent()
        advanceTimeBy(12_500)
        runCurrent()
        assertEquals(listOf("set:1", "set:0", "set:1", "set:0", "set:1"), rig.events)

        rig.coordinator.leaveSession()
        assertEquals("set:20", rig.events.last())
    }

    @Test fun `no resume while the shared-stream speak phase holds transient focus`() = runTest {
        val rig = rig(
            listen = MediaAction.PAUSE,
            speak = MediaAction.MUTE,
            ttsStreamType = { AudioManager.STREAM_MUSIC },
        )

        rig.coordinator.enterSession() // listen PAUSE: pause
        assertEquals(listOf("pause"), rig.events)

        rig.speaking.value = true
        runCurrent()
        // The speak phase takes transient focus instead of the volume hold; the player we
        // paused for listening must stay paused (resuming would play over the agent).
        assertEquals(listOf("pause", "focus"), rig.events)

        rig.speaking.value = false
        runCurrent()
        assertEquals(listOf("pause", "focus", "abandonFocus"), rig.events) // still no resume

        rig.coordinator.leaveSession()
        assertEquals(listOf("pause", "focus", "abandonFocus", "resume"), rig.events)
    }

    @Test fun `listen duck is not forced at settle when no player was active at focus`() = runTest {
        val rig = rig(
            listen = MediaAction.DUCK,
            speak = MediaAction.MUTE,
            ttsStreamType = { AudioManager.STREAM_MUSIC },
        )
        rig.audioState.musicActive = false // nothing playing, ever

        rig.coordinator.enterSession()
        assertTrue(rig.events.isEmpty()) // no hold seated without a player

        rig.speaking.value = true
        runCurrent()
        assertEquals(listOf("focus"), rig.events)

        rig.speaking.value = false
        runCurrent()
        // A focus taken while nothing played paused nothing: settling must not force a hold.
        assertEquals(listOf("focus", "abandonFocus"), rig.events)
        assertEquals(20, rig.streamVol())

        rig.coordinator.leaveSession()
        assertEquals(listOf("focus", "abandonFocus"), rig.events)
    }

    @Test fun `listen duck is forced at settle when a player was active at focus but paused by it`() = runTest {
        val rig = rig(
            listen = MediaAction.DUCK,
            speak = MediaAction.MUTE,
            ttsStreamType = { AudioManager.STREAM_MUSIC },
            focusPausesPlayer = true,
        )
        rig.audioState.musicActive = false // quiet at session start: no listen hold seated

        rig.coordinator.enterSession()
        assertTrue(rig.events.isEmpty())

        rig.audioState.musicActive = true // a player starts before the reply
        rig.speaking.value = true
        runCurrent()
        // playerActiveAtFocus sees the playing player (no own hold yet); the focus pauses it.
        assertEquals(listOf("focus"), rig.events)
        assertTrue(!rig.audioState.musicActive)

        rig.speaking.value = false
        runCurrent()
        // Settling takes includePaused: the listen duck is seated while the player is still
        // paused by our focus, before the focus is abandoned.
        assertEquals(listOf("focus", "set:1", "abandonFocus"), rig.events)
        assertEquals(1, rig.streamVol())

        rig.coordinator.leaveSession()
        assertEquals(listOf("focus", "set:1", "abandonFocus", "set:20"), rig.events)
    }

    @Test fun `foreign hold is lifted for shared speech, re-ducked for listening and restored by its owner`() = runTest {
        val rig = rig(
            listen = MediaAction.DUCK,
            speak = MediaAction.MUTE,
            ttsStreamType = { AudioManager.STREAM_MUSIC },
        )
        val foreignSaved = rig.audioCapture.duckMusic() // a hold the coordinator does not own
        assertEquals(20, foreignSaved)
        assertEquals(1, rig.streamVol())

        rig.coordinator.enterSession() // listen DUCK adjusts the live foreign hold, owns nothing
        assertEquals(listOf("set:1"), rig.events)

        rig.speaking.value = true
        runCurrent()
        // The agent's own speech shares the stream: the foreign hold lifts to the driver level.
        assertEquals(listOf("set:1", "focus", "set:20"), rig.events)
        assertEquals(20, rig.streamVol())

        rig.speaking.value = false
        runCurrent()
        // The next listen phase re-ducks before the focus is abandoned.
        assertEquals(listOf("set:1", "focus", "set:20", "set:1", "abandonFocus"), rig.events)
        assertEquals(1, rig.streamVol())

        rig.coordinator.leaveSession()
        assertEquals(1, rig.streamVol()) // the coordinator never restores a foreign hold

        rig.audioCapture.restoreMusic(foreignSaved)
        assertEquals(20, rig.streamVol()) // the driver's level, restored by its owner
        assertEquals("set:20", rig.events.last())
    }

    @Test fun `foreign hold is lifted when the shared-stream speak pause succeeds`() = runTest {
        val rig = rig(
            listen = MediaAction.DUCK,
            speak = MediaAction.PAUSE,
            ttsStreamType = { AudioManager.STREAM_MUSIC },
        )
        val foreignSaved = rig.audioCapture.duckMusic()
        assertEquals(20, foreignSaved)

        rig.coordinator.enterSession()
        rig.speaking.value = true
        runCurrent()
        // PAUSE silences the player but must also lift the foreign hold: speech plays on
        // the same stream and would otherwise stay at the duck index.
        assertEquals(listOf("set:1", "pause", "set:20"), rig.events)
        assertEquals(20, rig.streamVol())

        rig.speaking.value = false
        runCurrent()
        // Listen re-ducks before the resume; the foreign owner restores at the end.
        assertEquals(listOf("set:1", "pause", "set:20", "set:1", "resume"), rig.events)
        assertEquals(1, rig.streamVol())

        rig.coordinator.leaveSession()
        rig.audioCapture.restoreMusic(foreignSaved)
        assertEquals(20, rig.streamVol())
    }

    @Test fun `manual change during a foreign-hold lift becomes the restore level`() = runTest {
        val rig = rig(
            listen = MediaAction.DUCK,
            speak = MediaAction.MUTE,
            ttsStreamType = { AudioManager.STREAM_MUSIC },
        )
        val foreignSaved = rig.audioCapture.duckMusic()

        rig.coordinator.enterSession()
        rig.speaking.value = true
        runCurrent()
        assertEquals(listOf("set:1", "focus", "set:20"), rig.events)

        rig.driverSetVol(9) // the driver turns the knob during the lift

        rig.speaking.value = false
        runCurrent()
        // Not an override (the lift cleared the coordinator's applied level): the next listen
        // phase re-ducks, but 9 is adopted as the restore level, never the stale 20.
        assertEquals(listOf("set:1", "focus", "set:20", "set:1", "abandonFocus"), rig.events)
        assertEquals(1, rig.streamVol())
        assertEquals(9, rig.audioCapture.pendingRestoreVolume())

        rig.coordinator.leaveSession()
        rig.audioCapture.restoreMusic(foreignSaved)
        assertEquals(9, rig.streamVol())
        assertEquals("set:9", rig.events.last())
    }

    @Test fun `publishing the observed shared stream re-reconciles a reply latched on the prediction`() = runTest {
        val record = SpeechStreamRecord(
            currentRoute = { AssistantOutputRoute.AUTO },
            predict = { AudioManager.STREAM_NOTIFICATION },
        )
        val rig = rig(
            listen = MediaAction.DUCK,
            speak = MediaAction.MUTE,
            ttsStreamType = { record.streamType() },
        )
        record.onChanged = rig.coordinator::onPrefsChanged // the VoiceModule wiring

        rig.coordinator.enterSession() // set:1
        rig.speaking.value = true
        runCurrent()
        // Latched on the prediction (separate stream): the full speak volume policy applies.
        assertEquals(listOf("set:1", "set:0"), rig.events)

        // The opened track turns out to share the media stream: publish must re-reconcile
        // the already-latched reply onto the focus substitute, not wait for the next edge.
        assertTrue(record.publish(AudioManager.STREAM_MUSIC, AssistantOutputRoute.AUTO))
        assertEquals(listOf("set:1", "set:0", "focus", "set:20"), rig.events)
        assertEquals(20, rig.streamVol())

        rig.speaking.value = false
        runCurrent()
        assertEquals(listOf("set:1", "set:0", "focus", "set:20", "set:1", "abandonFocus"), rig.events)

        rig.coordinator.leaveSession()
        assertEquals("set:20", rig.events.last())
    }
}

/**
 * The speaking phase's own firmware lease, over a real [AutoVoiceDuck] and a recording daemon:
 * the daemon must hear exactly one on/off pair per phase and never be left on.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AssistantMediaCoordinatorSpeakLeaseTest {

    private val applied = AutoVoiceReply(HelperBinderProtocol.AUTO_VOICE_APPLIED, "ok")
    private val calls = mutableListOf<Boolean>()

    private fun duck(
        scope: CoroutineScope,
        initialVerdict: Int? = null,
        onOn: suspend () -> AutoVoiceReply? = { applied },
    ) = AutoVoiceDuck(
        setActive = { on -> calls += on; if (on) onOn() else applied },
        prefs = fakeSplitSharedPrefs(mutableMapOf()),
        initialVerdict = initialVerdict,
        scope = scope,
        offRetryDelaysMs = emptyList(),
    )

    @Test fun `speech outside a session holds the firmware duck until the release grace ends`() = runTest {
        val duck = duck(duckScope())
        val rig = rig(speak = MediaAction.MUTE, graceMs = 100L, realDuck = duck)

        rig.speaking.value = true
        runCurrent()
        assertEquals(listOf(true), calls)
        assertTrue(duck.isActive())

        rig.speaking.value = false
        runCurrent()
        advanceTimeBy(50)
        runCurrent()
        assertEquals(listOf(true), calls)

        advanceTimeBy(100)
        runCurrent()
        assertEquals(listOf(true, false), calls)
        assertFalse(duck.isActive())
        assertTrue("media volume left alone: ${rig.events}", rig.events.isEmpty())
    }

    @Test fun `firmware unsupported falls back to the speak action and restores it`() =
        assertMediaFallback(HelperBinderProtocol.AUTO_VOICE_UNSUPPORTED, listOf(true))

    @Test fun `firmware failure falls back to the speak action and still switches off`() =
        assertMediaFallback(HelperBinderProtocol.AUTO_VOICE_FAILED, listOf(true, false))

    private fun assertMediaFallback(outcome: Int, expectedCalls: List<Boolean>) = runTest {
        val rig = rig(speak = MediaAction.MUTE, realDuck = duck(duckScope()) { AutoVoiceReply(outcome, "no") })

        rig.speaking.value = true
        runCurrent()
        assertEquals(listOf("set:0"), rig.events)

        rig.speaking.value = false
        runCurrent()
        assertEquals(listOf("set:0", "set:20"), rig.events)
        assertEquals(expectedCalls, calls)
    }

    @Test fun `speech ending while the activate is pending leaves the firmware off and no level behind`() = runTest {
        val gate = CompletableDeferred<AutoVoiceReply?>()
        val duck = duck(duckScope()) { gate.await() }
        val rig = rig(speak = MediaAction.MUTE, realDuck = duck)

        rig.speaking.value = true
        runCurrent()
        rig.speaking.value = false
        runCurrent()
        gate.complete(applied)
        runCurrent()

        assertEquals(listOf(true, false), calls)
        assertFalse(duck.isActive())
        assertTrue("pending lease must not duck the media: ${rig.events}", rig.events.isEmpty())

        // A leaked level would swallow the next phase's on and off calls.
        rig.speaking.value = true
        runCurrent()
        assertTrue(duck.isActive())
        rig.speaking.value = false
        runCurrent()
        assertEquals(listOf(true, false, true, false), calls)
    }

    @Test fun `a session ending mid-speech keeps the firmware duck until speech ends`() = runTest {
        val duck = duck(duckScope())
        val rig = rig(speak = MediaAction.MUTE, realDuck = duck)

        rig.coordinator.enterSession()
        val sessionLease = duck.activate(duckMedia = { null }, restoreMedia = {})
        rig.coordinator.onLeaseSettled()
        rig.speaking.value = true
        runCurrent()

        rig.coordinator.leaveSession()
        duck.deactivate(sessionLease)
        runCurrent()
        assertEquals(listOf(true), calls)
        assertTrue(duck.isActive())

        rig.speaking.value = false
        runCurrent()
        assertEquals(listOf(true, false), calls)
        assertTrue(rig.events.isEmpty())
    }

    @Test fun `an immediately settling lease is taken once per speaking phase`() = runTest {
        val immediate = CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler))
        val duck = duck(immediate)
        val rig = rig(speak = MediaAction.MUTE, realDuck = duck, coordinatorScope = immediate)

        rig.speaking.value = true
        rig.coordinator.onPrefsChanged()
        rig.speaking.value = false

        // A second level would keep the daemon on after the phase.
        assertEquals(listOf(true, false), calls)
        assertFalse(duck.isActive())
        assertTrue(rig.events.isEmpty())
    }

    @Test fun `a firmware apply after the activate timeout hands the media duck back`() = runTest {
        val gate = CompletableDeferred<AutoVoiceReply?>()
        val duck = duck(duckScope()) { gate.await() }
        val rig = rig(speak = MediaAction.MUTE, realDuck = duck)

        rig.speaking.value = true
        runCurrent()
        advanceTimeBy(AutoVoiceDuck.ACTIVATE_TIMEOUT_MS + 1)
        runCurrent()
        assertEquals("fallback duck while the daemon is silent", 0, rig.streamVol())

        gate.complete(applied)
        runCurrent()
        assertTrue(duck.isActive())
        assertEquals("media must not stay ducked under voice mode", 20, rig.streamVol())

        rig.speaking.value = false
        runCurrent()
        assertEquals(20, rig.streamVol())
        assertFalse(duck.isActive())
        assertEquals(listOf(true, false), calls)
    }

    @Test fun `a session starting after a failed speech activation asks the firmware again`() = runTest {
        val replies = ArrayDeque(listOf(AutoVoiceReply(HelperBinderProtocol.AUTO_VOICE_FAILED, "boom"), applied))
        val duck = duck(duckScope()) { replies.removeFirst() }
        val rig = rig(speak = MediaAction.MUTE, realDuck = duck)

        rig.speaking.value = true
        runCurrent()
        rig.coordinator.enterSession()
        runCurrent()
        // The session's own lease, taken after enterSession as the voice controller does.
        val sessionLease = duck.activate(duckMedia = { null }, restoreMedia = {})
        rig.coordinator.onLeaseSettled()
        runCurrent()

        assertEquals("on calls in $calls", 2, calls.count { it })
        assertTrue(duck.isActive())

        rig.speaking.value = false
        runCurrent()
        rig.coordinator.leaveSession()
        duck.deactivate(sessionLease)
        runCurrent()
        assertFalse(duck.isActive())
        assertFalse("last daemon call must be off: $calls", calls.last())
        assertEquals(20, rig.streamVol())
    }

    @Test fun `firmware known to be unavailable is never asked`() = runTest {
        val duck = duck(duckScope(), initialVerdict = HelperBinderProtocol.AUTO_VOICE_UNSUPPORTED)
        val rig = rig(speak = MediaAction.MUTE, realDuck = duck)

        rig.speaking.value = true
        runCurrent()
        rig.speaking.value = false
        runCurrent()

        assertTrue(calls.isEmpty())
        assertEquals(listOf("set:0", "set:20"), rig.events)
    }
}
