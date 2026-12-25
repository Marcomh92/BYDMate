package com.bydmate.app.assistant.services

import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.assistant.core.MessagesAiText
import com.bydmate.app.assistant.core.PhoneContentPolicy
import com.bydmate.app.assistant.core.TurnDriverInput
import com.bydmate.app.assistant.core.VisibleStripKind
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.fakes.realTools
import com.bydmate.app.assistant.initiative.Initiative
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.assistant.testkit.P2Harness
import com.bydmate.app.ui.assistant.strip.StripSpec
import com.bydmate.app.voice.VoiceLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Take-over fixes of the messages lane (C4, D2..D5, L7, L8, L10), each through the real
 * [MessagesService] and Stage of [MessagesServiceHarness].
 */
class MessagesTakeoverTest : MessagesServiceHarness() {

    private fun replyInitiatives() =
        submitted.filter { it.kind == InitiativeKind.MESSAGE_READING && it.readOut == null }

    private fun postAndAwait(text: String = "Ik ben er om acht uur", canMarkRead: Boolean = false) {
        post(thread(canMarkRead = canMarkRead, messages = listOf(msg(text))))
        awaitListed()
    }

    private fun backlog() = listOf(
        thread(threadId = "th1", messages = listOf(msg("Een"))),
        thread(threadId = "th2", sender = "Jan", messages = listOf(msg("Twee", from = "Jan"))),
    )

    // --- C4: only message text is third-party content ---

    @Test
    fun `C4 event lines without message text and the reply prompt are phone content`() {
        settings.setMessagesAiText(MessagesAiText.ON_REQUEST)
        check(activeFlow.tryEmit(backlog()))
        post(thread(threadId = "th3", group = true, title = "Familie", sender = null, messages = listOf(msg("Drie"))))
        awaitListed(count = 3)
        val ref = listed().first().ref
        assertTrue(service.readAloud(ref))
        fireDrained()
        assertTrue(service.dismiss(ref))

        assertEquals("backlog, arrival, played, dismissed: $events", 4, events.size)
        assertEquals(List(4) { ContentOrigin.PHONE }, eventOrigins.toList())
        assertEquals(ContentOrigin.PHONE, replyInitiatives().single().origin)
    }

    @Test
    fun `C4 event lines that carry message text stay third-party`() {
        settings.setMessagesAiText(MessagesAiText.ALWAYS)
        check(activeFlow.tryEmit(backlog()))
        post(thread(threadId = "th3", sender = "Piet", messages = listOf(msg("Drie", from = "Piet"))))
        awaitListed(count = 3)
        assertTrue(service.readAloud(listed().first().ref))
        fireDrained()

        assertEquals("backlog, arrival, played: $events", 3, events.size)
        assertEquals(List(3) { ContentOrigin.THIRD_PARTY }, eventOrigins.toList())
    }

    // --- D2: last-off is compared on the phone clock ---

    @Test
    fun `D2 a car clock three hours ahead does not hide messages sent after switch-off`() {
        settings.setLastOffAtMs(T0 + 3 * 3_600_000L) // car-clock stamp, for the car's own use
        settings.setLastOffPhoneMs(T0)
        wallNow = T0 + 60_000L
        post(
            thread(
                threadId = "th1",
                messages = listOf(msg("voor", tsMs = T0 - 1_000L), msg("na", tsMs = T0 + 30_000L)),
            ),
        )
        check(
            activeFlow.tryEmit(
                listOf(thread(threadId = "th2", sender = "Jan", messages = listOf(msg("ook na", from = "Jan", tsMs = T0 + 40_000L)))),
            ),
        )
        awaitListed(count = 2)

        assertEquals(listOf(1, 1), service.unread(wallNow).map { it.unreadCount })
        assertEquals(2, specs.size)
    }

    // --- D3: the engine may call back into the inbox while an initiative is submitted ---

    /**
     * Models the engine tick on another thread during `submit`: it asks whether the initiative is
     * still valid and the inbox is cleared. Returns the initiative and whether that thread finished.
     */
    private fun submitWhileAnotherThreadUsesTheInbox(trigger: () -> Unit): Pair<Initiative, Boolean> {
        var seen: Initiative? = null
        var finished = false
        var cancelledDuringSubmit = 0
        submitHook = { initiative ->
            seen = initiative
            val other = Thread {
                initiative.isStillValid?.invoke()
                initiative.readOut?.isStillValid?.invoke()
                service.clearLinkContent()
            }.apply {
                isDaemon = true
                start()
            }
            other.join(5_000)
            finished = !other.isAlive
            cancelledDuringSubmit = cancelled.size
        }
        trigger()
        P2Harness.awaitTrue { seen != null && cancelled.size > cancelledDuringSubmit }
        val initiative = checkNotNull(seen)
        assertTrue(
            "cleared during the submit, so it must be cancelled after the engine accepted it: $cancelled",
            initiative.id in cancelled.drop(cancelledDuringSubmit),
        )
        return initiative to finished
    }

    @Test
    fun `D3 submitting an auto read does not hold the inbox lock and a clear still cancels it`() {
        settings.setMessagesAutoRead(true)

        val (_, finished) = submitWhileAnotherThreadUsesTheInbox {
            post(thread(messages = listOf(msg("Lees mij voor"))))
        }

        assertTrue("the engine thread deadlocked on the inbox lock", finished)
    }

    @Test
    fun `D3 submitting the reply prompt does not hold the inbox lock and a clear still cancels it`() {
        postAndAwait()
        assertTrue(service.readAloud(listed().single().ref))

        val (initiative, finished) = submitWhileAnotherThreadUsesTheInbox { fireDrained() }

        assertEquals(InitiativeKind.MESSAGE_READING, initiative.kind)
        assertTrue("the engine thread deadlocked on the inbox lock", finished)
    }

    // --- D4: "Reply?" expires although the engine never drops a P1 item by age ---

    @Test
    fun `D4 the reply prompt stops being valid thirty seconds after the read-out`() {
        postAndAwait()
        assertTrue(service.readAloud(listed().single().ref))
        fireDrained()
        val prompt = replyInitiatives().single()

        wallNow += 29_999L
        assertTrue(prompt.isStillValid?.invoke() == true)
        wallNow += 1L
        assertFalse("asked out of nowhere after a long hold", prompt.isStillValid?.invoke() == true)
    }

    // --- D5: an unknown number on the strip never reaches the request ---

    @Test
    fun `D5 the screen context of a strip from an unknown number holds no full number`() {
        val number = "+31612345678"
        val assembler = RunnerFixture(realTools(FakePorts())).assembler
        val strips = listOf(
            StripSpec.message(settings = null, sender = number, ref = "t1"),
            StripSpec(kind = VisibleStripKind.MISSED_CALL, sender = number),
        )

        for (spec in strips) {
            val message = assembler.turnMessage(
                TurnDriverInput.Utterance("wie was dat?"),
                strip = spec.visibleEntry(),
            )

            assertTrue("the strip is in the request: $message", message.contains("strip"))
            // H2: a strip on screen alone makes the turn phone content.
            assertTrue(PhoneContentPolicy.contextCarriesPhoneData(message))
            assertFalse("full number sent to the model: $message", message.contains("612345678"))
            assertEquals("the drawn strip keeps the number", number, spec.sender)
        }
    }

    // --- L7: Play with nothing left to read ---

    private fun startOtherSpeech(): Pair<Int, Int> {
        assertTrue(stage.announceAppPhrase("Het is achttien graden."))
        return speech.stopCalls to speech.handles.size
    }

    @Test
    fun `L7 play on the backlog strip after its chats were dismissed interrupts nothing`() {
        check(activeFlow.tryEmit(backlog()))
        P2Harness.awaitTrue { specs.size == 1 }
        val refs = listed().map { it.ref }
        refs.forEach { assertTrue(service.dismiss(it)) }
        hiddenRefs.clear()
        val (stops, handles) = startOtherSpeech()

        specs.single().onPlay?.invoke()

        assertEquals("running speech is not interrupted", stops, speech.stopCalls)
        assertEquals("nothing new is spoken", handles, speech.handles.size)
        assertEquals("the stale strip is removed", refs.map { it.value }.toSet(), hiddenRefs.toSet())
    }

    @Test
    fun `L7 play on the strip of an expired chat interrupts nothing`() {
        postAndAwait()
        wallNow = T0 + 61 * 60_000L
        val (stops, handles) = startOtherSpeech()

        specs.single().onPlay?.invoke()

        assertEquals(stops, speech.stopCalls)
        assertEquals(handles, speech.handles.size)
        assertEquals(listOf("t1"), hiddenRefs.toList())
    }

    // --- L8 and L10: read-outs that never read the message ---

    @Test
    fun `L8 with spoken output off the offline voice is not reported missing`() {
        settings.setMessagesOfflineVoice(true)
        speech.enabled = false
        postAndAwait()

        assertFalse(service.readAloud(listed().single().ref))

        val missing = PhraseCatalog().offlineVoiceMissing(VoiceLanguage.EN)
        assertFalse("nothing is missing: ${transcript.replyLines}", missing in transcript.replyLines)
    }

    @Test
    fun `L10 the another alphabet phrase leaves the message unread here and on the phone`() {
        settings.setVoiceLanguage(VoiceLanguage.NL)
        settings.setMessagesOfflineVoice(true)
        settings.setMessagesPlayMarksRead(true)
        postAndAwait(text = "Привет, я опоздаю", canMarkRead = true)
        val ref = listed().single().ref

        assertTrue(service.readAloud(ref))
        fireDrained()

        assertEquals(1, service.unread(wallNow).single().unreadCount)
        assertFalse(events.any { it == "message ${ref.value} played" })
        assertTrue("never read, so not marked read on the phone: $markReadCalls", markReadCalls.isEmpty())
        assertTrue(replyInitiatives().isEmpty())
    }

    private companion object {
        /** The harness's start time (its fake clock and default message stamps use it). */
        const val T0: Long = 1_785_000_000_000L
    }
}
