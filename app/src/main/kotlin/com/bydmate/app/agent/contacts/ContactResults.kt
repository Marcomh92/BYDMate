package com.bydmate.app.agent.contacts

import android.provider.ContactsContract
import com.bydmate.app.R
import com.bydmate.app.agent.ToolResultContract
import com.bydmate.app.util.AppStrings
import org.json.JSONObject

/**
 * Shared result shaping for the contacts tool pack and the contact-calling choice list: the
 * honest-failure envelope, the pick-list labels, and the localized phone-type labels used by
 * the Contact card.
 *
 * `ContactsToolContributor` delegates here for every envelope and label. `ContactCallFlow`
 * shares the pick-list labels and [contactPhoneCardLabel] but builds its own failure JSON with
 * an added `hint` field (mirrored in `message`), because its hints tell the model what to do
 * next. Labels carry the full name, number, and address: the part the model must pass on (the
 * number for a call, the address for navigation) is never shortened — the overlay ellipsizes
 * long labels visually instead.
 */

/** Honest-failure envelope for `ContactsToolContributor`: `ok:false`, a stable `status`, a sentence and corrective `hint`. */
internal fun contactFailure(status: String, message: String): String = JSONObject()
    .put("ok", false)
    .put("status", status)
    .put("message", message)
    .put("hint", ToolResultContract.hintForStatus(status))
    .toString()

/** `"<name>, <number>"` for a call pick, with the full name and stored number. */
internal fun contactOptionLabel(contact: Contact): String {
    val phone = contact.phones.firstOrNull() ?: return contact.name
    return contact.name + ", " + phone.number
}

/**
 * `"<name>, <address>"` for an address pick: the label *is* the navigation query (the POI
 * precedent), because the pick comes back only as a label and the model must pass it to
 * `navigation_start`. Neither part is shortened.
 */
internal fun contactPlaceLabel(contact: Contact): String = "${contact.name}, ${contact.address.orEmpty()}"

/** Short Russian phone-type line for the pick list's second row. */
internal fun phoneTypeLabel(phone: ContactPhone): String? = when (phone.type) {
    ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE -> "мобильный"
    ContactsContract.CommonDataKinds.Phone.TYPE_HOME -> "домашний"
    ContactsContract.CommonDataKinds.Phone.TYPE_WORK -> "рабочий"
    ContactsContract.CommonDataKinds.Phone.TYPE_MAIN -> "основной"
    ContactsContract.CommonDataKinds.Phone.TYPE_CUSTOM -> phone.typeLabel?.takeIf { it.isNotBlank() }
    else -> null
}

/**
 * Localized Contact-card phone label in the app's chosen language: the stored custom label for a
 * custom type, the localized name of a standard provider type, or null when the type has no
 * label (the card row then shows only the number).
 */
internal fun contactPhoneCardLabel(phone: ContactPhone, strings: AppStrings): String? = when (phone.type) {
    ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE -> strings.get(R.string.card_contact_phone_mobile)
    ContactsContract.CommonDataKinds.Phone.TYPE_HOME -> strings.get(R.string.card_contact_phone_home)
    ContactsContract.CommonDataKinds.Phone.TYPE_WORK -> strings.get(R.string.card_contact_phone_work)
    ContactsContract.CommonDataKinds.Phone.TYPE_MAIN -> strings.get(R.string.card_contact_phone_main)
    ContactsContract.CommonDataKinds.Phone.TYPE_CUSTOM -> phone.typeLabel?.trim()?.takeIf { it.isNotEmpty() }
    else -> null
}
