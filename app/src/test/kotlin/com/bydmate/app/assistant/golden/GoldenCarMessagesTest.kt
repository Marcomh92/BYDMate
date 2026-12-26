package com.bydmate.app.assistant.golden

import com.bydmate.app.assistant.core.VisibleStripKind
import com.bydmate.app.assistant.testkit.CAR_NOW_MS
import com.bydmate.app.assistant.testkit.CAR_ZONE
import com.bydmate.app.assistant.testkit.GoldenCarHarness
import com.bydmate.app.assistant.testkit.P2Harness
import com.bydmate.app.assistant.testkit.ScriptedLlm
import com.bydmate.app.phonelink.protocol.ContractNames
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Message scenarios S46–S52 and design rules D-1 and D-9 through the real push path, inbox,
 * Stage, initiative engine and voice bridge ([GoldenCarHarness]); only the model is scripted.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class GoldenCarMessagesTest {

    private var defaultTimeZone: TimeZone? = null
    private var harness: GoldenCarHarness? = null

    @Before
    fun pinTimeZone() {
        defaultTimeZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone(CAR_ZONE))
    }

    @After
    fun tearDown() {
        harness?.close()
        defaultTimeZone?.let { TimeZone.setDefault(it) }
    }

    private fun car(): GoldenCarHarness = GoldenCarHarness().also { harness = it }

    /** Pushes a message of the seeded replyable chat, so the fake phone accepts a reply to it. */
    private fun GoldenCarHarness.post(text: String) {
        link.push(
            ContractNames.PUSH_MESSAGES_POSTED,
            """{"thread":{"thread_id":"t-reply","app":"com.whatsapp","app_label":"WhatsApp",""" +
                """"group":false,"title":"Invented Person","sender":{"name":"Invented Person",""" +
                """"number":"+31612345678","e164":"+31612345678"},"messages":[{"ts_ms":""" +
                """${CAR_NOW_MS - 60_000L},"from":"Invented Person","text":"$text"}],""" +
                """"can_reply":true,"can_mark_read":true}}""",
        )
    }

    private fun GoldenCarHarness.postAndAwaitStrip(text: String) {
        post(text)
        // The message queue hands the strip to the initiative engine; a tick delivers it.
        P2Harness.awaitTrue(deadlineMs = 10_000) {
            pumpInitiatives()
            strips.isNotEmpty()
        }
    }

    private fun GoldenCarHarness.confirm(llm: ScriptedLlm = this.llm) {
        llm.enqueue { toolCall("confirm", """{"proposal":"x1"}""") }
        say("ja")
    }

    @Test
    fun `S46 Play reads the message, asks to reply and sends the dictated text after the yes`() {
        val car = car()
        car.postAndAwaitStrip("SENTINEL-ALPHA see you at seven")
        val strip = car.strips.first()
        assertEquals(VisibleStripKind.MESSAGE, strip.kind)
        assertNotNull(strip.onPlay)

        strip.onPlay!!.invoke()
        car.awaitSaid("SENTINEL-ALPHA see you at seven")
        P2Harness.awaitTrue(deadlineMs = 10_000) {
            car.pumpInitiatives()
            car.speech.said("Reply?")
        }

        car.llm.enqueueText("What should I say?")
        car.say("ja")
        car.awaitSaid("What should I say?")

        car.llm.enqueue {
            toolCall("send_message", """{"reply_to":"t1","text":"Ik ben er over tien minuten"}""")
        }
        car.llm.enqueueText("Send it to Invented Person?")
        car.say("Ik ben er over tien minuten")
        car.awaitSaid("Send it to Invented Person?")
        assertEquals("nothing is sent before the yes", 0, car.opCount(ContractNames.OP_MESSAGES_REPLY))

        car.confirm()

        P2Harness.awaitTrue(deadlineMs = 10_000) { car.opCount(ContractNames.OP_MESSAGES_REPLY) == 1 }
        val reply = car.link.fake.receivedRequests.single { it.op == ContractNames.OP_MESSAGES_REPLY }
        assertTrue(reply.body.toString(), reply.body.toString().contains("Ik ben er over tien minuten"))
    }

    @Test
    fun `S47 a reply said in one go sends after one yes`() {
        val car = car()
        car.postAndAwaitStrip("SENTINEL-BETA running behind")
        car.strips.first().onPlay!!.invoke()
        car.awaitSaid("SENTINEL-BETA")

        car.llm.enqueue { toolCall("send_message", """{"reply_to":"t1","text":"Ik ben wat later"}""") }
        car.llm.enqueueText("Send it to Invented Person?")
        car.say("zeg dat ik wat later ben")
        car.awaitSaid("Send it to Invented Person?")

        car.confirm()

        P2Harness.awaitTrue(deadlineMs = 10_000) { car.opCount(ContractNames.OP_MESSAGES_REPLY) == 1 }
    }

    @Test
    fun `S48 and S53 an unplayed message reaches the next turn without its text and can be read`() {
        val car = car()
        car.postAndAwaitStrip("SENTINEL-GAMMA the train is late")
        assertFalse("nothing is read without Play", car.speech.said("SENTINEL-GAMMA"))

        car.llm.enqueue { toolCall("messages", """{"action":"read","ref":"t1"}""") }
        car.say("Wat was dat?")

        car.awaitSaid("SENTINEL-GAMMA the train is late")
        val request = llmRequestText(car.llm)
        assertTrue(request, request.contains("new message t1 from Invented Person on WhatsApp, not played"))
        assertFalse("message text stays out of model requests", request.contains("SENTINEL-GAMMA"))
    }

    @Test
    fun `S49 and D9 message text goes to the model untrusted and is not persisted`() {
        val car = car()
        car.postAndAwaitStrip("SENTINEL-DELTA are you coming at seven")

        car.llm.enqueue { toolCall("messages", """{"action":"text","ref":"t1"}""") }
        car.llm.enqueueText("Around seven.")
        car.say("Hoe laat zei ze?")
        car.awaitSaid("Around seven.")

        val request = llmRequestText(car.llm)
        assertTrue(request, request.contains("SENTINEL-DELTA"))
        assertTrue(request, request.contains(""""untrusted":true"""))
        val persisted = car.persistedTranscript()
        assertTrue("the session is recorded at all: $persisted", persisted.contains("messages"))
        assertFalse("D-9: message text is never persisted: $persisted", persisted.contains("SENTINEL-DELTA"))
    }

    @Test
    fun `S51 a contact without a replyable chat gets an SMS after the yes`() {
        val car = car()
        // The phone knows no chat to answer this contact in; its mobile number takes the text.
        car.link.script(ContractNames.OP_MESSAGES_ROUTES, """{"routes":[]}""")
        car.llm.enqueue {
            toolCall("send_message", """{"to":"Invented Person","text":"Ik ben onderweg"}""")
        }
        car.llm.enqueueText("Send it as a text message?")
        car.say("Stuur Invented Person dat ik onderweg ben")
        car.awaitSaid("Send it as a text message?")
        assertEquals(0, car.opCount(ContractNames.OP_SMS_SEND))

        car.confirm()

        P2Harness.awaitTrue(deadlineMs = 10_000) { car.opCount(ContractNames.OP_SMS_SEND) == 1 }
        assertEquals(0, car.opCount(ContractNames.OP_MESSAGES_REPLY))
    }

    @Test
    fun `S52 dismissing the strip is told to the next turn and nothing is read`() {
        val car = car()
        car.postAndAwaitStrip("SENTINEL-EPSILON one")
        car.strips.first().onDismiss!!.invoke()

        car.llm.enqueueText("Okay.")
        car.say("Hallo")
        car.awaitSaid("Okay.")

        assertTrue(llmRequestText(car.llm), llmRequestText(car.llm).contains("dismissed"))
        assertFalse(car.speech.said("SENTINEL-EPSILON"))
    }

    @Test
    fun `D1 with messages switched off a push leaves no strip, context or event`() {
        val car = GoldenCarHarness(context = RuntimeEnvironment.getApplication()) {
            setLinkUseMessages(false)
        }.also { harness = it }
        car.post("SENTINEL-OFF secret")
        // Barrier: the missed call travels the same session after the message push.
        car.link.push(
            ContractNames.PUSH_CALLS_MISSED,
            """{"number":"+31612345678","name":"Anna","ts_ms":$CAR_NOW_MS}""",
        )
        P2Harness.awaitTrue(deadlineMs = 10_000) { car.strips.isNotEmpty() }

        car.llm.enqueueText("Okay.")
        car.say("Hallo")
        car.awaitSaid("Okay.")

        assertEquals(listOf(VisibleStripKind.MISSED_CALL), car.strips.map { it.kind })
        val request = llmRequestText(car.llm)
        assertFalse(request, request.contains("Invented Person"))
        assertFalse(request, request.contains("SENTINEL-OFF"))
    }
}
