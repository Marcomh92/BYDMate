package com.bydmate.app.assistant.cards

import java.util.Locale

/**
 * Driver-facing template text of the harness cards (Section 4.11; AV-11).
 *
 * Every card label that is not entity or agent text comes from here. P2-U3 implements this
 * interface with string resources read through a locale-correct context (RU + EN); the default
 * methods are English so the P1 card layer stays self-contained and testable. All text is
 * driver-facing; a composed button's `say` text also reaches the model as the driver's words
 * on tap, so it is localized for the driver's language.
 */
@Suppress("TooManyFunctions") // one template string per card text element
interface CardTextProvider {
    /** The language of the day and month names on cards: the one the templates are in. */
    fun locale(): Locale = Locale.getDefault()

    /** Title of a calendar event whose title the detail level hides (D-13). */
    fun busyLabel(): String = "Busy"

    /** The default list title used by the default-card policy (`Which one?`). */
    fun whichOneTitle(): String = "Which one?"

    /** Label of the primary Navigate button on place and contact cards. */
    fun navigateButton(): String = "Navigate"

    /** Label of the Add stop button on place and charger cards while a route is active. */
    fun addStopButton(): String = "Add stop"

    /** Label of a Call button; [numberLabel] is the contact number's label, null for a place. */
    fun callButton(numberLabel: String?): String =
        if (numberLabel.isNullOrBlank()) "Call" else "Call ${numberLabel.trim()}"

    /** Opening-status line while the place is open and closes at [time]. */
    fun openUntil(time: String): String = "Open until $time"

    /** Opening-status line while the place is closed and opens at [time]. */
    fun opensAt(time: String): String = "Opens at $time"

    /** Opening-status line while the place is open and the closing time is unknown. */
    fun openNow(): String = "Open now"

    /** Opening-status line while the place is closed and the opening time is unknown. */
    fun closed(): String = "Closed"

    /** Distance text for [kilometers], e.g. `0.4 km`. */
    fun distance(kilometers: String): String = "$kilometers km"

    /** Travel-time text for [minutes], e.g. `3 min`. */
    fun travelTime(minutes: String): String = "$minutes min"

    /** Weather card title for [location], e.g. `Weather · here`. */
    fun weatherTitle(location: String): String = if (location.isBlank()) "Weather" else "Weather · $location"

    /** Weather primary line: temperature in degrees and the condition text. */
    fun weatherPrimary(temperature: String, condition: String): String =
        if (condition.isBlank()) "$temperature°" else "$temperature° · $condition"

    /** Weather secondary line: apparent temperature in degrees. */
    fun feelsLike(temperature: String): String = "Feels like $temperature°"

    /** Weather secondary line: wind speed in m/s. */
    fun wind(speed: String): String = "Wind $speed m/s"

    /** Weather secondary line: precipitation chance in percent. */
    fun rainChance(percent: String): String = "Rain $percent%"

    /** Weather secondary line: relative humidity in percent. */
    fun humidity(percent: String): String = "Humidity $percent%"

    /** Charger fact: charging power in kW. */
    fun chargerPower(kilowatts: String): String = "$kilowatts kW"

    /** Charger fact: number of free connectors. */
    fun freeConnectors(count: String): String = "$count free"

    /**
     * Generic title of the route card when the active route exposes neither a destination nor a
     * current target, e.g. `Route`.
     */
    fun routeTitle(): String = "Route"

    /** Route card fact: expected arrival clock time, e.g. `ETA 14:15`. */
    fun eta(time: String): String = "ETA $time"

    /** Route card fact: the next maneuver instruction. */
    fun nextManeuver(maneuver: String): String = "Next: $maneuver"

    /** Route card fact: the stops on the route, comma-separated. */
    fun stops(names: String): String = "Stops: $names"

    /** Route card fact: expected battery charge on arrival in percent. */
    fun arrivalBattery(percent: String): String = "Battery $percent% at arrival"

    /** Title of a call confirmation card: `Call Anna de Vries?` (Section 4.9). */
    fun confirmationCallTitle(name: String): String = "Call ${name.trim()}?"

    /** Title of a confirmation card for a non-call sensitive action: `Confirm forget all?`. */
    fun confirmationGenericTitle(name: String): String = "Confirm ${name.trim()}?"

    /** Target line of a single-number call confirmation: `name · label · formatted number`. */
    fun confirmationTarget(name: String, numberLabel: String?, number: String): String {
        val label = numberLabel?.trim().orEmpty()
        return if (label.isEmpty()) "$name · $number" else "$name · $label · $number"
    }

    /** Label of the Cancel button of a confirmation card. */
    fun confirmationCancel(): String = "Cancel"

    /** Label of the confirm button of a generic non-call confirmation card. */
    fun confirmationConfirm(): String = "Confirm"

    /**
     * Title of a confirmation card for a dangerous vehicle command, where [subject] is the
     * localized subject from [confirmationVehicleSubject], e.g. `unlock the doors`.
     */
    fun confirmationVehicleTitle(subject: String): String = "Confirm ${subject.trim()}?"

    /**
     * Localized subject of a dangerous vehicle command confirmation card: the command words
     * and its value when one is set. The default returns the English tool words
     * (`doors unlock`, `sentry off`); the resource-backed provider maps the gated commands to
     * localized labels and falls back to this form for an unknown id.
     */
    fun confirmationVehicleSubject(command: String, value: String?): String {
        val words = command.replace('_', ' ').trim()
        val raw = value?.trim().orEmpty()
        return listOf(words, raw).filter { it.isNotEmpty() }.joinToString(" ")
    }

    /** Label of the confirm button that runs a dangerous vehicle command. */
    fun confirmationVehicleButton(): String = "Run"

    /** Title of the confirmation card that erases all stored memory (`forget{all}`). */
    fun confirmationForgetTitle(): String = "Erase all memory?"

    /** Label of the confirm button that erases all stored memory. */
    fun confirmationForgetButton(): String = "Erase"

    /** Title of the harness battery info card. */
    fun batteryCardTitle(): String = "Battery"

    /** Metric label of the state of charge tile on the harness battery card. */
    fun batteryChargeLabel(): String = "Charge"

    /** Metric unit of the state of charge tile on the harness battery card. */
    fun batteryChargeUnit(): String = "%"

    /** Metric label of the remaining range tile on the harness battery card. */
    fun batteryRangeLabel(): String = "Range"

    /** Metric unit of the remaining range tile on the harness battery card. */
    fun batteryRangeUnit(): String = "km"

    /** Label of the Find charger button on the harness battery card. */
    fun batteryFindChargerButton(): String = "Find charger"

    /** Say text sent to the model when the Find charger button is tapped. */
    fun batteryFindChargerSay(): String = "Find a charger"

    /** Label of a call button that names the person on an event card: `Call Anna` (Section 4.12). */
    fun callNamedButton(name: String): String = "Call ${name.trim()}"

    /** Event card and confirmation date and time line: e.g. `Tue 22 Dec · 09:30–10:00`. */
    fun eventWhenLine(day: String, timeRange: String): String = "$day · $timeRange"

    /** Event card date line of an all-day event: e.g. `Tue 22 Dec · all day`. */
    fun eventAllDayLine(day: String): String = "$day · all day"

    /** Event card place line of an online meeting. */
    fun onlineLabel(): String = "Online"

    /** Event card leave line: `Leave 09:05 · 24 min`, or `Leave 09:05` when [travel] is null. */
    fun leaveLine(leaveTime: String, travel: String?): String =
        if (travel.isNullOrBlank()) "Leave $leaveTime" else "Leave $leaveTime · $travel"

    /** Event list row secondary part: `leave 09:05`. */
    fun leaveShort(leaveTime: String): String = "leave $leaveTime"

    /** Event list row name: the start time and the event title, e.g. `09:30 Dentist`. */
    fun eventRowName(time: String, title: String): String = "$time $title"

    /** Reminder card title (Section 4.12). */
    fun reminderTitle(): String = "Reminder"

    /** Label of the Done button of a fired reminder card. */
    fun reminderDoneButton(): String = "Done"

    /** Label of the Later button of a fired reminder card. */
    fun reminderLaterButton(): String = "Later"

    /** Label of the Delete button of a listed reminder card. */
    fun reminderDeleteButton(): String = "Delete"

    /** Message list row name: `Anna · WhatsApp`. */
    fun messageRowName(sender: String, app: String): String = "$sender · $app"

    /** Message list row secondary line: `2 new · 14:05`. */
    fun messageRowSecondary(count: Int, time: String): String = "$count new · $time"

    /** Label of the app row of the message card. */
    fun messageAppLabel(): String = "App"

    /** Label of the new-count row of the message card. */
    fun messageNewLabel(): String = "New"

    /** Label of the Play button of the message card. */
    fun messagePlayButton(): String = "Play"

    /** Say text sent to the model when the Play button of the message card is tapped. */
    fun messagePlaySay(sender: String): String = "Play the message from ${sender.trim()}"

    /** Label of the Reply button of the message card. */
    fun messageReplyButton(): String = "Reply"

    /** Say text sent to the model when the Reply button of the message card is tapped. */
    fun messageReplySay(sender: String): String = "Reply to ${sender.trim()}"

    /** Title of the list card of calendar events. */
    fun agendaTitle(): String = "Agenda"

    /** Title of the list card of recent calls. */
    fun callsTitle(): String = "Recent calls"

    /** Title of the list card of message threads. */
    fun messagesTitle(): String = "Messages"

    /** Title of the list card of reminders. */
    fun remindersTitle(): String = "Reminders"

    /** Call-log row part for a missed call: `Missed`. */
    fun callTypeMissed(): String = "Missed"

    /** Call-log row part for an incoming call: `Incoming`. */
    fun callTypeIncoming(): String = "Incoming"

    /** Call-log row part for an outgoing call: `Outgoing`. */
    fun callTypeOutgoing(): String = "Outgoing"

    /** Call-log row part for a grouped call count: `×2`. */
    fun callCount(count: Int): String = "×$count"

    /** Event update time line when the time moved: `From Tue 22 Dec · 09:00 to Tue 22 Dec · 10:00`. */
    fun eventChangedWhen(from: String, to: String): String = "From $from to $to"

    /** Event schedule line when an update renames the event. */
    fun eventRenameTo(title: String): String = "Rename to '$title'"

    /** Event schedule line when an update removes the location. */
    fun eventRemoveLocation(): String = "Remove location"

    /** Event schedule line when the location is set or changed. */
    fun eventLocation(location: String): String = "Location: $location"

    /** Event schedule line when an update clears the repeat rule. */
    fun eventStopRepeating(): String = "Stop repeating"

    /** Event schedule line when an update sets a repeat rule. */
    fun eventRepeat(repeat: String): String = "Repeat: $repeat"

    /** Schedule part of an event that does not repeat. */
    fun eventNoRepeat(): String = "Does not repeat"

    /** Schedule part of a repeating event: `Repeats every day`. */
    fun eventRepeats(repeat: String): String = "Repeats $repeat"

    /**
     * Driver-facing form of a repeat label (`daily`, `weekdays`, `weekly`, `monthly`, `yearly`,
     * `every 2 weeks`, or `repeating` when the rule is unknown).
     */
    fun eventRepeatLabel(label: String): String = label

    /** Schedule part of an update that ends a series after the occurrence on [day]. */
    fun eventSeriesEnds(day: String): String = "Whole series: no more repeats after $day"

    /** Scope part of a series event that changes every occurrence. */
    fun eventWholeSeries(repeat: String): String = "The whole series ($repeat)"

    /** Warning after the scope of a series that gets another repeat rule (BUG-055). */
    fun eventMayChangePastDays(): String = "Can also change past days"

    /** Scope part of a series event that changes only the selected occurrence. */
    fun eventOnlyOneOfSeries(repeat: String): String = "Only this one of the $repeat series"

    /**
     * Driver-facing display of a model trigger phrase (`today 17:00`, `arriving home`).
     * The default capitalizes the model phrase; the resource-backed implementation translates
     * the phrase in the app language.
     */
    fun reminderTriggerDisplay(trigger: String): String =
        trigger.trim().replaceFirstChar { char -> if (char.isLowerCase()) char.titlecase(Locale.ROOT) else char.toString() }

    /** Driver-facing display of a reminder `where` value (`phone calendar`, `car only`, or a place label). */
    fun reminderWhereDisplay(where: String): String = where.trim()
}

/** The English template text used until P2-U3 binds a resource-backed [CardTextProvider]. */
object EnglishCardText : CardTextProvider
