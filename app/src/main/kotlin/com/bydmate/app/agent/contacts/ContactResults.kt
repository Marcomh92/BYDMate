package com.bydmate.app.agent.contacts

import android.provider.ContactsContract
import org.json.JSONObject

/**
 * Shared result shaping for the contacts and call packs: the honest-failure envelope, the length
 * clip that keeps every result within budget, and the pick-list labels.
 *
 * Both contributors delegate here so the envelope stays identical and neither class trips the
 * `TooManyFunctions` gate. Labels are built name-first but budgeted number/address-first: the part
 * the model must pass on (the number for a call, the address for navigation) is never the part
 * the clip eats.
 */

/** Hard cap for a `"<name>, <number>"` pick label; five of these plus the hint fit 400 chars. */
internal const val CONTACTS_MAX_LABEL = 44

/** A pick label for an address lookup may use the overlay's full width (64 chars, its cap). */
internal const val PLACE_MAX_LABEL = 64

/** Display numbers are clipped at this length; real numbers are far shorter, so none is ever cut. */
internal const val CONTACTS_MAX_NUMBER = 32

/** A clipped name keeps at least this many characters, so the option stays recognisable. */
internal const val CONTACTS_MIN_NAME = 8

/** Characters of `", "` joining the name to the number or address. */
internal const val LABEL_SEPARATOR = 2

/** Upper bound for a model-facing failure sentence. */
internal const val CONTACTS_MAX_MESSAGE = 120

/** Honest-failure envelope shared by both packs: `ok:false`, a stable `status`, a sentence. */
internal fun contactFailure(status: String, message: String): String = JSONObject()
    .put("ok", false)
    .put("status", status)
    .put("message", clipText(message, CONTACTS_MAX_MESSAGE))
    .toString()

/** Clips to [max] characters without splitting a surrogate pair. */
internal fun clipText(value: String, max: Int): String {
    if (value.length <= max) return value
    var end = max - 1
    if (end > 0 && Character.isHighSurrogate(value[end - 1])) end--
    return value.take(end) + "…"
}

/**
 * `"<name>, <number>"` for a call pick. The name is clipped to whatever the full number leaves,
 * so the round-trip value always survives; without a number the name takes the whole budget.
 */
internal fun contactOptionLabel(contact: Contact, maxLabel: Int = CONTACTS_MAX_LABEL): String {
    val phone = contact.phones.firstOrNull() ?: return clipText(contact.name, maxLabel)
    val nameBudget = (maxLabel - LABEL_SEPARATOR - minOf(phone.number.length, CONTACTS_MAX_NUMBER))
        .coerceAtLeast(CONTACTS_MIN_NAME)
    return clipText(contact.name, nameBudget) + ", " + clipText(phone.number, CONTACTS_MAX_NUMBER)
}

/**
 * `"<name>, <address>"` for an address pick: the label *is* the navigation query (the POI
 * precedent), because the pick comes back only as a label and the model must pass it to
 * `navigation_start`. The address is never clipped unless it alone overflows the overlay's width.
 */
internal fun contactPlaceLabel(contact: Contact): String {
    val address = contact.address.orEmpty()
    val nameBudget = (PLACE_MAX_LABEL - LABEL_SEPARATOR - address.length).coerceAtLeast(CONTACTS_MIN_NAME)
    val name = clipText(contact.name, nameBudget)
    val addressBudget = (PLACE_MAX_LABEL - LABEL_SEPARATOR - name.length).coerceAtLeast(0)
    return "$name, ${clipText(address, addressBudget)}"
}

/** Short Russian phone-type line for the pick list's second row. */
internal fun phoneTypeLabel(phone: ContactPhone): String? = when (phone.type) {
    ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE -> "мобильный"
    ContactsContract.CommonDataKinds.Phone.TYPE_HOME -> "домашний"
    ContactsContract.CommonDataKinds.Phone.TYPE_WORK -> "рабочий"
    ContactsContract.CommonDataKinds.Phone.TYPE_MAIN -> "основной"
    ContactsContract.CommonDataKinds.Phone.TYPE_CUSTOM -> phone.typeLabel?.takeIf { it.isNotBlank() }
    else -> null
}
