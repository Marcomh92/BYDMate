package com.bydmate.app.ui.settings

import com.bydmate.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChannelNameResTest {

    @Test
    fun `android 13 units name the car's own streams by number`() {
        val expected = mapOf(
            3 to R.string.settings_channel_volumes_stream_media,
            12 to R.string.settings_channel_volumes_stream_fm,
            14 to R.string.settings_channel_volumes_stream_bluetooth_music,
            15 to R.string.settings_channel_volumes_stream_navigation,
            16 to R.string.settings_channel_volumes_stream_mute,
            17 to R.string.settings_channel_volumes_stream_voice,
        )

        expected.forEach { (stream, name) ->
            assertEquals("stream $stream", name, channelNameRes(stream, isAndroid10 = false))
        }
    }

    @Test
    fun `android 10 units know only stream 14, navigation, among the car's own streams`() {
        assertEquals(R.string.settings_channel_volumes_stream_navigation, channelNameRes(14, isAndroid10 = true))
        (12..20).filter { it != 14 }.forEach { stream ->
            assertNull("stream $stream", channelNameRes(stream, isAndroid10 = true))
        }
    }

    @Test
    fun `android 10 units keep the platform stream names below 12`() {
        assertEquals(R.string.settings_channel_volumes_stream_call, channelNameRes(0, isAndroid10 = true))
        assertEquals(R.string.settings_channel_volumes_stream_assistant, channelNameRes(11, isAndroid10 = true))
    }

    @Test
    fun `a stream past the known ones has no name`() {
        assertNull(channelNameRes(18, isAndroid10 = false))
        assertNull(channelNameRes(20, isAndroid10 = false))
    }
}
