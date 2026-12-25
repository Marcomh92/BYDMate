package com.bydmate.app.assistant.cards

import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.Proposal
import com.bydmate.app.assistant.safety.SensitiveActionKind
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2-U4: the system confirmation card factory (Section 4.9).
 *
 * Adversary angles: a multi-number contact collapsing to one button, an unlabeled number
 * losing its distinct button, a place without a phone rendered as a call card, a vehicle
 * command subject losing its value, templates bypassing the injected text provider (model or
 * hardcoded English), and cards built for entities that do not exist.
 *
 * U2/D6 additions: a call card shows exactly the string that will be dialed, formatted for
 * display only — a stored national number is never shown rewritten to a `+7…` form.
 */
class ConfirmationCardFactoryTest {

    private val provenance = Provenance(tool = "test", backend = "fake", turnId = 1L)

    private fun contact(
        ref: EntityRef = EntityRef.of(EntityKind.CONTACT, 1),
        name: String = "Anna de Vries",
        numbers: List<Entity.ContactNumber> = listOf(
            Entity.ContactNumber(label = "mobile", number = "+31 6 1234 4821"),
            Entity.ContactNumber(label = "work", number = "+31 20 555 1170"),
        ),
    ): Entity.Contact = Entity.Contact(
        ref = ref,
        level = EntityLevel.DETAIL,
        provenance = provenance,
        name = name,
        numbers = numbers,
    )

    private fun place(
        ref: EntityRef = EntityRef.of(EntityKind.PLACE, 1),
        name: String = "Albert Heijn Damrak",
        phone: String? = "+31 20 555 0102",
    ): Entity.Place = Entity.Place(
        ref = ref,
        level = EntityLevel.DETAIL,
        provenance = provenance,
        name = name,
        phone = phone,
    )

    private fun callProposal(ref: EntityRef, turnId: Long = 1L): Proposal = Proposal(
        id = "prop-1",
        action = SensitiveActionKind.CALL,
        target = ActionTarget.Entity(ref),
        turnId = turnId,
        stagedAtMs = 1_000L,
    )

    private fun storeOf(vararg entities: Entity): EntityStore = EntityStore().also { store ->
        entities.forEach { store.put(it) }
    }

    @Test
    fun `contact with two numbers gets one numbered confirm button per number`() {
        val anna = contact()
        val factory = ConfirmationCardFactory()
        val card = factory.card("k9", callProposal(anna.ref), storeOf(anna))

        assertNotNull(card)
        card!!
        assertEquals("Call Anna de Vries?", card.title)
        assertEquals("mobile +316 123 448 21 · work +312 055 511 70", card.targetLine)
        assertEquals(
            listOf("Call mobile", "Call work", "Cancel"),
            card.buttons.map { it.label },
        )
        assertEquals(
            listOf(1, 2, null),
            card.buttons.map { (it.action as? ConfirmationAction.Confirm)?.numberIndex },
        )
        assertEquals(SensitiveActionKind.CALL, card.action)
        assertEquals(anna.ref, (card.target as ActionTarget.Entity).ref)
    }

    @Test
    fun `unlabeled numbers fall back to their ordinal so buttons stay distinct`() {
        val anna = contact(
            numbers = listOf(
                Entity.ContactNumber(label = null, number = "+31 6 1234 4821"),
                Entity.ContactNumber(label = " ", number = "+31 20 555 1170"),
            ),
        )
        val card = ConfirmationCardFactory().card("k9", callProposal(anna.ref), storeOf(anna))!!

        assertEquals(listOf("Call 1", "Call 2", "Cancel"), card.buttons.map { it.label })
    }

    @Test
    fun `single-number contact shows the formatted number on the target line`() {
        val jan = contact(
            name = "Jan de Vries",
            numbers = listOf(Entity.ContactNumber(label = "mobile", number = "+31 6 5555 3301")),
        )
        val card = ConfirmationCardFactory().card("k9", callProposal(jan.ref), storeOf(jan))!!

        assertEquals("Call Jan de Vries?", card.title)
        assertEquals("Jan de Vries · mobile · +316 555 533 01", card.targetLine)
        assertEquals(listOf("Call mobile", "Cancel"), card.buttons.map { it.label })
        assertEquals(null, (card.buttons[0].action as ConfirmationAction.Confirm).numberIndex)
    }

    @Test
    fun `contact without numbers still confirms by name`() {
        val eve = contact(name = "Eve NoNumber", numbers = emptyList())
        val card = ConfirmationCardFactory().card("k9", callProposal(eve.ref), storeOf(eve))!!

        assertEquals("Eve NoNumber", card.targetLine)
        assertEquals(listOf("Call", "Cancel"), card.buttons.map { it.label })
    }

    @Test
    fun `place with a phone becomes a call confirmation with the formatted number`() {
        val shop = place()
        val card = ConfirmationCardFactory().card("k9", callProposal(shop.ref), storeOf(shop))!!

        assertEquals("Call Albert Heijn Damrak?", card.title)
        assertEquals("Albert Heijn Damrak · +312 055 501 02", card.targetLine)
        assertEquals(listOf("Call", "Cancel"), card.buttons.map { it.label })
    }

    @Test
    fun `place without a phone falls back to the generic confirmation`() {
        val lidl = place(name = "Lidl Noord", phone = null)
        val card = ConfirmationCardFactory().card("k9", callProposal(lidl.ref), storeOf(lidl))!!

        assertEquals("Confirm Lidl Noord?", card.title)
        assertEquals(listOf("Confirm", "Cancel"), card.buttons.map { it.label })
    }

    @Test
    fun `vehicle command card titles the command subject with its value`() {
        val proposal = Proposal(
            id = "prop-2",
            action = SensitiveActionKind.VEHICLE_COMMAND,
            target = ActionTarget.VehicleCommand(command = "sentry", value = "off"),
            turnId = 1L,
            stagedAtMs = 1_000L,
        )
        val card = ConfirmationCardFactory().card("k9", proposal, EntityStore())!!

        assertEquals("Confirm sentry off?", card.title)
        assertEquals(listOf("Run", "Cancel"), card.buttons.map { it.label })
    }

    @Test
    fun `forget-all card asks to erase all memory`() {
        val proposal = Proposal(
            id = "prop-3",
            action = SensitiveActionKind.FORGET_ALL,
            target = ActionTarget.ForgetAll,
            turnId = 1L,
            stagedAtMs = 1_000L,
        )
        val card = ConfirmationCardFactory().card("k9", proposal, EntityStore())!!

        assertEquals("Erase all memory?", card.title)
        assertEquals(listOf("Erase", "Cancel"), card.buttons.map { it.label })
    }

    @Test
    fun `unknown entity yields no card instead of a guess`() {
        val ghost = EntityRef.of(EntityKind.CONTACT, 99)
        assertNull(ConfirmationCardFactory().card("k9", callProposal(ghost), EntityStore()))
    }

    @Test
    fun `action labels and subject names feed the confirmation event line`() {
        val factory = ConfirmationCardFactory()
        val anna = contact()
        val store = storeOf(anna)

        assertEquals("call", factory.actionLabel(callProposal(anna.ref)))
        assertEquals("Anna de Vries", factory.nameFor(callProposal(anna.ref), store))

        val vehicle = Proposal(
            id = "p", action = SensitiveActionKind.VEHICLE_COMMAND,
            target = ActionTarget.VehicleCommand(command = "doors_unlock"), turnId = 1L, stagedAtMs = 0L,
        )
        assertEquals("vehicle command", factory.actionLabel(vehicle))
        assertEquals("doors unlock", factory.nameFor(vehicle, store))

        val forget = Proposal(
            id = "p", action = SensitiveActionKind.FORGET_ALL,
            target = ActionTarget.ForgetAll, turnId = 1L, stagedAtMs = 0L,
        )
        assertEquals("forget", factory.actionLabel(forget))
        assertEquals("all memory", factory.nameFor(forget, store))

        val calendar = Proposal(
            id = "p", action = SensitiveActionKind.CALENDAR_WRITE,
            target = ActionTarget.CalendarWrite(key = "Dentist"), turnId = 1L, stagedAtMs = 0L,
        )
        assertEquals("calendar write", factory.actionLabel(calendar))
        assertEquals("Dentist", factory.nameFor(calendar, store))
    }

    @Test
    fun `every template string comes from the injected text provider`() {
        // Russian-flavored provider written with unicode escapes only: if the factory ever
        // hardcodes an English template or leaks model text, these assertions fail.
        val russian = object : CardTextProvider {
            override fun confirmationCallTitle(name: String): String = "\u041F\u043E\u0437\u0432\u043E\u043D\u0438\u0442\u044C $name?"
            override fun confirmationTarget(name: String, numberLabel: String?, number: String): String =
                "$name \u00B7 $number"
            override fun callButton(numberLabel: String?): String =
                if (numberLabel.isNullOrBlank()) "\u041F\u043E\u0437\u0432\u043E\u043D\u0438\u0442\u044C" else "\u041F\u043E\u0437\u0432\u043E\u043D\u0438\u0442\u044C $numberLabel"
            override fun confirmationCancel(): String = "\u041E\u0442\u043C\u0435\u043D\u0430"
            override fun confirmationVehicleSubject(command: String, value: String?): String =
                "S:$command"
            override fun confirmationVehicleTitle(subject: String): String = "VTITLE:$subject?"
            override fun confirmationVehicleButton(): String = "VRUN"
            override fun confirmationForgetTitle(): String = "FORGET?"
            override fun confirmationForgetButton(): String = "FERASE"
            override fun confirmationConfirm(): String = "CONF"
            override fun confirmationGenericTitle(name: String): String = "GEN:$name?"
        }
        val anna = contact(
            numbers = listOf(Entity.ContactNumber(label = "mobile", number = "+31 6 1234 4821")),
        )
        val card = ConfirmationCardFactory(russian).card("k9", callProposal(anna.ref), storeOf(anna))!!

        assertEquals("\u041F\u043E\u0437\u0432\u043E\u043D\u0438\u0442\u044C Anna de Vries?", card.title)
        assertEquals("Anna de Vries \u00B7 +316 123 448 21", card.targetLine)
        assertEquals(
            listOf("\u041F\u043E\u0437\u0432\u043E\u043D\u0438\u0442\u044C mobile", "\u041E\u0442\u043C\u0435\u043D\u0430"),
            card.buttons.map { it.label },
        )
    }

    @Test
    fun `vehicle forget and generic templates also come from the injected provider`() {
        val provider = object : CardTextProvider {
            override fun confirmationCancel(): String = "\u041E\u0442\u043C\u0435\u043D\u0430"
            override fun confirmationVehicleSubject(command: String, value: String?): String =
                "S:$command"
            override fun confirmationVehicleTitle(subject: String): String = "VTITLE:$subject?"
            override fun confirmationVehicleButton(): String = "VRUN"
            override fun confirmationForgetTitle(): String = "FORGET?"
            override fun confirmationForgetButton(): String = "FERASE"
            override fun confirmationConfirm(): String = "CONF"
            override fun confirmationGenericTitle(name: String): String = "GEN:$name?"
        }
        val factory = ConfirmationCardFactory(provider)
        val cancel = "\u041E\u0442\u043C\u0435\u043D\u0430"

        val vehicle = factory.card(
            "k1",
            Proposal(
                id = "p2", action = SensitiveActionKind.VEHICLE_COMMAND,
                target = ActionTarget.VehicleCommand(command = "doors_unlock", value = null),
                turnId = 1L, stagedAtMs = 0L,
            ),
            EntityStore(),
        )!!
        assertEquals("VTITLE:S:doors_unlock?", vehicle.title)
        assertEquals(listOf("VRUN", cancel), vehicle.buttons.map { it.label })

        val forget = factory.card(
            "k2",
            Proposal(
                id = "p3", action = SensitiveActionKind.FORGET_ALL,
                target = ActionTarget.ForgetAll, turnId = 1L, stagedAtMs = 0L,
            ),
            EntityStore(),
        )!!
        assertEquals("FORGET?", forget.title)
        assertEquals(listOf("FERASE", cancel), forget.buttons.map { it.label })

        // P8-U4: a CALENDAR_WRITE target now routes to the v3 card template, which needs
        // normalized arguments (or a summary); the generic template is still reached for a
        // place without a dialable phone, so that fixture keeps pinning the provider strings.
        val lidl = place(name = "Lidl Noord", phone = null)
        val generic = factory.card("k3", callProposal(lidl.ref), storeOf(lidl))!!
        assertEquals("GEN:Lidl Noord?", generic.title)
        assertEquals(listOf("CONF", cancel), generic.buttons.map { it.label })
    }

    @Test
    fun `v3 write without normalized arguments or summary yields no card`() {
        val proposal = Proposal(
            id = "p4", action = SensitiveActionKind.CALENDAR_WRITE,
            target = ActionTarget.CalendarWrite(key = "Dentist"), turnId = 1L, stagedAtMs = 0L,
        )

        assertNull(ConfirmationCardFactory().card("k3", proposal, EntityStore()))
    }

    @Test
    fun `more than MAX_CONFIRM_BUTTONS numbers are truncated to the first three`() {
        val anna = contact(
            numbers = (1..4).map { i ->
                Entity.ContactNumber(label = "n$i", number = "+31 6 0000 000$i")
            },
        )
        val card = ConfirmationCardFactory().card("k9", callProposal(anna.ref), storeOf(anna))!!

        assertEquals(
            listOf("Call n1", "Call n2", "Call n3", "Cancel"),
            card.buttons.map { it.label },
        )
        assertEquals(
            listOf(1, 2, 3, null),
            card.buttons.map { (it.action as? ConfirmationAction.Confirm)?.numberIndex },
        )
    }

    @Test
    fun `unknown target entity yields no card`() {
        val missing = callProposal(EntityRef.of(EntityKind.CONTACT, 404))

        assertNull(ConfirmationCardFactory().card("k9", missing, EntityStore()))
    }

    @Test
    fun `formatNumber keeps a leading plus and regroups digits by three`() {
        assertEquals("+316 123 448 21", formatNumber("+31 6 1234 4821"))
        assertEquals("020 555 010 2", formatNumber("0205550102"))
        assertEquals("+312 055 501 02", formatNumber("+31 20 555 0102"))
        assertEquals("no digits", formatNumber("  no digits  "))
        assertEquals("", formatNumber("   "))
    }

    @Test
    fun `the produced card passes the validator budget`() {
        val anna = contact()
        val card = ConfirmationCardFactory().card("k9", callProposal(anna.ref), storeOf(anna))!!
        assertTrue(card.title.length <= 28)
        val result = CardValidator.validate(card)
        assertTrue(result is CardValidation.Valid)
    }

    // --- U2/D6: the displayed number is the dialed string formatted for display only. ---
    // This class runs on the plain JVM, where the platform formatter is a stub and
    // formatNumber falls back to grouping the dialString digits by three (as above), so the
    // expected lines below are the exact formatted forms of the dial strings.

    @Test
    fun `single-number call card shows the dialed national number and never a rewritten code`() {
        val jan = contact(
            name = "Jan de Vries",
            numbers = listOf(Entity.ContactNumber(label = "mobile", number = "06-12345678")),
        )
        val card = ConfirmationCardFactory().card("k9", callProposal(jan.ref), storeOf(jan))!!

        assertEquals("Jan de Vries · mobile · 061 234 567 8", card.targetLine)
        assertFalse(
            "a stored national number is never displayed as +7: ${card.targetLine}",
            card.targetLine.orEmpty().contains("+7"),
        )
    }

    @Test
    fun `choose-number call card shows every dialed string formatted for display`() {
        val anna = contact(
            numbers = listOf(
                Entity.ContactNumber(label = "mobile", number = "06-12345678"),
                Entity.ContactNumber(label = "work", number = "+31 20 555 1170"),
            ),
        )
        val card = ConfirmationCardFactory().card("k9", callProposal(anna.ref), storeOf(anna))!!

        assertEquals("mobile 061 234 567 8 · work +312 055 511 70", card.targetLine)
        assertFalse(
            "no number may be displayed rewritten: ${card.targetLine}",
            card.targetLine.orEmpty().contains("+7"),
        )
    }

    @Test
    fun `place call card shows the dialed national number and never a rewritten code`() {
        val shop = place(name = "Albert Heijn", phone = "06-12345678")
        val card = ConfirmationCardFactory().card("k9", callProposal(shop.ref), storeOf(shop))!!

        assertEquals("Albert Heijn · 061 234 567 8", card.targetLine)
        assertFalse(
            "a stored national number is never displayed as +7: ${card.targetLine}",
            card.targetLine.orEmpty().contains("+7"),
        )
    }

    // --- D-7: the v3 event card states the repeat rule, the scope and each changed field. ---

    private fun atAmsterdam(hour: Int): Long = LocalDateTime.of(2026, 12, 22, hour, 0)
        .atZone(ZoneId.of("Europe/Amsterdam"))
        .toInstant()
        .toEpochMilli()

    private fun calendarWriteCard(args: String): ConfirmationCard {
        val proposal = Proposal(
            id = "p-d7",
            action = SensitiveActionKind.CALENDAR_WRITE,
            target = ActionTarget.CalendarWrite(key = "Weekly invented"),
            turnId = 1L,
            stagedAtMs = 0L,
            normalizedArguments = args,
            summary = "Weekly invented",
        )
        val factory = ConfirmationCardFactory(zone = { ZoneId.of("Europe/Amsterdam") })
        return factory.card("k-d7", proposal, EntityStore())!!
    }

    private fun deleteArgs(scope: String): String =
        """{"${ProposalArguments.ACTION}":"delete","${ProposalArguments.TITLE}":"Weekly invented",""" +
            """"${ProposalArguments.START_MS}":${atAmsterdam(10)},"${ProposalArguments.END_MS}":${atAmsterdam(11)},""" +
            """"${ProposalArguments.REPEAT}":"weekly","${ProposalArguments.SCOPE}":"$scope",""" +
            """"${ProposalArguments.CALENDAR}":"Personal"}"""

    @Test
    fun `D-7 delete-one-occurrence card says only this one of the series`() {
        val card = calendarWriteCard(deleteArgs("this"))

        assertEquals("@cancel_event", card.title)
        val line = card.targetLine.orEmpty()
        assertTrue("title on the card: $line", line.contains("Weekly invented"))
        assertTrue("repeat rule and scope on the card: $line", line.contains("Only this one of the weekly series"))
        assertTrue("calendar label on the card: $line", line.contains("Personal"))
        assertFalse("a single-occurrence delete never reads as the series: $line", line.contains("whole series"))
    }

    @Test
    fun `D-7 delete-whole-series card says the whole series`() {
        val card = calendarWriteCard(deleteArgs("all"))

        assertEquals("@cancel_event", card.title)
        val line = card.targetLine.orEmpty()
        assertTrue("title on the card: $line", line.contains("Weekly invented"))
        assertTrue("repeat rule and scope on the card: $line", line.contains("The whole series (weekly)"))
        assertFalse("a series delete never reads as one occurrence: $line", line.contains("Only this one"))
    }

    @Test
    fun `D-7 rename card shows the current title and the rename to the new title`() {
        val start = atAmsterdam(10)
        val end = atAmsterdam(11)
        val args = """{"${ProposalArguments.ACTION}":"update","${ProposalArguments.TITLE}":"New dentist name",""" +
            """"${ProposalArguments.PREVIOUS_TITLE}":"Dentist","${ProposalArguments.START_MS}":$start,""" +
            """"${ProposalArguments.END_MS}":$end,"${ProposalArguments.PREVIOUS_START_MS}":$start,""" +
            """"${ProposalArguments.PREVIOUS_END_MS}":$end}"""
        val card = calendarWriteCard(args)

        assertEquals("@change_event", card.title)
        val line = card.targetLine.orEmpty()
        assertTrue("current title is the primary line: $line", line.contains("Dentist"))
        assertTrue("changed field names the new title: $line", line.contains("Rename to 'New dentist name'"))
        assertFalse("an unchanged time is not shown as a move: $line", line.contains("From "))
    }

    @Test
    fun `D-7 move card shows from the old time to the new time`() {
        val args = """{"${ProposalArguments.ACTION}":"update","${ProposalArguments.TITLE}":"Dentist",""" +
            """"${ProposalArguments.PREVIOUS_TITLE}":"Dentist","${ProposalArguments.START_MS}":${atAmsterdam(11)},""" +
            """"${ProposalArguments.END_MS}":${atAmsterdam(12)},"${ProposalArguments.PREVIOUS_START_MS}":${atAmsterdam(10)},""" +
            """"${ProposalArguments.PREVIOUS_END_MS}":${atAmsterdam(11)}}"""
        val card = calendarWriteCard(args)

        assertEquals("@move_event", card.title)
        val line = card.targetLine.orEmpty()
        assertTrue("moved-from time on the card: $line", line.contains("From "))
        assertTrue("old time on the card: $line", line.contains("10:00"))
        assertTrue("new time on the card: $line", line.contains("11:00"))
    }

    @Test
    fun `formatNumber displays the dialString of a raw stored number via the JVM fallback`() {
        // On this plain-JVM class the platform formatter is a stub, so formatNumber always
        // takes its three-digit fallback and the locale argument has no observable effect:
        // what is verified here is the dialString pre-processing (00 -> +, */# kept), not the
        // platform formatter's country handling, which is device-only behavior.
        val nl = Locale.forLanguageTag("nl-NL")

        // No country code is invented for a national number.
        assertEquals("061 234 567 8", formatNumber("06-12345678", nl))
        // A leading 00 becomes the dialed + form before display formatting.
        assertEquals("+316 123 456 78", formatNumber("0031 6 1234 5678", nl))
        // A dial code is shown as the dialed string itself.
        assertEquals("*123#", formatNumber("*123#", nl))
    }
}
