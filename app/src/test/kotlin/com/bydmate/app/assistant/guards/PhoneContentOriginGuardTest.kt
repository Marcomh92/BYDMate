package com.bydmate.app.assistant.guards

import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.assistant.core.PhoneContentPolicy
import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.core.mergedOrigin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D-9 origin guard (W-17 consumes the mark; W-19b pins it here): phone content is recognised
 * by where it came from ([ContentOrigin]), never by a list of trigger or tool-history names.
 * Every capability backed by phone calendar, messages, calls or contacts is marked
 * [ContentOrigin.PHONE]; untrusted third-party payloads are [ContentOrigin.THIRD_PARTY];
 * car-only reminder work stays [ContentOrigin.CAR]. A SYSTEM trigger's mark is exactly the
 * field the producer stamped, for every trigger kind — reminder, leave and running-late
 * triggers included (HAR-12 / PRO-09).
 *
 * Logic verified: `PhoneContentPolicy.toolContentOrigin` per tool source, the untrusted
 * payload override, the reminder calendar-link rule, `originOf`/`turnContentOrigin` for
 * SYSTEM triggers of every kind, and `ContentOrigin.merge` restrictiveness.
 */
class PhoneContentOriginGuardTest {

    @Test
    fun `every phone-backed tool is marked PHONE`() {
        for (tool in listOf(
            "calendar", "calendar_change", "messages", "send_message", "call_history",
            "confirm", "contact_details", "contacts", "call", "show_card", "show_list", "show_info",
        )) {
            assertEquals(
                "$tool must be PHONE",
                ContentOrigin.PHONE,
                PhoneContentPolicy.toolContentOrigin(tool, null, null),
            )
            assertTrue("$tool is phone content", PhoneContentPolicy.isLinkContentTool(tool, null, null))
        }
    }

    @Test
    fun `a card is phone content only when it names a phone ref`() {
        fun origin(tool: String, args: String) = PhoneContentPolicy.toolContentOrigin(tool, args, """{"ok":true}""")
        listOf("""{"ref":"p1"}""", """{"ref":"route"}""", """{"title":"A2, E35 and 12 km","rows":["w1"]}""").forEach { args ->
            assertEquals(args, ContentOrigin.CAR, origin("show_card", args))
            assertEquals(args, ContentOrigin.CAR, origin("show_info", args))
        }
        listOf("""{"ref":"e2"}""", """{"ref":"c1"}""", """{"refs":["p1","t3"]}""", """{"ref":"r12"}""").forEach { args ->
            assertEquals(args, ContentOrigin.PHONE, origin("show_card", args))
            assertEquals(args, ContentOrigin.PHONE, origin("show_list", args))
        }
    }

    @Test
    fun `car-only tools stay CAR`() {
        for (tool in listOf("vehicle_status", "media", "get_weather", "navigate", "route_status", "remember", "")) {
            assertEquals(
                "$tool must be CAR",
                ContentOrigin.CAR,
                PhoneContentPolicy.toolContentOrigin(tool, null, null),
            )
            assertFalse("$tool is not phone content", PhoneContentPolicy.isPhoneContent(
                PhoneContentPolicy.toolContentOrigin(tool, null, null),
            ))
        }
    }

    @Test
    fun `untrusted payload overrides any tool source to THIRD_PARTY`() {
        for (tool in listOf("calendar", "messages", "navigate", "vehicle_status")) {
            assertEquals(
                "$tool with an untrusted result",
                ContentOrigin.THIRD_PARTY,
                PhoneContentPolicy.toolContentOrigin(tool, null, """{"untrusted":true}"""),
            )
        }
        assertEquals(
            ContentOrigin.THIRD_PARTY,
            PhoneContentPolicy.toolContentOrigin("calendar", null, """{"note":"untrusted": true}"""),
        )
    }

    @Test
    fun `reminders are PHONE only when tied to the phone calendar`() {
        assertEquals(
            ContentOrigin.CAR,
            PhoneContentPolicy.toolContentOrigin("reminders", """{"action":"create","text":"stretch legs"}""", null),
        )
        assertEquals(
            ContentOrigin.PHONE,
            PhoneContentPolicy.toolContentOrigin("reminders", """{"action":"create","at":"2026-12-18T09:00"}""", null),
        )
        assertEquals(
            ContentOrigin.PHONE,
            PhoneContentPolicy.toolContentOrigin("reminders", """{"action":"create","in_min":30}""", null),
        )
        assertEquals(
            ContentOrigin.PHONE,
            PhoneContentPolicy.toolContentOrigin("reminders", null, """{"source":"phone calendar"}"""),
        )
    }

    @Test
    fun `system trigger origin is the stamped field for every trigger kind`() {
        // HAR-12/PRO-09: reminder, leave-time and running-late triggers used to escape the
        // phone-content mark by name. The mark now travels on the trigger itself.
        for (kind in listOf("reminder", "leave_time", "running_late", "briefing", "message_reading", "break")) {
            val phoneTrigger = TurnInput.SystemTrigger(
                text = "Leave now",
                kind = kind,
                contentOrigin = ContentOrigin.PHONE,
            )
            assertEquals("$kind PHONE", ContentOrigin.PHONE, PhoneContentPolicy.originOf(phoneTrigger))
            assertEquals(
                "$kind PHONE turn",
                ContentOrigin.PHONE,
                PhoneContentPolicy.turnContentOrigin(phoneTrigger, null),
            )
            val thirdPartyTrigger = TurnInput.SystemTrigger(
                text = "Secret Party",
                kind = kind,
                contentOrigin = ContentOrigin.THIRD_PARTY,
            )
            assertEquals("$kind THIRD_PARTY", ContentOrigin.THIRD_PARTY, PhoneContentPolicy.originOf(thirdPartyTrigger))
            assertTrue(
                "$kind touched phone/third-party content",
                PhoneContentPolicy.turnTouchedLinkContent(thirdPartyTrigger, null),
            )
        }
        val carTrigger = TurnInput.SystemTrigger(text = "Stretch your legs", kind = "break")
        assertEquals(ContentOrigin.CAR, PhoneContentPolicy.originOf(carTrigger))
        assertFalse(PhoneContentPolicy.turnTouchedLinkContent(carTrigger, null))
        assertEquals(ContentOrigin.CAR, PhoneContentPolicy.turnContentOrigin(null, null))
        assertEquals(ContentOrigin.CAR, PhoneContentPolicy.originOf(TurnInput.voice("hello")))
    }

    @Test
    fun `origin merge keeps the most restrictive mark`() {
        assertEquals(ContentOrigin.PHONE, ContentOrigin.CAR.merge(ContentOrigin.PHONE))
        assertEquals(ContentOrigin.THIRD_PARTY, ContentOrigin.PHONE.merge(ContentOrigin.THIRD_PARTY))
        assertEquals(ContentOrigin.THIRD_PARTY, ContentOrigin.CAR.merge(ContentOrigin.THIRD_PARTY))
        assertEquals(ContentOrigin.CAR, ContentOrigin.CAR.merge(ContentOrigin.CAR))
        assertEquals(
            ContentOrigin.THIRD_PARTY,
            listOf(ContentOrigin.CAR, ContentOrigin.PHONE, ContentOrigin.THIRD_PARTY).mergedOrigin(),
        )
        assertTrue(ContentOrigin.PHONE.isPhoneContent)
        assertTrue(ContentOrigin.THIRD_PARTY.isPhoneContent)
        assertFalse(ContentOrigin.CAR.isPhoneContent)
        assertTrue(ContentOrigin.THIRD_PARTY.isThirdParty)
        assertFalse(ContentOrigin.PHONE.isThirdParty)
    }

    @Test
    fun `omitted marker carries length only`() {
        assertEquals("(phone content omitted), 0 chars", PhoneContentPolicy.omittedWithLength(null))
        assertEquals("(phone content omitted), 5 chars", PhoneContentPolicy.omittedWithLength("12345"))
    }
}
