package com.bydmate.app.assistant.voice

import com.bydmate.app.assistant.stage.ListeningMode
import com.bydmate.app.assistant.stage.ListeningOutput
import com.bydmate.app.assistant.testkit.P2Harness
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Round 3/4: a card tap after the voice session ended opens an answer session with the
 * Stage window (not the follow-up setting), a failed open drops the Stage window unless a
 * newer listening output arrived, a `Close` with no session open must not consume the next
 * session's close, and a local (offline-command) utterance drops the Stage window silently.
 *
 * Adversary angles: FOLLOW_UP / follow-up-0 / typed turns opening a microphone nobody asked
 * for, an async open failure dropping a newer window, and the stale `listeningOpen` flag
 * swallowing a later session close.
 */
class AssistantVoiceBridgeRound3Test {

    private lateinit var harness: P2Harness

    @Before
    fun setUp() {
        harness = P2Harness()
        harness.bridge.attachSession(harness.port)
    }

    @After
    fun tearDown() {
        harness.close()
    }

    /** One spoken statement turn drained with its FOLLOW_UP window open in the Stage. */
    private fun statementWindowOpen() {
        harness.llm.enqueueText("The battery is fine.")
        harness.port.say("How is the battery?")
        P2Harness.awaitTrue { harness.speech.allTexts().contains("The battery is fine.") }
        harness.speech.lastHandle().fireStart(0)
        harness.speech.lastHandle().fireEnd(0)
        harness.speech.lastHandle().fireDrained()
        P2Harness.awaitTrue {
            harness.port.listeningOutputs.any {
                it is ListeningOutput.Listen && it.mode == ListeningMode.FOLLOW_UP
            }
        }
        assertTrue(harness.stage.isListeningWindowOpen())
    }

    @Test
    fun `QUESTION listen while the session is closed opens a session with the Stage window not the follow-up`() {
        harness.settings.setFollowUpSeconds(8)
        harness.port.sessionOpen = false

        harness.bridge.applyListening(ListeningOutput.Listen(ListeningMode.QUESTION, 15_000L))

        assertEquals(
            "the opened window is the Stage 15 s window, not the 8 s follow-up",
            listOf(ListeningMode.QUESTION to 15_000L),
            harness.port.openSessionCalls.toList(),
        )
        assertTrue(harness.port.sessionOpen)
        assertTrue(
            "a redirected Listen is not also forwarded to the port",
            harness.port.listeningOutputs.isEmpty(),
        )
    }

    @Test
    fun `CARD listen while the session is closed opens a session with the 30 s Stage window`() {
        harness.settings.setFollowUpSeconds(5)
        harness.port.sessionOpen = false

        harness.bridge.applyListening(
            ListeningOutput.Listen(ListeningMode.CARD, 30_000L, canOpenSession = true),
        )

        assertEquals(
            "the card-answer session lasts for the card window, not the 5 s follow-up",
            listOf(ListeningMode.CARD to 30_000L),
            harness.port.openSessionCalls.toList(),
        )
    }

    @Test
    fun `FOLLOW_UP listen while the session is closed does not open a session`() {
        harness.port.sessionOpen = false

        harness.bridge.applyListening(ListeningOutput.Listen(ListeningMode.FOLLOW_UP, 8_000L))

        assertTrue(harness.port.openSessionCalls.isEmpty())
        assertFalse(harness.port.sessionOpen)
    }

    @Test
    fun `QUESTION listen with follow-up 0 still opens a session for the Stage window`() {
        // Section 4.8.5: a QUESTION window is the app-question window and opens for its full
        // windowMs regardless of the follow-up setting.
        harness.settings.setFollowUpSeconds(0)
        harness.port.sessionOpen = false

        harness.bridge.applyListening(ListeningOutput.Listen(ListeningMode.QUESTION, 15_000L))

        assertEquals(
            listOf(ListeningMode.QUESTION to 15_000L),
            harness.port.openSessionCalls.toList(),
        )
        assertTrue(harness.port.sessionOpen)
    }

    @Test
    fun `CARD listen with follow-up 0 does not open a session`() {
        harness.settings.setFollowUpSeconds(0)
        harness.port.sessionOpen = false

        harness.bridge.applyListening(ListeningOutput.Listen(ListeningMode.CARD, 30_000L))

        assertTrue("follow-up 0 keeps the microphone closed for a card tap", harness.port.openSessionCalls.isEmpty())
        assertFalse(harness.port.sessionOpen)
    }

    @Test
    fun `a typed turn listen never opens a session`() {
        harness.port.sessionOpen = false

        harness.bridge.applyListening(
            ListeningOutput.Listen(ListeningMode.QUESTION, 15_000L, canOpenSession = false),
        )

        assertTrue("typed turns must not open the microphone", harness.port.openSessionCalls.isEmpty())
        assertFalse(harness.port.sessionOpen)
    }

    @Test
    fun `a failed open drops the Stage window silently with no Cancel and no Close`() {
        statementWindowOpen()
        val outputsBefore = harness.port.listeningOutputs.size
        harness.port.sessionOpen = false
        harness.port.openSessionResult = false

        harness.bridge.applyListening(ListeningOutput.Listen(ListeningMode.QUESTION, 15_000L))

        assertEquals(listOf(ListeningMode.QUESTION to 15_000L), harness.port.openSessionCalls.toList())
        assertFalse(
            "the Stage window must not stay open without a microphone",
            harness.stage.isListeningWindowOpen(),
        )
        assertEquals(
            "dropping the window reports nothing to the port",
            outputsBefore,
            harness.port.listeningOutputs.size,
        )
    }

    @Test
    fun `a failed open does not drop a newer listening window that arrived while it was in flight`() {
        statementWindowOpen()
        harness.port.sessionOpen = false
        // The first open attempt fails late; meanwhile a newer CARD listening output arrived
        // and was forwarded to the now-open session. The stale failure must not drop it.
        harness.port.openSessionHook = { _, _ ->
            harness.port.sessionOpen = true
            harness.bridge.applyListening(ListeningOutput.Listen(ListeningMode.CARD, 30_000L))
            false
        }

        harness.bridge.applyListening(ListeningOutput.Listen(ListeningMode.QUESTION, 15_000L))

        assertEquals(listOf(ListeningMode.QUESTION to 15_000L), harness.port.openSessionCalls.toList())
        assertTrue(
            "the newer output was forwarded to the open session",
            harness.port.listeningOutputs.contains(ListeningOutput.Listen(ListeningMode.CARD, 30_000L)),
        )
        assertTrue(
            "the stale failed open must not drop the newer Stage window",
            harness.stage.isListeningWindowOpen(),
        )
    }

    @Test
    fun `Close with no session open does not consume the next session close`() {
        harness.port.sessionOpen = false

        harness.bridge.applyListening(ListeningOutput.Close)

        harness.port.sessionOpen = true
        harness.bridge.closeVoiceSession()
        harness.bridge.closeVoiceSession()

        assertEquals(
            "two Close outputs: the one forwarded while closed plus the first real close (deduped)",
            2,
            harness.port.listeningOutputs.count { it is ListeningOutput.Close },
        )
    }

    @Test
    fun `a local utterance drops the Stage window silently so its timer cannot close inside the command follow-up`() {
        statementWindowOpen()
        val outputsBefore = harness.port.listeningOutputs.size

        harness.port.emitLocalUtterance()

        P2Harness.awaitTrue { !harness.stage.isListeningWindowOpen() }
        assertEquals(
            "dropping for a local utterance reports no Cancel and no Close",
            outputsBefore,
            harness.port.listeningOutputs.size,
        )
        harness.advance(20_000)
        assertEquals(
            "the dropped Stage timer never closes the session inside the command follow-up",
            outputsBefore,
            harness.port.listeningOutputs.size,
        )
    }
}
