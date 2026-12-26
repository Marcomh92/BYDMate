package com.bydmate.app.assistant.stage

import com.bydmate.app.assistant.cards.CardSpec
import com.bydmate.app.assistant.cards.ConfirmationAction
import com.bydmate.app.assistant.cards.ConfirmationCard
import com.bydmate.app.assistant.cards.ConfirmationCardButton
import com.bydmate.app.assistant.cards.MessageCard
import com.bydmate.app.assistant.cards.MessageCardContent
import com.bydmate.app.assistant.cards.MessageCardLine
import com.bydmate.app.assistant.cards.MessageImage
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ListeningHint
import com.bydmate.app.assistant.core.VisibleCardKind
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.SensitiveActionKind
import com.bydmate.app.assistant.testkit.FakeCardSurface
import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.testkit.RecordingListening
import com.bydmate.app.assistant.testkit.RecordingTranscript
import com.bydmate.app.assistant.testkit.VirtualStageScheduler
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.VoiceRecording
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C-5 (plan sections 3.2 and 3.3): [Stage.startMessageReadOut] and the message card.
 *
 * Adversary angles: a card shown before the first audio or never released, a result reported
 * twice, not at all or for a read-out that never started, the wrong interruption cause, a failed
 * recording hidden behind "finished", message text escaping into anything but speech and the
 * card, and an image or a new line landing on a card that is gone.
 */
@Suppress("LargeClass") // one read-out scenario per test over one fixture
class StageMessageReadOutTest {

    /** One speech queue: keeps what was queued, in order; the test drives its audio events. */
    private class Queue(
        private val listener: SpeechEventListener,
        private val isRecordingAccepted: Boolean,
        private val onFinish: (Queue) -> Unit,
    ) : SpeechQueueHandle {
        val log = ArrayList<Any>()

        override fun enqueue(text: String): Boolean {
            log += text
            return true
        }

        override fun enqueueRecording(recording: VoiceRecording): Boolean {
            if (isRecordingAccepted) log += recording
            return isRecordingAccepted
        }

        override fun endMessage() {
            log += END
        }

        override fun finish() = onFinish(this)

        fun start(id: Int) = listener.onMessageAudioStart(id)
        fun end(id: Int) = listener.onMessageAudioEnd(id)
        fun fail(id: Int) = listener.onMessageAudioFailed(id)
        fun drain() = listener.onDrained()

        /** Every message heard from start to end, then the drain. */
        fun playAll(count: Int) {
            repeat(count) {
                start(it)
                end(it)
            }
            drain()
        }
    }

    private class Speech : StageSpeech {
        val queues = ArrayList<Queue>()
        var isAvailable = true
        var isRecordingAccepted = true
        var stopCalls = 0
        var onFinish: (Queue) -> Unit = {}

        override fun start(listener: SpeechEventListener): SpeechQueueHandle? {
            if (!isAvailable) return null
            return Queue(listener, isRecordingAccepted, onFinish).also { queues += it }
        }

        override fun stop() {
            stopCalls++
        }

        val queue: Queue get() = queues.last()
    }

    private class UpdatingSurface(val fake: FakeCardSurface = FakeCardSurface()) : CardSurface by fake {
        val updates = ArrayList<CardSpec>()

        override fun updateCard(card: CardSpec) {
            updates += card
        }
    }

    private class Fixture {
        val mono = FakeClock(startMs = 0L)
        val scheduler = VirtualStageScheduler(mono)
        val speech = Speech()
        val surface = UpdatingSurface()
        val transcript = RecordingTranscript()
        val listening = RecordingListening()
        val settings = AssistantSettings(FakeSharedPreferences()).also { it.setVoiceLanguage(VoiceLanguage.EN) }
        var isCallActive = false
        val surfaceEvents = ArrayList<SurfaceEvent>()
        val spoken = ArrayList<String>()
        val results = ArrayList<MessageReadOutResult>()
        val stage = Stage(
            settings = settings,
            speech = speech,
            cardSurface = surface,
            scheduler = scheduler,
            transcript = transcript,
            listeningOutput = listening,
            onSurfaceEvent = { surfaceEvents += it },
            onReplySpoken = { spoken += it },
            onReplyDisplayed = { spoken += it },
            clock = mono::nowMs,
            wallClock = mono::nowMs,
            callActive = { isCallActive },
        )

        fun read(readOut: MessageReadOut): MessageReadOutTicket =
            stage.startMessageReadOut(readOut) { results += it }

        val shown: List<MessageCard> get() = surface.fake.shownCards.filterIsInstance<MessageCard>()
        val hidden: List<Pair<String, CardHideReason>> get() = surface.fake.hidden
        val queue: Queue get() = speech.queue

        fun advance(ms: Long) = scheduler.advance(ms)
    }

    private val recording = VoiceRecording(SECRET_BYTES, "audio/ogg")

    private fun content(vararg texts: String = arrayOf("$SECRET one")) = MessageCardContent(
        sender = "Anna",
        app = "WhatsApp",
        sentAtMs = 1_000L,
        lines = texts.map { MessageCardLine(it) },
        ref = EntityRef.of(EntityKind.THREAD, 3),
    )

    private fun readOut(
        vararg parts: ReadOutPart = arrayOf(ReadOutPart.Speech("Anna says $SECRET")),
        card: MessageCardContent? = content(),
        hint: ListeningHint? = null,
    ) = MessageReadOut(parts.toList(), DISPLAYED, card, hint)

    private fun voiceReadOut(card: MessageCardContent? = content()) = readOut(
        ReadOutPart.Speech("Anna sent a voice message."),
        ReadOutPart.Recording(recording),
        card = card,
    )

    private fun confirmationCard() = ConfirmationCard(
        id = "k9",
        title = "Send the reply?",
        targetLine = "Anna",
        buttons = listOf(
            ConfirmationCardButton("Send", ConfirmationAction.Confirm()),
            ConfirmationCardButton("Cancel", ConfirmationAction.Cancel),
        ),
        action = SensitiveActionKind.MESSAGE_WRITE,
        target = ActionTarget.Entity(EntityRef.of(EntityKind.THREAD, 3)),
    )

    private fun Fixture.normalCardTimeMs(): Long = requireNotNull(settings.cardTtlMs(false))

    // --- Speech: order, start, what is reported ---

    @Test
    fun `parts are queued in order as one batch with the recording between the speech`() {
        val f = Fixture()

        f.read(
            readOut(
                ReadOutPart.Speech("before"),
                ReadOutPart.Speech("   "),
                ReadOutPart.Recording(recording),
                ReadOutPart.Speech("after"),
            ),
        )

        assertEquals(1, f.speech.queues.size)
        assertEquals(listOf("before", END, recording, END, "after"), f.queue.log)
    }

    @Test
    fun `a read-out with only blank parts is not started and reports nothing`() {
        val f = Fixture()

        val ticket = f.read(readOut(ReadOutPart.Speech(""), ReadOutPart.Speech(" \n ")))

        assertEquals(MessageReadOutStart.SPEECH_UNAVAILABLE, ticket.start)
        assertNull(ticket.cardId)
        assertTrue(f.speech.queues.isEmpty())
        assertTrue(f.shown.isEmpty())
        assertTrue(f.results.isEmpty())
    }

    @Test
    fun `finished is reported once and only after the last audio was heard`() {
        val f = Fixture()
        f.read(voiceReadOut())
        f.queue.start(0)
        f.queue.end(0)
        f.queue.start(1)
        assertTrue("the recording still plays", f.results.isEmpty())

        f.queue.end(1)
        f.queue.drain()
        f.queue.drain()
        f.stage.interrupt()
        f.stage.onSessionEnded()

        assertEquals(listOf(MessageReadOutResult.FINISHED), f.results)
    }

    @Test
    fun `a queue that plays everything from inside finish still reports finished once`() {
        val f = Fixture()
        f.speech.onFinish = { it.playAll(1) }

        val ticket = f.read(readOut())

        assertEquals(MessageReadOutStart.STARTED, ticket.start)
        assertEquals(listOf(MessageReadOutResult.FINISHED), f.results)
        assertEquals(listOf(ticket.cardId), f.shown.map { it.id })
    }

    @Test
    fun `every way of stopping a read-out reports its cause exactly once`() {
        val stops: List<Triple<String, MessageReadOutResult, (Fixture) -> Unit>> = listOf(
            Triple("barge-in", MessageReadOutResult.INTERRUPTED_BY_SPEECH) { it.stage.interrupt() },
            Triple("call interrupt", MessageReadOutResult.INTERRUPTED_BY_CALL) { it.stage.interrupt(forCall = true) },
            Triple("stop", MessageReadOutResult.INTERRUPTED_BY_SPEECH) { it.stage.stopMessageReadOut() },
            Triple("session end", MessageReadOutResult.INTERRUPTED_BY_SPEECH) { it.stage.onSessionEnded() },
            Triple("new turn", MessageReadOutResult.INTERRUPTED_BY_SPEECH) {
                it.stage.onTurnStarted(com.bydmate.app.assistant.core.TurnOrigin.VOICE)
            },
            Triple("next read-out", MessageReadOutResult.INTERRUPTED_BY_SPEECH) {
                it.stage.startMessageReadOut(readOut(card = null)) {}
            },
            Triple("speech taken during a call", MessageReadOutResult.INTERRUPTED_BY_CALL) {
                it.isCallActive = true
                it.stage.announceButtonConfirmation(ButtonConfirmation.StopAdded)
            },
        )
        stops.forEach { (name, expected, stop) ->
            val f = Fixture()
            f.read(readOut())
            val queue = f.queue
            queue.start(0)

            stop(f)
            queue.end(0)
            queue.drain()
            f.stage.interrupt()

            assertEquals(name, listOf(expected), f.results)
        }
    }

    @Test
    fun `a queue that drains without any audio reports not spoken and shows no card`() {
        val f = Fixture()
        f.read(readOut())

        f.queue.drain()
        f.queue.drain()

        assertEquals(listOf(MessageReadOutResult.NOT_SPOKEN), f.results)
        assertTrue(f.shown.isEmpty())
    }

    @Test
    fun `a recording that cannot be played reports unplayable after the other parts were spoken`() {
        val f = Fixture()
        f.read(
            readOut(
                ReadOutPart.Speech("before"),
                ReadOutPart.Recording(recording),
                ReadOutPart.Speech("after"),
            ),
        )
        f.queue.start(0)
        f.queue.end(0)
        f.queue.fail(1)
        assertTrue("the last part is still to come", f.results.isEmpty())
        f.queue.start(2)
        f.queue.end(2)

        f.queue.drain()

        assertEquals(listOf(MessageReadOutResult.UNPLAYABLE), f.results)
    }

    @Test
    fun `a queue that refuses the recording reports unplayable`() {
        val f = Fixture()
        f.speech.isRecordingAccepted = false
        f.read(voiceReadOut())
        f.queue.start(0)
        f.queue.end(0)

        f.queue.drain()

        assertEquals(listOf(MessageReadOutResult.UNPLAYABLE), f.results)
    }

    @Test
    fun `a failed recording that is then interrupted counts as interrupted`() {
        val f = Fixture()
        f.read(voiceReadOut())
        f.queue.start(0)
        f.queue.fail(1)

        f.stage.interrupt()

        assertEquals(listOf(MessageReadOutResult.INTERRUPTED_BY_SPEECH), f.results)
    }

    @Test
    fun `a result callback that throws does not break the next read-out`() {
        val f = Fixture()
        f.stage.startMessageReadOut(readOut(card = null)) { error("boom") }
        f.queue.playAll(1)

        f.read(readOut(card = null))
        f.queue.playAll(1)

        assertEquals(listOf(MessageReadOutResult.FINISHED), f.results)
    }

    @Test
    fun `the answer window opens only after the recording was heard`() {
        val f = Fixture()
        f.read(
            readOut(
                ReadOutPart.Speech("Anna sent a voice message."),
                ReadOutPart.Recording(recording),
                hint = ListeningHint.QUESTION,
            ),
        )
        f.queue.start(0)
        f.queue.end(0)
        f.queue.start(1)
        assertTrue(f.listening.outputs.none { it is ListeningOutput.Listen })

        f.queue.end(1)
        f.queue.drain()

        assertEquals(1, f.listening.outputs.count { it is ListeningOutput.Listen })
    }

    @Test
    fun `an interrupted read-out opens no answer window`() {
        val f = Fixture()
        f.read(readOut(hint = ListeningHint.QUESTION))
        f.queue.start(0)

        f.stage.interrupt()

        assertTrue(f.listening.outputs.none { it is ListeningOutput.Listen })
    }

    // --- Without speech ---

    @Test
    fun `without speech nothing is reported and the card is shown at once and held`() {
        val f = Fixture()
        f.speech.isAvailable = false

        val ticket = f.read(readOut())

        assertEquals(MessageReadOutStart.SPEECH_UNAVAILABLE, ticket.start)
        assertEquals(listOf(ticket.cardId), f.shown.map { it.id })
        assertEquals(listOf(DISPLAYED), f.transcript.replyLines)
        f.advance(f.normalCardTimeMs() * 10)
        assertTrue("held until released", f.hidden.isEmpty())
        assertTrue(f.results.isEmpty())

        assertTrue(f.stage.releaseMessageCard(requireNotNull(ticket.cardId)))
        f.advance(f.normalCardTimeMs())

        assertEquals(listOf(ticket.cardId to CardHideReason.EXPIRED), f.hidden)
    }

    // --- Card lifecycle ---

    @Test
    fun `the card appears at the first audio with the full content`() {
        val f = Fixture()
        val content = content("$SECRET read now", "$SECRET not read yet")

        val ticket = f.read(readOut(card = content))
        assertNotNull(ticket.cardId)
        assertTrue("nothing before the voice", f.shown.isEmpty())
        f.queue.start(0)

        assertEquals(listOf(MessageCard(requireNotNull(ticket.cardId), content)), f.shown)
    }

    @Test
    fun `the card stays after the read-out until released and then runs the normal card time`() {
        val f = Fixture()
        val id = requireNotNull(f.read(readOut()).cardId)
        f.queue.playAll(1)
        f.advance(f.normalCardTimeMs() * 10)
        assertTrue(f.hidden.isEmpty())

        assertTrue(f.stage.releaseMessageCard(id))
        f.advance(f.normalCardTimeMs() - 1)
        assertTrue("the whole card time is still ahead at release", f.hidden.isEmpty())
        f.advance(1)

        assertEquals(listOf(id to CardHideReason.EXPIRED), f.hidden)
        assertFalse(f.stage.releaseMessageCard(id))
    }

    @Test
    fun `a card released before its first audio is shown and counts down`() {
        val f = Fixture()
        val id = requireNotNull(f.read(readOut()).cardId)
        assertTrue(f.stage.releaseMessageCard(id))

        f.queue.playAll(1)
        f.advance(f.normalCardTimeMs())

        assertEquals(listOf(id to CardHideReason.EXPIRED), f.hidden)
    }

    @Test
    fun `a barge-in and the session end leave the held card on screen`() {
        val f = Fixture()
        f.read(readOut())
        f.queue.start(0)

        f.stage.interrupt()
        f.stage.onSessionEnded()
        f.advance(f.normalCardTimeMs() * 10)

        assertTrue(f.hidden.isEmpty())
        assertEquals(VisibleCardKind.MESSAGE, f.stage.visibleCard()?.kind)
    }

    @Test
    fun `closing the card leaves the read-out running to its end`() {
        val f = Fixture()
        val id = requireNotNull(f.read(readOut()).cardId)
        f.queue.start(0)

        f.stage.closeByDriver()

        assertEquals(0, f.speech.stopCalls)
        assertTrue(f.results.isEmpty())
        f.queue.end(0)
        f.queue.drain()
        assertEquals(listOf(MessageReadOutResult.FINISHED), f.results)
        assertFalse(f.stage.addToMessageCard(id, listOf(MessageCardLine("late"))))
        assertFalse(f.stage.setMessageCardImage(id, null))
        assertFalse(f.stage.releaseMessageCard(id))
    }

    @Test
    fun `a confirmation card replaces the held message card`() {
        val f = Fixture()
        val id = requireNotNull(f.read(readOut()).cardId)
        f.queue.playAll(1)

        assertTrue(f.stage.showHeldCard(confirmationCard()))

        assertEquals(listOf(id to CardHideReason.REPLACED), f.hidden)
        assertEquals("k9", f.stage.visibleCard()?.id)
        assertFalse(f.stage.addToMessageCard(id, listOf(MessageCardLine("late"))))
    }

    @Test
    fun `a read-out never takes the screen from an open confirmation`() {
        val f = Fixture()
        f.stage.showHeldCard(confirmationCard())

        val id = requireNotNull(f.read(readOut()).cardId)
        f.queue.start(0)

        assertTrue(f.shown.isEmpty())
        assertEquals("k9", f.stage.visibleCard()?.id)
        assertFalse(f.stage.addToMessageCard(id, listOf(MessageCardLine("late"))))
    }

    @Test
    fun `the next part of a read-out keeps the card on screen`() {
        val f = Fixture()
        val id = requireNotNull(f.read(readOut()).cardId)
        f.queue.playAll(1)

        val second = f.read(readOut(card = null))
        f.queue.playAll(1)

        assertNull(second.cardId)
        assertEquals(listOf(id), f.shown.map { it.id })
        assertTrue(f.hidden.isEmpty())
        assertEquals(List(2) { MessageReadOutResult.FINISHED }, f.results)
    }

    @Test
    fun `new messages of the chat are added to the visible card in place`() {
        val f = Fixture()
        val id = requireNotNull(f.read(readOut(card = content("first"))).cardId)
        f.queue.start(0)

        assertTrue(f.stage.addToMessageCard(id, listOf(MessageCardLine("second", "Bo"))))

        assertEquals(1, f.shown.size)
        val updated = f.surface.updates.single() as MessageCard
        assertEquals(id, updated.id)
        assertEquals(listOf(MessageCardLine("first"), MessageCardLine("second", "Bo")), updated.content.lines)
    }

    @Test
    fun `messages added before the first audio are on the card when it appears`() {
        val f = Fixture()
        val id = requireNotNull(f.read(readOut(card = content("first"))).cardId)

        assertTrue(f.stage.addToMessageCard(id, listOf(MessageCardLine("second"))))
        f.queue.start(0)

        assertEquals(listOf("first", "second"), f.shown.single().content.lines.map { it.text })
    }

    @Test
    fun `messages added while the card is still attaching stay on it`() {
        val f = Fixture()
        f.surface.fake.deferAttach = true
        val id = requireNotNull(f.read(readOut(card = content("first"))).cardId)
        f.queue.start(0)

        assertTrue(f.stage.addToMessageCard(id, listOf(MessageCardLine("second"))))

        val latest = f.surface.updates.single() as MessageCard
        assertEquals(listOf("first", "second"), latest.content.lines.map { it.text })
    }

    @Test
    fun `the picture arrives later and adding a line keeps it`() {
        val f = Fixture()
        val id = requireNotNull(f.read(readOut(card = content().copy(image = MessageImage.Loading))).cardId)
        f.queue.start(0)
        val picture = MessageImage.Picture(SECRET_BYTES, "image/jpeg")

        assertTrue(f.stage.setMessageCardImage(id, picture))
        assertTrue(f.stage.addToMessageCard(id, listOf(MessageCardLine("more"))))

        assertSame(picture, (f.surface.updates.last() as MessageCard).content.image)
    }

    @Test
    fun `a picture that fails to load is dropped from the card`() {
        val f = Fixture()
        val id = requireNotNull(f.read(readOut(card = content().copy(image = MessageImage.Loading))).cardId)
        f.queue.start(0)

        assertTrue(f.stage.setMessageCardImage(id, null))

        assertNull((f.surface.updates.single() as MessageCard).content.image)
    }

    @Test
    fun `withdrawing removes a visible card at once without stopping speech`() {
        val f = Fixture()
        val id = requireNotNull(f.read(readOut()).cardId)
        f.queue.start(0)

        f.stage.withdrawMessageCards()

        assertEquals(listOf(id to CardHideReason.CLOSED), f.hidden)
        assertNull(f.stage.visibleCard())
        assertEquals(0, f.speech.stopCalls)
    }

    @Test
    fun `a card withdrawn before its first audio is never shown`() {
        val f = Fixture()
        f.read(readOut())

        f.stage.withdrawMessageCards()
        f.queue.playAll(1)

        assertTrue(f.surface.fake.showAttempts.isEmpty())
    }

    @Test
    fun `a card withdrawn while attaching never becomes visible`() {
        val f = Fixture()
        f.surface.fake.deferAttach = true
        val id = requireNotNull(f.read(readOut()).cardId)
        f.queue.start(0)

        f.stage.withdrawMessageCards()
        f.surface.fake.redeliverAttached(id)

        assertNull(f.stage.visibleCard())
        assertEquals(listOf(id to CardHideReason.CLOSED), f.hidden)
    }

    @Test
    fun `with cards off the message is read and no card is made`() {
        val f = Fixture()
        f.settings.setCardsEnabled(false)

        val ticket = f.read(readOut())
        f.queue.playAll(1)

        assertNull(ticket.cardId)
        assertTrue(f.surface.fake.showAttempts.isEmpty())
        assertEquals(listOf(MessageReadOutResult.FINISHED), f.results)
    }

    // --- Privacy ---

    @Test
    fun `message text stays out of the screen context events and transcript`() {
        val f = Fixture()
        f.read(voiceReadOut())
        f.queue.start(0)
        f.queue.end(0)
        f.queue.start(1)

        val screen = requireNotNull(f.stage.visibleCard()).toScreenText()
        f.stage.closeByDriver()
        val events = f.stage.drainEvents().joinToString { it.toString() }

        assertTrue(screen, "Anna" in screen && "t3" in screen && "message" in screen)
        assertFalse(screen, SECRET in screen || "WhatsApp" in screen)
        assertFalse(events, SECRET in events)
        assertEquals("one line per read-out", listOf(DISPLAYED), f.transcript.replyLines)
        assertTrue("an app read-out is no model reply", f.spoken.isEmpty())
    }

    @Test
    fun `no read-out or card object reveals its content as text`() {
        val f = Fixture()
        val content = content("$SECRET line").copy(
            lines = listOf(MessageCardLine("$SECRET line", "$SECRET author")),
            image = MessageImage.Picture(SECRET_BYTES, "image/png"),
        )
        val speech = ReadOutPart.Speech("$SECRET spoken")
        val voice = ReadOutPart.Recording(recording)
        val readOut = readOut(speech, voice, card = content)
        f.read(readOut)
        f.queue.start(0)

        val dump = listOf(
            readOut,
            speech,
            voice,
            recording,
            content,
            content.lines.single(),
            content.image,
            f.shown.single(),
            f.surfaceEvents,
        ).joinToString("\n") { it.toString() }

        assertFalse(dump, SECRET in dump)
        assertFalse(dump, SECRET_BYTES.joinToString(", ") in dump)
    }

    private companion object {
        const val END = "<end>"
        const val SECRET = "zz-private-text"
        const val DISPLAYED = "Anna · WhatsApp"
        val SECRET_BYTES = byteArrayOf(11, 22, 33, 44, 55)
    }
}
