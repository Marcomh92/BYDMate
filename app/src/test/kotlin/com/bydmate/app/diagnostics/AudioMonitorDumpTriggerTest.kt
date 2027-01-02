package com.bydmate.app.diagnostics

import com.bydmate.app.data.vehicle.AudioDumpPart
import com.bydmate.app.data.vehicle.AudioDumpPart.AUDIO
import com.bydmate.app.data.vehicle.AudioDumpPart.AUDIO_FLINGER
import com.bydmate.app.data.vehicle.AudioDumpPart.AUDIO_POLICY
import com.bydmate.app.data.vehicle.AudioDumpPart.LOG_LINES
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Which moments take system dumps. The monitor's own start takes the first series. */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioMonitorDumpTriggerTest {

    @get:Rule val folder = TemporaryFolder()

    @Test
    fun `a ring of 300 ms gives the ringing dump and the call end pair`() = monitorTest(folder.root) { rig ->
        rig.recorder().setEnabled(true)
        pass(20_100)

        rig.system.phase = AndroidAudioMonitorSystem.PHASE_RINGING
        pass(300)
        rig.system.phase = AndroidAudioMonitorSystem.PHASE_IDLE
        pass(10_000)

        assertEquals(listOf("monitor_start", "call_ringing", "call_end", "call_end_after"), rig.dumpReasons())
    }

    @Test
    fun `answering 5 s into the ringing takes a series during the call`() = monitorTest(folder.root) { rig ->
        rig.recorder().setEnabled(true)
        pass(20_100)
        rig.system.phase = AndroidAudioMonitorSystem.PHASE_RINGING
        pass(5_000)

        rig.system.phase = AndroidAudioMonitorSystem.PHASE_ACTIVE
        pass(3_000)

        assertEquals(listOf("monitor_start", "call_ringing", "call_answered"), rig.dumpReasons())
    }

    @Test
    fun `a change of audio mode takes a series`() = monitorTest(folder.root) { rig ->
        rig.recorder().setEnabled(true)
        pass(20_000)

        rig.system.mode = 2
        pass(5_000)

        assertEquals(listOf("monitor_start", "audio_mode_0_to_2"), rig.dumpReasons())
    }

    @Test
    fun `requests within 15 s wait and share a series, reverse gear does not wait`() = monitorTest(folder.root) { rig ->
        rig.recorder().setEnabled(true)
        pass(5_000)
        AudioMonitor.requestSystemDump("early")
        AudioMonitor.requestSystemDump("second")
        pass(9_000)
        assertEquals(listOf("monitor_start"), rig.dumpReasons())
        pass(3_000)

        rig.system.gear = 2
        pass(20_000)

        assertEquals(listOf("monitor_start", "early+second", "gear_r", "gear_r_after"), rig.dumpReasons())
        assertTrue(rig.timeline().contains(" dump deferred reason=early ms=10000\n"))
    }

    @Test
    fun `a failure dumps at once, its repeats wait out 10 minutes and are not lost`() =
        monitorTest(folder.root) { rig ->
            rig.recorder().setEnabled(true)
            pass(5_000)
            AudioMonitor.requestSystemDump("speech-failed")
            pass(2_000)
            assertEquals(listOf("monitor_start", "speech-failed"), rig.dumpReasons())

            AudioMonitor.requestSystemDump("speech-failed")
            pass(60_000)
            AudioMonitor.requestSystemDump("speech-failed")
            pass(537_000)
            assertEquals("still cooling down", 2, rig.dumpReasons().size)
            pass(5_000)

            assertEquals(listOf("monitor_start", "speech-failed", "speech-failed"), rig.dumpReasons())
        }

    @Test
    fun `a cooling down failure does not ride along on a speech or call series`() = monitorTest(folder.root) { rig ->
        fun faultPoolDumps() = rig.dumpFiles().count { it.name.endsWith("_fault_audio.txt.gz") }
        rig.recorder().setEnabled(true)
        pass(5_000)
        AudioMonitor.requestSystemDump("speech-failed")
        pass(2_000)
        AudioMonitor.requestSystemDump("speech-failed")
        pass(23_000)

        AudioMonitor.requestSystemDump("speech-playing")
        pass(10_000)
        rig.system.phase = AndroidAudioMonitorSystem.PHASE_RINGING
        pass(5_000)

        val others = listOf("monitor_start", "speech-failed", "speech-playing", "call_ringing")
        assertEquals(others, rig.dumpReasons())
        assertEquals(1, faultPoolDumps())

        pass(564_000)

        assertEquals(others + "speech-failed", rig.dumpReasons())
        assertEquals(2, faultPoolDumps())
    }

    @Test
    fun `speech playing during a series gets tracks and audio service after the current part`() =
        monitorTest(folder.root) { rig ->
            rig.recorder().setEnabled(true)
            pass(100)

            AudioMonitor.requestSystemDump("speech-playing")
            pass(3_000)

            assertEquals(
                listOf(AUDIO, AUDIO_FLINGER, AUDIO, AUDIO_POLICY, AUDIO_FLINGER, LOG_LINES),
                rig.reads,
            )
            assertTrue(rig.dumps(AUDIO_FLINGER).first().startsWith("# part=audio_flinger reason=speech-playing "))
        }

    @Test
    fun `a series for playing speech reads the tracks first`() = monitorTest(folder.root) { rig ->
        rig.recorder().setEnabled(true)
        pass(5_000)
        rig.reads.clear()

        AudioMonitor.requestSystemDump("speech-playing")
        pass(3_000)

        assertEquals(listOf(AUDIO_FLINGER, AUDIO, AUDIO_POLICY, LOG_LINES), rig.reads)
    }

    @Test
    fun `starting already in reverse is no gear change`() = monitorTest(folder.root) { rig ->
        rig.system.gear = 2
        rig.recorder().setEnabled(true)

        pass(30_000)

        assertEquals(listOf("monitor_start"), rig.dumpReasons())
    }

    @Test
    fun `a part the daemon cannot give is recorded as unavailable`() = monitorTest(folder.root) { rig ->
        rig.readDump = { part: AudioDumpPart -> if (part == AUDIO_POLICY) null else "text\n" }
        rig.recorder().setEnabled(true)

        pass(2_000)

        assertTrue(rig.timeline().contains(" dump unavailable part=audio_policy reason=monitor_start\n"))
        assertEquals(emptyList<String>(), rig.dumps(AUDIO_POLICY))
        assertEquals(1, rig.dumps(AUDIO_FLINGER).size)
    }
}
