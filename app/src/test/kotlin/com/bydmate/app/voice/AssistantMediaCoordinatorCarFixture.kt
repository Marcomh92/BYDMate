package com.bydmate.app.voice

import android.media.AudioManager
import com.bydmate.app.data.vehicle.AutoVoiceReply
import com.bydmate.app.helper.HelperBinderProtocol
import com.bydmate.app.split.fakeSplitSharedPrefs
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent

/**
 * The head unit, media player and call state behind the coordinator tests, with a real
 * [AudioCapture], coordinator and call tracker on virtual time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
open class AssistantMediaCoordinatorCarFixture {

    protected class Car(var volume: Int, val max: Int = 39) {
        val events = mutableListOf<String>()
        var isActive = true
        /** False: the player reports itself active for a while after the pause. */
        var isSilentOnPause = false
        /** False: no media session can be paused. */
        var canPause = true
        /** False: what plays ignores the transient focus. */
        var isSilencedByFocus = true
        val audioManager: AudioManager = mockk<AudioManager>().also { am ->
            every {
                am.requestAudioFocus(
                    any<AudioManager.OnAudioFocusChangeListener>(),
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
                )
            } answers {
                events += "focus"
                if (isSilencedByFocus) isActive = false
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
            every { am.abandonAudioFocus(any<AudioManager.OnAudioFocusChangeListener>()) } answers {
                events += "abandon@$volume"
                if (isSilencedByFocus) isActive = true
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
            every { am.isMusicActive } answers { isActive }
            every { am.getStreamVolume(AudioManager.STREAM_MUSIC) } answers { volume }
            every { am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) } returns max
            every { am.setStreamVolume(AudioManager.STREAM_MUSIC, any(), 0) } answers {
                volume = secondArg()
                events += "set:$volume"
            }
        }
        val pauser = object : MediaPauseController {
            override fun pause(): Boolean {
                events += "pause"
                if (!canPause) return false
                if (isSilentOnPause) isActive = false
                return true
            }

            override fun resume() {
                events += "resume"
                isActive = true
            }
        }
    }

    protected class Rig(
        val car: Car,
        val capture: AudioCapture,
        val duck: AutoVoiceDuck,
        val speaking: MutableStateFlow<Boolean>,
    ) {
        var listen = MediaAction.PAUSE
        var speak = MediaAction.PAUSE
        lateinit var coordinator: AssistantMediaCoordinator
        var ttsStream: Int? = null
        var isFollowingMedia = true
        var isRinging = false
        var isInCall = false
        /** Moves only the call clock, so the call state can change between two polls. */
        var clockSkewMs = 0L
        /** Above 0: the after-call time runs out right after that many call clock readings. */
        var readsUntilTimeJump = 0
        var backing = mutableMapOf<String, Any?>()

        /** The session start in VoiceController's order. */
        suspend fun startSession(): AutoVoiceDuck.Lease {
            val asksFirmware = duck.mayApply()
            coordinator.enterSession()
            if (!asksFirmware) capture.duckMusic()
            val lease = duck.activate(capture::duckMusic) { saved ->
                capture.restoreMusic(saved)
                coordinator.onSessionLeaseRestore()
            }
            coordinator.onLeaseSettled()
            return lease
        }

        fun endSession(lease: AutoVoiceDuck.Lease) {
            duck.deactivate(lease)
            coordinator.leaveSession()
        }
    }

    protected fun TestScope.rig(
        car: Car,
        duck: AutoVoiceDuck = AutoVoiceDuck.OFF,
        ttsStream: Int? = null,
        followsMedia: Boolean = true,
        saved: AssistantOutputMethod? = null,
    ): Rig {
        lateinit var rig: Rig
        val tracker = CarCallTracker(
            isRingingOrActive = { rig.isRinging || rig.isInCall },
            isActive = { rig.isInCall },
            elapsedClock = {
                val now = testScheduler.currentTime + rig.clockSkewMs
                if (rig.readsUntilTimeJump > 0 && --rig.readsUntilTimeJump == 0) rig.clockSkewMs += 2_000
                now
            },
        )
        val backing = mutableMapOf<String, Any?>()
        val capture = AudioCapture(car.audioManager, fakeSplitSharedPrefs(backing), carCall = tracker)
        rig = Rig(car, capture, duck, MutableStateFlow(false))
        rig.backing = backing
        rig.ttsStream = ttsStream
        rig.isFollowingMedia = followsMedia
        backgroundScope.launch { capture.watchCarCall() }
        rig.coordinator = AssistantMediaCoordinator(
            listenAction = { rig.listen },
            speakAction = { rig.speak },
            audioCapture = capture,
            autoVoiceDuck = duck,
            pauser = car.pauser,
            speaking = rig.speaking,
            scope = backgroundScope,
            speakReleaseGraceMs = 0L,
            ttsStreamType = { rig.ttsStream },
            speechFollowsMediaVolume = {
                rig.isFollowingMedia && !VoiceAudioPrefs.hasOwnVolume(saved, duck.isActive())
            },
        )
        return rig
    }

    protected fun TestScope.duck(onOn: suspend () -> AutoVoiceReply?) = AutoVoiceDuck(
        setActive = { on -> if (on) onOn() else applied },
        prefs = fakeSplitSharedPrefs(mutableMapOf()),
        scope = duckScope(),
        offRetryDelaysMs = emptyList(),
    )

    protected val applied = AutoVoiceReply(HelperBinderProtocol.AUTO_VOICE_APPLIED, "ok")

    protected val ownVolumeMethod =
        AssistantOutputMethod.forRoute(AssistantOutputRoute.VOICE).first { !it.usesVoiceMode }

    protected fun TestScope.silence(car: Car) {
        car.isActive = false
        advanceTimeBy(150)
        runCurrent()
    }

    // A pause that fails is asked again at every reconcile.
    protected fun Car.eventsWithoutPauses() = events.filter { it != "pause" }

    /** The saved method is set aside or usable again while the paused hold is open. */
    protected fun Rig.speechFollows(isFollowing: Boolean) {
        isFollowingMedia = isFollowing
        coordinator.onPrefsChanged()
    }
}
