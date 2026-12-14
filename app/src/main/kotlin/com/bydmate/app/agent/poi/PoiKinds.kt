package com.bydmate.app.agent.poi

import java.util.Locale

/**
 * Kind parsing for `find_on_route`: the enum name plus the words a model actually emits
 * ("заправка", "gas", "ev"...). Kept out of the contributor so the tool pack stays a pack.
 */
internal object PoiKinds {

    fun parse(raw: String): PoiKind? {
        val value = raw.trim().lowercase(Locale.ROOT)
        if (value.isEmpty()) return null
        ALIASES[value]?.let { return it }
        return PoiKind.entries.firstOrNull { it.name.lowercase(Locale.ROOT) == value }
    }

    /** Words a model might use instead of the enum name. */
    private val ALIASES = mapOf(
        "gas" to PoiKind.FUEL,
        "petrol" to PoiKind.FUEL,
        "заправка" to PoiKind.FUEL,
        "ev" to PoiKind.CHARGING,
        "charger" to PoiKind.CHARGING,
        "charging_station" to PoiKind.CHARGING,
        "зарядка" to PoiKind.CHARGING,
        "eat" to PoiKind.FOOD,
        "restaurant" to PoiKind.FOOD,
        "cafe" to PoiKind.COFFEE,
        "кофе" to PoiKind.COFFEE,
        "park" to PoiKind.PARKING,
        "парковка" to PoiKind.PARKING,
        "аптека" to PoiKind.PHARMACY,
        "wc" to PoiKind.TOILET,
        "туалет" to PoiKind.TOILET,
        "shop" to PoiKind.SUPERMARKET,
        "магазин" to PoiKind.SUPERMARKET,
    )
}
