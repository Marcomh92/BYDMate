package com.bydmate.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SpeechStreamRecord] — the observed speech stream vs the route prediction.
 *
 * Adversary angles: an observed value must never leak across a route change (the track it
 * came from belongs to the old route), a re-publish of the same value must not re-fire the
 * reconcile callback, and a throwing callback must never surface to the publishing engine
 * thread or leave the record half-updated.
 */
class SpeechStreamRecordTest {

    // Sentinel predictions, distinct from every real stream type: if the record ever answers
    // with the prediction where the observed value belongs (or vice versa) the test sees it.
    private fun newRecord(route: () -> AssistantOutputRoute): SpeechStreamRecord =
        SpeechStreamRecord(
            currentRoute = route,
            predict = { selected ->
                when (selected) {
                    AssistantOutputRoute.AUTO -> 101
                    AssistantOutputRoute.VOICE -> 102
                    AssistantOutputRoute.NAVIGATION -> 103
                    AssistantOutputRoute.NOTIFICATION -> 104
                }
            },
        )

    @Test fun `prediction applies before the first publish`() {
        val record = newRecord { AssistantOutputRoute.AUTO }

        assertEquals(101, record.streamType())
    }

    @Test fun `no prediction and no publish means unknown`() {
        val record = SpeechStreamRecord(currentRoute = { AssistantOutputRoute.AUTO })

        assertNull(record.streamType())
    }

    @Test fun `observed value wins only under the route it was opened in`() {
        var route = AssistantOutputRoute.AUTO
        val record = newRecord { route }

        assertTrue(record.publish(3, AssistantOutputRoute.AUTO)) // 3 = STREAM_MUSIC
        assertEquals(3, record.streamType())

        route = AssistantOutputRoute.VOICE
        // After a route change the old track's stream must not be trusted: predict instead.
        assertEquals(102, record.streamType())

        route = AssistantOutputRoute.AUTO
        assertEquals(3, record.streamType()) // the observed value is retained, not cleared
    }

    @Test fun `an observed own volume beats the prediction until the record is forgotten`() {
        val record = newRecord { AssistantOutputRoute.AUTO }

        assertTrue(record.publish(null, AssistantOutputRoute.AUTO))
        assertNull(record.streamType())

        record.forget()
        assertEquals(101, record.streamType())
    }

    @Test fun `publish reports change once and fires onChanged once per change`() {
        val record = newRecord { AssistantOutputRoute.AUTO }
        var calls = 0
        record.onChanged = { calls++ }

        assertTrue(record.publish(3, AssistantOutputRoute.AUTO))
        assertFalse(record.publish(3, AssistantOutputRoute.AUTO)) // identical re-publish
        assertEquals(1, calls)

        assertTrue(record.publish(5, AssistantOutputRoute.AUTO)) // the stream changed
        assertEquals(2, calls)

        assertTrue(record.publish(5, AssistantOutputRoute.VOICE)) // the route changed
        assertEquals(3, calls)
    }

    @Test fun `route change alone does not fire onChanged`() {
        var route = AssistantOutputRoute.AUTO
        val record = newRecord { route }
        var calls = 0
        record.onChanged = { calls++ }
        record.publish(3, AssistantOutputRoute.AUTO)
        calls = 0

        route = AssistantOutputRoute.VOICE

        assertEquals(0, calls) // only an actual publish can fire the callback
        assertEquals(102, record.streamType())
    }

    @Test fun `throwing onChanged is swallowed and the record still updates`() {
        val record = newRecord { AssistantOutputRoute.AUTO }
        record.onChanged = { throw IllegalStateException("callback boom") }

        assertTrue(record.publish(3, AssistantOutputRoute.AUTO)) // must not throw
        assertEquals(3, record.streamType())

        assertFalse(record.publish(3, AssistantOutputRoute.AUTO)) // still deduplicates
    }
}
