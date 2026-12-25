package com.bydmate.app.ui.debug

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * W-25 probe verdicts over simulated signals: every check that turns samples into a
 * verdict must be able to pass, fail, and say it couldn't measure — and couldn't-measure
 * must win whenever the measurement itself was impossible (no call confirmed, no second
 * ring, unreadable configurations, no bonded phone), so a bench run never reads as a
 * device failure. Check 12's truth table pins the production separation criteria (own
 * playback by own UID, navigation guidance by active guidance usage from another UID);
 * check 3 pins the same observation from the other side.
 *
 * Tier T2: one test per distinct verdict branch, trackers fed hand-built sample sequences.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class HeadUnitSpikeProbesTest {

    // --- Shared simulated samples -----------------------------------------------------------

    private fun callState(
        portActive: Boolean = false,
        portRinging: Boolean = false,
        linkState: String = "idle",
        audioMode: Int = AudioManager.MODE_NORMAL,
        telecomInCall: Boolean? = null,
    ): SpikeCallState = SpikeCallState(
        portActive = portActive,
        portRinging = portRinging,
        linkState = linkState,
        audioMode = audioMode,
        telecomInCall = telecomInCall,
    )

    private fun config(
        clientUid: Int,
        isOwnUid: Boolean,
        usage: Int,
        isActive: Boolean = true,
        audioSessionId: Int = 7,
    ): SpikePlaybackConfig = SpikePlaybackConfig(
        clientUid = clientUid,
        isOwnUid = isOwnUid,
        playerType = 1,
        usage = usage,
        usageName = "USAGE_$usage",
        contentType = AudioAttributes.CONTENT_TYPE_MUSIC,
        audioSessionId = audioSessionId,
        isActive = isActive,
    )

    // --- Situation label (feeds checks 1, 4, 13, 16, 18 records) ----------------------------

    @Test
    fun `condition label separates idle ringing call and ringing-plus-call from every source`() {
        assertEquals("idle", SpikeCallState.conditionOf(false, false, AudioManager.MODE_NORMAL, null))
        assertEquals("ringing", SpikeCallState.conditionOf(false, true, AudioManager.MODE_NORMAL, null))
        assertEquals("ringing", SpikeCallState.conditionOf(false, false, AudioManager.MODE_RINGTONE, null))
        assertEquals("call", SpikeCallState.conditionOf(true, false, AudioManager.MODE_NORMAL, null))
        assertEquals("call", SpikeCallState.conditionOf(false, false, AudioManager.MODE_IN_CALL, null))
        assertEquals("call", SpikeCallState.conditionOf(false, false, AudioManager.MODE_IN_COMMUNICATION, null))
        assertEquals("call", SpikeCallState.conditionOf(false, false, AudioManager.MODE_NORMAL, telecomInCall = true))
        assertEquals(
            "ringing+call",
            SpikeCallState.conditionOf(false, true, AudioManager.MODE_IN_CALL, telecomInCall = true),
        )
        // A known-false telecom reading must not invent activity.
        assertEquals("idle", SpikeCallState.conditionOf(false, false, AudioManager.MODE_NORMAL, telecomInCall = false))
    }

    // --- Check 13: call detection tracker -----------------------------------------------------

    @Test
    fun `check 13 passes when any source saw the call and reports each transition once`() {
        val tracker = SpikeCallDetectionTracker()
        tracker.start(0L, callState())

        val ringing = tracker.sample(100L, callState(linkState = "ringing"))
        assertTrue("the ringing transition is reported: $ringing", ringing!!.contains("telecom="))
        assertNull("an unchanged sample reports no transition", tracker.sample(200L, callState(linkState = "ringing")))
        tracker.sample(300L, callState(linkState = "offhook", audioMode = AudioManager.MODE_IN_CALL))

        val report = tracker.summary(withCall = true, elapsedMs = 300L)
        assertEquals(SpikeVerdict.PASS, report.verdict)
        assertTrue(report.value, report.value.contains("sawLinkRinging=true"))
        assertTrue(report.value, report.value.contains("sawLinkOffhook=true"))
        assertTrue(report.value, report.value.contains("sawAudioCall=true"))
    }

    @Test
    fun `check 13 fails when the driver confirms a call no source detected`() {
        val tracker = SpikeCallDetectionTracker()
        tracker.start(0L, callState())
        tracker.sample(500L, callState())

        val report = tracker.summary(withCall = true, elapsedMs = 500L)
        assertEquals(SpikeVerdict.FAIL, report.verdict)
        assertTrue(report.reason, report.reason.contains("no source detected"))
    }

    @Test
    fun `check 13 cannot measure when no call is confirmed even if a source fired`() {
        val tracker = SpikeCallDetectionTracker()
        tracker.start(0L, callState())
        tracker.sample(100L, callState(portRinging = true))

        val report = tracker.summary(withCall = false, elapsedMs = 100L)
        assertEquals(SpikeVerdict.CANNOT_MEASURE, report.verdict)
    }

    // --- Check 15: announce-then-listen tracker ------------------------------------------------

    private fun ringingSample(
        tracker: SpikeRingingTracker,
        elapsedMs: Long,
        speaking: Boolean = false,
        windowOpen: Boolean = false,
    ) {
        tracker.sample(
            elapsedMs = elapsedMs,
            call = callState(portRinging = true),
            speaking = speaking,
            windowOpen = windowOpen,
            sessionOpen = false,
            listening = false,
            overlayShowing = false,
        )
    }

    private fun announceThenListenSequence(listenAtMs: Long): SpikeRingingTracker {
        val tracker = SpikeRingingTracker()
        ringingSample(tracker, 1_000L)
        ringingSample(tracker, 1_100L, speaking = true)
        if (listenAtMs in 1_100L until 2_000L) {
            ringingSample(tracker, listenAtMs, speaking = true, windowOpen = true)
        }
        ringingSample(tracker, 2_000L)
        if (listenAtMs >= 2_000L) {
            ringingSample(tracker, listenAtMs, windowOpen = true)
        }
        return tracker
    }

    @Test
    fun `check 15 passes when listening opens after the announcement finished`() {
        val report = announceThenListenSequence(listenAtMs = 2_100L).summary(canControl = true, voiceAnswerEnabled = true)
        assertEquals(SpikeVerdict.PASS, report.verdict)
        assertTrue(report.value, report.value.contains("ttsStart=100ms"))
        assertTrue(report.value, report.value.contains("listenStart=1100ms"))
    }

    @Test
    fun `check 15 tolerates listening opening within the order tolerance before speech ends`() {
        val report = announceThenListenSequence(listenAtMs = 1_900L).summary(canControl = true, voiceAnswerEnabled = true)
        assertEquals("listen at 900ms vs speech end 1000ms is inside the 150ms tolerance", SpikeVerdict.PASS, report.verdict)
    }

    @Test
    fun `check 15 fails when listening opens well before the announcement finished`() {
        val report = announceThenListenSequence(listenAtMs = 1_500L).summary(canControl = true, voiceAnswerEnabled = true)
        assertEquals(SpikeVerdict.FAIL, report.verdict)
        assertTrue(report.reason, report.reason.contains("before the announcement finished"))
    }

    @Test
    fun `check 15 fails when ringing is seen but nothing speaks or nothing listens`() {
        val silent = SpikeRingingTracker()
        ringingSample(silent, 1_000L)
        ringingSample(silent, 2_000L)
        assertEquals(
            SpikeVerdict.FAIL,
            silent.summary(canControl = true, voiceAnswerEnabled = true).verdict,
        )

        val noListen = SpikeRingingTracker()
        ringingSample(noListen, 1_000L)
        ringingSample(noListen, 1_100L, speaking = true)
        ringingSample(noListen, 2_000L)
        val report = noListen.summary(canControl = true, voiceAnswerEnabled = true)
        assertEquals(SpikeVerdict.FAIL, report.verdict)
        assertTrue(report.reason, report.reason.contains("no listening window"))
    }

    @Test
    fun `check 15 cannot measure without ringing control voice answer or a finished announcement`() {
        val noRing = SpikeRingingTracker()
        noRing.sample(0L, callState(), speaking = true, windowOpen = true, sessionOpen = false, listening = false, overlayShowing = false)
        assertEquals(SpikeVerdict.CANNOT_MEASURE, noRing.summary(true, true).verdict)

        val full = announceThenListenSequence(listenAtMs = 2_100L)
        assertEquals(SpikeVerdict.CANNOT_MEASURE, full.summary(canControl = false, voiceAnswerEnabled = true).verdict)
        assertEquals(SpikeVerdict.CANNOT_MEASURE, full.summary(canControl = true, voiceAnswerEnabled = false).verdict)

        val stillSpeaking = SpikeRingingTracker()
        ringingSample(stillSpeaking, 1_000L)
        ringingSample(stillSpeaking, 1_100L, speaking = true)
        val report = stillSpeaking.summary(canControl = true, voiceAnswerEnabled = true)
        assertEquals(SpikeVerdict.CANNOT_MEASURE, report.verdict)
        assertTrue(report.reason, report.reason.contains("still speaking"))
    }

    // --- Check 17: call waiting tracker ----------------------------------------------------------

    @Test
    fun `check 17 passes when call waiting stays silent and the active call stays active`() {
        val tracker = SpikeCallWaitingTracker()
        tracker.start(0L, callState(portActive = true))
        val transition = tracker.sample(
            1_000L, callState(portActive = true, portRinging = true),
            speaking = false, windowOpen = false, sessionOpen = false, listening = false, overlay = false,
        )
        assertTrue("the waiting transition is reported: $transition", transition!!.contains("ringing=true"))

        val report = tracker.summary()
        assertEquals(SpikeVerdict.PASS, report.verdict)
        assertTrue(report.value, report.value.contains("speechDuringWait=false"))
    }

    @Test
    fun `check 17 fails when the assistant speaks or opens listening during call waiting`() {
        val tracker = SpikeCallWaitingTracker()
        tracker.start(0L, callState(portActive = true))
        tracker.sample(
            1_000L, callState(portActive = true, portRinging = true),
            speaking = true, windowOpen = false, sessionOpen = false, listening = false, overlay = false,
        )
        val report = tracker.summary()
        assertEquals(SpikeVerdict.FAIL, report.verdict)
        assertTrue(report.reason, report.reason.contains("spoke or opened listening"))
    }

    @Test
    fun `check 17 fails when the active call stops being reported while the second call rings`() {
        val tracker = SpikeCallWaitingTracker()
        tracker.start(0L, callState(portActive = true, linkState = "offhook"))
        // Active only via the link push now, and ringing: waiting without the port report.
        tracker.sample(
            1_000L, callState(portActive = false, portRinging = true, linkState = "offhook"),
            speaking = false, windowOpen = false, sessionOpen = false, listening = false, overlay = false,
        )
        val report = tracker.summary()
        assertEquals(SpikeVerdict.FAIL, report.verdict)
        assertTrue(report.reason, report.reason.contains("stopped being reported"))
    }

    @Test
    fun `check 17 cannot measure without an active call first or without a second ring`() {
        val neverActive = SpikeCallWaitingTracker()
        neverActive.start(0L, callState())
        neverActive.sample(
            1_000L, callState(portRinging = true),
            speaking = false, windowOpen = false, sessionOpen = false, listening = false, overlay = false,
        )
        assertEquals(SpikeVerdict.CANNOT_MEASURE, neverActive.summary().verdict)

        val noSecondRing = SpikeCallWaitingTracker()
        noSecondRing.start(0L, callState(portActive = true))
        noSecondRing.sample(
            1_000L, callState(portActive = true),
            speaking = false, windowOpen = false, sessionOpen = false, listening = false, overlay = false,
        )
        val report = noSecondRing.summary()
        assertEquals(SpikeVerdict.CANNOT_MEASURE, report.verdict)
        assertTrue(report.reason, report.reason.contains("no second call"))
    }

    // --- Check 14: Bluetooth profiles --------------------------------------------------------------

    private fun bluetoothProbe(): HeadUnitSpikeBluetoothProbe =
        HeadUnitSpikeBluetoothProbe(mockk<Context>(relaxed = true))

    @Test
    fun `check 14 profile verdict separates no-adapter off unbonded connected and unconnected`() {
        val probe = bluetoothProbe()
        assertEquals(
            SpikeVerdict.CANNOT_MEASURE,
            probe.evaluateProfiles(SpikeBluetoothSnapshot(adapterAvailable = false)).verdict,
        )
        assertEquals(
            SpikeVerdict.CANNOT_MEASURE,
            probe.evaluateProfiles(SpikeBluetoothSnapshot(adapterAvailable = true, enabled = false, bondedCount = 1)).verdict,
        )
        assertEquals(
            SpikeVerdict.CANNOT_MEASURE,
            probe.evaluateProfiles(SpikeBluetoothSnapshot(adapterAvailable = true, enabled = true, bondedCount = 0)).verdict,
        )
        assertEquals(
            SpikeVerdict.FAIL,
            probe.evaluateProfiles(
                SpikeBluetoothSnapshot(adapterAvailable = true, enabled = true, bondedCount = 2),
            ).verdict,
        )
        // Connected on the car-side profile 16 counts, and surfaces in the car hint.
        val connected = probe.evaluateProfiles(
            SpikeBluetoothSnapshot(
                adapterAvailable = true, enabled = true, bondedCount = 1,
                headsetClient = PROFILE_STATE_CONNECTED,
            ),
        )
        assertEquals(SpikeVerdict.PASS, connected.verdict)
        assertTrue(connected.value, connected.value.contains("connectedHintCarSide=true"))
    }

    @Test
    fun `check 14 event watch cannot measure with no events and passes with at least one`() {
        val probe = bluetoothProbe()
        assertEquals(SpikeVerdict.CANNOT_MEASURE, probe.evaluateEvents(emptyList()).verdict)
        val report = probe.evaluateEvents(listOf("12ms acl-connected transport=BREDR(1) deviceType=DUAL(3) acl"))
        assertEquals(SpikeVerdict.PASS, report.verdict)
        assertTrue(report.value.contains("events=1"))
    }

    // --- Check 3: guidance sample evaluation ---------------------------------------------------------

    private fun audioProbe(): HeadUnitSpikeAudioProbe =
        HeadUnitSpikeAudioProbe(mockk(relaxed = true), ownUid = 1000)

    @Test
    fun `check 3 passes only for active foreign navigation-guidance playback`() {
        val probe = audioProbe()
        val guidance = config(
            clientUid = 2000, isOwnUid = false,
            usage = AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
        )
        assertEquals(
            SpikeVerdict.PASS,
            probe.evaluateGuidanceSample(listOf(guidance), configsReadable = true, sampleMs = 10_000L).verdict,
        )
        // The same guidance usage inactive is not the production hold signal.
        assertEquals(
            SpikeVerdict.CANNOT_MEASURE,
            probe.evaluateGuidanceSample(
                listOf(guidance.copy(isActive = false)), configsReadable = true, sampleMs = 10_000L,
            ).verdict,
        )
        // Our own guidance-usage playback never counts as the navigator.
        assertEquals(
            SpikeVerdict.CANNOT_MEASURE,
            probe.evaluateGuidanceSample(
                listOf(guidance.copy(clientUid = 1000, isOwnUid = true)),
                configsReadable = true, sampleMs = 10_000L,
            ).verdict,
        )
    }

    @Test
    fun `check 3 fails when another player is active without guidance usage and cannot measure when unreadable or silent`() {
        val probe = audioProbe()
        val foreignMedia = config(clientUid = 2000, isOwnUid = false, usage = AudioAttributes.USAGE_MEDIA)
        assertEquals(
            SpikeVerdict.FAIL,
            probe.evaluateGuidanceSample(listOf(foreignMedia), configsReadable = true, sampleMs = 10_000L).verdict,
        )
        assertEquals(
            SpikeVerdict.CANNOT_MEASURE,
            probe.evaluateGuidanceSample(emptyList(), configsReadable = true, sampleMs = 10_000L).verdict,
        )
        val guidance = config(
            clientUid = 2000, isOwnUid = false,
            usage = AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
        )
        val unreadable = probe.evaluateGuidanceSample(
            listOf(guidance), configsReadable = false, sampleMs = 10_000L, sampleError = "blocked",
        )
        assertEquals(SpikeVerdict.CANNOT_MEASURE, unreadable.verdict)
        assertTrue(unreadable.value, unreadable.value.contains("unreadable (blocked)"))
    }

    @Test
    fun `playback config classification names guidance and ringtone usages`() {
        assertTrue(
            config(1, false, AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE).isNavigationGuidance,
        )
        assertFalse(config(1, false, AudioAttributes.USAGE_MEDIA).isNavigationGuidance)
        assertTrue(config(1, false, AudioAttributes.USAGE_NOTIFICATION_RINGTONE).isRingtone)
        assertTrue(config(1, false, AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_REQUEST).isRingtone)
        assertFalse(config(1, false, AudioAttributes.USAGE_MEDIA).isRingtone)
    }

    // --- Check 12: own TTS versus navigation guidance ------------------------------------------------

    @Suppress("LongParameterList") // mirrors HeadUnitSpikeSpeechProbe.evaluateTts inputs, one knob each
    private fun evaluateTts(
        enqueued: Boolean = true,
        configsReadable: Boolean = true,
        ownSeen: Boolean = true,
        ownWhileSpeaking: Boolean = true,
        guidanceSeen: Boolean = true,
        configsError: String? = null,
    ): Pair<SpikeVerdict, String> = HeadUnitSpikeSpeechProbe.evaluateTts(
        enqueued = enqueued,
        configsReadable = configsReadable,
        ownSeen = ownSeen,
        ownWhileSpeaking = ownWhileSpeaking,
        guidanceSeen = guidanceSeen,
        configsError = configsError,
    )

    @Test
    fun `check 12 passes when own-UID playback is seen speaking and a guidance configuration is listed`() {
        val (verdict, reason) = evaluateTts()
        assertEquals(SpikeVerdict.PASS, verdict)
        assertTrue(reason, reason.contains("own UID"))
    }

    @Test
    fun `check 12 cannot measure when the phrase never enqueued configs are unreadable or own playback is not observed`() {
        assertEquals(SpikeVerdict.CANNOT_MEASURE, evaluateTts(enqueued = false).first)
        assertEquals(
            SpikeVerdict.CANNOT_MEASURE,
            evaluateTts(configsReadable = false, configsError = "blocked").first,
        )
        assertEquals(SpikeVerdict.CANNOT_MEASURE, evaluateTts(ownSeen = false).first)
        // Seen only before/after speaking is the scripted-engine ambiguity, not a pass.
        assertEquals(SpikeVerdict.CANNOT_MEASURE, evaluateTts(ownWhileSpeaking = false).first)
        assertTrue(evaluateTts(ownWhileSpeaking = false).second.contains("no own-UID"))
    }

    @Test
    fun `check 12 cannot measure without guidance in the window`() {
        assertEquals(SpikeVerdict.CANNOT_MEASURE, evaluateTts(guidanceSeen = false).first)
    }

    // --- Check 8 export and the per-check verdict (W-25 records) -------------------------------------

    @Test
    fun `L9 the call history report exports the format of the call times but not the times`() {
        val text = SpikePbapReport(
            path = "telecom/mch.vcf",
            ok = true,
            callDateTimes = listOf("20261221T093000", "20261220T181500"),
        ).describe()

        assertFalse(text, text.contains("20261221") || text.contains("093000") || text.contains("181500"))
        assertTrue(text, text.contains("datetimes=2"))
        assertTrue(text, text.contains("datetimeFormats=ddddddddTdddddd "))
    }

    @Test
    fun `L7 one passing sub-item does not hide another failing item of the same check`() {
        fun result(id: Int, item: String, verdict: SpikeVerdict) =
            SpikeResult(id = "$id", item = item, value = "", verdict = verdict)

        val verdicts = verdictsFrom(
            listOf(
                result(1, "2 mic idle", SpikeVerdict.CANNOT_MEASURE),
                result(2, "2 mic idle", SpikeVerdict.PASS),
                result(3, "2 mic ringing", SpikeVerdict.FAIL),
                result(4, "2 mic call", SpikeVerdict.PASS),
                result(5, "8 pbap", SpikeVerdict.PASS),
            ),
        )

        assertEquals(mapOf(2 to SpikeVerdict.FAIL, 8 to SpikeVerdict.PASS), verdicts)
    }

    /** The view model's pure aggregation, run on an instance whose constructor never ran. */
    @Suppress("UNCHECKED_CAST")
    private fun verdictsFrom(results: List<SpikeResult>): Map<Int, SpikeVerdict> {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafeField = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val viewModel = unsafeClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafeField.get(null), HeadUnitSpikeViewModel::class.java)
        val method = HeadUnitSpikeViewModel::class.java.getDeclaredMethod("verdictsFrom", List::class.java)
        method.isAccessible = true
        return method.invoke(viewModel, results) as Map<Int, SpikeVerdict>
    }

    // --- Mic outcome rendering (checks 2 and 18) -------------------------------------------------------

    @Test
    fun `mic outcome describes measured levels and reports errors without inventing levels`() {
        val measured = SpikeMicOutcome(
            sourceName = "MIC(1)", peakDbfs = -6.0, rmsDbfs = -20.5,
            frames = 30, durationMs = 3_000L,
        )
        val text = measured.describe("NORMAL(0)", "NORMAL(2)")
        assertTrue(text, text.contains("peak=-6.0 dBFS"))
        assertTrue(text, text.contains("frames=30"))

        val failed = SpikeMicOutcome(
            sourceName = "none", peakDbfs = -120.0, rmsDbfs = -120.0,
            frames = 0, durationMs = 5L, error = "MIC(1) not initialized",
        )
        val failedText = failed.describe("NORMAL(0)", "NORMAL(2)")
        assertTrue(failedText, failedText.contains("error=MIC(1) not initialized"))
        assertFalse(failedText, failedText.contains("peak="))

        val capture = SpikeMicCapture(
            sourceName = "MIC(1)", frames = listOf(ShortArray(1600), ShortArray(1600)),
            frameCount = 2, peakDbfs = -3.0, rmsDbfs = -9.0, durationMs = 200L,
        )
        assertEquals(2, capture.toOutcome().frames)
    }
}
