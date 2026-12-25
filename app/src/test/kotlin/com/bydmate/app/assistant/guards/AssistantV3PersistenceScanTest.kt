package com.bydmate.app.assistant.guards

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.assistant.core.Compactor
import com.bydmate.app.assistant.core.EarlierTodayStore
import com.bydmate.app.assistant.core.PhoneContentPolicy
import com.bydmate.app.assistant.core.SessionTranscriptExport
import com.bydmate.app.assistant.core.SessionTranscriptRecorder
import com.bydmate.app.assistant.core.SessionTranscriptStore
import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.core.TurnOrigin
import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.core.TurnOutput
import com.bydmate.app.assistant.core.TurnToolOutcome
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.fakes.realTools
import com.bydmate.app.assistant.llm.LlmMessage
import com.bydmate.app.assistant.llm.LlmToolCall
import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.ports.ReminderSaveResult
import com.bydmate.app.assistant.services.ReminderService
import com.bydmate.app.assistant.signals.CarSignals
import com.bydmate.app.assistant.signals.CarSignalsFeed
import com.bydmate.app.assistant.testkit.FakeCarSignals
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.reminders.ReminderCalendarGateway
import com.bydmate.app.data.reminders.ReminderKind
import com.bydmate.app.data.reminders.ReminderRefs
import com.bydmate.app.data.reminders.ReminderRepeat
import com.bydmate.app.data.reminders.ReminderRepository
import com.bydmate.app.data.reminders.reminderRow
import io.mockk.every
import io.mockk.mockk
import javax.inject.Provider
import com.bydmate.app.voice.VoiceJournal
import com.bydmate.app.voice.VoiceJournalDump
import com.bydmate.app.voice.VoiceJournalEntry
import com.bydmate.app.voice.online.PhraseDiskCache
import com.bydmate.app.voice.online.TtsPcm
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executor
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * P14-U3C persistence sentinel scan (plan Section 4.10 item 18, AV-16, S77; plan
 * Section 7 "persistence"): invented message/calendar/call sentinel strings are driven
 * through the production writing paths — the compactor-fed earlier-today store in the
 * `voice` preferences, the session-transcript recorder over a real file-backed store,
 * a transcript export, the voice journal's link-content omission, and the phrase disk
 * cache — then every persisted byte is scanned. No sentinel may survive anywhere; the
 * content-free marker [PhoneContentPolicy.OMITTED] must stand in where the store keeps
 * text. The phrase disk cache stores only SHA-256-named PCM files, so there the scan
 * asserts byte absence (no text marker applies). The Room table is covered by
 * [AssistantV3PersistenceRoomScanTest] in this file.
 *
 * Sister suite `core/PhoneContentSentinelTest.kt` pins the compactor, earlier-today,
 * transcript/export and journal stores at unit level with one sentinel (not the phrase
 * disk cache or Room); this guard widens it to three distinct sentinels (one per link
 * surface) in a single filesystem sweep and adds the phrase cache and the Room half
 * ([AssistantV3PersistenceRoomScanTest]) so a leak on any surface fails here.
 */
class AssistantV3PersistenceScanTest {

    private val inlineExecutor = Executor { it.run() }
    private val sentinels = listOf(SENTINEL_MESSAGE, SENTINEL_CALENDAR, SENTINEL_CALL)

    private fun assertNoSentinel(label: String, text: String) {
        for (sentinel in sentinels) {
            assertFalse("$label leaks $sentinel", text.contains(sentinel))
        }
    }

    /** Real history: one exchange touching message text, calendar details and call history. */
    private fun linkHistory(): List<LlmMessage> = listOf(
        LlmMessage.User("<context time=\"x\"/>\n<driver>read my messages, calendar and calls</driver>"),
        LlmMessage.Assistant(
            content = "",
            toolCalls = listOf(
                LlmToolCall("c1", "messages", """{"action":"text","ref":"t1"}"""),
                LlmToolCall("c2", "calendar", """{"details":true,"query":"dentist"}"""),
                LlmToolCall("c3", "call_history", """{}"""),
            ),
        ),
        LlmMessage.Tool("c1", """{"status":"text","messages":[{"text":"$SENTINEL_MESSAGE"}]}"""),
        LlmMessage.Tool("c2", """{"status":"found","title":"$SENTINEL_CALENDAR"}"""),
        LlmMessage.Tool("c3", """{"status":"found","calls":[{"name":"$SENTINEL_CALL"}]}"""),
        LlmMessage.Assistant(
            content = "Messages: $SENTINEL_MESSAGE. Calendar: $SENTINEL_CALENDAR. Calls: $SENTINEL_CALL.",
            spoken = true,
        ),
    )

    private fun systemOutput(): TurnOutput = TurnOutput.cancelled(TurnOrigin.SYSTEM).copy(
        turnId = 7L,
        outcome = TurnOutcome.COMPLETED,
        finalReply = "Played: $SENTINEL_MESSAGE $SENTINEL_CALENDAR $SENTINEL_CALL",
        toolOutcomes = listOf(
            TurnToolOutcome(
                callId = "c1",
                name = "messages",
                argumentsJson = """{"action":"text","ref":"t1"}""",
                status = "found",
                ok = true,
                endsTurn = false,
                resultJson = """{"messages":[{"text":"$SENTINEL_MESSAGE"}]}""",
            ),
            TurnToolOutcome(
                callId = "c2",
                name = "calendar",
                argumentsJson = """{"details":true}""",
                status = "found",
                ok = true,
                endsTurn = false,
                resultJson = """{"title":"$SENTINEL_CALENDAR"}""",
            ),
            TurnToolOutcome(
                callId = "c3",
                name = "call_history",
                argumentsJson = """{}""",
                status = "found",
                ok = true,
                endsTurn = false,
                resultJson = """{"name":"$SENTINEL_CALL"}""",
            ),
        ),
    )

    @Test
    fun `earlier today digest drops the phone-content exchange instead of persisting a marker`() {
        // The compactor classifies the real link exchange as phone content...
        val exchange = Compactor().exchanges(linkHistory()).single()
        assertTrue("exchange must be classified as phone content", exchange.phoneContent)
        assertEquals(PhoneContentPolicy.OMITTED, exchange.driver)
        assertEquals(PhoneContentPolicy.OMITTED, exchange.answer)

        // ...and the production idle-expiry path persists exactly that through the
        // store's earlier-today seam into the shared `voice` preferences.
        val fixture = RunnerFixture(realTools(FakePorts()))
        val conversation = fixture.store.acquire(fixture.mono.nowMs())
        conversation.append(linkHistory())
        fixture.advanceAll(fixture.settings.idleMinutes() * 60_000L + 1_000L)
        fixture.store.acquire(fixture.mono.nowMs())

        val earlier = EarlierTodayStore(fixture.prefs, clock = { fixture.wall.nowMs() }, timeZone = RunnerFixture.UTC)
        // D-9: EarlierTodayStore drops OMITTED exchanges entirely — zero entries persist.
        val entries = earlier.entries(fixture.wall.nowMs())
        assertEquals("no digest entry was persisted", 0, entries.size)

        val storedText = fixture.prefs.values.values.joinToString("\n") { it?.toString().orEmpty() }
        assertNoSentinel("voice preferences", storedText)
        assertFalse("the marker itself must not persist either", storedText.contains(PhoneContentPolicy.OMITTED))
        assertNoSentinel("earlier-today prompt block", earlier.promptBlock(fixture.wall.nowMs()))
    }

    @Test
    fun `compaction digest successor system block and transcript carry only the marker`() {
        val fixture = RunnerFixture(realTools(FakePorts()))
        val conversation = fixture.store.acquire(fixture.mono.nowMs())
        // Filler first (past the compaction message limit), link exchange last so the
        // digest's last-exchanges window keeps it.
        repeat(30) { index ->
            conversation.append(LlmMessage.User("filler $index"))
            conversation.append(LlmMessage.Assistant(content = "ok $index"))
        }
        conversation.append(linkHistory())

        val digest = Compactor().digest(conversation)
        assertTrue("digest is the compaction block", digest.contains(Compactor.HEADER))
        assertNoSentinel("compaction digest", digest)
        assertTrue("marker stands in for link content in the digest", digest.contains(PhoneContentPolicy.OMITTED))

        // Force compaction through the production acquire path: the successor's
        // System[1] is seeded with the digest and must hold only the marker.
        val successor = fixture.store.acquire(fixture.mono.nowMs())
        assertNotEquals("compaction started a successor session", conversation.id, successor.id)
        val successorText = successor.systemMessages.joinToString("\n") { it.content } + "\n" +
            successor.history.joinToString("\n") { it.toString() }
        assertNoSentinel("compaction successor", successorText)
        assertTrue("successor carries the digest marker", successorText.contains(PhoneContentPolicy.OMITTED))

        // The transcript recorder persists that digest on compaction (ConversationStore
        // transcript seam): the persisted chain must hold only the marker too.
        val root = Files.createTempDirectory("v3-digest-scan").toFile()
        try {
            val transcriptFile = File(root, SessionTranscriptStore.FILE_NAME)
            val recorder = SessionTranscriptRecorder(
                SessionTranscriptStore(
                    file = transcriptFile,
                    executor = inlineExecutor,
                    downloadsDir = { root },
                    wallClock = { 5_000L },
                ),
                clock = { 5_000L },
            )
            recorder.onCompaction("chain-digest", digest, 5_000L)
            assertTrue("transcript file exists after compaction record", transcriptFile.isFile)
            val transcriptText = transcriptFile.readText()
            assertNoSentinel("transcript after compaction", transcriptText)
            assertTrue("transcript carries the digest marker", transcriptText.contains(PhoneContentPolicy.OMITTED))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `transcript file journal phrase cache and export carry no sentinel`() {
        val root = Files.createTempDirectory("v3-persistence-scan").toFile()
        try {
            val filesDir = File(root, "files").apply { mkdirs() }
            driveTranscriptAndExport(root, filesDir)
            driveVoiceJournal(filesDir)
            drivePhraseCache(filesDir)
            sweepTree(root)
        } finally {
            root.deleteRecursively()
        }
    }

    /** Session transcripts in filesDir plus a Downloads export of the same chain. */
    private fun driveTranscriptAndExport(root: File, filesDir: File) {
        val transcriptFile = File(filesDir, SessionTranscriptStore.FILE_NAME)
        val transcriptStore = SessionTranscriptStore(
            file = transcriptFile,
            executor = inlineExecutor,
            downloadsDir = { root },
            wallClock = { 5_000L },
        )
        val recorder = SessionTranscriptRecorder(transcriptStore, clock = { 5_000L })
        recorder.onTurn(
            TurnInput.SystemTrigger(
                text = "read the message aloud",
                kind = "message_played",
                untrustedBlocks = sentinels,
            ),
            systemOutput(),
            "s1",
            "chain-scan",
        )
        assertTrue("transcript file exists", transcriptFile.isFile)
        val transcriptText = transcriptFile.readText()
        assertNoSentinel("session transcript file", transcriptText)
        assertTrue("marker stands in for link content", transcriptText.contains(PhoneContentPolicy.OMITTED))

        val exported = when (val result = transcriptStore.export("chain-scan")) {
            is SessionTranscriptExport.Exported -> File(result.path)
            is SessionTranscriptExport.Failed -> {
                fail("export must succeed deterministically, got $result")
                error("unreachable: JUnit fail throws")
            }
        }
        assertTrue("export file exists", exported.isFile)
        val exportText = exported.readText()
        assertNoSentinel("transcript export", exportText)
        assertTrue("export carries the marker", exportText.contains(PhoneContentPolicy.OMITTED))
    }

    /** Voice journal (filesDir/voice_journal.json): sentinel entry omitted, benign one kept. */
    private fun driveVoiceJournal(filesDir: File) {
        val journalFile = File(filesDir, VoiceJournal.FILE_NAME)
        val journal = VoiceJournal(journalFile, inlineExecutor)
        journal.add(
            VoiceJournalEntry(
                timestampMs = 1_000L,
                transcript = SENTINEL_MESSAGE,
                route = VoiceJournalEntry.Route.AGENT,
                detail = "calendar $SENTINEL_CALENDAR",
                outcome = VoiceJournalEntry.Outcome.OK,
                answer = SENTINEL_CALL,
            ),
        )
        journal.add(
            VoiceJournalEntry(
                timestampMs = 500L,
                transcript = "hello",
                route = VoiceJournalEntry.Route.AGENT,
                detail = "weather",
                outcome = VoiceJournalEntry.Outcome.OK,
                answer = "sunny",
            ),
        )
        // Negative control (TST-8): BEFORE the production omission runs, the raw journal
        // really does carry the sentinels — so the clean scan below can fail when the
        // filter (production caller: AssistantVoiceBridge.omitJournalLinkContent) stops
        // running, instead of passing vacuously against an empty file.
        val beforeOmit = journalFile.readText()
        for (sentinel in sentinels) {
            assertTrue("control: journal must hold $sentinel before omission", beforeOmit.contains(sentinel))
        }
        assertTrue("link entry was omitted", journal.omitLinkContent(sinceMs = 1_000L))
        val journalText = journalFile.readText()
        assertNoSentinel("voice journal file", journalText)
        assertTrue("journal carries the marker", journalText.contains(PhoneContentPolicy.OMITTED))
        assertTrue("the benign older entry survives", journalText.contains("hello"))
    }

    /**
     * Diagnostic-export leg (TST-8): the dump's voice section is exactly
     * [VoiceJournalDump.lines] over the persisted journal entries
     * (`DiagnosticDumpWriter` agent section). After the production omission the dump
     * lines carry only the marker; the control pair proves the same lines DO carry a
     * sentinel when the omission has not run, so this scan can fail.
     */
    @Test
    fun `diagnostic voice section shows the marker after omission and the sentinel before it`() {
        val entry = VoiceJournalEntry(
            timestampMs = 1_000L,
            transcript = SENTINEL_MESSAGE,
            route = VoiceJournalEntry.Route.AGENT,
            detail = "calendar $SENTINEL_CALENDAR",
            outcome = VoiceJournalEntry.Outcome.OK,
            answer = SENTINEL_CALL,
        )
        val before = VoiceJournalDump.lines(listOf(entry), limit = 20, answerChars = 200)
            .joinToString("\n")
        // The dump renders transcript (heard=) and answer only (VoiceJournalDump.kt:25,31);
        // the journal `detail` field is never printed, so the calendar sentinel carried
        // there is absent from the dump both before and after omission — pinned as such.
        for (sentinel in listOf(SENTINEL_MESSAGE, SENTINEL_CALL)) {
            assertTrue("control: dump lines must show $sentinel before omission", before.contains(sentinel))
        }
        assertFalse(
            "dump never renders the journal detail field",
            before.contains(SENTINEL_CALENDAR),
        )

        val omitted = entry.copy(
            transcript = PhoneContentPolicy.OMITTED,
            detail = PhoneContentPolicy.OMITTED,
            answer = PhoneContentPolicy.OMITTED,
        )
        val after = VoiceJournalDump.lines(listOf(omitted), limit = 20, answerChars = 200)
            .joinToString("\n")
        assertNoSentinel("diagnostic voice section", after)
        assertTrue("dump lines carry the omission marker", after.contains(PhoneContentPolicy.OMITTED))
    }

    /** Phrase disk cache: the phrase text enters only the SHA-256 key, never the bytes. */
    private fun drivePhraseCache(filesDir: File) {
        val phraseDir = File(filesDir, "phrase-cache").apply { mkdirs() }
        val phraseCache = PhraseDiskCache(phraseDir)
        val phraseText = "Played $SENTINEL_MESSAGE $SENTINEL_CALENDAR $SENTINEL_CALL"
        val phraseKey = "v5|fake-backend|f|fake-voice|$phraseText"
        phraseCache.write(phraseKey, TtsPcm(FloatArray(32) { 0.1f }, 16_000))
        assertNotNull("phrase cache actually stored the phrase", phraseCache.read(phraseKey))
        val phraseFiles = phraseDir.walkTopDown().filter { it.isFile }.toList()
        assertTrue("phrase cache wrote files", phraseFiles.isNotEmpty())
        for (file in phraseFiles) {
            assertNoSentinel("phrase cache file name ${file.name}", file.name)
            assertNoSentinel("phrase cache bytes ${file.name}", file.readBytes().toString(Charsets.ISO_8859_1))
        }
    }

    /** One sweep over the whole simulated filesDir + export tree. */
    private fun sweepTree(root: File) {
        val swept = root.walkTopDown().filter { it.isFile }.toList()
        assertTrue("sweep found persisted files", swept.size >= 4)
        for (file in swept) {
            assertNoSentinel("filesDir sweep ${file.name}", file.readBytes().toString(Charsets.ISO_8859_1))
        }
    }

    private companion object {
        const val SENTINEL_MESSAGE = "SENTINEL-MSG-4101"
        const val SENTINEL_CALENDAR = "SENTINEL-CAL-4102"
        const val SENTINEL_CALL = "SENTINEL-CALL-4103"
    }
}

/**
 * Room half of the S77 scan (plan Section 7), scoped honestly (plan Section 4.14):
 * reminders are "stored in Room and backed up, as the driver's own data" — there is NO
 * [PhoneContentPolicy] redaction on the reminder write path (no reference in
 * the `data/reminders` package, `ReminderService` or `ReminderRepository`, a DAO pass-through),
 * and the service round-trips driver-authored text verbatim. Feeding a link sentinel
 * in as driver dictation would therefore legitimately persist, so this class does NOT
 * claim redaction and never inserts a pre-baked marker row. What it pins instead: the
 * real production write paths ([ReminderService.saveTimeReminder] car-only and
 * `saveCarOrPlace`) over a real in-memory Room database persist exactly the
 * driver-authored rows, and the ENTIRE persisted row (read back, every column via
 * `toString()`) carries no link sentinel. Keeping link-derived text out of those
 * inputs is the taint/confirmation gates' job (AV-17, golden S77); this scan guards
 * the shape of what reaches Room after they have run. The gateway is never consulted
 * on the car-only path (`ReminderService.kt:180-183`), hence the relaxed stub.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class AssistantV3PersistenceRoomScanTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `reminder rows written through the real service hold only driver text and no link sentinel`() = runBlocking {
        val repository = ReminderRepository(db.reminderDao())
        val feed = mockk<CarSignalsFeed> { every { latestLocation() } returns null }
        val service = ReminderService(
            repository = repository,
            refs = ReminderRefs(),
            gateway = mockk<ReminderCalendarGateway>(relaxed = true),
            settings = AssistantSettings(FakeSharedPreferences()),
            feed = feed,
            signals = FakeCarSignals(CarSignals()),
            engine = Provider<AssistantEngine> { mockk<AssistantEngine>(relaxed = true) },
            clock = { NOW_MS },
        )

        // Real production writes: the car-only time-reminder path (no phone needed) and
        // the car/place path, both with driver-authored text only.
        val saved = service.saveTimeReminder(
            text = "Call the plumber at five",
            source = "remind me at five",
            atMs = NOW_MS + 600_000L,
            repeat = ReminderRepeat.ONCE,
            rrule = null,
            opKey = "s77-scan-op",
            carOnly = true,
        )
        assertTrue(
            "carOnly time reminder saved pending the phone calendar",
            saved is ReminderSaveResult.Saved && saved.pendingCalendar,
        )
        val carRow = service.saveCarOrPlace(
            reminderRow(
                kind = ReminderKind.CAR_START,
                text = "Check the boot lights",
                source = "check the boot lights at start",
            ),
        )
        assertEquals("car reminder persisted active", "active", carRow.state)

        // Read the rows back from Room and scan the ENTIRE persisted row (every column).
        val rows = repository.all()
        assertEquals("both service-written rows persisted", 2, rows.size)
        assertEquals(
            "driver-authored texts round-tripped verbatim (driver's own data, Section 4.14)",
            setOf("Call the plumber at five", "Check the boot lights"),
            rows.map { it.text }.toSet(),
        )
        val persisted = rows.joinToString("\n") { it.toString() }
        for (sentinel in listOf("SENTINEL-MSG-4101", "SENTINEL-CAL-4102", "SENTINEL-CALL-4103")) {
            assertFalse("Room row leaks $sentinel", persisted.contains(sentinel))
        }
        assertTrue("the scan reads a populated table", persisted.contains("Call the plumber at five"))
        assertTrue("the car reminder text persisted", persisted.contains("Check the boot lights"))
    }

    /**
     * Negative control (TST-8): inserting a sentinel into Room as driver-dictated reminder
     * text DOES surface it to the row scan — so the clean assertion in
     * [reminder rows written through the real service hold only driver text and no link sentinel]
     * can fail if a link sentinel ever reaches the table, instead of passing vacuously
     * against an empty or never-scanned table. (Reminder text is the driver's own data and
     * is stored verbatim by design; this control deliberately feeds the sentinel in as
     * dictation to prove detection, not as a link producer.)
     */
    @Test
    fun `control a sentinel inserted into Room is caught by the row scan`() = runBlocking {
        val repository = ReminderRepository(db.reminderDao())
        val feed = mockk<CarSignalsFeed> { every { latestLocation() } returns null }
        val service = ReminderService(
            repository = repository,
            refs = ReminderRefs(),
            gateway = mockk<ReminderCalendarGateway>(relaxed = true),
            settings = AssistantSettings(FakeSharedPreferences()),
            feed = feed,
            signals = FakeCarSignals(CarSignals()),
            engine = Provider<AssistantEngine> { mockk<AssistantEngine>(relaxed = true) },
            clock = { NOW_MS },
        )
        service.saveTimeReminder(
            text = "SENTINEL-MSG-4101",
            source = "remind me about the sentinel control",
            atMs = NOW_MS + 600_000L,
            repeat = ReminderRepeat.ONCE,
            rrule = null,
            opKey = "s77-control-op",
            carOnly = true,
        )
        val persisted = repository.all().joinToString("\n") { it.toString() }
        assertTrue(
            "control: the scan must catch the inserted sentinel in Room",
            persisted.contains("SENTINEL-MSG-4101"),
        )
    }

    private companion object {
        const val NOW_MS = 1_785_000_000_000L
    }
}
