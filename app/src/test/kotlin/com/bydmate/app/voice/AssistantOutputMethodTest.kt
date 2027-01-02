package com.bydmate.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The saved pref values and the order the output check plays the methods in. */
class AssistantOutputMethodTest {

    // A changed value would silently drop the driver's saved choice.
    @Test fun `every route lists its methods by their saved values in play order`() {
        val expected = mapOf(
            AssistantOutputRoute.VOICE to listOf(
                "stream_17", "focus_stream_17", "usage_assistant", "usage_accessibility",
                "usage_voice_communication", "communication_speaker", "stream_6", "voice_mode_17",
            ),
            AssistantOutputRoute.NAVIGATION to listOf(
                "stream_14", "stream_15", "focus_stream_15", "usage_navigation",
            ),
            AssistantOutputRoute.NOTIFICATION to listOf("usage_notification_event", "usage_notification"),
        )

        for ((route, values) in expected) {
            assertEquals(route.name, values, AssistantOutputMethod.forRoute(route).map { it.prefValue })
        }
    }

    @Test fun `a focus method sounds on the same channel as the method right before it`() {
        val focusMethods = AssistantOutputMethod.entries.filter { it.usesFocus }

        assertEquals(
            listOf(AssistantOutputMethod.FOCUS_STREAM_17, AssistantOutputMethod.FOCUS_STREAM_15),
            focusMethods,
        )
        for (method in focusMethods) {
            val base = AssistantOutputMethod.entries[method.ordinal - 1]
            assertEquals(method.name, base.candidate, method.candidate)
            assertTrue(method.name, !method.usesCommunicationMode && !method.usesVoiceMode)
        }
    }
}
