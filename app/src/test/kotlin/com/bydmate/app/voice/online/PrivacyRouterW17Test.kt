package com.bydmate.app.voice.online

import com.bydmate.app.assistant.core.PhoneContentKind
import com.bydmate.app.assistant.core.PhoneContentPolicy
import com.bydmate.app.voice.TtsEngine
import com.bydmate.app.voice.TtsGender
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * W-17 HAR-15/TST-9: online speech carrying phone content bypasses the short-phrase
 * disk cache on a real [TtsRouter] (the phrase directory stays empty for a marked
 * phone phrase, while an unmarked short phrase is cached as a control), and the
 * phrase-cache format version that triggers the one-time clear on update is pinned
 * at 2 (the clear itself runs in `VoiceModule` DI wiring at app start).
 *
 * Logic verified: real [TtsRouter] over [RecordingTtsEngine] + [FakeOnlineTtsBackend]
 * with [PhoneContentPolicy]'s sensitive-phrase registry, TemporaryFolder phrase dir.
 * Bugs documented: none.
 */
class PrivacyRouterW17Test {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val scopes = mutableListOf<CoroutineScope>()

    @After
    fun tearDown() {
        scopes.forEach { it.cancel() }
        PhoneContentPolicy.clearSensitivePhrases()
    }

    private fun router(
        delegate: RecordingTtsEngine,
        backend: FakeOnlineTtsBackend,
        phraseDir: File,
    ): TtsRouter {
        val scope = ioTestScope()
        scopes += scope
        return TtsRouter(
            delegate = delegate,
            backends = listOf(backend),
            selectedSource = { backend.id },
            selectedGender = { TtsGender.MALE },
            precachePhrases = { emptyList() },
            scope = scope,
            phraseDir = phraseDir,
            onOnlineFailure = { },
        )
    }

    private fun speakAll(router: TtsRouter, vararg messages: String) {
        val queue: TtsEngine.SpeechQueue = router.startQueue()!!
        messages.forEach { text ->
            queue.enqueue(text)
            queue.endMessage()
        }
        queue.finish()
        runBlocking { withTimeout(10_000) { queue.awaitPlayed() } }
    }

    private fun phraseFiles(dir: File): List<File> =
        dir.walkTopDown().filter { it.isFile && it.name != ".gitignore" }.toList()

    @Test
    fun `HAR-15 phone phrase bypasses the phrase cache and leaves the directory empty`() {
        PhoneContentPolicy.markSensitivePhrase("Anna belt je")
        val phraseDir = tempFolder.newFolder("phrase-cache")
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        val router = router(delegate, backend, phraseDir)

        speakAll(router, "Anna belt je")

        assertTrue(
            "the phone phrase was synthesized online, not skipped: ${backend.synthTexts}",
            backend.synthTexts.contains("Anna belt je"),
        )
        assertEquals(
            "phone content never enters the in-memory phrase cache",
            0,
            router.phraseCacheSizeForTest(),
        )
        assertTrue(
            "phone content never reaches the phrase disk cache: ${phraseFiles(phraseDir)}",
            phraseFiles(phraseDir).isEmpty(),
        )
    }

    @Test
    fun `control unmarked short phrase is cached while the marked one is not`() {
        PhoneContentPolicy.markSensitivePhrase("Anna belt je")
        val phraseDir = tempFolder.newFolder("phrase-cache")
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        val router = router(delegate, backend, phraseDir)

        speakAll(router, "Anna belt je")
        speakAll(router, "Ok then.")

        assertTrue(
            "the unmarked phrase proves the cache works: ${backend.synthTexts}",
            backend.synthTexts.contains("Ok then."),
        )
        awaitTrue(deadlineMs = 5_000) { router.phraseCacheSizeForTest() >= 1 }
        assertEquals(
            "only the unmarked phrase is cached",
            1,
            router.phraseCacheSizeForTest(),
        )
    }

    @Test
    fun `M1 an announcement saying a marked short name is never cached`() {
        PhoneContentPolicy.markSensitiveName("Anna", PhoneContentKind.CALLS)
        val phraseDir = tempFolder.newFolder("phrase-cache-name")
        val backend = FakeOnlineTtsBackend(capabilities = null)
        val router = router(RecordingTtsEngine(), backend, phraseDir)

        speakAll(router, "Ik bel Anna.")

        assertTrue(backend.synthTexts.contains("Ik bel Anna."))
        assertEquals(0, router.phraseCacheSizeForTest())
        assertTrue("name cached on disk: ${phraseFiles(phraseDir)}", phraseFiles(phraseDir).isEmpty())
    }

    @Test
    fun `H1 the mark follows the text that sanitizing rewrote`() {
        // The emoji is dropped before synthesis, so the spoken text no longer contains the marked one.
        val marked = "Bericht van Anna \uD83D\uDC4D gelezen"
        PhoneContentPolicy.markSensitivePhrase(marked, PhoneContentKind.MESSAGES)
        val phraseDir = tempFolder.newFolder("phrase-cache-sanitized")
        val backend = FakeOnlineTtsBackend(capabilities = null)
        val router = router(RecordingTtsEngine(), backend, phraseDir)

        speakAll(router, marked)

        assertTrue(
            "the emoji must have been sanitized away: ${backend.synthTexts}",
            backend.synthTexts.isNotEmpty() && backend.synthTexts.none { it.contains("\uD83D\uDC4D") },
        )
        assertEquals(0, router.phraseCacheSizeForTest())
        assertTrue("phone phrase cached on disk: ${phraseFiles(phraseDir)}", phraseFiles(phraseDir).isEmpty())
    }

    @Test
    fun `HAR-15 kind-tagged phone phrase still bypasses the cache after another kind is revoked`() {
        PhoneContentPolicy.markSensitivePhrase("Afspraak om drie uur", PhoneContentKind.CALENDAR)
        PhoneContentPolicy.markSensitivePhrase("Bericht van Anna gelezen", PhoneContentKind.MESSAGES)
        // Revoking the calendar must not unprotect the still-enabled messages phrase.
        PhoneContentPolicy.clearSensitivePhrases(PhoneContentKind.CALENDAR)
        val phraseDir = tempFolder.newFolder("phrase-cache-kind")
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        val router = router(delegate, backend, phraseDir)

        speakAll(router, "Bericht van Anna gelezen")

        assertTrue(backend.synthTexts.contains("Bericht van Anna gelezen"))
        assertEquals(0, router.phraseCacheSizeForTest())
        assertTrue(
            "a messages phrase stays out of the disk cache: ${phraseFiles(phraseDir)}",
            phraseFiles(phraseDir).isEmpty(),
        )
    }

    @Test
    fun `HAR-15 in-flight streamed speech of a kind revoked mid-flight is not cached`() {
        val text = "Afspraak bij de tandarts"
        PhoneContentPolicy.markSensitivePhrase(text, PhoneContentKind.CALENDAR)
        val phraseDir = tempFolder.newFolder("phrase-cache-inflight")
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        backend.streamBehavior = { request, sink ->
            started.complete(Unit)
            release.await()
            sink.onChunk(SpeechChunk(request.messageId, 0, floatArrayOf(0.1f, 0.2f), 24_000))
        }
        val router = router(delegate, backend, phraseDir)
        val queue: TtsEngine.SpeechQueue = router.startQueue()!!
        queue.enqueue(text)
        queue.endMessage()
        queue.finish()
        runBlocking { withTimeout(10_000) { started.await() } }

        // The calendar is switched off while this speech is still synthesizing.
        PhoneContentPolicy.clearSensitivePhrases(PhoneContentKind.CALENDAR)
        release.complete(Unit)
        runBlocking { withTimeout(10_000) { queue.awaitPlayed() } }
        awaitIdle(scopes.single())

        assertEquals(
            "speech that entered synthesis as calendar content is never cached",
            0,
            router.phraseCacheSizeForTest(),
        )
        assertTrue(
            "and never reaches the disk cache: ${phraseFiles(phraseDir)}",
            phraseFiles(phraseDir).isEmpty(),
        )
    }

    @Test
    fun `HAR-15 phrase cache version pins the one-time clear on update`() {
        // VoiceModule clears entries written by older formats once, keyed on this
        // version; version 2 is the first format that refuses phone phrases.
        assertTrue(
            "PHRASE_CACHE_VERSION must stay >= 2 so pre-fix entries are cleared once",
            TtsRouter.PHRASE_CACHE_VERSION >= 2,
        )
    }
}
