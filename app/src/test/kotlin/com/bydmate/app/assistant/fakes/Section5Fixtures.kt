package com.bydmate.app.assistant.fakes

import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.ports.ActiveRoute
import com.bydmate.app.assistant.ports.ChargerRecord
import com.bydmate.app.assistant.ports.ContactDetailsRecord
import com.bydmate.app.assistant.ports.PlaceRecord
import com.bydmate.app.assistant.ports.PlaceSlot
import com.bydmate.app.assistant.ports.SavedPlace
import com.bydmate.app.assistant.ports.VehicleReading
import com.bydmate.app.assistant.ports.VehicleTopic
import com.bydmate.app.assistant.ports.WeatherReport

/**
 * Deterministic Section 5 golden-scenario data shared by every fake port.
 *
 * Places are ordered nearest first with closed places last, exactly as a real backend
 * returns them: Albert Heijn Centraal (0.4 km), Damrak (0.6 km), Rokin (0.9 km, closed).
 */
object Section5Fixtures {

    val ahCentraal: PlaceRecord = PlaceRecord(
        providerId = "ah-centraal",
        name = "Albert Heijn Centraal Station",
        address = "Stationsplein 11, Amsterdam",
        lat = 52.378_000,
        lon = 4.900_000,
        phone = "+31 20 555 0101",
        hours = "07:00-23:00",
        openNow = true,
        closesAt = "23:00",
        distanceKm = 0.4,
        travelMin = 3,
    )

    val ahDamrak: PlaceRecord = PlaceRecord(
        providerId = "ah-damrak",
        name = "Albert Heijn Damrak",
        address = "Damrak 70, Amsterdam",
        lat = 52.374_000,
        lon = 4.899_000,
        phone = "+31 20 555 0102",
        hours = "07:00-22:00",
        openNow = true,
        closesAt = "22:00",
        distanceKm = 0.6,
        travelMin = 6,
    )

    val ahRokin: PlaceRecord = PlaceRecord(
        providerId = "ah-rokin",
        name = "Albert Heijn Rokin",
        address = "Rokin 55, Amsterdam",
        lat = 52.372_000,
        lon = 4.891_000,
        phone = "+31 20 555 0103",
        hours = "07:00-23:00",
        openNow = false,
        opensAt = "07:00",
        distanceKm = 0.9,
        travelMin = 9,
    )

    val jumboCentrum: PlaceRecord = PlaceRecord(
        providerId = "jumbo-centrum",
        name = "Jumbo Centrum",
        address = "Nieuwendijk 13, Amsterdam",
        lat = 52.376_000,
        lon = 4.896_000,
        phone = "+31 20 555 0140",
        openNow = true,
        closesAt = "21:00",
        distanceKm = 1.1,
        travelMin = 8,
    )

    val lidlNoord: PlaceRecord = PlaceRecord(
        providerId = "lidl-noord",
        name = "Lidl Noord",
        address = "IJplein 3, Amsterdam",
        lat = 52.387_000,
        lon = 4.905_000,
        phone = null,
        openNow = true,
        closesAt = "20:00",
        distanceKm = 2.2,
        travelMin = 11,
    )

    /** All places in backend order: nearest first, closed last. */
    val places: List<PlaceRecord> = listOf(ahCentraal, ahDamrak, ahRokin, jumboCentrum, lidlNoord)

    val fastnedDamrak: ChargerRecord = ChargerRecord(
        providerId = "fastned-damrak",
        name = "Fastned Damrak",
        address = "Damrak 80, Amsterdam",
        operator = "Fastned",
        lat = 52.375_000,
        lon = 4.900_000,
        powerKw = 300.0,
        freeConnectors = 2,
        distanceKm = 0.8,
    )

    val ionityRing: ChargerRecord = ChargerRecord(
        providerId = "ionity-ring",
        name = "Ionity Ring A10",
        address = "De Entree 1, Amsterdam",
        operator = "Ionity",
        lat = 52.310_000,
        lon = 4.940_000,
        powerKw = 350.0,
        freeConnectors = 4,
        distanceKm = 2.4,
    )

    val shellSlow: ChargerRecord = ChargerRecord(
        providerId = "shell-slow",
        name = "Shell Slow Charger",
        address = "Raadhuisstraat 4, Amsterdam",
        operator = "Shell",
        lat = 52.372_000,
        lon = 4.884_000,
        powerKw = 50.0,
        freeConnectors = 1,
        distanceKm = 1.2,
    )

    val chargers: List<ChargerRecord> = listOf(fastnedDamrak, shellSlow, ionityRing)

    val annaDeVries: ContactDetailsRecord = ContactDetailsRecord(
        providerId = "anna-de-vries",
        name = "Anna de Vries",
        numbers = listOf(
            Entity.ContactNumber(label = "mobile", number = "+31 6 1234 4821"),
            Entity.ContactNumber(label = "work", number = "+31 20 555 1170"),
        ),
        addresses = listOf("Prinsengracht 420, Amsterdam"),
    )

    val janDeVries: ContactDetailsRecord = ContactDetailsRecord(
        providerId = "jan-de-vries",
        name = "Jan de Vries",
        numbers = listOf(Entity.ContactNumber(label = "mobile", number = "+31 6 5555 3301")),
    )

    val janBakker: ContactDetailsRecord = ContactDetailsRecord(
        providerId = "jan-bakker",
        name = "Jan Bakker",
        numbers = listOf(Entity.ContactNumber(label = "mobile", number = "+31 6 5555 3302")),
        addresses = listOf("Damrak 12, Amsterdam"),
    )

    val janSmit: ContactDetailsRecord = ContactDetailsRecord(
        providerId = "jan-smit",
        name = "Jan Smit",
        numbers = listOf(Entity.ContactNumber(label = "work", number = "+31 20 555 3303")),
    )

    val eveNoNumber: ContactDetailsRecord = ContactDetailsRecord(
        providerId = "eve-no-number",
        name = "Eve NoNumber",
    )

    val contacts: List<ContactDetailsRecord> =
        listOf(annaDeVries, janDeVries, janBakker, janSmit, eveNoNumber)

    val homeSlot: PlaceSlot = PlaceSlot(
        label = "home",
        address = "Kerkstraat 12, Haarlem",
        lat = 52.387_000,
        lon = 4.646_000,
        placeId = 42L,
        source = "settings",
    )

    val workSlot: PlaceSlot = PlaceSlot(
        label = "work",
        address = "Zijlweg 120, Haarlem",
        lat = 52.385_000,
        lon = 4.619_000,
        placeId = 7L,
        source = "settings",
    )

    val savedHome: SavedPlace = SavedPlace(
        id = 42L,
        name = "Home",
        address = "Kerkstraat 12, Haarlem",
        lat = 52.387_000,
        lon = 4.646_000,
    )

    val savedWork: SavedPlace = SavedPlace(
        id = 7L,
        name = "Work",
        address = "Zijlweg 120, Haarlem",
        lat = 52.385_000,
        lon = 4.619_000,
    )

    val savedPlaces: List<SavedPlace> = listOf(savedHome, savedWork)

    val weatherReport: WeatherReport = WeatherReport(
        location = "Amsterdam",
        now = Entity.WeatherNow(
            tempC = 18.0,
            text = "Clear",
            feelsC = 17.0,
            windMs = 4.0,
            humidityPct = 60,
            precipChancePct = 10,
        ),
        forecast = listOf(
            Entity.WeatherDay(date = "2026-12-19", text = "Cloudy", minC = 12.0, maxC = 19.0, precipChancePct = 20),
            Entity.WeatherDay(date = "2026-12-20", text = "Rain", minC = 10.0, maxC = 15.0, precipChancePct = 70),
        ),
        backend = "fake-weather",
    )

    val activeRoute: ActiveRoute = ActiveRoute(
        destination = "Albert Heijn Damrak",
        eta = "14:15",
        remainingMin = 6,
        remainingKm = 6.1,
        nextManeuver = "Turn left",
        arrivalBatteryPct = 74,
        rangeOk = true,
    )

    val vehicleReadings: Map<VehicleTopic, List<VehicleReading>> = mapOf(
        VehicleTopic.BATTERY to listOf(
            VehicleReading(label = "Charge", value = "78", unit = "%"),
            VehicleReading(label = "Range", value = "312", unit = "km"),
        ),
        VehicleTopic.CHARGING to listOf(VehicleReading(label = "Charging", value = "No")),
        VehicleTopic.CLIMATE to listOf(
            VehicleReading(label = "Cabin temperature", value = "21", unit = "degC"),
        ),
        VehicleTopic.DOORS_WINDOWS to listOf(VehicleReading(label = "Windows", value = "Closed")),
        VehicleTopic.TIRES to listOf(VehicleReading(label = "Front left tyre", value = "2.4", unit = "bar")),
        VehicleTopic.HEALTH to listOf(VehicleReading(label = "Warnings", value = "None")),
        VehicleTopic.ADAS to listOf(VehicleReading(label = "Driver assistance", value = "Ready")),
    )
}
