package com.bydmate.app.assistant.stage

import com.bydmate.app.assistant.core.AssistantFailure
import com.bydmate.app.assistant.core.CallAnnouncement
import com.bydmate.app.voice.AnswerVocabulary
import com.bydmate.app.voice.RingingVocabulary
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.VoiceOverlayText
import com.bydmate.app.voice.assistantPhrases
import com.bydmate.app.voice.decimalSeparator
import com.bydmate.app.voice.weatherConditionWord
import com.bydmate.app.voice.weatherWords

/**
 * Adapter over the per-language voice phrase catalogs (Sections 4.10, 4.15, AV-14): the app
 * phrases the Stage, the Initiative engine and the services speak. Every phrase is user-facing
 * text in the driver's [VoiceLanguage] ([com.bydmate.app.assistant.core.AssistantSettings.voiceLanguage]);
 * callers never build phrase wording themselves. Pure and stateless: one instance serves every
 * language.
 */
@Suppress("TooManyFunctions") // one small accessor per catalog entry
class PhraseCatalog {
    /** One short wait phrase for a turn that has been silent for 2.5 s (the wait cue). */
    fun waitCue(language: VoiceLanguage): String = VoiceOverlayText.stageWaitCue(language)

    /** `Calling {name}` plus the number label when the callee has several numbers (Section 4.9). */
    fun callAnnouncement(language: VoiceLanguage, announcement: CallAnnouncement): String =
        VoiceOverlayText.stageCallAnnouncement(language, announcement.name, announcement.numberLabel)

    /** Canned confirmation of a Navigate button: `Route started, 6 min`, or `Route started` without an ETA. */
    fun routeStarted(language: VoiceLanguage, minutes: Int?): String =
        VoiceOverlayText.stageRouteStarted(language, minutes)

    /** Canned confirmation of an Add stop button: `Stop added`. */
    fun stopAdded(language: VoiceLanguage): String = VoiceOverlayText.stageStopAdded(language)

    /** Canned feedback of a Navigate button that matched several destinations instead of one. */
    fun multipleMatches(language: VoiceLanguage): String = VoiceOverlayText.stageMultipleMatches(language)

    /** Canned feedback of a Navigate button that only previewed the route on the map. */
    fun previewShown(language: VoiceLanguage): String = VoiceOverlayText.stagePreviewShown(language)

    /** Localized spoken failure phrase of a failed turn (Sections 4.10, 4.16). */
    fun failure(language: VoiceLanguage, failure: AssistantFailure): String =
        VoiceOverlayText.failurePhrase(language, failure)

    /** A list card spoken when cards are off: its [title] and at most three [options]. */
    fun listOptions(language: VoiceLanguage, title: String, options: List<String>): String =
        VoiceOverlayText.stageListOptions(language, title, options)

    /** `Reminder: <text>.` announcing a reminder (Section 4.5.6). */
    fun reminder(language: VoiceLanguage, text: String): String =
        fill(assistantPhrases(language).reminder, TEXT to text.trim())

    /** `Earlier reminder: <text>.` for a reminder left pending until the next car start (Section 4.5.6). */
    fun earlierReminder(language: VoiceLanguage, text: String): String =
        fill(assistantPhrases(language).earlierReminder, TEXT to text.trim())

    /** `Reminder saved.` after a confirmed reminder creation. */
    fun reminderSaved(language: VoiceLanguage): String = assistantPhrases(language).reminderSaved

    /** Message read-out frame `<sender> on <app>: <text>` (Section 4.6.4); [text] is inserted verbatim. */
    fun messageReadOut(language: VoiceLanguage, sender: String, app: String, text: String): String =
        fill(
            assistantPhrases(language).messageFrom,
            SENDER to sender.trim(),
            APP to app.trim(),
            TEXT to text,
        )

    /** Group read-out frame `<sender> in <group>: <text>` (Section 4.6.4); [text] is inserted verbatim. */
    fun groupMessageReadOut(language: VoiceLanguage, sender: String, group: String, text: String): String =
        fill(
            assistantPhrases(language).messageInGroup,
            SENDER to sender.trim(),
            GROUP to group.trim(),
            TEXT to text,
        )

    /** Trailing phrase after a read-out cut at `messages_read_chars` (`the rest is on your phone`). */
    fun messageRestOnPhone(language: VoiceLanguage): String =
        assistantPhrases(language).messageRestOnPhone

    /** `A message in another alphabet. It's on your phone.` when the local voice cannot read the text. */
    fun messageAnotherAlphabet(language: VoiceLanguage): String =
        assistantPhrases(language).anotherAlphabet

    /** `<sender> sent a photo.` for a message that is only a picture. */
    fun photoSent(language: VoiceLanguage, sender: String): String =
        fill(assistantPhrases(language).photoSent, SENDER to sender)

    /** `<sender> sent a photo in <group>.` */
    fun photoSentInGroup(language: VoiceLanguage, sender: String, group: String): String =
        fill(assistantPhrases(language).photoSentInGroup, SENDER to sender, GROUP to group)

    /** `<sender> sent a voice message in <group>.` */
    fun voiceMessageSentInGroup(language: VoiceLanguage, sender: String, group: String): String =
        fill(assistantPhrases(language).voiceMessageSentInGroup, SENDER to sender, GROUP to group)

    /** The voice message couldn't be fetched over the link to the phone. */
    fun recordingNotFetched(language: VoiceLanguage): String = assistantPhrases(language).recordingNotFetched

    /** `<sender> sent a voice message.`, spoken before the recording is played. */
    fun voiceMessageSent(language: VoiceLanguage, sender: String): String =
        fill(assistantPhrases(language).voiceMessageSent, SENDER to sender)

    /** `Message from <sender>. Shall I read it?` offered for a new message. */
    fun readOffer(language: VoiceLanguage, sender: String): String =
        fill(assistantPhrases(language).readOffer, SENDER to sender)

    /** `Shall I continue?` asked after the first part of a long message. */
    fun continuePrompt(language: VoiceLanguage): String = assistantPhrases(language).continuePrompt

    /** Shall I continue with the message from {sender}? after another chat was spoken of. */
    fun continuePromptFrom(language: VoiceLanguage, sender: String): String =
        fill(assistantPhrases(language).continuePromptFrom, SENDER to sender)

    /** Reply to {sender}? after another chat was spoken of. */
    fun replyPromptTo(language: VoiceLanguage, sender: String): String =
        fill(assistantPhrases(language).replyPromptTo, SENDER to sender)

    /** The voice message can't be provided by this phone or its companion app version. */
    fun recordingUnsupported(language: VoiceLanguage): String = assistantPhrases(language).recordingUnsupported

    /** The companion app has no access to voice notes; tells the driver to allow it there. */
    fun recordingNoAccess(language: VoiceLanguage): String = assistantPhrases(language).recordingNoAccess

    /** The phone found no recording that belongs to the message. */
    fun recordingNotFound(language: VoiceLanguage): String = assistantPhrases(language).recordingNotFound

    /** The recording is not downloaded on the phone yet. */
    fun recordingNotDownloaded(language: VoiceLanguage): String = assistantPhrases(language).recordingNotDownloaded

    /** The recording arrived but could not be played. */
    fun recordingUnplayable(language: VoiceLanguage): String = assistantPhrases(language).recordingUnplayable

    /** `Reply?` asked after a message read-out (Section 4.6.4). */
    fun replyPrompt(language: VoiceLanguage): String = assistantPhrases(language).replyPrompt

    /** `Sent.` after a message reply went out (Section 4.6.6). */
    fun messageSent(language: VoiceLanguage): String = assistantPhrases(language).sent

    /** `Added to your calendar.` after a calendar event was created (Section 4.4.5). */
    fun calendarAdded(language: VoiceLanguage): String = assistantPhrases(language).added

    /** `Saved.` confirmation after a value was stored. */
    fun saved(language: VoiceLanguage): String = assistantPhrases(language).saved

    /** `Moved.` after a calendar event was moved (Section 4.4.5). */
    fun calendarMoved(language: VoiceLanguage): String = assistantPhrases(language).moved

    /** `Changed.` after a calendar event was changed without moving its start. */
    fun calendarChanged(language: VoiceLanguage): String = assistantPhrases(language).changed

    /** `Cancelled.` after a calendar event was cancelled (Section 4.4.5). */
    fun calendarCancelled(language: VoiceLanguage): String = assistantPhrases(language).cancelled

    /** `Check your calendar.` when the app restarted with a calendar write outstanding (CAL-20). */
    fun checkCalendar(language: VoiceLanguage): String = assistantPhrases(language).checkCalendar

    /** `<caller> is calling.` announcement of a ringing incoming call (Section 4.7.3). */
    fun incomingCallAnnouncement(language: VoiceLanguage, caller: String): String =
        fill(assistantPhrases(language).incomingCall, CALLER to caller.trim())

    /** `Answer?` prompt asked while a call rings and voice answering is on (Section 4.7.3). */
    fun answerPrompt(language: VoiceLanguage): String = assistantPhrases(language).answerPrompt

    /** `Missed call from <caller>.` announcement of a missed call (Section 4.7.2). */
    fun missedCallAnnouncement(language: VoiceLanguage, caller: String): String =
        fill(assistantPhrases(language).missedCall, CALLER to caller.trim())

    /** Leave-time alert at car start: `<title> at <time> is <minutes> minutes away. Navigate?` */
    fun leaveAway(language: VoiceLanguage, title: String, time: String, minutes: Int): String =
        fill(
            assistantPhrases(language).leaveAway,
            TITLE to title.trim(),
            TIME to time.trim(),
            MINUTES to minutes.toString(),
        )

    /** Leave-time lead: `Leave in <minutes> minutes for <title> at <time>. Navigate?` */
    fun leaveInMinutes(language: VoiceLanguage, title: String, time: String, minutes: Int): String =
        fill(
            assistantPhrases(language).leaveInMinutes,
            TITLE to title.trim(),
            TIME to time.trim(),
            MINUTES to minutes.toString(),
        )

    /** `Time to leave for <title>.` when the leave-by time has passed. */
    fun timeToLeave(language: VoiceLanguage, title: String): String =
        fill(assistantPhrases(language).timeToLeave, TITLE to title.trim())

    /** Running-late alert: `You'll be about <minutes> minutes late for <title>.` */
    fun runningLateAlert(language: VoiceLanguage, title: String, minutes: Int): String =
        fill(
            assistantPhrases(language).runningLate,
            TITLE to title.trim(),
            MINUTES to minutes.toString(),
        )

    /** Offer to message [name] that the driver is running late (Section 4.9.3). */
    fun runningLateMessageOffer(language: VoiceLanguage, name: String): String =
        fill(assistantPhrases(language).runningLateMessageOffer, NAME to name.trim())

    /** `Want me to call them?` when the running-late message has no contact to go to. */
    fun runningLateCallOffer(language: VoiceLanguage): String =
        assistantPhrases(language).runningLateCallOffer

    /** Break reminder after [hours] of driving (Section 4.9.4); a fractional [hours] uses the language's decimal separator. */
    fun breakReminder(language: VoiceLanguage, hours: Int): String =
        fill(assistantPhrases(language).breakReminder, HOURS to hours.toString())

    /** Break reminder after a fractional driving time such as 1.5 hours (`1,5 uur` in Dutch). */
    fun breakReminder(language: VoiceLanguage, hours: Float): String =
        fill(assistantPhrases(language).breakReminder, HOURS to formatHours(language, hours))

    /** Localized weather condition for WMO [code]; `null` yields the generic unknown-weather word. */
    fun weatherCondition(language: VoiceLanguage, code: Int?): String =
        if (code == null) weatherWords(language).unknown else weatherConditionWord(language, code)

    /** Localized "strong wind gusts" condition (plan PRO-07 / SET-06 / OPN-6). */
    fun gustCondition(language: VoiceLanguage): String = weatherWords(language).gust

    /** Localized "wintry precipitation" condition (plan PRO-07 / SET-06 / OPN-6). */
    fun icyCondition(language: VoiceLanguage): String = weatherWords(language).ice

    /** Closing-time warning: [place] closes at [closesAt] and the ETA is [arrivalAt]. */
    fun closingTime(language: VoiceLanguage, place: String, closesAt: String, arrivalAt: String): String =
        fill(
            assistantPhrases(language).closingTime,
            PLACE to place.trim(),
            CLOSES to closesAt.trim(),
            ARRIVAL to arrivalAt.trim(),
        )

    /** Destination-weather notice for [condition] at [place] around the arrival (Section 4.9.4). */
    fun destinationWeather(language: VoiceLanguage, place: String, condition: String): String =
        fill(
            assistantPhrases(language).destinationWeather,
            CONDITION to condition.trim(),
            PLACE to place.trim(),
        )

    /** Arrival summary when [consumption] per hundred is better than the driver's average. */
    fun arrivalSummaryBetter(language: VoiceLanguage, distanceKm: Int, consumption: String, percent: Int): String =
        fill(
            assistantPhrases(language).arrivalSummaryBetter,
            DISTANCE to distanceKm.toString(),
            CONSUMPTION to consumption.trim(),
            PERCENT to percent.toString(),
        )

    /** Arrival summary when [consumption] per hundred is worse than the driver's average. */
    fun arrivalSummaryWorse(language: VoiceLanguage, distanceKm: Int, consumption: String, percent: Int): String =
        fill(
            assistantPhrases(language).arrivalSummaryWorse,
            DISTANCE to distanceKm.toString(),
            CONSUMPTION to consumption.trim(),
            PERCENT to percent.toString(),
        )

    /** Template fallback line of the drive-start briefing (Section 4.9.1). */
    fun briefingFallback(language: VoiceLanguage): String = assistantPhrases(language).briefingFallback

    /** Outgoing running-late message template with its `{minutes}` placeholder (Section 4.9.3). */
    fun runningLateTemplate(language: VoiceLanguage): String =
        assistantPhrases(language).runningLateMessage

    /** Outgoing running-late message text: `I'll be about <minutes> minutes late.` (Section 4.9.3). */
    fun runningLateMessage(language: VoiceLanguage, minutes: Int): String =
        fill(assistantPhrases(language).runningLateMessage, MINUTES to minutes.toString())

    /** Catalog word for "a link", substituted for URLs before a message read-out (Section 4.6.4). */
    fun linkWord(language: VoiceLanguage): String = assistantPhrases(language).linkWord

    /** Catalog word for "a code", substituted for a masked one-time code in a read-out. */
    fun codeWord(language: VoiceLanguage): String = assistantPhrases(language).codeWord

    /** Lower-case keywords that mark a message as carrying a one-time code (Section 4.6.4). */
    fun oneTimeCodeKeywords(language: VoiceLanguage): List<String> =
        assistantPhrases(language).codeKeywords

    /** `OK, I'll stay quiet this drive.` after the driver says "be quiet" (Section 4.8.4). */
    fun beQuietAck(language: VoiceLanguage): String = assistantPhrases(language).beQuietAck

    /** Closed answer vocabulary of [language] (Section 4.7.3). */
    fun answerVocabulary(language: VoiceLanguage): AnswerVocabulary = assistantPhrases(language).vocabulary

    /** Separate ringing-call answer/decline vocabulary of [language] (plan CLL-08 / SET-15). */
    fun ringingVocabulary(language: VoiceLanguage): RingingVocabulary =
        assistantPhrases(language).vocabulary.ringing

    /** D-6: the write is still in flight; don't repeat it, the app will report the result. */
    fun writePending(language: VoiceLanguage): String = assistantPhrases(language).writePending

    /** D-6: the write failed and nothing was changed. */
    fun writeFailed(language: VoiceLanguage): String = assistantPhrases(language).writeFailed

    /** D-6: the write's outcome could not be confirmed; check the phone instead of retrying. */
    fun outcomeUnknown(language: VoiceLanguage): String = assistantPhrases(language).outcomeUnknown
    /** MSG-15: there is nothing to read aloud; the content is on the phone. */
    fun nothingToReadAloud(language: VoiceLanguage): String =
        assistantPhrases(language).nothingToReadAloud

    /** SET-12: the offline voice is not downloaded yet; download it in settings. */
    fun offlineVoiceMissing(language: VoiceLanguage): String =
        assistantPhrases(language).offlineVoiceMissing

    /** PRO-18: [place] is closed today. */
    fun closedToday(language: VoiceLanguage, place: String): String =
        fill(assistantPhrases(language).closedToday, PLACE to place.trim())
    /** Formats fractional [hours] with one decimal and the decimal separator of [language]; whole hours stay plain. */
    private fun formatHours(language: VoiceLanguage, hours: Float): String {
        val tenths = kotlin.math.round(hours * 10f).toInt()
        val whole = tenths / 10
        val fraction = tenths % 10
        return if (fraction == 0) whole.toString() else "$whole${decimalSeparator(language)}$fraction"
    }

    /** Replaces every placeholder in [values] inside [template] in one pass, so inserted values are never rescanned. */
    private fun fill(template: String, vararg values: Pair<String, String>): String {
        val map = values.toMap()
        return PLACEHOLDER.replace(template) { map[it.value] ?: it.value }
    }
}

private val PLACEHOLDER = Regex("\\{[a-z]+\\}")

private const val TEXT = "{text}"
private const val SENDER = "{sender}"
private const val APP = "{app}"
private const val GROUP = "{group}"
private const val CALLER = "{caller}"
private const val NAME = "{name}"
private const val TITLE = "{title}"
private const val TIME = "{time}"
private const val MINUTES = "{minutes}"
private const val HOURS = "{hours}"
private const val PLACE = "{place}"
private const val CLOSES = "{closes}"
private const val ARRIVAL = "{arrival}"
private const val CONDITION = "{condition}"
private const val DISTANCE = "{distance}"
private const val CONSUMPTION = "{consumption}"
private const val PERCENT = "{percent}"
