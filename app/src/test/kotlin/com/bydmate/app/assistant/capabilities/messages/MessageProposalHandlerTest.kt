package com.bydmate.app.assistant.capabilities.messages

import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.cards.ProposalArguments
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.Proposal
import com.bydmate.app.assistant.safety.ProposalOutcome
import com.bydmate.app.assistant.safety.SensitiveActionKind
import com.bydmate.app.assistant.services.MessagesService
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.testkit.FakeCardSurface
import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.testkit.FakeStageSpeech
import com.bydmate.app.assistant.testkit.VirtualStageScheduler
import com.bydmate.app.phonelink.LinkFailure
import com.bydmate.app.phonelink.LinkMessagesSource
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.LinkSmsSource
import com.bydmate.app.phonelink.LinkStatus
import com.bydmate.app.phonelink.PhoneSendStatus
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.util.Collections
import javax.inject.Provider
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P11-T1 confirmed message sends (plan Sections 4.6.6-4.6.8, AV-17): a reply goes through
 * `messages.reply` with the proposal `op_key`, an SMS through `sms.send` with the cleaned
 * request number (IOP-02: a raw stored number is cleaned before the send, an invalid one
 * never sends), success speaks "Sent." and records the event, a timeout answers
 * `outcome_unknown`, a rejected saved link offers SMS, and a replayed write answers
 * `already_done` without speaking or re-marking the thread.
 */
class MessageProposalHandlerTest {

    private val engineEvents: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val repliedRefs: MutableList<EntityRef> = Collections.synchronizedList(mutableListOf())
    private val replyCalls: MutableList<Triple<String, String, String>> = Collections.synchronizedList(mutableListOf())
    private val smsCalls: MutableList<Triple<String, String, String>> = Collections.synchronizedList(mutableListOf())

    private val eventOrigins: MutableList<ContentOrigin> = Collections.synchronizedList(mutableListOf())

    private fun handler(
        replyResult: LinkResult<PhoneSendStatus>,
        smsResult: LinkResult<PhoneSendStatus> = LinkResult.Ok(PhoneSendStatus.SUBMITTED),
        speech: FakeStageSpeech,
        settings: AssistantSettings = AssistantSettings(FakeSharedPreferences()),
    ): MessageProposalHandler {
        settings.setVoiceLanguage(VoiceLanguage.EN)
        val mono = FakeClock(startMs = 0L)
        val stage = Stage(
            settings = settings,
            speech = speech,
            cardSurface = FakeCardSurface(),
            scheduler = VirtualStageScheduler(mono),
            clock = mono::nowMs,
            wallClock = mono::nowMs,
        )
        val messages = mockk<MessagesService> {
            every { markReplied(EntityRef.of(EntityKind.THREAD, 1)) } answers {
                // EntityRef is a value class over String, so the recorded argument arrives
                // as its underlying "t1" string: parse it instead of casting firstArg<EntityRef>().
                repliedRefs += EntityRef.parseOrNull(firstArg<String>())
                    ?: error("markReplied called with an unparseable ref")
                true
            }
        }
        val engine = mockk<AssistantEngine> {
            every { recordEvent(any(), any()) } answers { engineEvents += firstArg<String>() }
            every { recordSurfaceEvent(any()) } answers {
                val event = firstArg<com.bydmate.app.assistant.core.ConversationEvent>()
                engineEvents += event.text
                eventOrigins += event.origin
            }
        }
        val linkMessages = mockk<LinkMessagesSource> {
            coEvery { reply(any(), any(), any()) } answers {
                replyCalls += Triple(firstArg<String>(), secondArg<String>(), thirdArg<String>())
                replyResult
            }
        }
        val linkSms = mockk<LinkSmsSource> {
            coEvery { send(any(), any(), any()) } answers {
                smsCalls += Triple(firstArg<String>(), secondArg<String>(), thirdArg<String>())
                smsResult
            }
        }
        return MessageProposalHandler(messages, linkMessages, linkSms, settings, stage, Provider { engine })
    }

    private fun proposal(args: Map<String, Any?>, opKey: String? = "op-stable-1"): Proposal {
        val json = JSONObject().apply { args.forEach { (k, v) -> if (v != null) put(k, v) } }.toString()
        return Proposal(
            id = "pr1",
            action = SensitiveActionKind.MESSAGE_WRITE,
            target = ActionTarget.MessageWrite("reply:th1"),
            turnId = 1L,
            stagedAtMs = 0L,
            normalizedArguments = json,
            opKey = opKey,
        )
    }

    private fun replyProposal(): Proposal = proposal(
        mapOf(
            MessageProposalKeys.KIND to MessageProposalKeys.KIND_REPLY,
            MessageProposalKeys.REF to "t1",
            MessageProposalKeys.THREAD_ID to "th1",
            MessageProposalKeys.ROUTE to "whatsapp_reply",
            MessageProposalKeys.NAME to "Anna",
            ProposalArguments.TEXT to "On my way",
            ProposalArguments.APP to "WhatsApp",
            ProposalArguments.RECIPIENT to "Anna",
        ),
    )

    private fun smsProposal(number: String = "06-12345678"): Proposal = proposal(
        mapOf(
            MessageProposalKeys.KIND to MessageProposalKeys.KIND_NEW,
            MessageProposalKeys.ROUTE to MessageProposalKeys.ROUTE_SMS,
            MessageProposalKeys.NUMBER to number,
            MessageProposalKeys.NAME to "Anna de Vries",
            ProposalArguments.TEXT to "Running late",
            ProposalArguments.RECIPIENT to "Anna de Vries",
            ProposalArguments.APP to ProposalArguments.APP_SMS,
        ),
    )

    @Test
    fun `confirmed reply sends with the proposal op key speaks sent and marks the thread replied`() = runTest {
        engineEvents.clear(); repliedRefs.clear(); replyCalls.clear(); smsCalls.clear()
        val speech = FakeStageSpeech()
        val handler = handler(LinkResult.Ok(PhoneSendStatus.SENT), speech = speech)

        val result = handler.execute(replyProposal())

        assertEquals(ProposalOutcome.DONE, result.outcome)
        assertEquals(listOf(Triple("op-stable-1", "th1", "On my way")), replyCalls.toList())
        assertTrue(smsCalls.isEmpty())
        assertTrue(speech.allTexts().toString(), speech.allTexts().joinToString(" ").contains("Sent."))
        assertEquals(listOf(EntityRef.of(EntityKind.THREAD, 1)), repliedRefs.toList())
        assertTrue(engineEvents.toString(), engineEvents.contains("reply to t1 sent"))
    }

    @Test
    fun `confirmed sms sends the cleaned stored number and records the route event`() = runTest {
        engineEvents.clear(); repliedRefs.clear(); replyCalls.clear(); smsCalls.clear()
        val speech = FakeStageSpeech()
        val handler = handler(LinkResult.Ok(PhoneSendStatus.SENT), speech = speech)

        val result = handler.execute(smsProposal())

        assertEquals(ProposalOutcome.DONE, result.outcome)
        // IOP-02: the raw stored number "06-12345678" is cleaned to its request form.
        assertEquals(listOf(Triple("op-stable-1", "0612345678", "Running late")), smsCalls.toList())
        assertTrue("a new sms must not mark any thread replied", repliedRefs.isEmpty())
        assertTrue(
            engineEvents.toString(),
            engineEvents.contains("message to Anna de Vries sent (sms)"),
        )
    }

    // C4: the app's own "sent" lines name a person but quote nothing, so they never taint.
    @Test
    fun `C4 sent lines of a reply and a new sms are phone content and not third-party text`() = runTest {
        val handler = handler(LinkResult.Ok(PhoneSendStatus.SENT), speech = FakeStageSpeech())

        handler.execute(replyProposal())
        handler.execute(smsProposal())

        assertEquals(listOf(ContentOrigin.PHONE, ContentOrigin.PHONE), eventOrigins.toList())
    }

    // L5 (D-1): a proposal staged before Messages was switched off must not send.
    @Test
    fun `L5 a confirmed send is refused once messages are switched off`() = runTest {
        replyCalls.clear(); smsCalls.clear()
        val settings = AssistantSettings(FakeSharedPreferences())
        val speech = FakeStageSpeech()
        val handler = handler(LinkResult.Ok(PhoneSendStatus.SENT), speech = speech, settings = settings)
        settings.setLinkUseMessages(false)

        val reply = handler.execute(replyProposal())
        val sms = handler.execute(smsProposal())

        assertEquals(ProposalOutcome.FAILED, reply.outcome)
        assertEquals(ProposalOutcome.FAILED, sms.outcome)
        assertTrue("nothing reaches the phone", replyCalls.isEmpty() && smsCalls.isEmpty())
        assertTrue("and nothing says it was sent", speech.allTexts().isEmpty())
    }

    @Test
    fun `confirmed sms strips unicode spaces and direction marks from the stored number`() = runTest {
        // IOP-02: a contact number pasted with a non-breaking space (U+00A0) and a
        // left-to-right mark (U+200E) must still send, in cleaned request form.
        engineEvents.clear(); repliedRefs.clear(); replyCalls.clear(); smsCalls.clear()
        val handler = handler(LinkResult.Ok(PhoneSendStatus.SENT), speech = FakeStageSpeech())

        val result = handler.execute(smsProposal(number = "+31\u00A06-1234\u200E5678"))

        assertEquals(ProposalOutcome.DONE, result.outcome)
        assertEquals(listOf(Triple("op-stable-1", "+31612345678", "Running late")), smsCalls.toList())
    }

    @Test
    fun `confirmed sms with an unusable stored number fails without touching the phone`() = runTest {
        // IOP-02: cleaning leaves nothing dialable, so no sms.send is attempted at all.
        engineEvents.clear(); repliedRefs.clear(); replyCalls.clear(); smsCalls.clear()
        val handler = handler(LinkResult.Ok(PhoneSendStatus.SENT), speech = FakeStageSpeech())

        val result = handler.execute(smsProposal(number = "not-a-number"))

        assertEquals(ProposalOutcome.FAILED, result.outcome)
        assertTrue(replyCalls.isEmpty() && smsCalls.isEmpty())
    }

    @Test
    fun `phone timeout answers outcome unknown and tells the driver to check the phone`() = runTest {
        engineEvents.clear(); repliedRefs.clear(); replyCalls.clear()
        val handler = handler(
            LinkResult.Err(LinkFailure(status = LinkStatus.OUTCOME_UNKNOWN)),
            speech = FakeStageSpeech(),
        )

        val result = handler.execute(replyProposal())

        assertEquals(ProposalOutcome.OUTCOME_UNKNOWN, result.outcome)
        assertTrue(result.hint.orEmpty(), result.hint.orEmpty().contains("check the phone"))
        assertTrue(result.hint.orEmpty(), result.hint.orEmpty().contains("don't send again"))
        assertTrue("an uncertain send must not mark the thread replied", repliedRefs.isEmpty())
    }

    @Test
    fun `a rejected saved link fails with an offer to send a text message instead`() = runTest {
        engineEvents.clear(); repliedRefs.clear(); replyCalls.clear()
        val handler = handler(
            LinkResult.Err(
                LinkFailure(status = LinkStatus.FAILED, offerSms = true, detailReason = "link_rejected"),
            ),
            speech = FakeStageSpeech(),
        )

        val result = handler.execute(replyProposal())

        assertEquals(ProposalOutcome.FAILED, result.outcome)
        assertTrue(result.hint.orEmpty(), result.hint.orEmpty().contains("text message"))
    }

    @Test
    fun `a replayed reply answers already done without speaking or marking again`() = runTest {
        engineEvents.clear(); repliedRefs.clear(); replyCalls.clear()
        val speech = FakeStageSpeech()
        val handler = handler(LinkResult.Ok(PhoneSendStatus.SENT, replayed = true), speech = speech)

        val result = handler.execute(replyProposal())

        assertEquals(ProposalOutcome.ALREADY_DONE, result.outcome)
        assertTrue("nothing may be spoken for a replay", speech.allTexts().isEmpty())
        assertTrue(repliedRefs.isEmpty())
        assertTrue(engineEvents.isEmpty())
    }

    @Test
    fun `lost proposal details fail without touching the phone`() = runTest {
        replyCalls.clear(); smsCalls.clear()
        val handler = handler(LinkResult.Ok(PhoneSendStatus.SENT), speech = FakeStageSpeech())
        val broken = proposal(mapOf(ProposalArguments.TEXT to "   "))

        val result = handler.execute(broken)

        assertEquals(ProposalOutcome.FAILED, result.outcome)
        assertTrue(replyCalls.isEmpty() && smsCalls.isEmpty())
    }
}
