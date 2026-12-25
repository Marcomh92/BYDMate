package com.bydmate.app.voice

import android.content.Context
import com.bydmate.app.assistant.core.PhoneContentPolicy
import com.bydmate.app.assistant.testkit.P2Harness
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.util.appStringsOver
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.util.concurrent.Executor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Privacy H3: the raw words of an assistant turn are not in the voice journal FILE before the
 * turn is committed as free of phone content. The real [VoiceController] records the phrase,
 * the real bridge and turn runner (P2Harness, scripted LLM) commit it, and every assertion
 * reads the journal file a diagnostic export or a restart would read.
 */
class VoiceJournalHeldTextTest {

    @get:Rule val tmp = TemporaryFolder()

    private class FakeContinuousAsr : ContinuousAsr {
        val events = MutableSharedFlow<ContinuousAsrEvent>(extraBufferCapacity = 16)
        override fun isReady(): Boolean = true
        override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = events
    }

    private val harness = P2Harness()

    @After fun tearDown() {
        PhoneContentPolicy.setTurnCommitListener(null)
        PhoneContentPolicy.clearSensitivePhrases()
        harness.close()
    }

    private inner class Rig {
        val file = File(tmp.root, VoiceJournal.FILE_NAME)
        val journal = VoiceJournal(file, Executor { it.run() })
        private val asr = FakeContinuousAsr()
        val controller: VoiceController

        init {
            val gate = mockk<VoiceGate> {
                every { isEnabled() } returns true
                every { vehicleSnapshot() } returns null
                every { snapshotAgeMs() } returns null
                every { rangeKm() } returns null
                every { ttsEnabled() } returns true
            }
            val audioCapture = mockk<AudioCapture>(relaxed = true)
            every { audioCapture.captureSession(any(), any<(ShortArray) -> Any?>()) } returns
                kotlinx.coroutines.flow.flow { }
            val resolver = mockk<VoiceAutomationResolver>()
            coEvery { resolver.match(any()) } returns null
            val ctx = mockk<Context>(relaxed = true)
            val speaking = MutableStateFlow(false)
            val tts = mockk<TtsEngine>(relaxed = true) {
                every { this@mockk.speaking } returns speaking
                every { audible() } answers { speaking.value }
                every { speak(any()) } returns true
            }
            controller = VoiceController(
                audioCapture,
                mockk<ActionDispatcher>(relaxed = true),
                mockk<VoiceEarcon>(relaxed = true),
                gate,
                mockk<AutomationEngine>(relaxed = true),
                resolver,
                ctx,
                tts,
                journal,
                asr,
                agentIdentity = { AgentIdentity("Leo", AgentPersona.NAVIGATOR) },
                ttsModelManager = mockk(relaxed = true),
                ruStressMarker = RuStressMarker { null },
                selectedTtsVoice = { TtsVoiceCatalog.byId("dmitri") },
                appStrings = appStringsOver(ctx),
                echoFilter = SelfEchoFilter(),
            )
            controller.coroutineDispatcher = Dispatchers.Unconfined
            controller.injectAssistantVoiceBridge(harness.bridge)
        }

        fun emit(event: ContinuousAsrEvent) {
            controller.onPttPressed()
            P2Harness.awaitTrue { controller.listening.value }
            P2Harness.awaitTrue { asr.events.subscriptionCount.value >= 1 }
            // A turn releases only an entry stamped just before its start: keep the fake car
            // clock slightly ahead of the real clock the journal entry is stamped with.
            harness.wall.setNowMs(System.currentTimeMillis() + CLOCK_LEAD_MS)
            asr.events.tryEmit(event)
        }

        fun say(text: String) {
            emit(ContinuousAsrEvent.Utterance(text))
            runBlocking { withTimeout(10_000) { controller.routingJobForTest()?.join() } }
        }

        fun onDisk(): List<VoiceJournalEntry> {
            val array = JSONArray(file.readText())
            return (0 until array.length()).mapNotNull { VoiceJournal.fromJson(array.getJSONObject(it)) }
        }
    }

    private fun assertFileHidesWords(r: Rig, label: String) {
        assertFalse("$label: raw words in the file: ${r.file.readText()}", r.file.readText().contains(DICTATED))
        val entry = r.onDisk().single()
        assertEquals(label, PhoneContentPolicy.OMITTED, entry.transcript)
        assertEquals(label, PhoneContentPolicy.OMITTED, entry.detail)
    }

    @Test fun `words are not on disk mid-turn and arrive in full after a clean commit`() {
        val r = Rig()
        val release = run {
            var gate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
            harness.llm.enqueue {
                text("The charge is fine.")
                gate = holdBeforeFinish()
            }
            checkNotNull(gate)
        }

        r.say(DICTATED)
        P2Harness.awaitTrue { harness.llm.requests.isNotEmpty() }

        assertFileHidesWords(r, "mid-turn")
        assertEquals("the in-memory journal keeps the words", DICTATED, r.journal.entries.value.single().transcript)

        release.complete(Unit)
        P2Harness.awaitTrue { r.onDisk().single().transcript == DICTATED }
    }

    @Test fun `a turn that used the messages tool stays omitted on disk after its commit`() {
        val r = Rig()
        harness.llm.enqueue { toolCall("messages", """{"action":"list"}""") }
        harness.llm.enqueueText("No new messages.")

        r.say(DICTATED)
        P2Harness.awaitTrue { harness.speech.allTexts().contains("No new messages.") }
        P2Harness.awaitTrue { r.journal.entries.value.single().transcript == PhoneContentPolicy.OMITTED }

        assertFileHidesWords(r, "phone commit")
    }

    private fun cancelMidTurn(r: Rig) {
        harness.llm.enqueue {
            text("Sending")
            holdBeforeFinish()
        }
        r.say(DICTATED)
        P2Harness.awaitTrue { harness.llm.requests.isNotEmpty() }
        assertFileHidesWords(r, "before the cancel")
        harness.engine.cancel()
    }

    @Test fun `a cancelled turn with messages available never puts the dictated words on disk`() {
        val r = Rig()

        cancelMidTurn(r)
        P2Harness.awaitTrue { r.journal.entries.value.single().transcript == PhoneContentPolicy.OMITTED }

        assertFileHidesWords(r, "cancelled")
    }

    @Test fun `a cancelled turn without messages releases the words`() {
        harness.updateCapabilities(harness.capabilities.copy(messages = false))
        val r = Rig()

        cancelMidTurn(r)

        P2Harness.awaitTrue { r.onDisk().single().transcript == DICTATED }
    }

    @Test fun `a locally handled command is on disk in full at once`() {
        val r = Rig()
        // "close the windows": resolves locally, no assistant turn ever commits it.
        val command = "закрой окна"

        r.say(command)

        assertEquals(command, r.onDisk().single().transcript)
    }

    @Test fun `a recognition error keeps its text on disk`() {
        val r = Rig()

        r.emit(ContinuousAsrEvent.DecodeFailed("timeout"))
        P2Harness.awaitTrue { r.journal.entries.value.isNotEmpty() }

        val entry = r.onDisk().single()
        assertEquals("timeout", entry.reason)
        assertEquals("nothing was said, so nothing is redacted", "", entry.transcript)
    }

    private companion object {
        const val DICTATED = "tell Anna I am at the hospital"
        const val CLOCK_LEAD_MS = 4_000L
    }
}
