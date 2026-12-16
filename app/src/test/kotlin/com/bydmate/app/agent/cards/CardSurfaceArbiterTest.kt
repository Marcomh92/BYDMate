package com.bydmate.app.agent.cards

import com.bydmate.app.agent.choice.ChoiceClock
import com.bydmate.app.agent.choice.ChoiceOption
import com.bydmate.app.agent.choice.ChoicePresenter
import com.bydmate.app.agent.choice.ChoiceSelectionBridge
import com.bydmate.app.agent.choice.ChoiceSession
import com.bydmate.app.agent.choice.ChoiceSessionManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The card/choice surface switch: an information card is suppressed while a
 * live choice session waits for the driver's answer, and allowed otherwise.
 */
class CardSurfaceArbiterTest {

    private var nowMs = 0L
    private lateinit var sessions: ChoiceSessionManager
    private lateinit var arbiter: CardSurfaceArbiter

    @Before
    fun setup() {
        nowMs = 0L
        val clock = ChoiceClock { nowMs }
        sessions = ChoiceSessionManager(FakeChoicePresenter(), clock, ChoiceSelectionBridge(clock))
        arbiter = CardSurfaceArbiter(sessions)
    }

    @Test
    fun `allows cards with no live choice session`() {
        assertTrue(arbiter.canShow())
    }

    @Test
    fun `suppresses cards while a choice session is live`() {
        sessions.present(
            kind = "place",
            title = null,
            options = listOf(ChoiceOption("o1", "Depot, Riga")),
        )

        assertFalse(arbiter.canShow())
    }

    @Test
    fun `allows cards again after the choice session expires`() {
        sessions.present(
            kind = "place",
            title = null,
            options = listOf(ChoiceOption("o1", "Depot, Riga")),
        )
        nowMs += ChoiceSessionManager.TTL_MS

        assertTrue(arbiter.canShow())
    }

    private class FakeChoicePresenter : ChoicePresenter {
        override fun isAvailable(): Boolean = true
        override fun show(session: ChoiceSession): Boolean = true
        override fun hide(choiceId: String) = Unit
    }
}
