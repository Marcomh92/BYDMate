package com.bydmate.app.agent.place

import com.bydmate.app.agent.cards.testCardEmissionGate
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.agent.AgentToolCall
import com.bydmate.app.agent.AgentTurnGate
import com.bydmate.app.agent.call.CallOutcome
import com.bydmate.app.agent.call.CallStarter
import com.bydmate.app.agent.call.CallStarterResolver
import com.bydmate.app.agent.call.PlaceCallDispatcher
import com.bydmate.app.agent.cards.AssistantCard
import com.bydmate.app.agent.cards.CardDisposition
import com.bydmate.app.agent.cards.CardPresenter
import com.bydmate.app.agent.cards.FakeCardPresenter
import com.bydmate.app.agent.cards.TravelBasis
import com.bydmate.app.agent.choice.ChoiceClock
import com.bydmate.app.agent.choice.ChoicePresenter
import com.bydmate.app.agent.choice.ChoiceSelectionBridge
import com.bydmate.app.agent.choice.ChoiceSession
import com.bydmate.app.agent.choice.ChoiceSessionManager
import com.bydmate.app.agent.nav.NavigationProviderResolver
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.util.AppStrings
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import org.json.JSONObject
import org.junit.Before

class FlowChoicePresenter(var showResult: Boolean = true) : ChoicePresenter {
    override fun isAvailable(): Boolean = true
    override fun show(session: ChoiceSession): Boolean = showResult
    override fun hide(choiceId: String) = Unit
}

class FlowLocation(var fix: RouteAnchor? = RouteAnchor(55.75, 37.61)) : CurrentLocationSource {
    override fun current(): RouteAnchor? = fix
}

/** Records [onShow] at the moment the card reaches the presenter — i.e. at publish time. */
class PendingProbePresenter(var onShow: () -> Unit = {}) : CardPresenter {
    val shown = mutableListOf<AssistantCard>()

    override fun isAvailable(): Boolean = true

    override fun show(card: AssistantCard): Boolean {
        onShow()
        shown += card
        return true
    }

    override fun hide(cardId: String) = Unit
}

class FlowStarter(var outcome: CallOutcome = CallOutcome.Started) : CallStarter {
    val calls = mutableListOf<String>()

    override suspend fun start(normalizedNumber: String): CallOutcome {
        calls += normalizedNumber
        return outcome
    }
}

/** Shared fixture for the place-call flow tests: mocks, presenter/dispatcher wiring, helpers. */
open class PlaceCallFlowTestRig {
    protected val resolver = mockk<PlaceDetailsResolver>()
    protected val travel = mockk<PlaceTravelTime>()
    protected val settings = mockk<SettingsRepository>()
    protected val location = FlowLocation()
    protected val gate = testCardEmissionGate()
    protected val turnGate = AgentTurnGate(gate)
    protected val navState = NavigationStateStore()
    protected val navResolver = mockk<NavigationProviderResolver>()
    protected var now = 0L
    protected val store = PlaceCandidateStore(ChoiceClock { now })
    protected val starter = FlowStarter()
    protected lateinit var dispatcher: PlaceCallDispatcher
    protected lateinit var choices: ChoiceSessionManager
    protected lateinit var cards: FakeCardPresenter
    protected lateinit var presenter: PlaceDetailsToolContributor
    protected lateinit var flow: PlaceCallFlow

    protected var poiSource = ""
    protected var braveKey = ""
    protected var placeDetailsEnabledValue = "true"

    @Before
    fun setup() {
        now = 0L
        poiSource = ""
        braveKey = ""
        placeDetailsEnabledValue = "true"
        val clock = ChoiceClock { now }
        choices = ChoiceSessionManager(FlowChoicePresenter(), clock, ChoiceSelectionBridge(clock))
        choices.injectPlaceCandidates(store)
        cards = FakeCardPresenter()
        navState.clear()
        val context = ApplicationProvider.getApplicationContext<Application>()
        presenter = PlaceDetailsToolContributor(
            resolver, travel, settings, location, choices, gate, navState, navResolver, context,
            AppStrings(context),
        )
        presenter.injectCardPresenter(cards)
        presenter.injectPlaceCandidates(store)
        val starterResolver = mockk<CallStarterResolver>()
        every { starterResolver.resolve() } returns starter
        dispatcher = PlaceCallDispatcher(starterResolver, store)
        dispatcher.nowMs = { now }
        presenter.injectPlaceCallDispatcher(dispatcher)
        presenter.injectTurnGate(turnGate)
        presenter.nowMs = { now }
        flow = PlaceCallFlow(resolver, location, store, dispatcher, presenter, gate, turnGate)
        flow.nowMs = { now }

        coEvery { settings.getString(any(), any()) } coAnswers {
            when (firstArg<String>()) {
                SettingsRepository.KEY_POI_SOURCE -> poiSource
                SettingsRepository.KEY_BRAVE_API_KEY -> braveKey
                SettingsRepository.KEY_PLACE_DETAILS_ENABLED -> placeDetailsEnabledValue
                else -> "test-key"
            }
        }
        // The legacy key stays readable (backups) but no longer gates anything; the raw
        // read above still serves it so a stored "false" cannot hide place_details.
        coEvery { travel.estimate(any(), any(), any()) } returns
            TravelEstimate(300, 1500, TravelBasis.TRAFFIC_AWARE)
        turnGate.beginTurn(true)
    }

    internal fun place(
        name: String = "Аптека Б",
        phone: String? = "+7 (916) 123-45-62",
        id: String = "osm:node/2",
    ): PlaceDetails = PlaceDetails(
        name = name,
        address = "Мира 2",
        lat = 55.752,
        lon = 37.61,
        hoursToday = "09:00–18:00",
        id = id,
        phone = phone,
    )

    protected fun newTurn(userPresent: Boolean = true) = turnGate.beginTurn(userPresent)

    protected suspend fun callPlace(
        query: String,
        city: String? = null,
        selection: String? = null,
        showChoices: Boolean? = null,
    ): JSONObject =
        JSONObject(flow.execute(JSONObject().put("query", query).apply {
            if (city != null) put("city", city)
            if (selection != null) put("selection", selection)
            if (showChoices != null) put("show_choices", showChoices)
        }))

    protected suspend fun placeDetails(
        query: String,
        city: String? = null,
        selection: String? = null,
        showChoices: Boolean? = null,
    ): JSONObject =
        JSONObject(presenter.execute(
            AgentToolCall("1", PlaceDetailsToolContributor.TOOL_NAME, "{}"),
            JSONObject().put("query", query).apply {
                if (city != null) put("city", city)
                if (selection != null) put("selection", selection)
                if (showChoices != null) put("show_choices", showChoices)
            },
        )!!)

    protected fun lastCard(): AssistantCard.Place = cards.shown.last() as AssistantCard.Place

    protected fun flowWithPresenterDisposition(disposition: CardDisposition): PlaceCallFlow {
        val mockPresenter = mockk<PlaceDetailsToolContributor>(relaxed = true)
        fun presentation(target: PlaceCardTarget, ref: String?) =
            PlaceDetailsToolContributor.PlacePresentation(
                place = target.place,
                source = target.source,
                destination = "dest",
                estimate = TravelEstimate(300, 1500, TravelBasis.TRAFFIC_AWARE),
                disposition = disposition,
                callRef = ref,
            )
        // The 3-arg overload serves the confirmation path (beforePublish installs the
        // pending record); the 2-arg overload serves the no-phone path.
        coEvery { mockPresenter.presentResolved(any(), any(), any()) } answers {
            val target = firstArg<PlaceCardTarget>()
            val beforePublish = thirdArg<(String?) -> Unit>()
            val ref = dispatcher.registerVerified(target.place, now)
            beforePublish(ref)
            presentation(target, ref)
        }
        coEvery { mockPresenter.presentResolved(any(), any()) } answers {
            val target = firstArg<PlaceCardTarget>()
            presentation(target, dispatcher.registerVerified(target.place, now))
        }
        return PlaceCallFlow(resolver, location, store, dispatcher, mockPresenter, gate, turnGate)
            .apply { nowMs = { now } }
    }
}
