package com.bydmate.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SentenceChunkerTest {

    @Test
    fun `two sentences split on terminator plus space`() {
        val c = SentenceChunker()
        val out = c.feed("Заряд 80 процентов. Хватит до Минска.")
        assertEquals(listOf("Заряд 80 процентов."), out)
        assertEquals("Хватит до Минска.", c.flush())
    }

    @Test
    fun `decimal number does not split`() {
        val c = SentenceChunker()
        val out = c.feed("Температура 22.5 градуса. Тепло.")
        assertEquals(listOf("Температура 22.5 градуса."), out)
        assertEquals("Тепло.", c.flush())
    }

    @Test
    fun `char by char feeding emits sentence once boundary is complete`() {
        val c = SentenceChunker()
        val collected = mutableListOf<String>()
        "Да. Нет.".forEach { ch -> collected += c.feed(ch.toString()) }
        assertEquals(listOf("Да."), collected)
        assertEquals("Нет.", c.flush())
    }

    @Test
    fun `newline is a boundary`() {
        val c = SentenceChunker()
        val out = c.feed("Первая строка\nВторая строка")
        assertEquals(listOf("Первая строка"), out)
        assertEquals("Вторая строка", c.flush())
    }

    @Test
    fun `terminator run stays together`() {
        val c = SentenceChunker()
        val out = c.feed("Правда?! Да. ")
        assertEquals(listOf("Правда?!", "Да."), out)
        assertNull(c.flush())
    }

    @Test
    fun `ellipsis char is a terminator`() {
        val c = SentenceChunker()
        val out = c.feed("Подожди… Сейчас проверю.")
        assertEquals(listOf("Подожди…"), out)
        assertEquals("Сейчас проверю.", c.flush())
    }

    @Test
    fun `flush on empty buffer returns null and resets`() {
        val c = SentenceChunker()
        c.feed("Готово. ")
        assertNull(c.flush())
    }

    // --- Round A: Arabic question mark ---

    @Test
    fun `arabic question mark terminates a sentence like ascii question mark`() {
        val c = SentenceChunker()
        val out = c.feed("هل أفتح النافذة؟ حسنا")
        assertEquals(listOf("هل أفتح النافذة؟"), out)
        assertEquals("حسنا", c.flush())
    }

    // --- Provisional first clause: synthesis starts before the first sentence terminator ---

    @Test
    fun `a comma ends a provisional first clause once the buffer passes 24 chars`() {
        val c = SentenceChunker()
        val out = c.feed("First part of the answer, continued later without end")
        // The boundary char stays on the emitted clause, like a sentence that arrived mid-reply.
        assertEquals(listOf("First part of the answer,"), out)
        assertEquals("continued later without end", c.flush())
    }

    @Test
    fun `no provisional clause is emitted before the 24-char trigger without a qualifying boundary`() {
        val c = SentenceChunker()
        assertEquals(emptyList<String>(), c.feed("Hi, this is a much longer sentence without end"))
        assertEquals("Hi, this is a much longer sentence without end", c.flush())
    }

    @Test
    fun `a boundary before index 6 never splits a provisional clause`() {
        val c = SentenceChunker()
        assertEquals(emptyList<String>(), c.feed("Hi, there"))
        assertEquals("Hi, there", c.flush())
    }

    @Test
    fun `the provisional split applies only before the first emission`() {
        val c = SentenceChunker()
        val out = c.feed("Done. Next part, continued long after the stop.")
        assertEquals(listOf("Done."), out)
        assertEquals("Next part, continued long after the stop.", c.flush())
    }

    @Test
    fun `the 24-char trigger is exclusive on both sides`() {
        // Exactly 24 chars: no provisional clause even with a qualifying comma.
        val c = SentenceChunker()
        assertEquals(emptyList<String>(), c.feed("Abcdef, ghijklmnopqrsuv "))
        // One char more tips the buffer over the trigger: the comma clause goes out.
        assertEquals(listOf("Abcdef,"), c.feed("x"))
        assertEquals("ghijklmnopqrsuv x", c.flush())
    }

    @Test
    fun `a boundary at index 5 never splits but index 6 does`() {
        val early = SentenceChunker()
        assertEquals(emptyList<String>(), early.feed("12345, abcdefghijklmnopqr"))
        assertEquals("12345, abcdefghijklmnopqr", early.flush())
        val late = SentenceChunker()
        assertEquals(listOf("123456,"), late.feed("123456, abcdefghijklmnopq"))
        assertEquals("abcdefghijklmnopq", late.flush())
    }

    @Test
    fun `every provisional boundary fires once the buffer passes 24 chars`() {
        listOf(',', ';', ':', '—', '–').forEach { boundary ->
            val c = SentenceChunker()
            val head = "12345678901234567890$boundary"
            assertEquals("boundary '$boundary'", listOf(head), c.feed(head + " abcd"))
            assertEquals("boundary '$boundary'", "abcd", c.flush())
        }
    }

    @Test
    fun `char by char feeding fires the provisional clause on the 25th delta`() {
        // 6 digits, a comma, a space, then 17 digits: the comma sits at index 6 with
        // whitespace after it, but the 24-char trigger only trips on the 25th delta.
        val c = SentenceChunker()
        val deltas = ("123456, " + "12345678901234567").toList().map { it.toString() }
        assertEquals(25, deltas.size)
        val collected = mutableListOf<String>()
        deltas.forEachIndexed { index, delta ->
            val out = c.feed(delta)
            if (index < deltas.size - 1) {
                assertTrue("delta ${index + 1} must stay silent", out.isEmpty())
            } else {
                assertEquals(listOf("123456,"), out)
            }
            collected += out
        }
        assertEquals(listOf("123456,"), collected)
        assertEquals("12345678901234567", c.flush())
    }

    @Test
    fun `flush re-arms the provisional split for the next streamed sentence`() {
        val c = SentenceChunker()
        assertEquals(listOf("Done."), c.feed("Done. "))
        assertNull(c.flush())
        // firstEmitted reset: the next sentence goes provisional again, not silent.
        assertEquals(listOf("Next part,"), c.feed("Next part, continued long after."))
        assertEquals("continued long after.", c.flush())
    }
}
