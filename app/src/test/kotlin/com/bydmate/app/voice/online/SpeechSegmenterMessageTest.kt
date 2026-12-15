package com.bydmate.app.voice.online

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U4: [SpeechSegmenter.endMessage] message-boundary contract.
 * Adversary angles: flush-then-increment, turn-global ids/sentenceIndex, no loss/dup across
 * boundaries, empty tail produces no clause but still advances the index.
 */
class SpeechSegmenterMessageTest {

    @Test fun `endMessage flushes the tail and increments messageIndex`() {
        val segmenter = SpeechSegmenter()
        // Feed a long first sentence so it emits immediately (message 0).
        val first = segmenter.feed("Eerste zin voor de test is lang. ")
        assertTrue(first.isNotEmpty())
        assertTrue(first.all { it.messageIndex == 0 })
        // Unterminated tail stays buffered until the boundary flushes it as message 0.
        assertTrue(segmenter.feed("tweede deel zonder punt").isEmpty())
        val tail = segmenter.endMessage()
        assertEquals(1, tail.size)
        assertEquals("tweede deel zonder punt", tail.single().text)
        assertEquals(0, tail.single().messageIndex)
        // Everything fed afterwards belongs to message 1.
        val next = segmenter.feed("Derde zin voor de test is lang. ") + segmenter.flush()
        assertTrue(next.isNotEmpty())
        assertTrue(next.all { it.messageIndex == 1 })
    }

    @Test fun `endMessage with empty buffer still advances the index`() {
        val segmenter = SpeechSegmenter()
        val first = segmenter.feed("Eerste zin voor de test is lang. ")
        assertTrue(first.isNotEmpty())
        assertTrue(segmenter.endMessage().isEmpty())
        val next = segmenter.feed("Tweede zin voor de test is lang. ") + segmenter.flush()
        assertTrue(next.isNotEmpty())
        assertTrue(next.all { it.messageIndex == 1 })
    }

    @Test fun `clause ids and sentenceIndex stay turn-global across messages`() {
        val segmenter = SpeechSegmenter()
        val first = segmenter.feed("Eerste zin voor de test. Tweede zin voor de test. ")
        val boundary = segmenter.endMessage()
        val second = segmenter.feed("Derde zin voor de test. Vierde zin voor de test. ") + segmenter.flush()
        val all = first + boundary + second
        assertEquals(all.indices.toList(), all.map { it.id })
        // sentenceIndex grows with every finished sentence, never reset by endMessage.
        assertEquals(listOf(0, 1, 2, 3), all.map { it.sentenceIndex })
        // The boundary sits between the two message pairs.
        assertEquals(listOf(0, 0, 1, 1), all.map { it.messageIndex })
    }

    @Test fun `force-split run is flushed across the message boundary without loss`() {
        // A 50-char run with no usable word boundary inside 20..40: the feed falls back
        // to the 40-char ceiling (splitting off "Kort. " alone would cut at 6, under the
        // 20-char floor), and endMessage flushes the remainder as the message tail.
        val segmenter = SpeechSegmenter()
        val run = "b".repeat(50)
        val first = segmenter.feed("Kort. $run")
        assertEquals(listOf("Kort. " + run.substring(0, 34)), first.map { it.text })
        val tail = segmenter.endMessage()
        assertEquals(listOf(run.substring(34)), tail.map { it.text })
        val all = first + tail
        assertEquals(listOf(0, 1), all.map { it.id })
        assertEquals(listOf(0, 0), all.map { it.messageIndex })
        // Reassembled with no separator: the force-split cut falls inside a
        // continuous run, so a " " join would invent a space the input never had.
        assertEquals("Kort. $run", all.joinToString("") { it.text })
        // The next message advances the index; ids and sentenceIndex stay turn-global.
        val next = segmenter.feed("Volgende zin voor de test. ") + segmenter.flush()
        assertTrue(next.isNotEmpty())
        assertTrue(next.all { it.messageIndex == 1 })
        assertEquals(listOf(0, 0, 1), (all + next).map { it.sentenceIndex })
        assertEquals((all + next).size, (all + next).map { it.id }.toSet().size)
    }

    @Test fun `no text is lost or duplicated across the boundary`() {
        val segmenter = SpeechSegmenter()
        val out = mutableListOf<SpeechClause>()
        out += segmenter.feed("Eerste zin voor de test. Tweede deel ")
        out += segmenter.endMessage()
        out += segmenter.feed("derde deel voor de test. Vierde zin voor de test. ")
        out += segmenter.flush()
        val rebuilt = out.joinToString(" ") { it.text }
        val expected = "Eerste zin voor de test. Tweede deel derde deel voor de test. Vierde zin voor de test."
        assertEquals(expected.replace(Regex("\\s+"), " "), rebuilt.replace(Regex("\\s+"), " "))
        assertEquals(out.size, out.map { it.id }.toSet().size)
    }
}
