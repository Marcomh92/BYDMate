package com.bydmate.app.agent.contacts

import com.bydmate.app.agent.cards.testCardDispatchers
import com.bydmate.app.agent.cards.testCardEmissionGate
import com.bydmate.app.agent.cards.testCardSurfaceArbiter
import android.app.Application
import android.provider.ContactsContract.CommonDataKinds.Phone
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.agent.AgentTurnGate
import com.bydmate.app.agent.SessionSurfaceLease
import com.bydmate.app.agent.call.AndroidCallStarter
import com.bydmate.app.agent.call.CallOutcome
import com.bydmate.app.agent.call.CallStarter
import com.bydmate.app.agent.call.CallStarterResolver
import com.bydmate.app.agent.call.ContactCallDispatcher
import com.bydmate.app.agent.call.ContactDialOutcome
import com.bydmate.app.agent.cards.AssistantCard
import com.bydmate.app.agent.cards.CardAction
import com.bydmate.app.agent.cards.CardEmissionGate
import com.bydmate.app.agent.cards.CardPresenter
import com.bydmate.app.agent.cards.CardSurfaceHints
import com.bydmate.app.agent.cards.FakeCardPresenter
import com.bydmate.app.agent.choice.ChoiceClock
import com.bydmate.app.agent.choice.ChoiceOutcome
import com.bydmate.app.agent.choice.ChoicePresenter
import com.bydmate.app.agent.choice.ChoiceSelectionBridge
import com.bydmate.app.agent.choice.ChoiceSession
import com.bydmate.app.agent.choice.ChoiceSessionManager
import com.bydmate.app.util.AppStrings
import io.mockk.every
import io.mockk.mockk
import java.util.Locale
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private class ContactFlowChoicePresenter : ChoicePresenter {
    override fun isAvailable(): Boolean = true
    override fun show(session: ChoiceSession): Boolean = true
    override fun hide(choiceId: String) = Unit
}

/** Records [onShow] at the moment the card reaches the presenter — i.e. at publish time. */
private class ContactPendingProbePresenter(var onShow: () -> Unit = {}) : CardPresenter {
    val shown = mutableListOf<AssistantCard>()

    override fun isAvailable(): Boolean = true

    override fun show(card: AssistantCard): Boolean {
        onShow()
        shown += card
        return true
    }

    override fun hide(cardId: String) = Unit
}

private class ContactFlowStarter(var outcome: CallOutcome = CallOutcome.Started) : CallStarter {
    val calls = mutableListOf<String>()

    override suspend fun start(normalizedNumber: String): CallOutcome {
        calls += normalizedNumber
        return outcome
    }
}

/**
 * Two-step `call_contact` through [ContactCallFlow] + [ContactCallDispatcher]: the first step
 * shows the rich Contact card and never dials, a later-turn confirmation or a card tap dials
 * exactly once from `details()` order, and invalid/conflicting/invented indices and numbers are
 * refused honestly. Tier T1 (wrong-number and duplicate dials are the failures under test).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@Suppress("LargeClass") // one Robolectric harness drives call, choice-continuation and digit-form scenarios side by side
class ContactCallFlowTest {

    private val gate = testCardEmissionGate()
    private val turnGate = AgentTurnGate(gate)
    private val starter = ContactFlowStarter()
    private lateinit var provider: FakeProvider
    private lateinit var dispatcher: ContactCallDispatcher
    private lateinit var choices: ChoiceSessionManager
    private lateinit var cards: FakeCardPresenter
    private lateinit var flow: ContactCallFlow

    private var now = 0L

    @Before
    fun setup() {
        now = 0L
        provider = FakeProvider()
        cards = FakeCardPresenter()
        val clock = ChoiceClock { now }
        choices = ChoiceSessionManager(ContactFlowChoicePresenter(), clock, ChoiceSelectionBridge(clock))
        val resolver = mockk<CallStarterResolver>()
        every { resolver.resolve() } returns starter
        dispatcher = ContactCallDispatcher(resolver).apply { nowMs = { now } }
        val context = ApplicationProvider.getApplicationContext<Application>()
        flow = ContactCallFlow(
            provider,
            DriverMemoryAliasResolver(),
            choices,
            dispatcher,
            gate,
            turnGate,
            AppStrings(context),
        ).apply {
            nowMs = { now }
            injectCardPresenter(cards)
        }
        turnGate.beginTurn(true)
    }

    private fun newTurn(userPresent: Boolean = true) = turnGate.beginTurn(userPresent)

    private fun phone(number: String, type: Int = Phone.TYPE_MOBILE, label: String? = null): ContactPhone =
        ContactPhone(number, ContactNormalizer.normalizeNumber(number), type, label)

    /** Registers a contact in both views: the capped mobile-first search pick list and full details. */
    private fun addContact(details: Contact, searchPhones: List<ContactPhone> = details.phones) {
        provider.searchContacts += details.copy(phones = searchPhones)
        provider.detailsById[details.id] = details
    }

    private fun addMashaPair() {
        addContact(
            Contact(1L, "Маша Иванова", listOf(phone("+79161234561"), phone("+79161234562"))),
        )
        addContact(
            Contact(2L, "Маша Петрова", listOf(phone("+79161234564"), phone("+79161234565"))),
        )
    }

    private fun masha(): Contact = Contact(
        id = 1L,
        name = "Маша",
        phones = listOf(phone("+79161234561"), phone("+79161234562")),
    )

    private suspend fun callContact(
        contact: String = "",
        phoneIndex: Int? = null,
        number: String? = null,
        rawIndex: Any? = null,
    ): JSONObject {
        val args = JSONObject().put("contact", contact)
        if (phoneIndex != null) args.put("phone_index", phoneIndex)
        if (rawIndex != null) args.put("phone_index", rawIndex)
        if (number != null) args.put("number", number)
        return JSONObject(flow.execute(args))
    }

    private fun lastCard(): AssistantCard.Contact = cards.shown.last() as AssistantCard.Contact

    // --- two-step core ---

    @Test
    fun `first call shows the rich card from details order and never dials`() = runTest {
        addContact(
            Contact(
                id = 1L,
                name = "Маша",
                phones = listOf(
                    phone("+7 916 123-45-61", Phone.TYPE_HOME),
                    phone("+7 916 123-45-62", Phone.TYPE_MOBILE),
                    phone("+7 916 123-45-63", Phone.TYPE_CUSTOM, "дачный"),
                ),
                address = "Мира 2",
                addresses = listOf("Мира 2", "Тверская 4"),
                emails = listOf("a@x.ru", "b@x.ru"),
                note = "коллега",
                photoUri = "content://photo/1",
            ),
            searchPhones = listOf(phone("+7 916 123-45-62", Phone.TYPE_MOBILE)),
        )

        val result = callContact(contact = "Маша")

        assertTrue(result.getBoolean("ok"))
        assertEquals("confirmation_requested", result.getString("status"))
        assertEquals("shown", result.getString("surface"))
        assertEquals(
            "The contact card with all numbers is on screen. Ask which number to call; " +
                "after the answer call call_contact with contact and phone_index " +
                "(e.g. 2 — the second number) — the call will start.",
            result.getString("hint"),
        )
        assertTrue("first step must not dial", starter.calls.isEmpty())
        assertTrue(dispatcher.hasPending(atMs = now))
        assertFalse("result must carry no stored numbers: $result", result.toString().contains("123-45-6"))
        assertFalse("result must carry no photo uri: $result", result.toString().contains("content://photo"))

        val card = lastCard()
        assertEquals("Маша", card.name)
        assertEquals("content://photo/1", card.photoUri)
        assertEquals(
            listOf("+7 916 123-45-61", "+7 916 123-45-62", "+7 916 123-45-63"),
            card.phones.map { it.number },
        )
        assertEquals("домашний", card.phones[0].label)
        assertEquals("мобильный", card.phones[1].label)
        assertEquals("дачный", card.phones[2].label)
        assertEquals(listOf(1, 2, 3), card.phones.map { it.action?.phoneIndex })
        assertEquals(card.phones.mapNotNull { it.action }, card.actions)
        assertEquals(listOf("Мира 2", "Тверская 4"), card.addresses)
        assertEquals(listOf("a@x.ru", "b@x.ru"), card.emails)
        assertEquals("коллега", card.note)
    }

    @Test
    fun `missing detail fields are omitted from the card`() = runTest {
        addContact(
            Contact(
                id = 1L,
                name = "Маша",
                phones = listOf(phone("+79161234561")),
                addresses = listOf(" ", ""),
                emails = listOf(" "),
                note = "  ",
                photoUri = " ",
            ),
        )

        val result = callContact(contact = "Маша")

        assertEquals("confirmation_requested", result.getString("status"))
        assertEquals("shown", result.getString("surface"))
        assertEquals(
            "The contact card with a \"Call\" button is on screen. Ask for confirmation; " +
                "after \"yes\" call call_contact again with the same contact — the call will start.",
            result.getString("hint"),
        )
        val card = lastCard()
        assertNull(card.photoUri)
        assertNull(card.note)
        assertTrue(card.addresses.isEmpty())
        assertTrue(card.emails.isEmpty())
        assertEquals(1, card.phones.size)
        assertNotNull(card.phones[0].action)
    }

    @Test
    fun `single address fallback uses the contact address when addresses list is empty`() = runTest {
        addContact(
            Contact(
                id = 1L,
                name = "Маша",
                phones = listOf(phone("+79161234561")),
                address = "Мира 2",
                addresses = emptyList(),
            ),
        )

        val result = callContact(contact = "Маша")

        assertEquals("confirmation_requested", result.getString("status"))
        assertEquals(listOf("Мира 2"), lastCard().addresses)
    }

    @Test
    fun `same-turn repeat call still does not dial`() = runTest {
        addContact(masha())
        callContact(contact = "Маша")

        val again = callContact(contact = "Маша")

        assertEquals("confirmation_requested", again.getString("status"))
        // U2 §6: the same-turn repeat carries no surface key at all — only the exact
        // same-turn hint, with no card disposition to contradict.
        assertFalse(again.has("surface"))
        assertEquals(
            "The confirmation was requested in this turn; wait for the driver's confirmation " +
                "and do not call in the same turn.",
            again.getString("hint"),
        )
        assertTrue(starter.calls.isEmpty())
    }

    // --- U2 §6 surface/hint contract per disposition (local gate/arbiter rig) ---

    private fun flowOnGate(localGate: CardEmissionGate): ContactCallFlow {
        val context = ApplicationProvider.getApplicationContext<Application>()
        return ContactCallFlow(
            provider,
            DriverMemoryAliasResolver(),
            choices,
            dispatcher,
            localGate,
            AgentTurnGate(localGate),
            AppStrings(context),
        ).apply {
            nowMs = { now }
            injectCardPresenter(cards)
        }
    }

    private fun singlePhoneContact() {
        addContact(Contact(1L, "Маша", listOf(phone("+79161234561"))))
    }

    @Test
    fun `confirmation result carries the queued surface and hint`() = runTest {
        singlePhoneContact()
        val lease = SessionSurfaceLease(ChoiceClock { now })
        val arbiter = testCardSurfaceArbiter(lease)
        arbiter.beginChoicePresentation("choice-blocker")
        val localGate = CardEmissionGate(arbiter)
        localGate.beginTurn(true)

        val result = JSONObject(flowOnGate(localGate).execute(JSONObject().put("contact", "Маша")))

        assertEquals("confirmation_requested", result.getString("status"))
        assertEquals("queued", result.getString("surface"))
        assertEquals(
            CardSurfaceHints.QUEUED,
            result.getString("hint"),
        )
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `confirmation result carries the deferred surface and hint while held for speech`() = runTest {
        singlePhoneContact()
        // The flow and the arbiter must share one contact dispatcher, or the held card's
        // verified ref looks dead to the arbiter on release.
        val lease = SessionSurfaceLease(ChoiceClock { now })
        val dispatchers = testCardDispatchers(lease, nowMs = { now })
        val localGate = CardEmissionGate(testCardSurfaceArbiter(lease, dispatchers))
        localGate.beginTurn(true)
        val dispatched = mutableListOf<() -> Unit>()
        val hold = localGate.beginSpeechHold { dispatched += it }
        val context = ApplicationProvider.getApplicationContext<Application>()
        val flow = ContactCallFlow(
            provider,
            DriverMemoryAliasResolver(),
            choices,
            dispatchers.contactCalls,
            localGate,
            AgentTurnGate(localGate),
            AppStrings(context),
        ).apply {
            nowMs = { now }
            injectCardPresenter(cards)
        }

        val result = JSONObject(flow.execute(JSONObject().put("contact", "Маша")))

        assertEquals("confirmation_requested", result.getString("status"))
        assertEquals("deferred", result.getString("surface"))
        assertEquals(
            CardSurfaceHints.DEFERRED,
            result.getString("hint"),
        )
        assertTrue(cards.shown.isEmpty())
        assertTrue(dispatchers.starter.calls.isEmpty())

        hold.onSpeechStarted()
        dispatched.forEach { it() }
        assertEquals(1, cards.shown.size)
    }

    @Test
    fun `confirmation result carries the failed surface and hint`() = runTest {
        singlePhoneContact()
        cards.showResult = false
        val localGate = testCardEmissionGate()
        localGate.beginTurn(true)

        val result = JSONObject(flowOnGate(localGate).execute(JSONObject().put("contact", "Маша")))

        assertEquals("confirmation_requested", result.getString("status"))
        assertEquals("failed", result.getString("surface"))
        assertEquals(
            CardSurfaceHints.FAILED,
            result.getString("hint"),
        )
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `confirmation result carries the unavailable surface and the spoken hint`() = runTest {
        singlePhoneContact()
        cards.available = false
        val localGate = testCardEmissionGate()
        localGate.beginTurn(true)

        val result = JSONObject(flowOnGate(localGate).execute(JSONObject().put("contact", "Маша")))

        assertEquals("confirmation_requested", result.getString("status"))
        assertEquals("unavailable", result.getString("surface"))
        assertEquals(
            "Screen unavailable: name the contact and ask for confirmation; " +
                "after \"yes\" call call_contact again with the same contact — the call will start.",
            result.getString("hint"),
        )
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `later-turn confirmation dials a single stored number exactly once`() = runTest {
        addContact(masha().copy(phones = listOf(phone("+79161234567"))))
        callContact(contact = "Маша")
        newTurn()

        val confirmed = callContact(contact = "Маша")

        assertTrue(confirmed.getBoolean("ok"))
        assertEquals("calling", confirmed.getString("status"))
        assertEquals(listOf("+79161234567"), starter.calls)

        // Consumed: a further spoken confirm starts a fresh confirmation instead of redialling.
        newTurn()
        val third = callContact(contact = "Маша")
        assertEquals("confirmation_requested", third.getString("status"))
        assertEquals(1, starter.calls.size)
    }

    @Test
    fun `several numbers without an index ask which, then phone_index dials the details row`() = runTest {
        // Search view is mobile-first and capped; details order (home, mobile, work) is authority.
        addContact(
            masha().copy(
                phones = listOf(
                    phone("+79161234561", Phone.TYPE_HOME),
                    phone("+79161234562", Phone.TYPE_MOBILE),
                    phone("+79161234563", Phone.TYPE_WORK),
                ),
            ),
            searchPhones = listOf(phone("+79161234562", Phone.TYPE_MOBILE)),
        )
        val first = callContact(contact = "Маша")
        assertEquals("confirmation_requested", first.getString("status"))
        assertTrue(first.getString("hint").contains("phone_index"))

        newTurn()
        val stillAsking = callContact(contact = "Маша")
        assertEquals("confirmation_requested", stillAsking.getString("status"))
        assertTrue(starter.calls.isEmpty())

        val dialed = callContact(contact = "Маша", phoneIndex = 1)
        assertEquals("calling", dialed.getString("status"))
        assertEquals(listOf("+79161234561"), starter.calls)
    }

    @Test
    fun `card tap on a per-number Call button dials that row and consumes the pending record`() = runTest {
        addContact(masha())
        callContact(contact = "Маша")
        val action = lastCard().phones[1].action!!

        assertEquals(ContactDialOutcome.Started, dispatcher.dialByRef(action.contactRef, action.phoneIndex, atMs = now))
        assertEquals(listOf("+79161234562"), starter.calls)

        newTurn()
        val after = callContact(contact = "Маша")
        assertEquals("confirmation_requested", after.getString("status"))
        assertEquals(1, starter.calls.size)
    }

    // --- index and number validation ---

    @Test
    fun `fractional phone_index is refused without a card or a dial`() = runTest {
        addContact(masha())

        val result = callContact(contact = "Маша", rawIndex = 2.7)

        assertFalse(result.getBoolean("ok"))
        assertEquals("invalid_phone_index", result.getString("status"))
        assertTrue(cards.shown.isEmpty())
        assertFalse(dispatcher.hasPending(atMs = now))
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `zero phone_index is refused honestly`() = runTest {
        addContact(masha())

        val result = callContact(contact = "Маша", phoneIndex = 0)

        assertEquals("invalid_phone_index", result.getString("status"))
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `out-of-range phone_index is refused before anything is promised`() = runTest {
        addContact(masha())

        val result = callContact(contact = "Маша", phoneIndex = 5)

        assertFalse(result.getBoolean("ok"))
        assertEquals("invalid_phone_index", result.getString("status"))
        assertTrue(cards.shown.isEmpty())
        assertFalse(dispatcher.hasPending(atMs = now))
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `number and phone_index pointing at different rows conflict`() = runTest {
        addContact(masha())

        val result = callContact(contact = "Маша", phoneIndex = 1, number = "+79161234562")

        assertFalse(result.getBoolean("ok"))
        assertEquals("invalid_phone_index", result.getString("status"))
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `a model-invented number is refused as not_a_contact`() = runTest {
        addContact(masha())

        val result = callContact(contact = "Маша", number = "+70000000000")

        assertFalse(result.getBoolean("ok"))
        assertEquals("not_a_contact", result.getString("status"))
        assertTrue(cards.shown.isEmpty())
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `number ownership is verified against full details, not the capped search view`() = runTest {
        addContact(
            masha().copy(
                phones = listOf(
                    phone("+79161234561", Phone.TYPE_HOME),
                    phone("+79161234562", Phone.TYPE_MOBILE),
                    phone("+79161234563", Phone.TYPE_WORK),
                ),
            ),
            searchPhones = listOf(phone("+79161234562", Phone.TYPE_MOBILE)),
        )

        // The work number exists only in details(): ownership must still verify and select row 3.
        val first = callContact(contact = "Маша", number = "89161234563")
        assertEquals("confirmation_requested", first.getString("status"))

        newTurn()
        val confirmed = callContact(contact = "Маша")
        assertEquals("calling", confirmed.getString("status"))
        assertEquals(listOf("+79161234563"), starter.calls)
    }

    @Test
    fun `number owned by another contact resolves via the digit-fragment second lookup`() = runTest {
        addContact(Contact(1L, "Маша", listOf(phone("+79161234561"))))
        addContact(Contact(2L, "Иван", listOf(phone("+79161234562"))))

        // The name lookup owns nothing diallable for this number, so the digit-fragment
        // fallback must find the owner on the second lookup.
        val first = callContact(contact = "Маша", number = "+79161234562")
        assertEquals("confirmation_requested", first.getString("status"))
        assertEquals("Иван", first.getString("name"))
        assertTrue(starter.calls.isEmpty())

        newTurn()
        val confirmed = callContact(contact = "Иван")
        assertEquals("calling", confirmed.getString("status"))
        assertEquals(listOf("+79161234562"), starter.calls)
    }

    @Test
    fun `same-name contacts resolve number-first to the owning contact`() = runTest {
        addContact(Contact(1L, "Маша", listOf(phone("+79161234561"))))
        addContact(Contact(2L, "Маша", listOf(phone("+79161234562"))))

        val first = callContact(contact = "Маша", number = "89161234562")
        assertEquals("confirmation_requested", first.getString("status"))
        assertTrue(starter.calls.isEmpty())

        newTurn()
        val confirmed = callContact(contact = "Маша")
        assertEquals("calling", confirmed.getString("status"))
        assertEquals(listOf("+79161234562"), starter.calls)
    }

    @Test
    fun `later-turn number the pending contact does not own is refused`() = runTest {
        addContact(masha())
        callContact(contact = "Маша")
        newTurn()

        val result = callContact(contact = "Маша", number = "+70000000000")

        assertFalse(result.getBoolean("ok"))
        assertEquals("not_a_contact", result.getString("status"))
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `an undialable row has no Call button and answers no_number when chosen`() = runTest {
        addContact(masha().copy(phones = listOf(phone("+79161234562"), phone("—"))))
        val first = callContact(contact = "Маша")
        assertEquals("confirmation_requested", first.getString("status"))
        val card = lastCard()
        assertNotNull(card.phones[0].action)
        assertNull("undialable row must carry no Call action", card.phones[1].action)
        assertEquals("—", card.phones[1].number)

        newTurn()
        val result = callContact(contact = "Маша", phoneIndex = 2)
        assertFalse(result.getBoolean("ok"))
        assertEquals("no_number", result.getString("status"))
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `a phoneless contact shows its card with no Call buttons and answers no_number`() = runTest {
        addContact(Contact(9L, "Маша", emptyList()))

        val result = callContact(contact = "Маша")

        assertFalse(result.getBoolean("ok"))
        assertEquals("no_number", result.getString("status"))
        val card = lastCard()
        assertTrue(card.phones.isEmpty())
        assertTrue(card.actions.isEmpty())
        assertFalse(dispatcher.hasPending(atMs = now))
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `all rows undialable answers no_number with rows shown and no Call buttons`() = runTest {
        addContact(Contact(9L, "Маша", listOf(phone("—"), phone("  "))))

        val result = callContact(contact = "Маша")

        assertFalse(result.getBoolean("ok"))
        assertEquals("no_number", result.getString("status"))
        val card = lastCard()
        assertEquals(2, card.phones.size)
        assertTrue(card.phones.all { it.action == null })
        assertTrue(card.actions.isEmpty())
        assertFalse(dispatcher.hasPending(atMs = now))
        assertTrue(starter.calls.isEmpty())
    }

    // --- ambiguous contacts and the choice continuation ---

    @Test
    fun `ambiguous name presents choices and carries phone_index to the picked contact`() = runTest {
        addContact(
            Contact(1L, "Маша Иванова", listOf(phone("+79161234561"), phone("+79161234562"))),
        )
        addContact(
            Contact(2L, "Маша Петрова", listOf(phone("+79161234564"), phone("+79161234565"))),
        )

        val first = callContact(contact = "Маша", phoneIndex = 2)
        assertTrue(first.getBoolean("ok"))
        assertEquals("awaiting_selection", first.getString("status"))
        assertTrue(starter.calls.isEmpty())
        assertEquals("contact", choices.current()?.kind)

        // The picked label carries the FIRST phone; the carried index (2) must still win over it.
        newTurn()
        val picked = callContact(contact = "Маша Петрова, +79161234564")
        assertEquals("confirmation_requested", picked.getString("status"))
        assertTrue(starter.calls.isEmpty())
        val pickedCard = lastCard()
        assertEquals("Маша Петрова", pickedCard.name)
        assertEquals(listOf("+79161234564", "+79161234565"), pickedCard.phones.map { it.number })
        assertEquals(listOf(1, 2), pickedCard.phones.map { it.action?.phoneIndex })

        newTurn()
        val confirmed = callContact(contact = "Маша Петрова")
        assertEquals("calling", confirmed.getString("status"))
        assertEquals(listOf("+79161234565"), starter.calls)
    }

    // Regression: the choice continuation is bound to its choice session id and must survive
    // the driver's actual overlay selection (selection fires no ended-listener) so the carried
    // phone_index still wins over the picked label's embedded first number.
    @Test
    fun `choice continuation survives the overlay selection`() = runTest {
        addMashaPair()

        val first = callContact(contact = "Маша", phoneIndex = 2)
        assertEquals("awaiting_selection", first.getString("status"))
        val outcome = choices.resolveIndex(2)
        assertTrue(outcome is ChoiceOutcome.Selected)

        newTurn()
        val picked = callContact(contact = "Маша Петрова, +79161234564")
        assertEquals("confirmation_requested", picked.getString("status"))
        assertTrue(starter.calls.isEmpty())

        newTurn()
        val confirmed = callContact(contact = "Маша Петрова")
        assertEquals("calling", confirmed.getString("status"))
        assertEquals(listOf("+79161234565"), starter.calls)
    }

    // Regression: cancelling the choice session clears its continuation (via the ended
    // listener), so the picked label's embedded first number applies again.
    @Test
    fun `cancelling the choice session clears the carried phone_index`() = runTest {
        addMashaPair()
        assertEquals("awaiting_selection", callContact(contact = "Маша", phoneIndex = 2).getString("status"))

        assertTrue(choices.cancel())

        newTurn()
        val picked = callContact(contact = "Маша Петрова, +79161234564")
        assertEquals("confirmation_requested", picked.getString("status"))

        newTurn()
        val confirmed = callContact(contact = "Маша Петрова")
        assertEquals("calling", confirmed.getString("status"))
        assertEquals("embedded row 1 must win once the continuation is cleared", listOf("+79161234564"), starter.calls)
    }

    @Test
    fun `expiring the choice session clears the carried phone_index`() = runTest {
        addMashaPair()
        assertEquals("awaiting_selection", callContact(contact = "Маша", phoneIndex = 2).getString("status"))

        now = 60_000L
        assertNull(choices.current()) // TTL expiry notifies the ended listener

        newTurn()
        val picked = callContact(contact = "Маша Петрова, +79161234564")
        assertEquals("confirmation_requested", picked.getString("status"))

        newTurn()
        val confirmed = callContact(contact = "Маша Петрова")
        assertEquals("calling", confirmed.getString("status"))
        assertEquals(listOf("+79161234564"), starter.calls)
    }

    // Regression: a replacement choice session ends the previous one; its continuation must
    // not leak onto a contact picked from the new list.
    @Test
    fun `replacing the choice session clears the previous carried phone_index`() = runTest {
        addMashaPair()
        addContact(Contact(3L, "Ольга Иванова", listOf(phone("+79161234571"), phone("+79161234572"))))
        addContact(Contact(4L, "Ольга Петрова", listOf(phone("+79161234574"), phone("+79161234575"))))

        assertEquals("awaiting_selection", callContact(contact = "Маша", phoneIndex = 2).getString("status"))
        assertEquals("awaiting_selection", callContact(contact = "Ольга", phoneIndex = 1).getString("status"))

        newTurn()
        val picked = callContact(contact = "Маша Петрова, +79161234564")
        assertEquals("confirmation_requested", picked.getString("status"))

        newTurn()
        val confirmed = callContact(contact = "Маша Петрова")
        assertEquals("calling", confirmed.getString("status"))
        assertEquals(listOf("+79161234564"), starter.calls)
    }

    // The continuation's own TTL still applies even when nobody touches the choice manager:
    // after 60 s the carried index is dropped and the embedded number wins.
    @Test
    fun `carried phone_index expires by TTL without a manager touch`() = runTest {
        addMashaPair()
        assertEquals("awaiting_selection", callContact(contact = "Маша", phoneIndex = 2).getString("status"))

        now = 60_000L
        newTurn()
        val picked = callContact(contact = "Маша Петрова, +79161234564")
        assertEquals("confirmation_requested", picked.getString("status"))

        newTurn()
        val confirmed = callContact(contact = "Маша Петрова")
        assertEquals("calling", confirmed.getString("status"))
        assertEquals(listOf("+79161234564"), starter.calls)
    }

    // Regression (liveness guard): if the just-presented session already ended by the time
    // presentChoices installs its continuation, nothing may be installed. Simulated by a
    // listener that cancels the replacement session when the previous one ends.
    @Test
    fun `continuation is not installed when the presented session already ended`() = runTest {
        addMashaPair()
        choices.addChoiceEndedListener { endedId -> if (endedId == "c1") choices.cancel() }

        assertEquals("awaiting_selection", callContact(contact = "Маша", phoneIndex = 2).getString("status"))
        val second = callContact(contact = "Маша", phoneIndex = 2)

        assertEquals("awaiting_selection", second.getString("status"))
        assertNull("the replacement session was cancelled during presentation", choices.current())

        newTurn()
        val picked = callContact(contact = "Маша Петрова, +79161234564")
        assertEquals("confirmation_requested", picked.getString("status"))

        newTurn()
        val confirmed = callContact(contact = "Маша Петрова")
        assertEquals("calling", confirmed.getString("status"))
        assertEquals("no continuation may be installed for a dead session", listOf("+79161234564"), starter.calls)
    }

    // Regression: digit extraction for picked labels uses only the digits after the last
    // comma, so a digit inside the contact's own name must not pollute the number match.
    @Test
    fun `digit in a contact name does not break the embedded-number pick`() = runTest {
        addContact(Contact(1L, "Маша 2", listOf(phone("+79161234561"), phone("+79161234562"))))

        val picked = callContact(contact = "Маша 2, +79161234562")
        assertEquals("confirmation_requested", picked.getString("status"))
        assertTrue(starter.calls.isEmpty())

        newTurn()
        val confirmed = callContact(contact = "Маша 2")
        assertEquals("calling", confirmed.getString("status"))
        assertEquals(listOf("+79161234562"), starter.calls)
    }

    @Test
    fun `digit in a contact name does not break ambiguous owner resolution`() = runTest {
        addContact(Contact(1L, "Маша 2", listOf(phone("+79161234561"), phone("+79161234562"))))
        addContact(Contact(2L, "Маша 3", listOf(phone("+79161234563"), phone("+79161234564"))))

        val picked = callContact(contact = "Маша 2, +79161234562")
        assertEquals(
            "the number after the comma names the owner directly, no choice overlay",
            "confirmation_requested",
            picked.getString("status"),
        )
        assertTrue(starter.calls.isEmpty())

        newTurn()
        val confirmed = callContact(contact = "Маша 2")
        assertEquals("calling", confirmed.getString("status"))
        assertEquals(listOf("+79161234562"), starter.calls)
    }

    // Regression: the pending confirmation must already exist when the card reaches the
    // presenter, so a tap in the same instant can never race ahead of the pending record.
    @Test
    fun `pending confirmation exists before the card is published`() = runTest {
        addContact(masha().copy(phones = listOf(phone("+79161234567"))))
        var pendingAtShow: Boolean? = null
        val probe = ContactPendingProbePresenter { pendingAtShow = dispatcher.hasPending(atMs = now) }
        flow.injectCardPresenter(probe)

        val result = callContact(contact = "Маша")

        assertEquals("confirmation_requested", result.getString("status"))
        assertEquals(true, pendingAtShow)
        assertTrue(starter.calls.isEmpty())
        assertEquals(1, probe.shown.size)
    }

    // Regression: when createPending rejects the just-registered ref as no longer live, the
    // flow must answer `expired` and must not publish a card for it.
    @Test
    fun `dead call ref answers expired and publishes no card`() = runTest {
        addContact(masha().copy(phones = listOf(phone("+79161234567"))))
        val deadRefDispatcher = mockk<ContactCallDispatcher>()
        every { deadRefDispatcher.matchPending(any(), any(), any(), any()) } returns null
        every { deadRefDispatcher.clearPending(any()) } answers { Unit }
        every { deadRefDispatcher.registerVerified(any(), any()) } returns "contact-call-1"
        every { deadRefDispatcher.createPending(any(), any()) } returns null
        val context = ApplicationProvider.getApplicationContext<Application>()
        val expiredFlow = ContactCallFlow(
            provider, DriverMemoryAliasResolver(), choices, deadRefDispatcher, gate, turnGate, AppStrings(context),
        ).apply {
            nowMs = { now }
            injectCardPresenter(cards)
        }

        val result = JSONObject(expiredFlow.execute(JSONObject().put("contact", "Маша")))

        assertFalse(result.getBoolean("ok"))
        assertEquals("expired", result.getString("status"))
        assertTrue(starter.calls.isEmpty())
        assertTrue("no card may be published for a dead ref", cards.shown.isEmpty())
    }

    @Test
    fun `phone_index no offered candidate can satisfy is refused before the overlay`() = runTest {
        addContact(Contact(1L, "Маша Иванова", listOf(phone("+79161234561"))))
        addContact(Contact(2L, "Маша Петрова", listOf(phone("+79161234562"))))

        val result = callContact(contact = "Маша", phoneIndex = 3)

        assertFalse(result.getBoolean("ok"))
        assertEquals("invalid_phone_index", result.getString("status"))
        assertNull(choices.current())
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `picking a phoneless contact clears the carried phone_index`() = runTest {
        addContact(Contact(1L, "Ольга Безномера", emptyList()))
        addContact(
            Contact(2L, "Ольга Сномерами", listOf(phone("+79161234571"), phone("+79161234572"))),
        )

        val first = callContact(contact = "Ольга", phoneIndex = 2)
        assertEquals("awaiting_selection", first.getString("status"))

        val picked = callContact(contact = "Ольга Безномера")
        assertEquals("no_number", picked.getString("status"))
        assertTrue(lastCard().actions.isEmpty())

        // The continuation is gone: the numbered candidate now asks which number instead of
        // silently dialling row 2 on confirmation.
        val other = callContact(contact = "Ольга Сномерами")
        assertEquals("confirmation_requested", other.getString("status"))
        newTurn()
        val confirm = callContact(contact = "Ольга Сномерами")
        assertEquals("confirmation_requested", confirm.getString("status"))
        assertTrue(starter.calls.isEmpty())
    }

    // --- lifecycle: expiry, replacement, dismissal ---

    @Test
    fun `expired pending confirmation never dials on a later turn`() = runTest {
        addContact(masha().copy(phones = listOf(phone("+79161234567"))))
        callContact(contact = "Маша")
        now = 60_000L
        newTurn()

        val result = callContact(contact = "Маша")

        assertEquals("confirmation_requested", result.getString("status"))
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `an unrelated call replaces the pending confirmation`() = runTest {
        addContact(masha().copy(phones = listOf(phone("+79161234567"))))
        addContact(Contact(2L, "Иван", listOf(phone("+79161234568"))))
        callContact(contact = "Маша")
        newTurn()
        val other = callContact(contact = "Иван")
        assertEquals("confirmation_requested", other.getString("status"))

        newTurn()
        val backToFirst = callContact(contact = "Маша")
        assertEquals("confirmation_requested", backToFirst.getString("status"))
        assertTrue(starter.calls.isEmpty())
    }

    // An explicit clearPending() is the replacement/non-Call-action path: CardOverlayManager
    // passes the incoming card's own ref as the exemption, and only a replacement whose ref
    // does not match (or a non-Call action) actually clears. Card close/auto-hide KEEP the
    // pending record instead (INV-326) — pinned in CardOverlayManagerTest. A cleared pending
    // must start a fresh confirmation instead of dialling on the next turn.
    @Test
    fun `explicitly cleared pending starts a fresh confirmation instead of dialling`() = runTest {
        addContact(masha().copy(phones = listOf(phone("+79161234567"))))
        callContact(contact = "Маша")
        dispatcher.clearPending()
        newTurn()

        val result = callContact(contact = "Маша")

        assertEquals("confirmation_requested", result.getString("status"))
        assertTrue(starter.calls.isEmpty())
    }

    // --- honest failures and gates ---

    @Test
    fun `automation turns never resolve, present, or dial`() = runTest {
        addContact(masha())
        newTurn(userPresent = false)

        val result = callContact(contact = "Маша")

        assertFalse(result.getBoolean("ok"))
        assertEquals("automation_unavailable", result.getString("status"))
        assertTrue(provider.queries.isEmpty())
        assertTrue(cards.shown.isEmpty())
        assertFalse(dispatcher.hasPending(atMs = now))
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `missing contact and number refuses without touching the provider`() = runTest {
        val result = callContact(contact = "  ")

        assertEquals("missing_contact", result.getString("status"))
        assertTrue(provider.queries.isEmpty())
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `unknown name answers not_found honestly with no card pending or dial`() = runTest {
        addContact(masha())

        val result = callContact(contact = "Неизвестный")

        assertFalse(result.getBoolean("ok"))
        assertEquals("not_found", result.getString("status"))
        assertTrue(cards.shown.isEmpty())
        assertFalse(dispatcher.hasPending(atMs = now))
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `matched contact whose details row vanished answers not_found`() = runTest {
        provider.searchContacts += masha()
        // detailsById deliberately empty: details() returns null for the matched id.

        val result = callContact(contact = "Маша")

        assertFalse(result.getBoolean("ok"))
        assertEquals("not_found", result.getString("status"))
        assertTrue(cards.shown.isEmpty())
        assertFalse(dispatcher.hasPending(atMs = now))
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `denied contacts access degrades to permission_denied without dialling`() = runTest {
        addContact(masha())
        provider.searchFailure = ContactsAccessDenied()

        val result = callContact(contact = "Маша", number = "+79161234561")

        assertFalse(result.getBoolean("ok"))
        assertEquals("permission_denied", result.getString("status"))
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `denied details access degrades to permission_denied without dialling`() = runTest {
        addContact(masha())
        provider.detailsFailure = ContactsAccessDenied()

        val result = callContact(contact = "Маша")

        assertFalse(result.getBoolean("ok"))
        assertEquals("permission_denied", result.getString("status"))
        assertTrue(cards.shown.isEmpty())
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `a provider crash degrades to search_failed without dialling`() = runTest {
        addContact(masha())
        provider.searchFailure = IllegalStateException("cursor gone")

        val result = callContact(contact = "Маша")

        assertFalse(result.getBoolean("ok"))
        assertEquals("search_failed", result.getString("status"))
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `later-turn confirm surfaces call permission denial honestly`() = runTest {
        addContact(masha().copy(phones = listOf(phone("+79161234567"))))
        callContact(contact = "Маша")
        starter.outcome = CallOutcome.Failed(AndroidCallStarter.REASON_PERMISSION_DENIED)
        newTurn()

        val result = callContact(contact = "Маша")

        assertFalse(result.getBoolean("ok"))
        assertEquals("permission_denied", result.getString("status"))
        assertEquals(listOf("+79161234567"), starter.calls)
    }

    @Test
    fun `later-turn confirm maps needs-user-tap to dial_opened`() = runTest {
        addContact(masha().copy(phones = listOf(phone("+79161234567"))))
        callContact(contact = "Маша")
        starter.outcome = CallOutcome.NeedsUserTap("tel:+79161234567")
        newTurn()

        val result = callContact(contact = "Маша")

        assertTrue(result.getBoolean("ok"))
        assertEquals("dial_opened", result.getString("status"))
        assertEquals("Tap the green button", result.getString("message"))
        assertEquals(listOf("+79161234567"), starter.calls)
    }

    private class FakeProvider : ContactsProvider {
        val searchContacts = mutableListOf<Contact>()
        val detailsById = mutableMapOf<Long, Contact>()
        val queries = mutableListOf<String>()
        var searchFailure: Throwable? = null
        var detailsFailure: Throwable? = null

        override suspend fun search(
            query: String,
            limit: Int,
            includeAddresses: Boolean,
        ): Result<List<Contact>> {
            queries += query
            searchFailure?.let { return Result.failure(it) }
            // An exact full-name query resolves uniquely (as the real provider does);
            // fragments fall back to ranking over the capped search view.
            val normalized = query.trim().lowercase(Locale.ROOT)
            val exact = searchContacts.filter { it.name.lowercase(Locale.ROOT) == normalized }
            val found = exact.ifEmpty { ContactNormalizer.rank(searchContacts, query) }
            return Result.success(found.take(limit.coerceAtLeast(1)))
        }

        override suspend fun details(contactId: Long): Result<Contact?> {
            detailsFailure?.let { return Result.failure(it) }
            return Result.success(detailsById[contactId])
        }
    }
}
