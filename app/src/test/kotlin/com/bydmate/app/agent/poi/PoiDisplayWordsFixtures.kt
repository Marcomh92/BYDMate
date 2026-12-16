package com.bydmate.app.agent.poi

/**
 * Hand-built display-word fixtures mirroring the RU/EN string resources byte-for-byte.
 *
 * Pure JVM tests use these instead of [poiDisplayWords] so they stay fast and hermetic;
 * [PoiDisplayWordsTest] pins the factory output equal to these fixtures, so any resource
 * drift fails there rather than silently weakening these pins.
 */
internal fun ruPoiDisplayWords(): PoiDisplayWords = PoiDisplayWords(
    titles = mapOf(
        PoiKind.FUEL to "Заправки по пути",
        PoiKind.CHARGING to "Зарядки по пути",
        PoiKind.FOOD to "Еда по пути",
        PoiKind.COFFEE to "Кофе по пути",
        PoiKind.PARKING to "Парковки по пути",
        PoiKind.PHARMACY to "Аптеки по пути",
        PoiKind.TOILET to "Туалеты по пути",
        PoiKind.SUPERMARKET to "Магазины по пути",
    ),
    todayHoursFormat = "сегодня %1${'$'}s",
    closed = "закрыто",
    alwaysOpen = "круглосуточно",
    detourTrafficFormat = "крюк %1${'$'}s",
    detourEstimateFormat = "крюк %1${'$'}s (оценка)",
    underMinute = "меньше минуты",
    minutesFormat = "%1${'$'}d мин",
    metersFormat = "%1${'$'}d м",
    kilometersFormat = "%1${'$'}s км",
)

internal fun enPoiDisplayWords(): PoiDisplayWords = PoiDisplayWords(
    titles = mapOf(
        PoiKind.FUEL to "Fuel along the route",
        PoiKind.CHARGING to "Chargers along the route",
        PoiKind.FOOD to "Food along the route",
        PoiKind.COFFEE to "Coffee along the route",
        PoiKind.PARKING to "Parking along the route",
        PoiKind.PHARMACY to "Pharmacies along the route",
        PoiKind.TOILET to "Toilets along the route",
        PoiKind.SUPERMARKET to "Stores along the route",
    ),
    todayHoursFormat = "today %1${'$'}s",
    closed = "closed",
    alwaysOpen = "open 24/7",
    detourTrafficFormat = "detour %1${'$'}s",
    detourEstimateFormat = "detour %1${'$'}s (estimate)",
    underMinute = "less than a minute",
    minutesFormat = "%1${'$'}d min",
    metersFormat = "%1${'$'}d m",
    kilometersFormat = "%1${'$'}s km",
)
