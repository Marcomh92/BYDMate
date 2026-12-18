package com.bydmate.app.agent.contacts

import android.provider.ContactsContract.CommonDataKinds.Phone
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U4: PBAP vCard 2.1/3.0 decoding. Break vectors: the owner card as the first complete card
 * (even a minimal one), folded and quoted-printable soft-broken lines in Cyrillic, escaped
 * separators inside structured names, and phone types that must survive to the call flow.
 */
class PbapVCardParserTest {

    private fun card(vararg lines: String): String =
        (listOf("BEGIN:VCARD", "VERSION:3.0") + lines + "END:VCARD").joinToString("\r\n") + "\r\n"

    @Test fun `minimal card parses name and one phone with placeholder id`() {
        val contacts = PbapVCardParser.parse(card("FN:Ivan Petrov", "TEL:+79161234567"))
        assertEquals(1, contacts.size)
        assertEquals(0L, contacts[0].id)
        assertEquals("Ivan Petrov", contacts[0].name)
        assertEquals(listOf("+79161234567"), contacts[0].phones.map { it.normalized })
    }

    @Test fun `multiple cards keep file order`() {
        val contacts = PbapVCardParser.parse(card("FN:First") + card("FN:Second") + card("FN:Third"))
        assertEquals(listOf("First", "Second", "Third"), contacts.map { it.name })
    }

    @Test fun `owner card is skipped as the first complete card even when minimal`() {
        val raw = card("FN:Owner") + card("FN:Real Contact", "TEL:+79161234567")
        val contacts = PbapVCardParser.parse(raw, skipFirstOwner = true)
        assertEquals(listOf("Real Contact"), contacts.map { it.name })
    }

    @Test fun `owner skip disabled keeps the first card`() {
        val raw = card("FN:Owner") + card("FN:Real Contact")
        assertEquals(listOf("Owner", "Real Contact"), PbapVCardParser.parse(raw).map { it.name })
    }

    @Test fun `unclosed trailing card is dropped`() {
        val raw = card("FN:Complete") + "BEGIN:VCARD\r\nFN:Truncated\r\nTEL:+7916"
        assertEquals(listOf("Complete"), PbapVCardParser.parse(raw).map { it.name })
    }

    @Test fun `name falls back FN then structured N then ORG`() {
        assertEquals("Full Name", PbapVCardParser.parse(card("FN:Full Name", "N:Family;Given")).single().name)
        assertEquals("Given Family", PbapVCardParser.parse(card("N:Family;Given")).single().name)
        assertEquals("OrgCo", PbapVCardParser.parse(card("ORG:OrgCo;Dept")).single().name)
    }

    @Test fun `escaped separators inside structured name survive as text`() {
        val contacts = PbapVCardParser.parse(card("N:Pet\\;rov;Ivan\\,Jr"))
        assertEquals("Ivan,Jr Pet;rov", contacts.single().name)
    }

    @Test fun `folded continuation line joins the value`() {
        val raw = "BEGIN:VCARD\r\nFN:Iva\r\n n Petrov\r\nEND:VCARD\r\n"
        assertEquals("Ivan Petrov", PbapVCardParser.parse(raw).single().name)
    }

    @Test fun `quoted printable cyrillic decodes with its charset`() {
        // "Пётр" in UTF-8 quoted-printable.
        val contacts = PbapVCardParser.parse(
            card("FN;ENCODING=QUOTED-PRINTABLE;CHARSET=UTF-8:=D0=9F=D1=91=D1=82=D1=80"),
        )
        assertEquals("Пётр", contacts.single().name)
    }

    @Test fun `quoted printable soft break across two lines rejoins`() {
        val raw = "BEGIN:VCARD\r\n" +
            "FN;ENCODING=QUOTED-PRINTABLE;CHARSET=UTF-8:=D0=9F=D1=91=\r\n" +
            "=D1=82=D1=80\r\nEND:VCARD\r\n"
        assertEquals("Пётр", PbapVCardParser.parse(raw).single().name)
    }

    @Test fun `tel types map to contacts-contract types`() {
        val contacts = PbapVCardParser.parse(
            card(
                "FN:Types",
                "TEL;TYPE=CELL:+79161111111",
                "TEL;TYPE=WORK:+79162222222",
                "TEL;TYPE=HOME:+79163333333",
                "TEL;TYPE=FAX:+79164444444",
                "TEL;TYPE=PAGER:+79165555555",
                "TEL:+79166666666",
            ),
        )
        assertEquals(
            listOf(Phone.TYPE_MOBILE, Phone.TYPE_WORK, Phone.TYPE_HOME, Phone.TYPE_FAX_WORK, Phone.TYPE_PAGER, Phone.TYPE_OTHER),
            contacts.single().phones.map { it.type },
        )
    }

    @Test fun `bare 2_1 tel types and tel uri prefix parse`() {
        val contacts = PbapVCardParser.parse(card("FN:Old", "TEL;WORK;VOICE:tel:+79161111111"))
        assertEquals(Phone.TYPE_WORK, contacts.single().phones.single().type)
        assertEquals("+79161111111", contacts.single().phones.single().normalized)
    }

    @Test fun `duplicate numbers in different formats collapse to one phone`() {
        val contacts = PbapVCardParser.parse(
            card("FN:Dup", "TEL:+7 916 123-45-67", "TEL:89161234567"),
        )
        assertEquals(1, contacts.single().phones.size)
    }

    @Test fun `email mailto prefix is cleaned and duplicates collapse`() {
        val contacts = PbapVCardParser.parse(
            card("FN:Mail", "EMAIL:mailto:ivan@example.com", "EMAIL:ivan@example.com"),
        )
        assertEquals(listOf("ivan@example.com"), contacts.single().emails)
    }

    @Test fun `address parts join and escaped semicolons stay inside a part`() {
        val contacts = PbapVCardParser.parse(
            card("FN:Addr", "ADR:;;Line\\;One;City;;"),
        )
        assertEquals("Line;One, City", contacts.single().address)
        assertEquals(listOf("Line;One, City"), contacts.single().addresses)
    }

    @Test fun `https photo kept and base64 photo ignored`() {
        val withUrl = PbapVCardParser.parse(card("FN:Pic", "PHOTO:https://example.com/p.jpg"))
        assertEquals("https://example.com/p.jpg", withUrl.single().photoUri)
        val withB64 = PbapVCardParser.parse(card("FN:Pic", "PHOTO;ENCODING=b;TYPE=JPEG:QUJDRA=="))
        assertNull(withB64.single().photoUri)
    }

    @Test fun `note is kept once`() {
        val contacts = PbapVCardParser.parse(card("FN:Note", "NOTE:первая заметка", "NOTE:вторая"))
        assertEquals("первая заметка", contacts.single().note)
    }

    @Test fun `parseBytes strips a utf-8 BOM`() {
        val bytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            card("FN:Bom").toByteArray(StandardCharsets.UTF_8)
        assertEquals("Bom", PbapVCardParser.parseBytes(bytes).single().name)
    }

    @Test fun `garbage and empty input parse to nothing without throwing`() {
        assertTrue(PbapVCardParser.parse("").isEmpty())
        assertTrue(PbapVCardParser.parse("not a vcard at all").isEmpty())
        assertTrue(PbapVCardParser.parse("BEGIN:VCARD\r\nEND:VCARD\r\n").isEmpty())
        assertTrue(PbapVCardParser.parseBytes(byteArrayOf(1, 2, 3)).isEmpty())
    }

    @Test fun `lines without a colon are ignored`() {
        val contacts = PbapVCardParser.parse(card("FN:Ok", "GARBAGE LINE", "TEL:+79161234567"))
        assertEquals("Ok", contacts.single().name)
        assertEquals(1, contacts.single().phones.size)
    }

    @Test fun `cr-only line endings parse like crlf`() {
        val raw = "BEGIN:VCARD\rFN:Cr Only\rTEL:+79161234567\rEND:VCARD\r"
        val contacts = PbapVCardParser.parse(raw)
        assertEquals("Cr Only", contacts.single().name)
        assertEquals(listOf("+79161234567"), contacts.single().phones.map { it.normalized })
    }

    @Test fun `three-way quoted printable soft break rejoins every segment`() {
        val raw = "BEGIN:VCARD\r\n" +
            "FN;ENCODING=QUOTED-PRINTABLE;CHARSET=UTF-8:=D0=9F=\r\n" +
            "=D1=91=\r\n=D1=82=\r\n=D1=80\r\nEND:VCARD\r\n"
        assertEquals("Пётр", PbapVCardParser.parse(raw).single().name)
    }

    @Test fun `space-folded continuation of a quoted printable line joins before decoding`() {
        val raw = "BEGIN:VCARD\r\n" +
            "FN;ENCODING=QUOTED-PRINTABLE;CHARSET=UTF-8:=D0=9F\r\n" +
            " =D1=91=D1=82=D1=80\r\nEND:VCARD\r\n"
        assertEquals("Пётр", PbapVCardParser.parse(raw).single().name)
    }

    @Test fun `quoted tel type list still maps the mobile token`() {
        val contacts = PbapVCardParser.parse(card("FN:Quoted", "TEL;TYPE=\"CELL,VOICE\":+79161111111"))
        assertEquals(Phone.TYPE_MOBILE, contacts.single().phones.single().type)
    }

    @Test fun `plain http photo uri is kept`() {
        val contacts = PbapVCardParser.parse(card("FN:Pic", "PHOTO:http://example.com/p.jpg"))
        assertEquals("http://example.com/p.jpg", contacts.single().photoUri)
    }

    @Test fun `escapes are resolved exactly once`() {
        // Content holds an escaped backslash followed by 'n': one unescape pass yields a
        // literal backslash + n, not a newline (a second pass would fold it further).
        val contacts = PbapVCardParser.parse(card("FN:Esc", "NOTE:a\\\\nb"))
        assertEquals("a\\nb", contacts.single().note)
        val newline = PbapVCardParser.parse(card("FN:Esc", "NOTE:line1\\nline2"))
        assertEquals("line1\nline2", newline.single().note)
    }
}
