package com.bydmate.app.voice

import android.content.SharedPreferences
import android.media.AudioManager
import com.bydmate.app.split.fakeSplitSharedPrefs
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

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

    private class FakePauser(
        val events: MutableList<String>,
        var pauseResult: Boolean = true,
    ) : MediaPauseController {
        override fun pause(): Boolean {
            events += "pause"
            return pauseResult
        }

        override fun resume() {
            events += "resume"
        }
    }

    private class Rig(
        val events: MutableList<String>,
        val pauser: FakePauser,
        val speaking: MutableStateFlow<Boolean>,
        val coordinator: AssistantMediaCoordinator,
        var listenAction: MediaAction,
        var speakAction: MediaAction,
    ) {
        /** Latest seated stream level, or the user's 20 when nothing was ever set. */
        fun currentVol(): Int = events.lastOrNull { it.startsWith("set:") }
            ?.substringAfter("set:")?.toInt() ?: 20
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
    ): Rig {
        val events = mutableListOf<String>()
        var vol = 20
        val audioManager = mockk<AudioManager>().also { am ->
            every { am.isMusicActive } returns true
            every { am.getStreamVolume(AudioManager.STREAM_MUSIC) } answers { vol }
            every { am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) } returns 39
            every { am.setStreamVolume(AudioManager.STREAM_MUSIC, any(), 0) } answers {
                val level: Int = secondArg()
                events += "set:$level"
                vol = level
            }
        }
        val pauser = FakePauser(events, pauseResult)
        val speaking = MutableStateFlow(false)
        val duck = mockk<AutoVoiceDuck>().also {
            every { it.mayApply() } returns mayApply
            every { it.isActive() } returns firmwareActive
        }
        lateinit var rig: Rig
        val coordinator = AssistantMediaCoordinator(
            listenAction = { rig.listenAction },
            speakAction = { rig.speakAction },
            audioCapture = AudioCapture(audioManager, fakeSplitSharedPrefs(mutableMapOf())),
            autoVoiceDuck = duck,
            pauser = pauser,
            speaking = speaking,
            prefs = prefs ?: fakeSplitSharedPrefs(mutableMapOf()),
            scope = backgroundScope,
            speakReleaseGraceMs = graceMs,
        )
        rig = Rig(events, pauser, speaking, coordinator, listen, speak)
        return rig
    }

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

    @Test fun `pause failure degrades to duck without touching the transport again`() = runTest {
        val rig = rig(listen = MediaAction.DUCK, speak = MediaAction.PAUSE, pauseResult = false)

        rig.coordinator.enterSession()
        rig.speaking.value = true
        runCurrent()
        assertEquals(1, rig.currentVol()) // honest duck fallback
        rig.speaking.value = false
        runCurrent()
        rig.coordinator.leaveSession()

        assertEquals(listOf("set:1", "pause", "set:20"), rig.events)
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
