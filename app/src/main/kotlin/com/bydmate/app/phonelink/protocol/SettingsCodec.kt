package com.bydmate.app.phonelink.protocol

/** The three capture settings the head unit owns and sends through `session.settings` (LP.10). */
data class LinkSettings(
    /** `messages.apps`: capture allowlist, at most 20 package names. */
    val messagesApps: List<String> = ContractNames.DEFAULT_MESSAGE_APPS,
    /** `messages.saved_links`: keep reply actions after a notification is gone. */
    val messagesSavedLinks: Boolean = Limits.SAVED_LINKS_DEFAULT,
    /** `messages.saved_link_days`: how long a saved reply link is kept, 1–30. */
    val messagesSavedLinkDays: Int = Limits.SAVED_LINK_DAYS_DEFAULT,
)

/** Codec and validation for the LP.10 settings keys. */
object SettingsCodec {
    /**
     * Validates [settings] and returns the `values` map of a `session.settings` request.
     *
     * @throws ContractFieldException when a key's value is outside its LP.10 type or range.
     */
    fun encodeValues(settings: LinkSettings): Map<String, JsonValue> {
        validate(settings)
        val values = LinkedHashMap<String, JsonValue>()
        values[ContractNames.SETTING_MESSAGES_APPS] =
            JsonValue.Arr(settings.messagesApps.map { JsonValue.Str(it) })
        values[ContractNames.SETTING_MESSAGES_SAVED_LINKS] = JsonValue.Bool(settings.messagesSavedLinks)
        values[ContractNames.SETTING_MESSAGES_SAVED_LINK_DAYS] = JsonValue.Num(settings.messagesSavedLinkDays.toString())
        return values
    }

    /** The `session.settings` request that carries [settings]. */
    fun encodeRequest(settings: LinkSettings): SessionSettingsRequest =
        SessionSettingsRequest(encodeValues(settings))

    /** Throws [ContractFieldException] when a field of [settings] is outside its LP.10 type or range. */
    fun validate(settings: LinkSettings) {
        val apps = settings.messagesApps
        if (apps.size > Limits.MESSAGE_APPS_LIST_MAX) {
            throw ContractFieldException(ContractNames.SETTING_MESSAGES_APPS, "at most 20 package names")
        }
        if (apps.any { it.isEmpty() }) {
            throw ContractFieldException(ContractNames.SETTING_MESSAGES_APPS, "package names must not be empty")
        }
        requireRange(
            settings.messagesSavedLinkDays,
            Limits.SAVED_LINK_DAYS_MIN,
            Limits.SAVED_LINK_DAYS_MAX,
            ContractNames.SETTING_MESSAGES_SAVED_LINK_DAYS,
        )
    }

    /**
     * Reads a `values` map into [LinkSettings], keeping the defaults for absent keys and for keys
     * whose value is JSON `null` (LP.6 Fields: `null` counts as omitted), and ignoring unknown keys.
     *
     * @throws ContractFieldException when a known key holds an invalid non-null value.
     */
    fun decodeValues(values: Map<String, JsonValue>): LinkSettings {
        val defaults = LinkSettings()
        val apps = values[ContractNames.SETTING_MESSAGES_APPS]
            ?.takeUnless { it is JsonValue.Null }
            ?.let { decodeApps(it) }
            ?: defaults.messagesApps
        val savedLinks = values[ContractNames.SETTING_MESSAGES_SAVED_LINKS]
            ?.takeUnless { it is JsonValue.Null }
            ?.let { decodeSavedLinks(it) }
            ?: defaults.messagesSavedLinks
        val days = values[ContractNames.SETTING_MESSAGES_SAVED_LINK_DAYS]
            ?.takeUnless { it is JsonValue.Null }
            ?.let { decodeDays(it) }
            ?: defaults.messagesSavedLinkDays
        return LinkSettings(apps, savedLinks, days)
    }

    /**
     * Whether [value] is a valid value for the LP.10 setting [key]; unknown keys are false.
     * JSON `null` counts as omitted (LP.6 Fields), so it is valid for a known key.
     */
    fun isValid(key: String, value: JsonValue): Boolean {
        if (value is JsonValue.Null) return isKnownKey(key)
        return try {
            when (key) {
                ContractNames.SETTING_MESSAGES_APPS -> {
                    decodeApps(value)
                    true
                }
                ContractNames.SETTING_MESSAGES_SAVED_LINKS -> {
                    decodeSavedLinks(value)
                    true
                }
                ContractNames.SETTING_MESSAGES_SAVED_LINK_DAYS -> {
                    decodeDays(value)
                    true
                }
                else -> false
            }
        } catch (_: ContractFieldException) {
            false
        }
    }

    private fun isKnownKey(key: String): Boolean =
        key == ContractNames.SETTING_MESSAGES_APPS ||
            key == ContractNames.SETTING_MESSAGES_SAVED_LINKS ||
            key == ContractNames.SETTING_MESSAGES_SAVED_LINK_DAYS

    private fun decodeSavedLinks(value: JsonValue): Boolean {
        return (value as? JsonValue.Bool)?.value
            ?: throw ContractFieldException(ContractNames.SETTING_MESSAGES_SAVED_LINKS, "expected a boolean")
    }

    private fun decodeApps(value: JsonValue): List<String> {
        val items = (value as? JsonValue.Arr)?.items
            ?: failField(ContractNames.SETTING_MESSAGES_APPS, "expected an array")
        if (items.size > Limits.MESSAGE_APPS_LIST_MAX) {
            failField(ContractNames.SETTING_MESSAGES_APPS, "at most 20 package names")
        }
        return items.map { item ->
            val name = (item as? JsonValue.Str)?.value
                ?: failField(ContractNames.SETTING_MESSAGES_APPS, "expected strings")
            if (name.isEmpty()) {
                failField(ContractNames.SETTING_MESSAGES_APPS, "package names must not be empty")
            }
            name
        }
    }

    private fun decodeDays(value: JsonValue): Int {
        val number = (value as? JsonValue.Num)?.longValueOrNull()
            ?: throw ContractFieldException(ContractNames.SETTING_MESSAGES_SAVED_LINK_DAYS, "expected an integer")
        if (number < Limits.SAVED_LINK_DAYS_MIN || number > Limits.SAVED_LINK_DAYS_MAX) {
            throw ContractFieldException(ContractNames.SETTING_MESSAGES_SAVED_LINK_DAYS, "value outside 1..30")
        }
        return number.toInt()
    }
}
