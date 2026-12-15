package com.bydmate.app.voice

import android.content.SharedPreferences
import android.media.AudioManager
import com.bydmate.app.split.fakeSplitSharedPrefs
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * U4: [AssistantMediaCoordinator] stays seated through the inter-message TTS pause.
 * Adversary angle: the 300 ms rendered silence keeps speaking true (no dip), so PAUSE never
 * resumes and DUCK never restores mid-reply; the 400 ms media grace is untouched.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AssistantMediaCoordinatorMessagePauseTest {

    private class FakePauser(val events: MutableList<String>) : MediaPauseController {
        override fun pause(): Boolean { events += "pause"; return true }
        override fun resume() { events += "resume" }
    }

    private fun TestScope.rig(
        listen: MediaAction = MediaAction.DUCK,
        speak: MediaAction = MediaAction.PAUSE,
    ): Triple<AssistantMediaCoordinator, MutableStateFlow<Boolean>, MutableList<String>> {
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
        val speaking = MutableStateFlow(false)
        val duck = mockk<AutoVoiceDuck>().also {
            every { it.mayApply() } returns false
            every { it.isActive() } returns false
        }
        val prefs: SharedPreferences = fakeSplitSharedPrefs(mutableMapOf())
        val coordinator = AssistantMediaCoordinator(
            listenAction = { listen },
            speakAction = { speak },
            audioCapture = AudioCapture(audioManager, fakeSplitSharedPrefs(mutableMapOf())),
            autoVoiceDuck = duck,
            pauser = FakePauser(events),
            speaking = speaking,
            prefs = prefs,
            scope = backgroundScope,
            speakReleaseGraceMs = 400L,
        )
        return Triple(coordinator, speaking, events)
    }

    @Test fun `speaking held true through the inter-message pause never resumes`() = runTest {
        val (coordinator, speaking, events) = rig()
        coordinator.enterSession()
        speaking.value = true
        runCurrent()
        assertEquals(listOf("pause"), events.filter { it == "pause" || it == "resume" })
        // The 300 ms rendered silence keeps speaking true (still true from above:
        // setting it again would be a StateFlow no-op): no dip, no resume, no re-pause.
        runCurrent()
        testScheduler.advanceTimeBy(300)
        runCurrent()
        assertEquals(listOf("pause"), events.filter { it == "pause" || it == "resume" })
        speaking.value = false
        runCurrent()
        testScheduler.advanceTimeBy(500)
        runCurrent()
        assertEquals(listOf("pause", "resume"), events.filter { it == "pause" || it == "resume" })
    }

    @Test fun `duck hold survives the pause without restore-then-reduck`() = runTest {
        // speak=MUTE (not DUCK): with DUCK/DUCK the speaking hold already sits at the
        // listen level, so volume would legitimately never move. MUTE makes the hold
        // observable: set:1 (listen) -> set:0 (speak) -> set:1 (release) -> set:20 (exit).
        val (coordinator, speaking, events) = rig(listen = MediaAction.DUCK, speak = MediaAction.MUTE)
        coordinator.enterSession()
        assertEquals(listOf("set:1"), events.filter { it.startsWith("set:") })
        speaking.value = true
        runCurrent()
        assertEquals(listOf("set:1", "set:0"), events.filter { it.startsWith("set:") })
        // Held through the inter-message pause: no restore to the listen hold, no re-duck.
        testScheduler.advanceTimeBy(300)
        runCurrent()
        assertEquals(listOf("set:1", "set:0"), events.filter { it.startsWith("set:") })
        speaking.value = false
        runCurrent()
        testScheduler.advanceTimeBy(500)
        runCurrent()
        // Released once, back to the listen hold — never restored-then-reducked mid-reply.
        assertEquals(listOf("set:1", "set:0", "set:1"), events.filter { it.startsWith("set:") })
        coordinator.leaveSession()
        assertEquals(listOf("set:1", "set:0", "set:1", "set:20"), events.filter { it.startsWith("set:") })
    }
}
