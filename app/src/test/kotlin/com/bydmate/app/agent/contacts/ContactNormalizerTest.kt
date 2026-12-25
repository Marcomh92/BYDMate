package com.bydmate.app.agent.contacts

import android.provider.ContactsContract.CommonDataKinds.Phone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the pure matching rules of [ContactNormalizer]: ё/е folding, Russian case-form stems,
 * word-order independence, digit-canonical numbers, stem non-collision, and the
 * exact > prefix > word-prefix > contains tier order.
 */
class ContactNormalizerTest {

    private fun contact(name: String, vararg numbers: String): Contact = Contact(
        id = name.hashCode().toLong(),
        name = name,
        phones = numbers.map {
            ContactPhone(number = it, normalized = ContactNormalizer.normalizeNumber(it), type = Phone.TYPE_MOBILE)
        },
    )

    private fun namesOf(book: List<Contact>, query: String): List<String> =
        ContactNormalizer.rank(book, query).map { it.name }

    // ё/е folding: an е-spelling reaches the same stored name as the ё-spelling.
    @Test fun `yo and ye spellings resolve to the same stored name`() {
        val stored = contact("Артём", "+79161234567")
        assertEquals(listOf("Артём"), namesOf(listOf(stored), "артем"))
        assertEquals(
            listOf("Артем"),
            namesOf(listOf(contact("Артем", "+79161234567")), "Артём"),
        )
    }

    // A ё name queried with its own spelling must survive normalization untouched.
    @Test fun `yo spelling is not mangled by normalization`() {
        val stored = contact("Артём", "+79161234567")
        assertEquals(listOf("Артём"), namesOf(listOf(stored), "Артём"))
    }

    // Russian case forms ("Маша", "Маше", "Машу") share the stem "маш".
    @Test fun `russian case forms match through stems`() {
        val stored = contact("Маша", "+79161234567")
        assertEquals(listOf("Маша"), namesOf(listOf(stored), "маше"))
        assertEquals(listOf("Маша"), namesOf(listOf(stored), "машу"))
    }

    // "Фамилия Имя" must find the stored "Имя Фамилия": every query word has its own LIKE and
    // the ranker compares stem sets, not positions.
    @Test fun `word order does not matter`() {
        val stored = contact("Маша Иванова", "+79161234567")
        assertEquals(listOf("Маша Иванова"), namesOf(listOf(stored), "иванова маша"))
    }

    // A 10-digit trunk number and its 11-digit 8-prefixed form canonicalize to the same +7… number.
    @Test fun `trunk-eight and ten-digit spellings share one canonical number`() {
        val canonical = ContactNormalizer.normalizeNumber("89161234567")
        assertEquals("+79161234567", canonical)
        assertEquals(canonical, ContactNormalizer.normalizeNumber("9161234567"))
        assertEquals(canonical, ContactNormalizer.normalizeNumber("+7 916 123-45-67"))
    }

    // International trunk-zero: both the `+` and `00` spellings lose the `(0)` group and key
    // exactly like the dialed digits PhoneNumbers.dialString produces (+31612345678).
    @Test fun `international trunk-zero numbers key like their dialed digits`() {
        assertEquals("+31612345678", ContactNormalizer.normalizeNumber("+31 (0)6 12345678"))
        assertEquals("+31612345678", ContactNormalizer.normalizeNumber("0031 (0)6 12345678"))
        // The plain 00 spelling (no trunk group) converts to `+` on its own.
        assertEquals("+31612345678", ContactNormalizer.normalizeNumber("0031 6 1234 5678"))
        assertEquals("+31612345678", ContactNormalizer.normalizeNumber("+31612345678"))
        // Domestic parentheses are not a trunk group and stay untouched.
        assertEquals("+79161234567", ContactNormalizer.normalizeNumber("8 (916) 123-45-67"))
    }

    // BUG-029: a Dutch landline written nationally is the same number as its +31 form.
    @Test fun `dutch national landline keys like its international form`() {
        assertEquals("+31201234567", ContactNormalizer.normalizeNumber("020 1234567"))
        assertEquals(
            ContactNormalizer.normalizeNumber("+31 20 123 4567"),
            ContactNormalizer.normalizeNumber("020-1234567"),
        )
    }

    @Test fun `empty and digitless numbers canonicalize to empty`() {
        assertEquals("", ContactNormalizer.normalizeNumber(""))
        assertEquals("", ContactNormalizer.normalizeNumber("—"))
    }

    // The documented fallback branch ("anything else keeps its digits with a + prefix"),
    // pinned with the repo's own Belarus example number — not a challenge to the +7 rule.
    @Test fun `international numbers keep their digits with a plus prefix`() {
        assertEquals("+375291234567", ContactNormalizer.normalizeNumber("+375 29 123-45-67"))
    }

    // Stems are equality on shared letters: unrelated names share nothing and only the true
    // name survives the rank.
    @Test fun `stems never collide across unrelated names`() {
        assertTrue(
            ContactNormalizer.stemCandidates("маша")
                .intersect(ContactNormalizer.stemCandidates("даша")).isEmpty(),
        )
        val book = listOf(contact("Маша", "+79161234567"), contact("Даша", "+79161234568"))
        assertEquals(listOf("Маша"), namesOf(book, "маша"))
    }

    // Only the MIN_STEM floor separates these: without it "аду" would strip to "ад" and match
    // "Ада" through tier 85. The Маша control proves two-letter stems are the only casualty —
    // three-letter stems still match.
    @Test fun `stems shorter than the floor never match`() {
        assertEquals(emptyList<String>(), namesOf(listOf(contact("Ада", "+79161234567")), "аду"))
        assertEquals(listOf("Маша"), namesOf(listOf(contact("Маша", "+79161234567")), "машу"))
    }

    // Two-letter queries contribute no stems (filtered from the query words), so they can only
    // match by prefix — never by the stem tier.
    @Test fun `short queries match by prefix without stems`() {
        val book = listOf(contact("Маша", "+79161234561"), contact("Даша", "+79161234562"))

        assertEquals(listOf("Даша"), namesOf(book, "да"))
    }

    // The list is ordered worst-first to prove the tier order comes from scores, not provider order.
    @Test fun `match tiers order exact before prefix before word-prefix before contains`() {
        val book = listOf(
            contact("Иванна", "+79160000001"), // contains → 40
            contact("Мама Анна", "+79160000002"), // word-prefix → 60
            contact("Анна Мария", "+79160000003"), // prefix → 75
            contact("Анна", "+79160000004"), // exact → 100
        )
        assertEquals(
            listOf("Анна", "Анна Мария", "Мама Анна", "Иванна"),
            namesOf(book, "анна"),
        )
    }
}
