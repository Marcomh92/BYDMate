package com.bydmate.app.assistant.capabilities.messages

import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.ports.PhoneContact
import com.bydmate.app.assistant.ports.PhoneNumberKind
import com.bydmate.app.assistant.ports.PhoneLinkContract
import com.bydmate.app.assistant.ports.linkNumber
import com.bydmate.app.assistant.ports.messageNumberKey
import java.text.Normalizer
import java.util.Locale

/** One candidate number of a contact for routing and SMS fallback (never model-facing raw). */
internal data class SendNumber(
    val raw: String,
    val e164: String?,
    val kind: PhoneNumberKind?,
    val label: String?,
    val primary: Boolean,
    val entity: Entity.ContactNumber,
) {
    val key: String get() = messageNumberKey(e164, raw)

    val isMobile: Boolean
        get() = kind == PhoneNumberKind.MOBILE || label.equals("mobile", ignoreCase = true)
}

/** A resolved message recipient: a contact entity (when one exists) plus its phone details. */
internal data class SendContact(
    val ref: Entity.Contact?,
    val name: String,
    val numbers: List<SendNumber>,
    val lookupKey: String?,
    val phoneContact: PhoneContact?,
)

/**
 * Contact resolution and de-duplication for `send_message` (Sections 4.3.5 and 4.6.7).
 *
 * Numbers are matched by the contract's `e164` when the phone supplies it, otherwise by
 * [messageNumberKey] (`ContactNormalizer.normalizeNumber`). A phone number without an `e164`
 * (a local device contact) also matches a phone contact by the contract's number rule (LP.8):
 * both having at least 9 digits with equal last 9. That lets a Dutch local `06...` merge with a
 * phone contact whose `e164` is `+316...` while BUG-029 stays open in the normalizer itself.
 */
@Suppress("TooManyFunctions") // small contact identity and route matching helpers
internal object MessageContacts {

    fun fromEntity(contact: Entity.Contact): SendContact = SendContact(
        ref = contact,
        name = contact.name,
        numbers = distinctNumbers(
            contact.numbers.mapNotNull { number ->
                val raw = number.number.trim()
                if (raw.isEmpty()) null else SendNumber(
                    raw = raw,
                    e164 = null,
                    kind = kindOf(number.label),
                    label = number.label,
                    primary = false,
                    entity = number,
                )
            },
        ),
        lookupKey = contact.lookupKey,
        phoneContact = null,
    )

    fun fromPhone(contact: PhoneContact): SendContact = SendContact(
        ref = null,
        name = contact.name,
        numbers = distinctNumbers(
            contact.numbers.mapNotNull { number ->
                val entity = linkNumber(number) ?: return@mapNotNull null
                SendNumber(
                    raw = number.number.trim(),
                    e164 = number.e164?.trim()?.takeIf { it.isNotEmpty() },
                    kind = number.kind,
                    label = number.kind.wire,
                    primary = number.primary,
                    entity = entity,
                )
            },
        ),
        lookupKey = PhoneLinkContract.contactLookupKey(contact.contactId),
        phoneContact = contact,
    )

    /** Merges a phone lookup result into a local contact, keeping the local ref and name. */
    fun merge(local: SendContact, phone: SendContact): SendContact {
        val numbers = local.numbers.toMutableList()
        for (candidate in phone.numbers) {
            val index = numbers.indexOfFirst { numbersMatch(it, candidate) }
            if (index >= 0) numbers[index] = candidate else numbers.add(candidate)
        }
        return local.copy(
            name = local.name.ifBlank { phone.name },
            numbers = distinctNumbers(numbers),
            lookupKey = local.lookupKey ?: phone.lookupKey,
            phoneContact = phone.phoneContact ?: local.phoneContact,
        )
    }

    /**
     * Combines local contact entities and phone lookup results, merging duplicates across
     * sources by lookup key or matching number. Local order comes first, then unmatched phone
     * contacts in the order the phone returned them.
     */
    fun combine(local: List<SendContact>, phone: List<SendContact>): List<SendContact> {
        val result = ArrayList<SendContact>()
        for (contact in local) addDistinct(result, contact)
        for (contact in phone) addDistinct(result, contact)
        return result
    }

    private fun addDistinct(result: MutableList<SendContact>, incoming: SendContact) {
        val index = result.indexOfFirst { existing -> sameContact(existing, incoming) }
        if (index >= 0) {
            result[index] = merge(result[index], incoming)
        } else {
            result.add(incoming)
        }
    }

    private fun sameContact(left: SendContact, right: SendContact): Boolean {
        if (left.lookupKey != null && left.lookupKey == right.lookupKey) return true
        return left.numbers.any { l -> right.numbers.any { r -> numbersMatch(l, r) } }
    }

    /** True when two numbers identify the same person under LP.8 / Section 4.3.5. */
    fun numbersMatch(left: SendNumber, right: SendNumber): Boolean {
        if (left.key == right.key) return true
        if (left.e164 != null && right.e164 != null) return false
        val leftDigits = left.raw.filter(Char::isDigit)
        val rightDigits = right.raw.filter(Char::isDigit)
        if (leftDigits.length < MIN_SUFFIX_DIGITS || rightDigits.length < MIN_SUFFIX_DIGITS) return false
        return leftDigits.takeLast(MIN_SUFFIX_DIGITS) == rightDigits.takeLast(MIN_SUFFIX_DIGITS)
    }

    /** Drops repeated numbers of one contact (same LP.8 / e164 key), keeping phone-supplied data. */
    fun distinctNumbers(numbers: List<SendNumber>): List<SendNumber> {
        val result = ArrayList<SendNumber>()
        for (number in numbers) {
            if (result.none { numbersMatch(it, number) }) result.add(number)
        }
        return result
    }

    /**
     * True when every word of [query] prefixes a word of [name], ignoring case and accents.
     * This is a deliberately wider local pre-filter for choosing among the head unit's own
     * contact entities, not LP.8's exact name normalization used by the phone's
     * `contacts.lookup` and `messages.routes`: "Jan" can match "Janneke" here.
     */
    fun matchesName(query: String, name: String): Boolean {
        val queryWords = words(query)
        if (queryWords.isEmpty()) return false
        val nameWords = words(name)
        if (nameWords.isEmpty()) return false
        return queryWords.all { q -> nameWords.any { n -> n.startsWith(q) } }
    }

    /** The mobile numbers of [contact] eligible for SMS fallback (or its single unknown number). */
    fun smsNumbers(contact: SendContact): List<SendNumber> {
        val mobile = distinctNumbers(contact.numbers.filter { it.isMobile })
        if (mobile.isNotEmpty()) return mobile
        val unknown = distinctNumbers(contact.numbers.filter { it.kind == null && it.label.isNullOrBlank() })
        return if (unknown.size == 1 && contact.numbers.size == 1) unknown else emptyList()
    }

    fun kindOf(label: String?): PhoneNumberKind? = when (label?.trim()?.lowercase(Locale.ROOT)) {
        "mobile" -> PhoneNumberKind.MOBILE
        "home" -> PhoneNumberKind.HOME
        "work" -> PhoneNumberKind.WORK
        null, "" -> null
        else -> PhoneNumberKind.OTHER
    }

    private fun words(text: String): List<String> {
        val normalized = Normalizer.normalize(text.trim(), Normalizer.Form.NFD)
            .replace(MARKS, "")
            .lowercase(Locale.ROOT)
        return normalized.split(WHITESPACE).filter { it.isNotEmpty() }
    }

    private const val MIN_SUFFIX_DIGITS = 9
    private val MARKS = Regex("\\p{M}+")
    private val WHITESPACE = Regex("\\s+")
}

/** Model-facing hint naming the phone permissions to allow for messaging (Section 4.3.4). */
internal fun permissionMissingHint(missingPermissions: List<String>): String {
    val names = missingPermissions.map { it.trim() }.filter { it.isNotEmpty() }
    return if (names.isEmpty()) {
        "The phone needs a messaging permission. Open BYDMate Link on your phone and allow it."
    } else {
        "The phone needs permission for messaging. Open BYDMate Link on your phone and allow: ${names.joinToString(", ")}."
    }
}
