package com.bydmate.app.di

import com.bydmate.app.assistant.cards.CardAction
import com.bydmate.app.assistant.cards.EntityCard
import com.bydmate.app.assistant.cards.EntityCardButton
import com.bydmate.app.assistant.cards.EntityCardSubject
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ListeningHint
import com.bydmate.app.assistant.core.LiveContextProvider
import com.bydmate.app.assistant.core.SurfaceAnchor
import com.bydmate.app.assistant.core.SurfaceRequest
import com.bydmate.app.assistant.core.TurnOrigin
import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.core.TurnOutput
import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.core.toActionOrigin
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.stage.ReplyPresentation
import com.bydmate.app.assistant.stage.SurfaceEvent
import com.bydmate.app.assistant.testkit.FakeCardSurface
import com.bydmate.app.assistant.testkit.FakeStageSpeech
import com.bydmate.app.assistant.testkit.RecordingDialer
import com.bydmate.app.assistant.testkit.RecordingListening
import com.bydmate.app.assistant.testkit.RecordingTranscript
import com.bydmate.app.assistant.voice.AssistantVoiceBridge
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.inject.Provider

/**
 * INT-B production wiring pin: [AssistantModule.provideStage] must forward the Stage's
 * reply-presentation observer to the bridge (the one-line Stage C prerequisite for every B4
 * spoken-presentation record in production) and its surface-event observer alongside it.
 * The harness tests wire both observers by hand in `P2Harness`, so they cannot catch the
 * production provider forgetting either argument — this test builds the Stage through the
 * production provider and drives one typed turn carrying a shown card.
 */
class AssistantModuleStageWiringTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `provideStage forwards reply presentations and surface events to the bridge`() {
        val bridge = mockk<AssistantVoiceBridge>(relaxed = true)
        val settings = AssistantSettings(FakeSharedPreferences()).also {
            it.setVoiceLanguage(VoiceLanguage.EN)
        }
        val stage = AssistantModule.provideStage(
            settings = settings,
            speech = FakeStageSpeech(),
            cardSurface = FakeCardSurface(),
            scope = scope,
            transcript = RecordingTranscript(),
            listeningOutput = RecordingListening(),
            callDialer = RecordingDialer(),
            liveContext = LiveContextProvider.Empty,
            bridge = Provider { bridge },
        )

        val token = stage.onTurnStarted(TurnOrigin.TYPED)
        val trace = TurnTrace(TurnOrigin.TYPED.toActionOrigin(), 3L).apply { turnStarted() }
        val placeRef = EntityRef.of(EntityKind.PLACE, 1)
        val card = EntityCard(
            id = "k1",
            subject = EntityCardSubject.PLACE,
            ref = placeRef,
            title = "Albert Heijn Damrak",
            buttons = listOf(EntityCardButton("Navigate", CardAction.Navigate(placeRef))),
        )
        val output = TurnOutput(
            origin = TurnOrigin.TYPED,
            turnId = 3L,
            outcome = TurnOutcome.COMPLETED,
            finalReply = "Shown, not spoken.",
            failure = null,
            surfaces = listOf(SurfaceRequest.Show(card, SurfaceAnchor.FINAL_REPLY)),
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

        assertTrue(stage.onTurnOutput(output, turnToken = token))

        verify(exactly = 1) {
            bridge.onReplyPresented(
                match<ReplyPresentation> { it.text == "Shown, not spoken." && it.turnId == 3L && it.turnToken == token },
            )
        }
        verify(exactly = 1) {
            bridge.onSurfaceEvent(
                match<SurfaceEvent> { it is SurfaceEvent.Shown && it.cardId == "k1" },
            )
        }
    }
}
