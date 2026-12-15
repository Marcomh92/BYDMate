package com.bydmate.app.ui.overlay

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * U4: [ListeningOverlay] multi-message dialog rows.
 * Adversary angles: showMessages replaces the list, blank rows dropped, answerState tracks the
 * last row, showAnswer keeps single-answer semantics, showHeard/clearDialog reset messages.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ListeningOverlayMessagesTest {

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        ListeningOverlay.permissionCheck = { true }
        ListeningOverlay.poster = { it.run() }
        ListeningOverlay.attachWindow = { _, _ -> error("no window in this test") }
        ListeningOverlay.clearDialog()
    }

    @After
    fun tearDown() {
        ListeningOverlay.poster = { it.run() }
        ListeningOverlay.hide()
        ListeningOverlay.clearDialog()
        ListeningOverlay.attachWindow = { _, initial -> error("attachWindow not stubbed: $initial") }
        ListeningOverlay.permissionCheck = { c -> ListeningOverlay.canShow(c) }
        Dispatchers.resetMain()
    }

    @Test fun `showMessages replaces the list and syncs answerState to the last row`() {
        ListeningOverlay.showMessages(listOf("Первое.", "Второе."))
        assertEquals(listOf("Первое.", "Второе."), ListeningOverlay.messages)
        assertEquals("Второе.", ListeningOverlay.answerText)
    }

    @Test fun `showMessages drops blank rows`() {
        ListeningOverlay.showMessages(listOf("  ", "", "Ответ."))
        assertEquals(listOf("Ответ."), ListeningOverlay.messages)
        assertEquals("Ответ.", ListeningOverlay.answerText)
    }

    @Test fun `showMessages with all blank clears the block`() {
        ListeningOverlay.showMessages(listOf("Первое."))
        ListeningOverlay.showMessages(listOf(" ", ""))
        assertTrue(ListeningOverlay.messages.isEmpty())
        assertNull(ListeningOverlay.answerText)
    }

    @Test fun `showAnswer keeps single-answer semantics as one row`() {
        ListeningOverlay.showAnswer("здравствуй")
        assertEquals(listOf("здравствуй"), ListeningOverlay.messages)
        assertEquals("здравствуй", ListeningOverlay.answerText)
        ListeningOverlay.showAnswer("   ")
        assertTrue(ListeningOverlay.messages.isEmpty())
        assertNull(ListeningOverlay.answerText)
    }

    @Test fun `showHeard and clearDialog reset messages`() {
        ListeningOverlay.showMessages(listOf("старый ответ"))
        ListeningOverlay.showHeard("привет")
        assertEquals("привет", ListeningOverlay.heardText)
        assertNull(ListeningOverlay.answerText)
        assertTrue(ListeningOverlay.messages.isEmpty())

        ListeningOverlay.showMessages(listOf("новое."))
        ListeningOverlay.clearDialog()
        assertNull(ListeningOverlay.heardText)
        assertNull(ListeningOverlay.answerText)
        assertTrue(ListeningOverlay.messages.isEmpty())
    }

    @Test fun `dialog mutators are safe before show`() {
        ListeningOverlay.showHeard("x")
        ListeningOverlay.showMessages(listOf("a", "b"))
        assertEquals(listOf("a", "b"), ListeningOverlay.messages)
        assertEquals("b", ListeningOverlay.answerText)
        ListeningOverlay.clearDialog()
        assertTrue(ListeningOverlay.messages.isEmpty())
    }
}
