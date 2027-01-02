package com.bydmate.app.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioTrack
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * U2: [SherpaTtsEngine] track creation — candidate order/fallback mechanics and applied gain.
 *
 * [FakeAudioTrackShadow] stands in for the hardware track (usage of every tried candidate, the
 * applied gain and releases) and [FakeAudioAttributesBuilderShadow] records the legacy stream
 * type passed to the builder: both BYD streams map to `USAGE_UNKNOWN` (0) on Robolectric, so
 * the usage alone cannot tell stream 14 from 17 and the builder record is what makes the
 * route assertions non-vacuous. All tests run at SDK 29 except the modern-chain test
 * (SDK 32), so `LegacyHeadUnit.isAndroid10` is true and AUTO means the navigation-first chain.
 * Adversary angles: a rejected preferred route must fall through the AUTO chain (releasing the
 * dead track), total rejection must surface, and the gain must arrive clamped and finite — a
 * NaN gain must never reach the HAL.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [29],
    shadows = [FakeAudioTrackShadow::class, FakeAudioAttributesBuilderShadow::class],
)
class SherpaTtsEngineTrackRouteTest {

    @Before fun setUp() {
        FakeAudioTrackShadow.reset()
        FakeAudioAttributesBuilderShadow.reset()
    }

    private fun engine(
        gain: Float = 1f,
        route: AssistantOutputRoute = AssistantOutputRoute.AUTO,
    ): SherpaTtsEngine = SherpaTtsEngine(mockk(), gain = { gain }, route = { route })

    @Test fun `auto route builds one track on the navigation stream with unity gain`() {
        val track = engine().ensureTrackForRate(22_050)

        assertNotNull(track)
        assertEquals(1, FakeAudioTrackShadow.constructions.size)
        // 14, not 17: the legacy AUTO chain asks for the navigation stream first.
        assertEquals(listOf(14), FakeAudioAttributesBuilderShadow.legacyStreams)
        assertEquals(22_050, FakeAudioTrackShadow.constructions.single().sampleRate)
        assertEquals(4 * 1024, FakeAudioTrackShadow.constructions.single().bufLen)
        assertEquals(listOf(1f), FakeAudioTrackShadow.volumes)
        assertEquals(0, FakeAudioTrackShadow.releases)
    }

    @Config(sdk = [32])
    @Test fun `auto route on a modern unit builds one track on the voice stream`() {
        val track = engine().ensureTrackForRate(22_050)

        assertNotNull(track)
        assertEquals(1, FakeAudioTrackShadow.constructions.size)
        // 17, not 14: the modern AUTO chain asks for the BYD Voice stream first.
        assertEquals(listOf(17), FakeAudioAttributesBuilderShadow.legacyStreams)
        assertEquals(listOf(1f), FakeAudioTrackShadow.volumes)
        assertEquals(0, FakeAudioTrackShadow.releases)
    }

    @Test fun `explicit notification route tries the notification usage first`() {
        engine(route = AssistantOutputRoute.NOTIFICATION).ensureTrackForRate(22_050)

        assertEquals(AudioAttributes.USAGE_NOTIFICATION_EVENT, FakeAudioTrackShadow.constructions.single().usage)
        // A Usage candidate never touches setLegacyStreamType.
        assertTrue(FakeAudioAttributesBuilderShadow.legacyStreams.isEmpty())
        assertEquals(listOf(1f), FakeAudioTrackShadow.volumes)
    }

    @Test fun `rejected preferred route falls back through the auto chain in order`() {
        FakeAudioTrackShadow.failNextConstructions = 2

        engine(route = AssistantOutputRoute.NOTIFICATION, gain = 0.5f).ensureTrackForRate(22_050)

        // Explicit usage first, then the legacy AUTO chain. The middle (legacy Stream)
        // candidate maps to USAGE_UNKNOWN (0) on Robolectric — its 14 identity is pinned by
        // legacyStreams instead of the vacuous 0 == 0 usage comparison.
        assertEquals(
            listOf(
                AudioAttributes.USAGE_NOTIFICATION_EVENT,
                0,
                AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
            ),
            FakeAudioTrackShadow.constructions.map { it.usage },
        )
        assertEquals(listOf(14), FakeAudioAttributesBuilderShadow.legacyStreams)
        // The two thrown tracks never initialized: nothing to release, one gain on the winner.
        assertEquals(0, FakeAudioTrackShadow.releases)
        assertEquals(listOf(0.5f), FakeAudioTrackShadow.volumes)
    }

    @Test fun `rejected-but-initialized track is released before the next candidate`() {
        FakeAudioTrackShadow.stateQueue.add(AudioTrack.STATE_UNINITIALIZED)

        engine().ensureTrackForRate(22_050)

        assertEquals(2, FakeAudioTrackShadow.constructions.size)
        assertEquals(listOf(14), FakeAudioAttributesBuilderShadow.legacyStreams)
        assertEquals(
            listOf(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE),
            FakeAudioTrackShadow.constructions.drop(1).map { it.usage },
        )
        assertEquals(1, FakeAudioTrackShadow.releases)
        assertEquals(listOf(1f), FakeAudioTrackShadow.volumes)
    }

    @Test fun `all candidates dead throws audio track bad state`() {
        // Three state polls: primary takeIfInitialized, the fallback candidate, and the final
        // check in createTrack that rejects the last uninitialized track.
        FakeAudioTrackShadow.stateQueue.add(AudioTrack.STATE_UNINITIALIZED)
        FakeAudioTrackShadow.stateQueue.add(AudioTrack.STATE_UNINITIALIZED)
        FakeAudioTrackShadow.stateQueue.add(AudioTrack.STATE_UNINITIALIZED)

        val thrown = assertThrows(IllegalStateException::class.java) {
            engine().ensureTrackForRate(22_050)
        }

        assertEquals("audio track bad state", thrown.message)
        assertEquals(2, FakeAudioTrackShadow.constructions.size)
        assertEquals(listOf(14), FakeAudioAttributesBuilderShadow.legacyStreams)
        assertEquals(2, FakeAudioTrackShadow.releases)
        assertTrue(FakeAudioTrackShadow.volumes.isEmpty())
    }

    @Test fun `all candidates throwing rethrows the last rejection with nothing to release`() {
        FakeAudioTrackShadow.failNextConstructions = 2

        val thrown = assertThrows(RuntimeException::class.java) {
            engine().ensureTrackForRate(22_050)
        }

        assertEquals("route rejected", thrown.message)
        // Primary plus the AUTO-chain fallback tried, in order, before giving up.
        assertEquals(2, FakeAudioTrackShadow.constructions.size)
        assertEquals(listOf(14), FakeAudioAttributesBuilderShadow.legacyStreams)
        assertEquals(0, FakeAudioTrackShadow.releases)
        assertTrue(FakeAudioTrackShadow.volumes.isEmpty())
    }

    private fun methodEngine(
        record: SpeechStreamRecord? = null,
        method: AssistantOutputMethod = AssistantOutputMethod.NOTIFICATION_USAGE,
        allowsFallback: Boolean = true,
        opened: MutableList<OpenedTrack> = mutableListOf(),
        communicationMode: CommunicationSpeechMode? = null,
    ) = SherpaTtsEngine(
        mockk(),
        route = { method.route },
        speechStream = record,
        method = { method },
        allowsFallback = allowsFallback,
        onTrackOpened = { opened += it },
        communicationMode = communicationMode,
    )

    private fun record() = SpeechStreamRecord(currentRoute = { AssistantOutputRoute.NOTIFICATION }, predict = { 7 })

    @Test fun `the saved method opens first and counts as a volume of its own`() {
        val record = record()
        val opened = mutableListOf<OpenedTrack>()

        methodEngine(record, opened = opened).ensureTrackForRate(22_050)

        assertEquals(AudioAttributes.USAGE_NOTIFICATION, FakeAudioTrackShadow.constructions.single().usage)
        assertNull(record.streamType())
        assertEquals(listOf(AssistantOutputMethod.NOTIFICATION_USAGE.candidate), opened.map { it.requested })
    }

    @Test fun `a rejected saved method falls back and publishes the stream really opened`() {
        val record = record()
        FakeAudioTrackShadow.failNextConstructions = 1

        methodEngine(record).ensureTrackForRate(22_050)

        assertEquals(2, FakeAudioTrackShadow.constructions.size)
        assertEquals(5, record.streamType())
    }

    @Test fun `the check engine tries only its method`() {
        FakeAudioTrackShadow.failNextConstructions = 1

        assertThrows(RuntimeException::class.java) {
            methodEngine(allowsFallback = false).ensureTrackForRate(22_050)
        }

        assertEquals(1, FakeAudioTrackShadow.constructions.size)
    }

    @Test fun `only a communication method takes the communication mode when audio is written`() {
        val cases = mapOf(AssistantOutputMethod.CALL_USAGE_SPEAKER to 1, AssistantOutputMethod.CALL_USAGE to 0)
        for ((method, expected) in cases) {
            val mode = mockk<CommunicationSpeechMode>(relaxed = true)
            val engine = methodEngine(method = method, communicationMode = mode)

            engine.playPcm(FloatArray(100), 22_050)

            verify(exactly = expected) { mode.sync(any()) }
            engine.stop()
        }
    }

    @Test
    @Config(shadows = [PlayOrderAudioTrackShadow::class, FakeAudioAttributesBuilderShadow::class])
    fun `a focus method takes focus before the first frame, another method never does`() {
        val cases = mapOf(AssistantOutputMethod.FOCUS_STREAM_17 to "focus", AssistantOutputMethod.STREAM_17 to "write")
        for ((method, first) in cases) {
            val order = mutableListOf<String>()
            PlayOrderAudioTrackShadow.onWrite = { order += "write" }
            val audioManager = mockk<AudioManager>(relaxed = true) {
                every { mode } returns AudioManager.MODE_NORMAL
                every { requestAudioFocus(any<AudioFocusRequest>()) } answers {
                    order += "focus"
                    AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                }
            }
            val context = mockk<Context> { every { getSystemService(Context.AUDIO_SERVICE) } returns audioManager }
            val focus = SpeechAudioFocus(context, { false })
            val engine = SherpaTtsEngine(mockk(), route = { method.route }, method = { method }, speechFocus = focus)

            engine.playPcm(FloatArray(100), 22_050)
            engine.stop()
            focus.release()

            assertEquals(method.name, first, order.first())
            assertEquals(method.name, if (method.usesFocus) 1 else 0, order.count { it == "focus" })
        }
        PlayOrderAudioTrackShadow.onWrite = {}
    }

    @Test fun `a parked track is rebuilt when the method in use changes`() {
        var method: AssistantOutputMethod? = AssistantOutputMethod.CALL_USAGE_SPEAKER
        val engine = SherpaTtsEngine(mockk(), route = { AssistantOutputRoute.VOICE }, method = { method })
        engine.ensureTrackForRate(22_050)

        method = null // a call rings
        engine.ensureTrackForRate(22_050)

        assertEquals(2, FakeAudioTrackShadow.constructions.size)
        assertEquals(listOf(17), FakeAudioAttributesBuilderShadow.legacyStreams)
    }

    @Test fun `gain below unity is applied to the track`() {
        engine(gain = 0.5f).ensureTrackForRate(22_050)

        assertEquals(listOf(0.5f), FakeAudioTrackShadow.volumes)
    }

    @Test fun `gain above unity clamps to full scale`() {
        engine(gain = 2f).ensureTrackForRate(22_050)

        assertEquals(listOf(1f), FakeAudioTrackShadow.volumes)
    }

    @Test fun `non-finite gain falls back to full scale`() {
        engine(gain = Float.NaN).ensureTrackForRate(22_050)
        assertEquals(listOf(1f), FakeAudioTrackShadow.volumes)

        FakeAudioTrackShadow.reset()
        FakeAudioAttributesBuilderShadow.reset()
        engine(gain = Float.POSITIVE_INFINITY).ensureTrackForRate(22_050)
        assertEquals(listOf(1f), FakeAudioTrackShadow.volumes)
    }

    @Test fun `negative gain clamps to silence`() {
        engine(gain = -0.5f).ensureTrackForRate(22_050)

        assertEquals(listOf(0f), FakeAudioTrackShadow.volumes)
    }
}
