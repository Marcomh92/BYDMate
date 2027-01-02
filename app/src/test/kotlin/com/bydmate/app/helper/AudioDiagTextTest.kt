package com.bydmate.app.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioDiagTextTest {

    @Test
    fun `a bluetooth device's name and address are masked everywhere, its type stays`() {
        val dump = "[DeviceInfo: type:0x80 (bt_a2dp) name:Marco's iPhone addr:AA:BB:CC:DD:EE:FF codec: 1f000000]\n" +
            "now routing to Marco's iPhone"

        assertEquals(
            "[DeviceInfo: type:0x80 (bt_a2dp) name:<device-name> addr:<mac> codec: 1f000000]\n" +
                "now routing to <device-name>",
            maskPrivateData(dump),
        )
    }

    @Test
    fun `a quoted non-latin device name in a policy dump is masked`() {
        // "Telefon Very"
        val line = "  - Port ID: 12; \"\u0422\u0435\u043b\u0435\u0444\u043e\u043d \u0412\u0435\u0440\u044b\""

        assertEquals("  - Port ID: 12; \"<device-name>\"", maskPrivateData(line))
    }

    @Test
    fun `phone numbers are masked in every usual spelling`() {
        for (number in listOf("+31 6 12345678", "06-12345678", "31612345678")) {
            assertEquals(number, "caller <number> ringing", maskPrivateData("caller $number ringing"))
        }
    }

    @Test
    fun `what diagnoses the audio path is left as it is`() {
        val lines = listOf(
            "  - Port ID: 3; \"bus0_media_out\"",
            "  - name: primary output",
            "  packageName=com.spotify.music",
            "  AUDIO_DEVICE_OUT_BUS name:cabin_front_zone address:bus0_media_out",
            "  frames=123456789",
            "12-31 14:05:09.123 D/AudioTrack(  812): start",
        )

        for (line in lines) assertEquals(line, maskPrivateData(line))
    }

    @Test
    fun `only audio lines of the log are kept, never telephony or bluetooth tags`() {
        fun line(tag: String, message: String = "m") = "12-31 14:05:09.123 I/$tag(  812): $message"
        val kept = listOf(
            line("AS.AudioService"),
            line("audio_hw_primary"),
            line("McuService", "setMCUVolume 7"),
            "[timeout 500ms]",
        )
        val dropped = listOf(
            line("BluetoothVolumeControl"),
            line("TelecomVolume"),
            line("OutputCheck", "setMCUVolume 7"),
            line("SomeApp", "AudioService said something"),
            "--------- beginning of main",
        )

        assertEquals(kept.joinToString("\n"), filterAudioLogLines((dropped + kept).joinToString("\n")))
    }

    @Test
    fun `the lines our own sampling causes are dropped, volume writes and the active stream stay`() {
        fun line(tag: String, message: String) = "12-31 14:05:09.123 V/$tag(  812): $message"
        val polling = listOf(
            line("AudioManager", "getStreamVolume, streamType is 3"),
            line("AS.AudioService", "isSpeakerphoneOn()"),
            line("AudioSystem", "isBluetoothScoOn()"),
        )
        val kept = listOf(
            line("AudioPolicyClient", "setMCUVolume stream 12 index 20"),
            line("SomeVendorTag", "setStreamVolumeIndex() stream 3, device 0x2, index 20"),
            line("SomeVendorTag", "mActiveStream 12"),
        )

        assertEquals(kept.joinToString("\n"), filterAudioLogLines((polling + kept).joinToString("\n")))
    }

    @Test
    fun `a cut dump keeps outputs, patches and the timeout line within the limit`() {
        val staticTable = "HW Modules:\n" + "  static row of a table\n".repeat(500)
        val dump = staticTable +
            " Outputs dump:\n  active-output-marker\n" +
            "Audio Patches:\n  patch-marker\n" +
            "\n[timeout 1500ms]"

        val cut = cutDump(dump, maxChars = 2_000)

        assertTrue("${cut.length}", cut.length <= 2_000)
        assertTrue(cut, cut.contains("active-output-marker"))
        assertTrue(cut, cut.contains("patch-marker"))
        assertTrue(cut, cut.contains("[cut: section of"))
        assertTrue(cut, cut.endsWith("\n[timeout 1500ms]"))
    }

    @Test
    fun `an oversized audio service dump keeps mode, focus, event log and playback activity`() {
        val table = "  static row of a table\n".repeat(500)
        val dump = "VOLUME GROUPS\n$table" +
            "Audio mode:\n  mode-marker\n" +
            "MediaFocusControl dump\n  focus-marker\n" +
            "Spatial audio:\n$table" +
            "Events log: mode changes\n  event-marker\n" +
            "PlaybackActivityMonitor dump\n  playback-marker\n" +
            "Loaded sound effects:\n$table" +
            "Supported System Usages:\n  usage\n"

        val cut = cutDump(dump, maxChars = 3_000)

        assertTrue("${cut.length}", cut.length <= 3_000)
        for (marker in listOf("mode-marker", "focus-marker", "event-marker", "playback-marker")) {
            assertTrue("$marker in $cut", cut.contains(marker))
        }
    }

    @Test
    fun `an oversized dump of an unknown layout keeps its end`() {
        val dump = "something new\n".repeat(1_000) + "newest-marker"

        val cut = cutDump(dump, maxChars = 1_000)

        assertTrue("${cut.length}", cut.length <= 1_000)
        assertTrue(cut, cut.endsWith("newest-marker"))
    }

    @Test
    fun `the logcat since argument is epoch seconds with milliseconds`() {
        assertEquals("-T 1700000000.007", logcatSinceArgument(1_700_000_000_007))
    }

    @Test
    fun `an over-long log keeps its newest whole lines`() {
        val lines = (0 until 1_000).map { "line number $it" }

        val kept = keepNewest(lines.joinToString("\n"), maxChars = 200)

        assertTrue("${kept.length}", kept.length <= 200)
        val keptLines = kept.split("\n")
        assertEquals("[cut: older lines left out]", keptLines.first())
        assertEquals(lines.takeLast(keptLines.size - 1), keptLines.drop(1))
    }
}
