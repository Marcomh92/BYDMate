package com.bydmate.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceControllerLogLineTest {

    @Test fun `what was heard is logged as a length and every value stays on one line`() {
        val e = VoiceJournalEntry(
            transcript = "скажи \"привет\"\nещё", route = VoiceJournalEntry.Route.AUTOMATION, detail = "",
            outcome = VoiceJournalEntry.Outcome.OK, command = "Дом\n\"вечер\"\r\n  ночь", refusal = null,
        )
        assertEquals(
            "heard_len=18 route=automation cmd=Дом 'вечер' ночь reason=-",
            VoiceController.logLine(e),
        )
    }

    @Test fun `the detail line next to it is flattened and capped too`() {
        val line = VoiceController.logDetail("скажи \"x\"\n" + "а".repeat(1_000))
        assertTrue(line, '\n' !in line && '"' !in line)
        assertTrue(line.length.toString(), line.length < 600)
    }

    // The v1 busy-drop log line is gone with the busy drop itself: an utterance heard while a
    // turn runs is routed (it preempts through the bridge), never dropped.

    @Test fun `long values are capped`() {
        val long = "а".repeat(1_000)
        val line = VoiceController.logLine(VoiceJournalEntry(transcript = long, route = VoiceJournalEntry.Route.NLU,
            detail = "", outcome = VoiceJournalEntry.Outcome.OK, command = long))
        assertTrue(line.length.toString(), line.length < 500)
        assertTrue(line, '\n' !in line)
    }
}
