package com.bydmate.app.ui.debug

import com.bydmate.app.assistant.core.SessionTranscript
import com.bydmate.app.assistant.core.SessionTranscriptCodec
import com.bydmate.app.assistant.core.SessionTranscriptStore
import com.bydmate.app.assistant.core.TranscriptInput
import com.bydmate.app.assistant.core.TranscriptTool
import com.bydmate.app.assistant.core.TranscriptTransport
import com.bydmate.app.assistant.core.TranscriptTurn
import com.bydmate.app.assistant.core.TurnOrigin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executor

/**
 * U1-C: [SessionTranscriptsViewModel] over a real [SessionTranscriptStore] built on temp files
 * (internal constructor, fake Downloads dir, fixed wall clock): list passthrough in store order,
 * the Idle -> Exporting -> Exported/Failed transitions, the CAS re-entry guard, and dismiss.
 * The store's own ring/file/export behaviour is pinned by `SessionTranscriptStoreTest`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionTranscriptsViewModelTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()
    private val ioDispatcher = StandardTestDispatcher()
    private lateinit var downloads: File

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        downloads = tmp.newFolder("downloads")
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun newStore(): SessionTranscriptStore = SessionTranscriptStore(
        file = File(tmp.root, SessionTranscriptStore.FILE_NAME),
        executor = Executor { it.run() },
        downloadsDir = { downloads },
        wallClock = { FIXED_NOW_MS },
    )

    private fun chain(id: String, ended: Long = 2000L): SessionTranscript = SessionTranscript(
        chainId = id,
        sessionIds = listOf("session-$id"),
        startedWallMs = 1000L,
        endedWallMs = ended,
        finalized = true,
        origin = TurnOrigin.VOICE,
        transport = TranscriptTransport(route = "route-1", model = "model-$id", upstream = "up-1"),
        turns = listOf(
            TranscriptTurn(
                turnId = "turn-1",
                origin = TurnOrigin.VOICE,
                input = TranscriptInput(text = "hello $id", source = "mic", kind = "voice"),
                tools = listOf(TranscriptTool(callId = "call-1", name = "web_search", ok = true)),
            ),
        ),
    )

    @Test
    fun `fresh store exposes an empty chain list and idle export state`() {
        val viewModel = SessionTranscriptsViewModel(newStore(), ioDispatcher)

        assertTrue(viewModel.chains.value.isEmpty())
        assertEquals(SessionTranscriptExportState.Idle, viewModel.exportState.value)
    }

    @Test
    fun `chains mirror the store newest first with display fields and live upserts`() {
        val store = newStore()
        val viewModel = SessionTranscriptsViewModel(store, ioDispatcher)

        store.upsert(chain("older", ended = 1111L))
        store.upsert(chain("newer", ended = 2222L))

        val chains = viewModel.chains.value
        assertEquals(listOf("newer", "older"), chains.map { it.chainId })
        val latest = chains.first()
        assertEquals("model-newer", latest.transport.model)
        assertEquals("route-1", latest.transport.route)
        assertEquals("hello newer", latest.turns.single().input.text)
        assertEquals("web_search", latest.turns.single().tools.single().name)
        assertTrue(latest.finalized)
    }

    @Test
    fun `export publishes exporting then exported for the requested chain only`() = runTest {
        val store = newStore()
        store.upsert(chain("a", ended = 1111L))
        store.upsert(chain("b", ended = 2222L))
        val viewModel = SessionTranscriptsViewModel(store, ioDispatcher)

        viewModel.export("a")
        assertEquals(SessionTranscriptExportState.Exporting("a"), viewModel.exportState.value)

        // The store call runs on the separate io scheduler: draining Main alone must not finish it.
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(SessionTranscriptExportState.Exporting("a"), viewModel.exportState.value)
        ioDispatcher.scheduler.advanceUntilIdle()
        testDispatcher.scheduler.advanceUntilIdle()

        val exported = viewModel.exportState.value as SessionTranscriptExportState.Exported
        assertEquals("a", exported.chainId)
        val file = File(exported.path)
        assertEquals(downloads.canonicalPath, file.parentFile.canonicalPath)
        assertEquals(file.length().toInt(), exported.bytes)
        assertEquals(1111L, SessionTranscriptCodec.decode(file.readText())?.endedWallMs)
        assertEquals(1, downloads.listFiles()?.size)
    }

    @Test
    fun `export of an unknown chain surfaces a safe failure and writes nothing`() = runTest {
        val store = newStore()
        store.upsert(chain("a"))
        val viewModel = SessionTranscriptsViewModel(store, ioDispatcher)

        viewModel.export("missing")
        testDispatcher.scheduler.advanceUntilIdle()
        ioDispatcher.scheduler.advanceUntilIdle()
        testDispatcher.scheduler.advanceUntilIdle()

        val failed = viewModel.exportState.value as SessionTranscriptExportState.Failed
        assertEquals("missing", failed.chainId)
        assertTrue(failed.reason.contains("no transcript chain to export"))
        assertEquals(0, downloads.listFiles()?.size ?: 0)
    }

    @Test
    fun `second export and dismiss while one is running are ignored`() = runTest {
        val store = newStore()
        store.upsert(chain("a", ended = 1111L))
        store.upsert(chain("b", ended = 2222L))
        val viewModel = SessionTranscriptsViewModel(store, ioDispatcher)

        viewModel.export("a")
        viewModel.export("b")
        viewModel.dismissExportResult()
        assertEquals(SessionTranscriptExportState.Exporting("a"), viewModel.exportState.value)

        testDispatcher.scheduler.advanceUntilIdle()
        ioDispatcher.scheduler.advanceUntilIdle()
        testDispatcher.scheduler.advanceUntilIdle()

        val exported = viewModel.exportState.value as SessionTranscriptExportState.Exported
        assertEquals("a", exported.chainId)
        assertEquals(1, downloads.listFiles()?.size)
    }

    @Test
    fun `dismiss clears a finished export and a later export runs again`() = runTest {
        val store = newStore()
        store.upsert(chain("a"))
        store.upsert(chain("b"))
        val viewModel = SessionTranscriptsViewModel(store, ioDispatcher)

        viewModel.export("a")
        testDispatcher.scheduler.advanceUntilIdle()
        ioDispatcher.scheduler.advanceUntilIdle()
        testDispatcher.scheduler.advanceUntilIdle()
        viewModel.dismissExportResult()
        assertEquals(SessionTranscriptExportState.Idle, viewModel.exportState.value)
        viewModel.dismissExportResult()
        assertEquals(SessionTranscriptExportState.Idle, viewModel.exportState.value)

        viewModel.export("b")
        assertEquals(SessionTranscriptExportState.Exporting("b"), viewModel.exportState.value)
        testDispatcher.scheduler.advanceUntilIdle()
        ioDispatcher.scheduler.advanceUntilIdle()
        testDispatcher.scheduler.advanceUntilIdle()
        val exported = viewModel.exportState.value as SessionTranscriptExportState.Exported
        assertEquals("b", exported.chainId)
        assertEquals(2, downloads.listFiles()?.size)
    }

    private companion object {
        const val FIXED_NOW_MS = 1_700_000_000_000L
    }
}

/*
 * Logic Verified: the io dispatcher is a distinct scheduler from Main and an export stays
 * Exporting until it is drained; empty initial state; chains mirror the real store newest-first with transport,
 * turn input and tool fields intact and live upserts visible; export goes Idle -> Exporting
 * (synchronously) -> Exported carrying the requested chain id, the Downloads path and the byte
 * count, writing exactly that chain; an unknown chain id surfaces Failed with the store's safe
 * reason and writes no file; a concurrent export attempt and a dismiss while Exporting are
 * ignored (one file, first chain wins); dismiss clears a finished result (idempotent on Idle)
 * and a later export runs again.
 * Bugs Documented: none found; no known_issues entries created.
 * Fakes Updated: none (real SessionTranscriptStore on TemporaryFolder + fake Downloads dir).
 * Review Status: pending dedicated test review.
 */
