package com.bydmate.app.ui.assistant.strip

import com.bydmate.app.assistant.cards.ConfirmationAction
import com.bydmate.app.assistant.cards.ConfirmationCard
import com.bydmate.app.assistant.cards.ConfirmationCardButton
import com.bydmate.app.assistant.cards.ListCard
import com.bydmate.app.assistant.cards.ListCardRow
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ListeningHint
import com.bydmate.app.assistant.core.SurfaceAnchor
import com.bydmate.app.assistant.core.SurfaceRequest
import com.bydmate.app.assistant.core.TurnOrigin
import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.core.TurnOutput
import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.core.VisibleStrip
import com.bydmate.app.assistant.core.VisibleStripKind
import com.bydmate.app.assistant.core.toActionOrigin
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.ports.MuteDuration
import com.bydmate.app.assistant.ports.MuteScope
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.SensitiveActionKind
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.stage.StripCallSignals
import com.bydmate.app.assistant.stage.StripGate
import com.bydmate.app.assistant.stage.StripSurfaces
import com.bydmate.app.assistant.testkit.FakeCardSurface
import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.testkit.FakeStageSpeech
import com.bydmate.app.assistant.testkit.VirtualStageScheduler
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.voice.VoiceLanguage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P8-U3 strip state machine (plan Section 4.12): one strip at a time with "+N", waits behind
 * dialogue with the 30 s cap, chime holds, countdown expiry, taps, disabled Play refresh and
 * attach failure. Virtual time only; the host runs dispatches inline like the window queue.
 */
class NotifierTest {

    private class FakeHost : StripHost {
        override var listener: StripTapListener? = null
        var attachResult = true
        val shown = mutableListOf<StripView>()
        var hideCount = 0

        override fun dispatch(action: Runnable) = action.run()

        override fun show(view: StripView, onResult: (Boolean) -> Unit) {
            shown += view
            onResult(attachResult)
        }

        override fun hide() {
            hideCount++
        }
    }

    private class FakeGate : StripGate {
        var waiting = false
        var chimeHeld = false
        var playDisabled = false

        override fun isWaitingForDialogue(): Boolean = waiting
        override fun isChimeHeld(): Boolean = chimeHeld
        override fun isPlayDisabled(): Boolean = playDisabled
    }

    private val clock = FakeClock(startMs = 0L)
    private val scheduler = VirtualStageScheduler(clock)
    private val host = FakeHost()
    private val gate = FakeGate()
    private var chimes = 0
    private val notifier = Notifier(host, gate, scheduler, { chimes++ }, clock::nowMs)

    @After
    fun tearDown() {
        StripSurfaces.publish(null)
        StripCallSignals.clearForTest()
    }

    @Suppress("LongParameterList")
    private fun message(
        ref: String?,
        sender: String = "Anna",
        countdownSeconds: Int = 20,
        onPlay: (() -> Unit)? = {},
        onDismiss: (() -> Unit)? = {},
        onExpire: (() -> Unit)? = {},
    ) = StripSpec(
        kind = VisibleStripKind.MESSAGE,
        ref = ref,
        sender = sender,
        countdownSeconds = countdownSeconds,
        onPlay = onPlay,
        onDismiss = onDismiss,
        onExpire = onExpire,
    )

    @Test
    fun `one strip at a time other threads accumulate plus N same thread updates in place`() {
        notifier.show(message("t1"))
        assertEquals(1, host.shown.size)
        assertEquals(0, host.shown.last().extra)

        notifier.show(message("t2", sender = "Jan"))
        assertEquals("Jan", host.shown.last().sender)
        assertEquals(1, host.shown.last().extra)

        notifier.show(message("t3", sender = "Piet"))
        assertEquals(2, host.shown.last().extra)

        // Same key again: updates the shown strip instead of growing the badge. Each show
        // attaches once and chimes exactly once: four shows, four chimes, never two per show.
        notifier.show(message("t3", sender = "Piet"))
        assertEquals(2, host.shown.last().extra)
        assertEquals("t3", StripSurfaces.visibleStrip()?.ref)
        assertEquals(4, chimes)
    }

    @Test
    fun `strip waits behind dialogue and appears when it clears`() {
        gate.waiting = true
        notifier.show(message("t1"))
        assertTrue(host.shown.isEmpty())

        gate.waiting = false
        scheduler.advance(STRIP_WAIT_RETRY_MS)
        assertEquals(1, host.shown.size)
    }

    @Test
    fun `strip waiting past thirty seconds is shown anyway`() {
        gate.waiting = true
        notifier.show(message("t1"))
        scheduler.advance(STRIP_MAX_WAIT_MS - 1)
        assertTrue("must still wait just before the cap", host.shown.isEmpty())

        scheduler.advance(1L)
        assertEquals("the 30 s cap releases the strip", 1, host.shown.size)
    }

    @Test
    fun `a shown strip is taken down when a new spec arrives during dialogue`() {
        notifier.show(message("t1"))
        assertEquals(1, host.shown.size)
        val hidesBefore = host.hideCount

        gate.waiting = true
        notifier.show(message("t2", sender = "Jan"))
        assertTrue("shown strip comes down while dialogue owns the screen", host.hideCount > hidesBefore)
        assertEquals(1, host.shown.size)

        gate.waiting = false
        scheduler.advance(STRIP_WAIT_RETRY_MS)
        assertEquals("Jan", host.shown.last().sender)
    }

    @Test
    fun `chime is held during speech or calls and when the spec disables it`() {
        gate.chimeHeld = true
        notifier.show(message("t1"))
        assertEquals(0, chimes)

        // Isolate the spec branch: gate released, but the spec itself disables the chime.
        gate.chimeHeld = false
        notifier.show(message("t1").copy(chime = false))
        assertEquals("a chime=false spec must never chime even when unheld", 0, chimes)

        notifier.show(message("t1"))
        assertEquals("a normal unheld spec chimes exactly once here", 1, chimes)
    }

    @Test
    fun `unheld chime plays once when the strip attaches`() {
        notifier.show(message("t1"))
        assertEquals(1, chimes)
    }

    @Test
    fun `countdown expiry hides the strip and calls onExpire`() {
        var expired = false
        notifier.show(message("t1", countdownSeconds = 5, onExpire = { expired = true }))
        scheduler.advance(4_999L)
        assertFalse(expired)

        scheduler.advance(1L)
        assertTrue(expired)
        assertNull(StripSurfaces.visibleStrip())
    }

    @Test
    fun `play tap hides first then runs the handler`() {
        var played = false
        var hidesAtPlay = -1
        notifier.show(
            message(
                "t1",
                onPlay = {
                    played = true
                    hidesAtPlay = host.hideCount
                },
            ),
        )
        val hidesBefore = host.hideCount
        host.listener!!.onPlayTapped()

        assertTrue(played)
        assertTrue("strip must be hidden before the handler runs", hidesAtPlay > hidesBefore)
        assertNull(StripSurfaces.visibleStrip())
    }

    @Test
    fun `dismiss tap hides and runs the dismiss handler`() {
        var dismissed = false
        notifier.show(message("t1", onDismiss = { dismissed = true }))
        host.listener!!.onCloseTapped()
        assertTrue(dismissed)
        assertNull(StripSurfaces.visibleStrip())
    }

    @Test
    fun `disabled play ignores the tap and refreshes after five hundred ms`() {
        var played = false
        gate.playDisabled = true
        notifier.show(message("t1", onPlay = { played = true }))
        assertFalse(host.shown.last().playEnabled)

        host.listener!!.onPlayTapped()
        assertFalse("disabled Play must not run its handler", played)

        gate.playDisabled = false
        scheduler.advance(STRIP_REFRESH_MS)
        assertTrue("refresh tick re-enables Play", host.shown.last().playEnabled)

        host.listener!!.onPlayTapped()
        assertTrue(played)
    }

    @Test
    fun `attach failure drops the strip with no publish chime or expiry`() {
        host.attachResult = false
        var expired = false
        notifier.show(message("t1", countdownSeconds = 2, onExpire = { expired = true }))

        assertNull(StripSurfaces.visibleStrip())
        assertEquals(0, chimes)
        scheduler.advance(5_000L)
        assertFalse(expired)
    }

    @Test
    fun `missed call strip offers callback not play`() {
        var called = false
        notifier.show(
            StripSpec.missedCall(
                settings = null,
                sender = "Anna",
                ref = "c1",
                onCallBack = { called = true },
            ),
        )
        assertFalse(host.shown.last().hasPlay)
        assertTrue(host.shown.last().hasCallBack)

        host.listener!!.onCallBackTapped()
        assertTrue(called)
    }

    @Test
    fun `screen entry is independent of the card and carries sender and ref only`() {
        notifier.show(message("t2", sender = "Anna"))
        val strip = StripSurfaces.visibleStrip()
        assertEquals("strip t2 (message) Anna", strip?.toScreenText())
        assertEquals(strip, VisibleStrip(VisibleStripKind.MESSAGE, "t2", "Anna"))
    }

    @Test
    fun `call signals publish and clear for the stage gate`() {
        assertFalse(StripCallSignals.isCallActive())
        StripCallSignals.publishCallActive(true)
        assertTrue(StripCallSignals.isCallActive())
        StripCallSignals.publishCallActive(false)
        assertFalse(StripCallSignals.isCallActive())
    }

    @Test
    fun `factories take countdown and sound from settings`() {
        val spec = StripSpec.message(settings = null, sender = "Anna", ref = "t9")
        assertEquals(20, spec.countdownSeconds)
        assertTrue(spec.chime)

        val earlier = StripSpec.earlierMessages(settings = null, count = 3)
        assertFalse("earlier-messages summary never chimes", earlier.chime)
        assertEquals(VisibleStripKind.EARLIER_MESSAGES, earlier.kind)

        val missed = StripSpec.missedCall(settings = null, sender = "Anna", hasNumber = false)
        assertFalse(missed.canCallBack)
        assertFalse(missed.canPlay)

        // With real settings the factories honor the driver's strip seconds and sound toggle.
        val settings = com.bydmate.app.assistant.core.AssistantSettings(
            com.bydmate.app.assistant.fakes.FakeSharedPreferences(),
        )
        settings.setMessagesStripSec(30)
        settings.setMessagesSound(false)
        val fromSettings = StripSpec.message(settings = settings, sender = "Anna", ref = "t9")
        assertEquals(30, fromSettings.countdownSeconds)
        assertFalse("sound off in settings must reach the spec", fromSettings.chime)

        val earlierFromSettings = StripSpec.earlierMessages(settings = settings, count = 3)
        assertEquals(30, earlierFromSettings.countdownSeconds)
        assertFalse(earlierFromSettings.chime)

        val missedFromSettings = StripSpec.missedCall(settings = settings, sender = "Anna")
        assertEquals(30, missedFromSettings.countdownSeconds)
        assertFalse("missed-call strips never chime from the factory", missedFromSettings.chime)

        settings.setMessagesSound(true)
        assertTrue(StripSpec.message(settings = settings, sender = "Anna", ref = "t9").chime)
    }

    // --- Mute control (message-text-display-and-muting plan, section 3). ---

    private val mutes = mutableListOf<Pair<MuteScope, MuteDuration>>()
    private var expiries = 0

    private fun mutable(
        ref: String = "t1",
        sender: String = "Anna",
        countdownSeconds: Int = 20,
        text: String? = null,
    ) = message(ref, sender, countdownSeconds, onExpire = { expiries++ }).copy(
        messageText = text?.let(::StripText),
        onMute = { scope, duration -> mutes += scope to duration },
    )

    private fun view() = host.shown.last()

    private fun tapPanel(id: Long = view().presentationId) = host.listener!!.onMutePanelTapped(id)

    private fun tapScope(scope: MuteScope, id: Long = view().presentationId) =
        host.listener!!.onMuteScopeTapped(id, scope)

    private fun tapMute(scope: MuteScope, duration: MuteDuration, id: Long = view().presentationId) =
        host.listener!!.onMuteTapped(id, scope, duration)

    @Test
    fun `a mute choice hides the strip before onMute gets it, once`() {
        val hidesAtMute = mutableListOf<Int>()
        notifier.show(
            mutable().copy(
                onMute = { scope, duration ->
                    hidesAtMute += host.hideCount
                    mutes += scope to duration
                    assertNull(StripSurfaces.visibleStrip())
                },
            ),
        )
        val id = view().presentationId
        val hidesBefore = host.hideCount

        tapMute(MuteScope.CHAT, MuteDuration.TRIP, id)
        tapMute(MuteScope.CHAT, MuteDuration.TRIP, id)

        assertEquals(listOf(MuteScope.CHAT to MuteDuration.TRIP), mutes)
        assertEquals(listOf(hidesBefore + 1), hidesAtMute)
        scheduler.advance(60_000L)
        assertEquals("a muted strip must not expire later", 0, expiries)
    }

    @Test
    fun `the arrow opens and closes the panel without muting`() {
        notifier.show(mutable())
        assertNull(view().mutePanel)

        tapPanel()
        assertEquals(MuteScope.CHAT, view().mutePanel)
        tapPanel()

        assertNull(view().mutePanel)
        assertTrue(mutes.isEmpty())
    }

    @Test
    fun `the switch chooses who without muting and a tile mutes that side for that long`() {
        notifier.show(mutable())
        tapPanel()

        tapScope(MuteScope.EVERYONE)
        assertEquals(MuteScope.EVERYONE, view().mutePanel)
        assertTrue(mutes.isEmpty())
        tapMute(MuteScope.EVERYONE, MuteDuration.FOUR_HOURS)

        assertEquals(listOf(MuteScope.EVERYONE to MuteDuration.FOUR_HOURS), mutes)
    }

    @Test
    fun `the panel starts on the chat every time it is opened`() {
        notifier.show(mutable())
        tapPanel()
        tapScope(MuteScope.EVERYONE)
        tapPanel()

        tapPanel()

        assertEquals(MuteScope.CHAT, view().mutePanel)
    }

    private fun expiresAfterOpening(countdownSeconds: Int, openAtMs: Long, expectedExpiryMs: Long) {
        notifier.show(mutable(countdownSeconds = countdownSeconds))
        scheduler.advance(openAtMs)
        tapPanel()
        scheduler.advance(expectedExpiryMs - openAtMs - 1)
        assertEquals("expired too early", 0, expiries)
        scheduler.advance(1)
        assertEquals("the strip expires normally with the panel open", 1, expiries)
        assertNull(StripSurfaces.visibleStrip())
    }

    @Test
    fun `opening the panel on a nearly expired strip gives fifteen seconds`() {
        expiresAfterOpening(countdownSeconds = 20, openAtMs = 19_000L, expectedExpiryMs = 34_000L)
    }

    @Test
    fun `opening the panel on a strip shorter than fifteen seconds gives fifteen seconds`() {
        expiresAfterOpening(countdownSeconds = 5, openAtMs = 0L, expectedExpiryMs = 15_000L)
    }

    @Test
    fun `opening the panel does not shorten a longer remaining time`() {
        expiresAfterOpening(countdownSeconds = 60, openAtMs = 10_000L, expectedExpiryMs = 60_000L)
    }

    @Test
    fun `opening the panel on a strip without countdown does not start one`() {
        notifier.show(mutable(countdownSeconds = 0))
        tapPanel()

        scheduler.advance(3_600_000L)

        assertEquals(0, expiries)
        assertEquals(MuteScope.CHAT, view().mutePanel)
    }

    @Test
    fun `a newer message of the chat keeps panel and choice and holds the text until closed`() {
        notifier.show(mutable(countdownSeconds = 5, text = "first"))
        val oldId = view().presentationId
        tapPanel()
        tapScope(MuteScope.EVERYONE)

        notifier.show(mutable(countdownSeconds = 5, text = "second"))

        assertEquals(MuteScope.EVERYONE, view().mutePanel)
        assertEquals(StripText("first"), view().text)
        scheduler.advance(14_999L)
        assertEquals("an update must not cut the open panel short", 0, expiries)

        tapPanel()
        assertEquals(StripText("second"), view().text)
        // The driver's finger was already on a tile drawn before the update: same chat, still valid.
        tapMute(MuteScope.CHAT, MuteDuration.ONE_HOUR, oldId)
        assertEquals(listOf(MuteScope.CHAT to MuteDuration.ONE_HOUR), mutes)
    }

    @Test
    fun `another chat closes the panel and taps of the replaced notification do nothing`() {
        val janMutes = mutableListOf<Pair<MuteScope, MuteDuration>>()
        notifier.show(mutable())
        val annaId = view().presentationId
        tapPanel()
        tapScope(MuteScope.EVERYONE)

        notifier.show(mutable(ref = "t2", sender = "Jan").copy(onMute = { s, d -> janMutes += s to d }))
        assertNull(view().mutePanel)
        val pushes = host.shown.size

        tapMute(MuteScope.CHAT, MuteDuration.ALWAYS, annaId)
        tapPanel(annaId)
        tapScope(MuteScope.EVERYONE, annaId)

        assertTrue(mutes.isEmpty())
        assertTrue("Jan must not be muted by a tap meant for Anna", janMutes.isEmpty())
        assertEquals(pushes, host.shown.size)
        assertEquals("t2", StripSurfaces.visibleStrip()?.ref)

        tapPanel()
        assertEquals("the new strip's panel starts on the chat", MuteScope.CHAT, view().mutePanel)
    }

    @Test
    fun `a tap from the first strip stays dead when its chat comes back after another`() {
        notifier.show(mutable())
        val firstId = view().presentationId
        notifier.show(mutable(ref = "t2", sender = "Jan"))
        notifier.show(mutable())

        tapMute(MuteScope.CHAT, MuteDuration.TRIP, firstId)

        assertTrue(mutes.isEmpty())
    }

    @Test
    fun `no mute control without onMute, on the earlier summary or on a missed call`() {
        val onMute: (MuteScope, MuteDuration) -> Unit = { s, d -> mutes += s to d }
        val specs = listOf(
            message("t1"),
            StripSpec.earlierMessages(settings = null, sender = "Anna", count = 2, ref = "t2").copy(onMute = onMute),
            StripSpec.missedCall(settings = null, sender = "Anna", ref = "c1").copy(onMute = onMute),
        )
        for (spec in specs) {
            notifier.show(spec)
            assertFalse("${spec.kind}", view().hasMute)
            tapPanel()
            assertNull("${spec.kind}", view().mutePanel)
            tapMute(MuteScope.CHAT, MuteDuration.TRIP)
            assertTrue("${spec.kind}", mutes.isEmpty())
            assertEquals("${spec.kind} strip stays", spec.ref, StripSurfaces.visibleStrip()?.ref)
        }
    }

    @Test
    fun `message text is in no toString and not in the screen entry`() {
        val secret = "PINEAPPLE-4711"
        val spec = mutable(text = secret)

        notifier.show(spec)

        assertEquals("the strip itself has the text", secret, view().text?.value)
        assertFalse(spec.toString(), secret in spec.toString())
        assertFalse(view().toString(), secret in view().toString())
        val entry = StripSurfaces.visibleStrip()!!
        assertFalse(secret in entry.toString())
        assertFalse(secret in entry.toScreenText())
    }

    // --- Real-Stage integration (H5): the production Stage.stripGate, not a fake gate. ---

    private inner class StageFixture(ttsEnabled: Boolean = true) {
        val mono = FakeClock(startMs = 0L)
        val wall = FakeClock(startMs = 1_785_000_000_000L)
        val scheduler = VirtualStageScheduler(mono)
        val speech = FakeStageSpeech()
        val surface = FakeCardSurface()
        var callActive = false
        val settings = AssistantSettings(
            FakeSharedPreferences().seed(SettingsRepository.KEY_TTS_ENABLED, ttsEnabled),
        ).also { it.setVoiceLanguage(VoiceLanguage.EN) }
        val stage = Stage(
            settings = settings,
            speech = speech,
            cardSurface = surface,
            scheduler = scheduler,
            clock = mono::nowMs,
            wallClock = wall::nowMs,
            callActive = { callActive },
        )

        fun output(surfaces: List<SurfaceRequest> = emptyList()): TurnOutput {
            val trace = TurnTrace(TurnOrigin.VOICE.toActionOrigin(), 1L).apply { turnStarted() }
            return TurnOutput(
                origin = TurnOrigin.VOICE,
                turnId = 1L,
                outcome = TurnOutcome.COMPLETED,
                finalReply = "Done.",
                failure = null,
                surfaces = surfaces,
                cardStager = null,
                confirmationProposals = emptyList(),
                toolOutcomes = emptyList(),
                events = emptyList(),
                suggestedEvents = emptyList(),
                endsTurn = false,
                startedCall = false,
                callAnnouncement = null,
                pendingDial = null,
                endConversation = false,
                listening = ListeningHint.STATEMENT,
                capabilityScope = null,
                trace = trace,
            )
        }

        fun showCard(card: com.bydmate.app.assistant.cards.CardSpec) {
            val token = stage.onTurnStarted(TurnOrigin.VOICE)
            stage.onTurnOutput(
                output(surfaces = listOf(SurfaceRequest.Show(card, SurfaceAnchor.FINAL_REPLY))),
                turnToken = token,
            )
        }
    }

    private fun listCard(id: String = "k1"): ListCard = ListCard(
        id = id,
        title = "Which one?",
        rows = (1..3).map { ordinal ->
            ListCardRow.Ref(ordinal, EntityRef.of(EntityKind.PLACE, ordinal), "Place $ordinal")
        },
    )

    private fun confirmationCard(id: String = "k1"): ConfirmationCard = ConfirmationCard(
        id = id,
        title = "Call Anna de Vries?",
        targetLine = "Anna de Vries",
        buttons = listOf(
            ConfirmationCardButton("Call", ConfirmationAction.Confirm()),
            ConfirmationCardButton("Cancel", ConfirmationAction.Cancel),
        ),
        action = SensitiveActionKind.CALL,
        target = ActionTarget.Entity(EntityRef.of(EntityKind.CONTACT, 1)),
    )

    @Test
    fun `real stage list and confirmation cards hold the strip until dismissed`() {
        val fixture = StageFixture()
        fixture.speech.enabled = false
        fixture.showCard(listCard())

        assertTrue("a visible list must make the strip wait", fixture.stage.stripGate.isWaitingForDialogue())
        val stageHost = FakeHost()
        var stageChimes = 0
        val realNotifier = Notifier(stageHost, fixture.stage.stripGate, fixture.scheduler, { stageChimes++ }, fixture.mono::nowMs)
        realNotifier.show(message("t1"))
        assertTrue("strip must not attach behind a real list card", stageHost.shown.isEmpty())

        fixture.surface.fireDismissed("k1")
        assertFalse(fixture.stage.stripGate.isWaitingForDialogue())
        fixture.scheduler.advance(STRIP_WAIT_RETRY_MS)
        assertEquals(1, stageHost.shown.size)

        // A confirmation card holds the strip the same way.
        val second = StageFixture()
        second.speech.enabled = false
        second.showCard(confirmationCard())
        assertTrue(second.stage.stripGate.isWaitingForDialogue())
    }

    @Test
    fun `real stage active speech holds the chime until the reply drains`() {
        val fixture = StageFixture()
        val token = fixture.stage.onTurnStarted(TurnOrigin.VOICE)
        fixture.stage.onTurnOutput(fixture.output(), turnToken = token)

        assertTrue("speaking must hold the chime", fixture.stage.stripGate.isChimeHeld())
        val stageHost = FakeHost()
        var stageChimes = 0
        val realNotifier = Notifier(stageHost, fixture.stage.stripGate, fixture.scheduler, { stageChimes++ }, fixture.mono::nowMs)
        realNotifier.show(message("t1"))
        assertEquals(1, stageHost.shown.size)
        assertEquals("no chime into the assistant's own speech", 0, stageChimes)

        val handle = fixture.speech.handles.last()
        handle.fireStart(0)
        handle.fireEnd(0)
        handle.fireDrained()
        assertFalse("after the drain the chime is no longer held", fixture.stage.stripGate.isChimeHeld())
    }

    @Test
    fun `real stage call active holds chime and disables play and tts off disables play`() {
        val fixture = StageFixture()
        assertFalse(fixture.stage.stripGate.isChimeHeld())
        assertFalse(fixture.stage.stripGate.isPlayDisabled())

        fixture.callActive = true
        assertTrue("a call must hold the chime", fixture.stage.stripGate.isChimeHeld())
        assertTrue("a call must disable Play", fixture.stage.stripGate.isPlayDisabled())

        val stageHost = FakeHost()
        var stageChimes = 0
        val realNotifier = Notifier(stageHost, fixture.stage.stripGate, fixture.scheduler, { stageChimes++ }, fixture.mono::nowMs)
        realNotifier.show(message("t1"))
        assertEquals(0, stageChimes)
        assertFalse(stageHost.shown.last().playEnabled)

        fixture.callActive = false
        assertFalse(fixture.stage.stripGate.isChimeHeld())
        assertFalse(fixture.stage.stripGate.isPlayDisabled())

        // TTS off alone disables Play (but does not hold the chime).
        val silent = StageFixture(ttsEnabled = false)
        assertFalse(silent.stage.stripGate.isChimeHeld())
        assertTrue(silent.stage.stripGate.isPlayDisabled())
    }
}
