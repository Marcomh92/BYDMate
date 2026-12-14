package com.bydmate.app.voice.online

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the clause splitter the streaming path and the resume ledger share (A3). */
class SpeechSegmenterTest {

    private fun collect(segmenter: SpeechSegmenter, vararg deltas: String): List<SpeechClause> {
        val out = mutableListOf<SpeechClause>()
        deltas.forEach { out += segmenter.feed(it) }
        out += segmenter.flush()
        return out
    }

    @Test
    fun `a sentence terminator followed by space ends a clause at worst`() {
        val clauses = collect(SpeechSegmenter(), "Eerste zin voor de test. Tweede zin voor de test.")
        assertEquals(listOf("Eerste zin voor de test.", "Tweede zin voor de test."), clauses.map { it.text })
    }

    @Test
    fun `concatenating clause texts reproduces the fed text exactly`() {
        val original = "Eerst dit allemaal doen, dan dat doen. Daarna nog iets heel anders proberen!"
        val clauses = collect(SpeechSegmenter(), original)
        assertTrue("expected more than one clause, got $clauses", clauses.size > 1)
        val rebuilt = clauses.joinToString(" ") { it.text }
        val normalized = original.trim().replace(Regex("\\s+"), " ")
        assertEquals(normalized, rebuilt)
    }

    @Test
    fun `concatenation is exact across split feeds and newlines`() {
        val segmenter = SpeechSegmenter()
        val out = mutableListOf<SpeechClause>()
        out += segmenter.feed("Eerste zin voor de test\nTweede zin")
        out += segmenter.feed(" voor de test. Derde zin voor de test!")
        out += segmenter.flush()
        val rebuilt = out.joinToString(" ") { it.text }
        val normalized = "Eerste zin voor de test\nTweede zin voor de test. Derde zin voor de test!"
            .trim().replace(Regex("\\s+"), " ")
        assertEquals(normalized, rebuilt)
        out.forEach { assertTrue("clause over 40 chars: '${it.text}'", it.text.length <= 40) }
    }

    @Test
    fun `clauses never exceed 40 chars and never split words when a boundary fits`() {
        val clauses = collect(
            SpeechSegmenter(),
            "Dit is een vrij lange Nederlandse zin zonder enig leesteken erin te vinden",
        )
        assertTrue(clauses.size > 1)
        clauses.forEach {
            assertTrue("clause over 40 chars: '${it.text}'", it.text.length <= 40)
            assertTrue("clause under 20 chars: '${it.text}'", it.text.length >= 20)
        }
        val rebuilt = clauses.joinToString(" ") { it.text }
        assertEquals(
            "Dit is een vrij lange Nederlandse zin zonder enig leesteken erin te vinden",
            rebuilt,
        )
    }

    @Test
    fun `a clause shorter than 20 chars accumulates instead of emitting a fragment`() {
        val segmenter = SpeechSegmenter()
        assertTrue(segmenter.feed("Kort. ").isEmpty())
        val clauses = segmenter.feed("Dit is een langere tweede zin.") + segmenter.flush()
        assertEquals(listOf("Kort. Dit is een langere tweede zin."), clauses.map { it.text })
    }

    @Test
    fun `decimal numbers never split a clause`() {
        val clauses = collect(SpeechSegmenter(), "De temperatuur is 22.5 graden. Dat is best warm.")
        assertEquals(
            listOf("De temperatuur is 22.5 graden.", "Dat is best warm."),
            clauses.map { it.text },
        )
    }

    @Test
    fun `common abbreviations and single-letter initials never split a clause`() {
        val segmenter = SpeechSegmenter()
        val clauses = segmenter.feed("Neem contact op met dhr. Jansen van de firma. Hij weet ervan.") +
            segmenter.flush()
        assertEquals(2, clauses.size)
        // No boundary right after the abbreviation: its sentence stays attached.
        assertTrue(clauses[0].text.contains("dhr. Jansen"))
        assertEquals(
            "Neem contact op met dhr. Jansen van de firma. Hij weet ervan.",
            clauses.joinToString(" ") { it.text },
        )
        val initials = collect(SpeechSegmenter(), "A. Jansen komt later op de avond langs. Tot dan.")
        assertEquals(2, initials.size)
        assertTrue(initials[0].text.startsWith("A. Jansen"))
    }

    @Test
    fun `a comma ends a long clause at the word boundary`() {
        val clauses = collect(SpeechSegmenter(), "Eerst dit allemaal doen, dan dat doen en klaar.")
        assertEquals(listOf("Eerst dit allemaal doen,", "dan dat doen en klaar."), clauses.map { it.text })
    }

    @Test
    fun `a provisional first clause is emitted before any terminator on streaming input`() {
        val segmenter = SpeechSegmenter()
        // 52 chars, no terminator: past the 40-char ceiling the head must go out now so
        // synthesis can start while the sentence is still streaming in. The split keeps
        // the word boundary, so the head is the 26-char first word.
        val early = segmenter.feed("abcdefghijklmnopqrstuvwxyz abcdefghijklmnopqrstuvwxy")
        assertEquals(1, early.size)
        assertEquals("abcdefghijklmnopqrstuvwxyz", early[0].text)
        val rest = early + segmenter.flush()
        assertEquals(
            "abcdefghijklmnopqrstuvwxyz abcdefghijklmnopqrstuvwxy",
            rest.joinToString(" ") { it.text },
        )
    }

    @Test
    fun `nothing is emitted before the ceiling without a qualifying boundary`() {
        val segmenter = SpeechSegmenter()
        assertTrue(segmenter.feed("nog geen leesteken hier").isEmpty())
        assertEquals(listOf("nog geen leesteken hier"), segmenter.flush().map { it.text })
    }

    @Test
    fun `char offsets map each clause back onto the fed text`() {
        val original = "Eerste zin voor de test. Tweede zin voor de test."
        val segmenter = SpeechSegmenter()
        val clauses = segmenter.feed(original) + segmenter.flush()
        clauses.forEach {
            assertEquals(it.text, original.substring(it.charStart, it.charEnd))
        }
        assertEquals(0, clauses.first().charStart)
        assertEquals(original.length, clauses.last().charEnd)
    }

    @Test
    fun `sentence index advances only on sentence terminators`() {
        val clauses = collect(
            SpeechSegmenter(),
            "Eerst dit allemaal doen, dan dat. Daarna nog iets anders doen. En een derde.",
        )
        // The comma ends a clause without advancing; the over-short "dan dat." merges
        // into the next clause, which keeps its starting sentence; the period advances
        // exactly once for whatever follows.
        assertEquals(
            listOf("Eerst dit allemaal doen,", "dan dat. Daarna nog iets anders doen.", "En een derde."),
            clauses.map { it.text },
        )
        assertEquals(listOf(0, 0, 1), clauses.map { it.sentenceIndex })
    }

    @Test
    fun `flush on an empty segmenter returns nothing`() {
        assertTrue(SpeechSegmenter().flush().isEmpty())
    }

    @Test
    fun `a long digit run force-splits at the ceiling instead of shredding single chars`() {
        // Regression for BUG-006 (fixed; see known_issues/fixed/): the digit walk in
        // forceSplit used to run to cut=1 on a pure digit run, emitting one clause per
        // digit. It now falls back to the maxChars ceiling — one mid-number cut per window.
        val digits = "1234567890".repeat(5) // 50 digits, no word boundary inside
        val clauses = collect(SpeechSegmenter(), "Bel $digits nu")
        assertEquals(
            listOf("Bel", digits.substring(0, 40), digits.substring(40) + " nu"),
            clauses.map { it.text },
        )
        clauses.forEach { assertTrue("clause over 40 chars: '${it.text}'", it.text.length <= 40) }
        assertTrue(
            "digit run shredded into single chars: $clauses",
            clauses.none { it.text.length <= 1 },
        )
    }

    @Test
    fun `a glued prefix digit run force-splits at the ceiling`() {
        // Regression for the BUG-006 widening: a sign glued to the run ("-50 digits") must
        // not defeat the ceiling fallback either — buffer[1] is a digit, so cut=1 gives way
        // to maxChars instead of shredding.
        val digits = "1234567890".repeat(5) // 50 digits glued to a minus sign
        val clauses = collect(SpeechSegmenter(), "-$digits")
        assertEquals(
            listOf("-" + digits.substring(0, 39), digits.substring(39)),
            clauses.map { it.text },
        )
        clauses.forEach { assertTrue("clause over 40 chars: '${it.text}'", it.text.length <= 40) }
        assertTrue(
            "digit run shredded into single chars: $clauses",
            clauses.none { it.text.length <= 1 },
        )
    }

    @Test
    fun `every boundary character emits a provisional clause on streaming input`() {
        // Each boundary below fires a provisional head without waiting for a sentence
        // terminator, so synthesis can start while the sentence is still streaming.
        listOf('?', '!', ',', ';', ':', '—', '–', '…').forEach { boundary ->
            val segmenter = SpeechSegmenter()
            val head = "12345678901234567890$boundary"
            val early = segmenter.feed(head + " rest van de tekst volgt")
            assertEquals("boundary '$boundary'", listOf(head), early.map { it.text })
            val rest = segmenter.flush()
            assertEquals("boundary '$boundary'", listOf("rest van de tekst volgt"), rest.map { it.text })
        }
    }

    @Test
    fun `a trailing boundary emits on the next delta, not the delta that completes it`() {
        // A boundary at the very end of the buffer is not provisional: the sentence may
        // still continue the same clause. The emission fires once text follows it.
        val segmenter = SpeechSegmenter()
        val deltas = "12345678901234567890123, ".toList().map { it.toString() }
        deltas.forEachIndexed { index, delta ->
            val out = segmenter.feed(delta)
            if (index < deltas.size - 1) {
                assertTrue("delta ${index + 1} must stay silent", out.isEmpty())
            } else {
                // The 25th delta (the space after the comma) releases the provisional head.
                assertEquals(listOf("12345678901234567890123,"), out.map { it.text })
            }
        }
        // Only the separating space is left buffered: the flush emits nothing.
        assertTrue(segmenter.flush().isEmpty())
    }

    @Test
    fun `flush re-arms the segmenter for the next streamed sentence`() {
        // A flush must leave no stuck state: the next feed streams provisionally again.
        val segmenter = SpeechSegmenter()
        assertEquals(
            listOf("Eerste zin voor de test."),
            segmenter.feed("Eerste zin voor de test. ").map { it.text },
        )
        assertTrue(segmenter.flush().isEmpty())
        assertEquals(
            listOf("Tweede zin voor de test."),
            segmenter.feed("Tweede zin voor de test. ").map { it.text },
        )
        assertTrue(segmenter.flush().isEmpty())
    }

    @Test
    fun `a terminator at the ceiling still waits for the text that follows it`() {
        // 39 chars plus '.': the dot is at the very end, so the clause is not
        // provisional mid-stream — but the flush keeps the terminator attached.
        val segmenter = SpeechSegmenter()
        val head = "a".repeat(39) + "."
        assertTrue(segmenter.feed(head).isEmpty())
        assertEquals(listOf(head), segmenter.flush().map { it.text })
    }

    @Test
    fun `a terminator past the ceiling force-splits the head and flushes the dot`() {
        // 40 chars plus '.': the head no longer fits, so the feed emits the 40-char
        // head now and the lone dot comes out of the flush — never lost.
        val segmenter = SpeechSegmenter()
        val head = "a".repeat(40)
        assertEquals(listOf(head), segmenter.feed(head + ".").map { it.text })
        assertEquals(listOf("."), segmenter.flush().map { it.text })
    }

    @Test
    fun `a 41-char feed splits at 40 with the single remainder from the flush`() {
        val segmenter = SpeechSegmenter()
        assertEquals(listOf("a".repeat(40)), segmenter.feed("a".repeat(41)).map { it.text })
        assertEquals(listOf("a"), segmenter.flush().map { it.text })
    }

    @Test
    fun `invalid segmenter bounds are rejected`() {
        val zeroMin = assertThrows(IllegalArgumentException::class.java) {
            SpeechSegmenter(minChars = 0)
        }
        assertTrue(zeroMin.message!!.contains("invalid segmenter bounds"))
        val inverted = assertThrows(IllegalArgumentException::class.java) {
            SpeechSegmenter(minChars = 30, maxChars = 20)
        }
        assertTrue(inverted.message!!.contains("invalid segmenter bounds"))
    }

    @Test
    fun `forced split never separates two digits`() {
        val clauses = collect(SpeechSegmenter(), "het jaar 2026202620262026202620262026 telt acht cijfers extra")
        clauses.forEach { assertTrue("clause over 40 chars: '${it.text}'", it.text.length <= 40) }
        assertEquals(
            "het jaar 2026202620262026202620262026 telt acht cijfers extra",
            clauses.joinToString(" ") { it.text },
        )
    }
}
