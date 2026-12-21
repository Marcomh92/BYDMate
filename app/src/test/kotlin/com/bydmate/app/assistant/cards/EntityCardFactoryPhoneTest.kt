package com.bydmate.app.assistant.cards

import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.Provenance
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Place card phone line (D5.4): the phone appears as a display line only when it is dialable,
 * shown as the entity stores it (entity text is shown as given, trimmed). A phone-bearing
 * full-field card keeps the phone on its own secondary line and merges open status with
 * distance/travel onto the other, staying inside `CardValidator.MAX_SECONDARY_LINES`.
 */
class EntityCardFactoryPhoneTest {

    private fun place(phone: String?, address: String? = "Damrak 70, Amsterdam") = Entity.Place(
        ref = EntityRef.of(EntityKind.PLACE, 1),
        level = EntityLevel.DETAIL,
        provenance = Provenance("place_details", "brave", turnId = 1L),
        name = "Albert Heijn Damrak",
        address = address,
        phone = phone,
        openNow = true,
        closesAt = "22:00",
    )

    @Test
    fun `place card shows the phone line for a dialable number`() = runTest {
        val card = EntityCardFactory().card("k1", place(phone = "+31 20 555 0102"))!!

        assertEquals("Damrak 70, Amsterdam", card.primaryLine)
        assertTrue(
            "phone line must be a secondary line: ${card.secondaryLines}",
            card.secondaryLines.contains("+31 20 555 0102"),
        )
    }

    @Test
    fun `place card shows a dutch national number trimmed and otherwise unchanged`() = runTest {
        val card = EntityCardFactory().card("k1", place(phone = " 06 12345678 "))!!

        assertTrue(
            "stored national number, trimmed only: ${card.secondaryLines}",
            card.secondaryLines.contains("06 12345678"),
        )
    }

    @Test
    fun `place card shows no phone line for a non-dialable phone text`() = runTest {
        val card = EntityCardFactory().card("k1", place(phone = "call the shop"))!!

        val lines = listOfNotNull(card.primaryLine) + card.secondaryLines
        assertTrue("a digit-less phone text must not render as a line: $lines", lines.none { it.contains("call the shop") })
        assertTrue(card.buttons.none { it.label == "Call" })
    }

    @Test
    fun `place card without an address shows the phone as the primary line`() = runTest {
        val card = EntityCardFactory().card("k1", place(phone = "+31 20 555 0102", address = null))!!

        assertEquals("+31 20 555 0102", card.primaryLine)
    }

    @Test
    fun `full-field place card with a dialable phone is valid with the phone as first secondary line`() = runTest {
        val full = place(phone = "+31 20 555 0102").copy(distanceKm = 0.6, travelMin = 6)
        val card = EntityCardFactory().card("k1", full)!!

        assertTrue(CardValidator.validate(card) is CardValidation.Valid)
        assertEquals("Damrak 70, Amsterdam", card.primaryLine)
        assertEquals("+31 20 555 0102", card.secondaryLines[0])
        assertEquals("Open until 22:00 · 0.6 km · 6 min", card.secondaryLines[1])
        assertTrue(card.secondaryLines.size <= CardValidator.MAX_SECONDARY_LINES)
    }

    @Test
    fun `full-field place card without a phone keeps status and distance on separate lines`() = runTest {
        val full = place(phone = null).copy(distanceKm = 0.6, travelMin = 6)
        val card = EntityCardFactory().card("k1", full)!!

        assertEquals(listOf("Open until 22:00", "0.6 km · 6 min"), card.secondaryLines)
        assertTrue(CardValidator.validate(card) is CardValidation.Valid)
    }

    @Test
    fun `full-field charger card is valid within the secondary line budget`() = runTest {
        val charger = place(phone = null).copy(
            isCharger = true,
            chargerPowerKw = 300.0,
            freeConnectors = 2,
            distanceKm = 0.8,
            travelMin = 5,
        )
        val card = EntityCardFactory().card("k1", charger)!!

        assertTrue(CardValidator.validate(card) is CardValidation.Valid)
        assertTrue(card.secondaryLines.size <= CardValidator.MAX_SECONDARY_LINES)
    }
}
