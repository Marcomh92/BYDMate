package com.bydmate.app.assistant.stage

import com.bydmate.app.assistant.core.AssistantFailure
import com.bydmate.app.assistant.core.CallAnnouncement
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.VoiceOverlayText

/**
 * Adapter over the per-language voice phrase catalogs (Section 4.10, AV-14): the app phrases the
 * Stage speaks. Every phrase is user-facing text in the driver's [VoiceLanguage]
 * ([com.bydmate.app.assistant.core.AssistantSettings.voiceLanguage]); the Stage never builds
 * phrase wording itself.
 *
 * Pure and stateless: one instance serves every language.
 */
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
}
