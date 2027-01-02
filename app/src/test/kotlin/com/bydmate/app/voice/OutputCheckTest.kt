package com.bydmate.app.voice

import android.content.Context
import android.media.AudioManager
import com.bydmate.app.assistant.signals.CallActivityProbe
import com.bydmate.app.data.vehicle.AutoVoiceReply
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.helper.HelperBinderProtocol
import com.bydmate.app.split.fakeSplitSharedPrefs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The in-car output check: media at zero while a method sounds, and always given back. */
@OptIn(ExperimentalCoroutinesApi::class)
class OutputCheckTest {

    private var volume = 14
    private var hasStream6 = true
    /** The daemon's answer to the on and off calls; null is no answer. */
    private var onReply: Int? = HelperBinderProtocol.AUTO_VOICE_APPLIED
    private var offReply: Int? = HelperBinderProtocol.AUTO_VOICE_APPLIED
    private var hasVoice = true
    private var opensTrack = true
    private val beeper = mockk<MethodBeeper> { coEvery { playThrough(any()) } returns true }
    private val audioManager = mockk<AudioManager>().also { am ->
        every { am.mode } returns AudioManager.MODE_NORMAL
        every { am.isMusicActive } returns false
        every { am.getStreamVolume(any()) } answers { if (firstArg<Int>() == 3) volume else 1 }
        every { am.getStreamMaxVolume(any()) } answers { if (firstArg<Int>() == 6 && !hasStream6) 0 else 39 }
        every { am.setStreamVolume(AudioManager.STREAM_MUSIC, any(), 0) } answers { volume = secondArg() }
    }
    private val backing = mutableMapOf<String, Any?>()
    private val prefs = fakeSplitSharedPrefs(backing)
    private var callClockMs = 0L
    private val capture = AudioCapture(audioManager, prefs, carCall = CarCallTracker(elapsedClock = { callClockMs }))
    private val target = OutputCheckTarget()
    private val daemon = mutableListOf<Boolean>()

    /** Media volume seen while each method sounded. */
    private val heard = mutableListOf<Pair<AssistantOutputMethod?, Int>>()
    private var onPlay: suspend () -> Unit = {}
    private var stops = 0

    private val engine = object : TtsEngine {
        override val speaking = MutableStateFlow(false)
        override fun isReady() = true
        override fun speak(text: String) = true
        override fun stop() {
            stops++
        }

        override fun startQueue() = if (!hasVoice) {
            null
        } else {
            object : TtsEngine.SpeechQueue {
                override fun enqueue(text: String) = true
                override fun finish() = Unit
                override suspend fun awaitPlayed() {
                    if (opensTrack) target.openedTrack = OpenedTrack(target.method!!.candidate, null, null)
                    heard += target.method to volume
                    onPlay()
                }
            }
        }
    }

    @After fun resetProbe() {
        CallActivityProbe.active = { false }
    }

    private fun TestScope.check(): OutputCheck {
        val context = mockk<Context> {
            every { getSharedPreferences(any(), any()) } returns prefs
            every { getSystemService(Context.AUDIO_SERVICE) } returns audioManager
        }
        val duck = AutoVoiceDuck(
            setActive = { on ->
                daemon += on
                (if (on) onReply else offReply)?.let { AutoVoiceReply(it, "reply") }
            },
            prefs = prefs,
            scope = duckScope(),
            offRetryDelaysMs = emptyList(),
            // The saved method does without the voice mode; the check tries it all the same.
            allowed = { false },
        )
        val helper = mockk<HelperClient> { coEvery { readAudioDiag() } returns null }
        return OutputCheck(context, { engine }, target, capture, duck, helper, beeper)
    }

    private fun assertGivenBack() {
        assertEquals("media volume", 14, volume)
        assertFalse(capture.isDuckActive())
        assertEquals(null, capture.pendingRestoreVolume())
        assertFalse(backing.containsKey(AudioCapture.KEY_PAUSED_MEDIA_HOLD))
        assertEquals(null, target.method)
    }

    @Test fun `every method sounds with media at zero and both volume and voice mode come back`() = runTest {
        val check = check()

        assertTrue(check.run(AssistantOutputRoute.VOICE) {})
        advanceUntilIdle()

        assertEquals(AssistantOutputMethod.forRoute(AssistantOutputRoute.VOICE).map { it to 0 }, heard)
        assertEquals("one on/off pair for the voice mode method", listOf(true, false), daemon)
        assertTrue("voice mode plays last", heard.last().first!!.usesVoiceMode)
        coVerify(exactly = heard.size) { beeper.playThrough(any()) }
        assertGivenBack()
        assertTrue(OutputCheck.lastReport(prefs)!!.startsWith("output check: route=voice"))
    }

    @Test fun `stream 6 is only offered where it exists`() = runTest {
        val check = check()
        hasStream6 = false

        check.run(AssistantOutputRoute.VOICE) {}

        assertFalse(heard.any { it.first == AssistantOutputMethod.STREAM_6 })
        assertGivenBack()
    }

    private val silentVoiceRoute = AssistantOutputMethod.forRoute(AssistantOutputRoute.VOICE)
        .filterNot { it.usesVoiceMode }

    // A marker without auto_voice_maybe_on: whether its on call ever got through is unknown.
    @Test fun `a left-over marker whose on call is ruled out lets the other methods play`() {
        for (on in listOf(HelperBinderProtocol.AUTO_VOICE_FAILED, HelperBinderProtocol.AUTO_VOICE_UNSUPPORTED)) {
            runTest {
                backing.clear()
                heard.clear()
                backing[AutoVoiceDuck.KEY_MARKER] = true
                onReply = on
                offReply = HelperBinderProtocol.AUTO_VOICE_FAILED
                val check = check()

                assertTrue("on=$on", check.run(AssistantOutputRoute.VOICE) {})

                assertEquals("on=$on", silentVoiceRoute, heard.map { it.first })
                assertEquals("on=$on", VoiceModeProblem.NOT_SWITCHED_ON, check.voiceModeProblem)
                assertGivenBack()
            }
        }
    }

    @Test fun `a left-over marker that may still mean voice mode keeps every method silent`() {
        for (on in listOf(null, HelperBinderProtocol.AUTO_VOICE_APPLIED)) {
            runTest {
                backing.clear()
                backing[AutoVoiceDuck.KEY_MARKER] = true
                onReply = on
                offReply = on?.let { HelperBinderProtocol.AUTO_VOICE_FAILED }
                val check = check()

                assertFalse("on=$on", check.run(AssistantOutputRoute.VOICE) {})

                assertTrue("on=$on", heard.isEmpty())
                assertEquals("on=$on", VoiceModeProblem.STILL_ON, check.voiceModeProblem)
                assertTrue("the marker stays for the next try", backing[AutoVoiceDuck.KEY_MARKER] == true)
                assertGivenBack()
            }
        }
    }

    @Test fun `a left-over marker that switches off needs no on call before the first method`() = runTest {
        backing[AutoVoiceDuck.KEY_MARKER] = true
        val check = check()
        var callsAtFirstMethod: List<Boolean>? = null
        onPlay = { if (callsAtFirstMethod == null) callsAtFirstMethod = daemon.toList() }

        check.run(AssistantOutputRoute.VOICE) {}

        assertEquals(listOf(false), callsAtFirstMethod)
    }

    @Test fun `a left-over marker during a call gets no on call`() = runTest {
        backing[AutoVoiceDuck.KEY_MARKER] = true
        offReply = HelperBinderProtocol.AUTO_VOICE_FAILED
        CallActivityProbe.active = { true }
        val check = check()

        assertFalse(check.run(AssistantOutputRoute.VOICE) {})

        assertFalse("daemon calls: $daemon", true in daemon)
        assertTrue(heard.isEmpty())
    }

    @Test fun `a voice mode method that was not played is not offered when off stays unconfirmed`() = runTest {
        onReply = null
        offReply = HelperBinderProtocol.AUTO_VOICE_FAILED
        val check = check()

        check.run(AssistantOutputRoute.VOICE) {}

        assertEquals(VoiceModeProblem.STILL_ON, check.voiceModeProblem)
        assertEquals(silentVoiceRoute, check.playedMethods)
    }

    @Test fun `only methods that made a sound are offered, and only those of the last run`() = runTest {
        val check = check()
        val heardBeep = AssistantOutputMethod.NOTIFICATION_USAGE
        coEvery { beeper.playThrough(any()) } answers { firstArg<AssistantOutputMethod>() == heardBeep }

        hasVoice = false
        check.run(AssistantOutputRoute.NOTIFICATION) {}
        assertEquals("beep only", listOf(heardBeep), check.playedMethods)

        hasVoice = true
        check.run(AssistantOutputRoute.NOTIFICATION) {}
        val all = AssistantOutputMethod.forRoute(AssistantOutputRoute.NOTIFICATION)
        assertEquals("speech alone", all, check.playedMethods)

        opensTrack = false
        check.run(AssistantOutputRoute.NOTIFICATION) {}
        assertEquals("no track and never audible", listOf(heardBeep), check.playedMethods)

        CallActivityProbe.active = { true }
        check.run(AssistantOutputRoute.NOTIFICATION) {}
        assertTrue(check.playedMethods.isEmpty())
    }
    @Test fun `within 2 s after a call nothing is played and the report names the call`() = runTest {
        val check = check()
        CallActivityProbe.active = { true }
        capture.carCall.phase()
        CallActivityProbe.active = { false }
        capture.carCall.phase() // the end of the call is seen
        callClockMs += 1_999

        assertFalse(check.run(AssistantOutputRoute.VOICE) {})

        assertTrue(heard.isEmpty())
        assertEquals(14, volume)
        assertTrue(OutputCheck.lastReport(prefs)!!.contains("stopped: call"))
        callClockMs += 1
        assertFalse(check.isCallActive())
    }

    @Test fun `an off call that fails after the voice mode method is reported`() = runTest {
        offReply = HelperBinderProtocol.AUTO_VOICE_FAILED
        val check = check()

        check.run(AssistantOutputRoute.VOICE) {}

        assertEquals(VoiceModeProblem.STILL_ON, check.voiceModeProblem)
        assertGivenBack()
    }

    @Test fun `the voice mode method is not played when the mode does not switch on`() = runTest {
        onReply = HelperBinderProtocol.AUTO_VOICE_FAILED
        val check = check()

        check.run(AssistantOutputRoute.VOICE) {}

        assertFalse(heard.any { it.first!!.usesVoiceMode })
        assertEquals(VoiceModeProblem.NOT_SWITCHED_ON, check.voiceModeProblem)
        assertGivenBack()
    }

    @Test fun `a method that throws gives the media volume back`() = runTest {
        val check = check()
        onPlay = { error("track died") }

        val result = runCatching { check.run(AssistantOutputRoute.NOTIFICATION) {} }

        assertEquals("track died", result.exceptionOrNull()?.message)
        assertGivenBack()
    }

    @Test fun `cancel gives volume and voice mode back at once`() = runTest {
        val check = check()
        onPlay = { if (target.method!!.usesVoiceMode) CompletableDeferred<Unit>().await() }
        val run = async { check.run(AssistantOutputRoute.VOICE) {} }
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(0, volume)

        val stopsBefore = stops
        check.abort()
        assertGivenBack()
        assertEquals(stopsBefore + 1, stops)
        run.cancel()
        advanceUntilIdle()

        assertEquals(listOf(true, false), daemon)
        assertGivenBack()
    }

    @Test fun `cancel during the first method never asks for the voice mode`() = runTest {
        val check = check()
        onPlay = { CompletableDeferred<Unit>().await() }
        val run = async { check.run(AssistantOutputRoute.VOICE) {} }
        runCurrent()

        check.abort()
        run.cancel()
        advanceUntilIdle()

        assertTrue("daemon calls: $daemon", daemon.isEmpty())
        assertGivenBack()
    }

    @Test fun `a process death during the check restores the media volume at the next start`() = runTest {
        val check = check()
        onPlay = { CompletableDeferred<Unit>().await() }
        val run = async { check.run(AssistantOutputRoute.NOTIFICATION) {} }
        runCurrent()

        AudioCapture(audioManager, prefs).restoreStuckDuck()

        assertEquals(14, volume)
        run.cancel()
    }

    @Test fun `a knob turn mutes again for the next method and the original still comes back`() = runTest {
        val check = check()
        onPlay = { volume = 25 }

        check.run(AssistantOutputRoute.NOTIFICATION) {}

        assertEquals(listOf(0, 0), heard.map { it.second })
        assertGivenBack()
    }

    @Test fun `refuses during a call without touching anything`() = runTest {
        val check = check()
        CallActivityProbe.active = { true }

        assertFalse(check.run(AssistantOutputRoute.VOICE) {})

        assertTrue(heard.isEmpty())
        assertTrue(daemon.isEmpty())
        assertGivenBack()
    }

    @Test fun `a call that starts stops before the next method`() = runTest {
        val check = check()
        onPlay = { CallActivityProbe.active = { true } }

        assertFalse(check.run(AssistantOutputRoute.NOTIFICATION) {})

        assertEquals(1, heard.size)
        assertGivenBack()
    }

    @Test fun `a call that cuts the last method short is reported as cut short`() = runTest {
        val check = check()
        onPlay = { if (heard.size == 2) CallActivityProbe.active = { true } }

        val isComplete = check.run(AssistantOutputRoute.NOTIFICATION) {}

        assertGivenBack()
        assertFalse(isComplete)
    }
}
