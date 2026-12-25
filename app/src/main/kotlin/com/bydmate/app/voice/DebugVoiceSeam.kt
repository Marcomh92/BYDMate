package com.bydmate.app.voice

/**
 * Debug-build hook that lets the debug bench substitute the speech engine and the recognizer
 * (W-01).
 *
 * [com.bydmate.app.di.VoiceModule] reads this seam only when `BuildConfig.DEBUG` is true, so a
 * release build ignores it and nothing in `app/src/main` installs an override. In debug builds a
 * startup provider declared in the debug manifest (`BenchVoiceInstaller`) installs the scripted
 * implementations before the application graph is built, but only after the bench lab armed
 * bench mode; otherwise a debug build uses the real voice and microphone.
 */
object DebugVoiceSeam {
    /** Scripted speech engine of a debug build, or null to use the production engine. */
    @Volatile
    var ttsEngine: TtsEngine? = null

    /** Scripted recognizer of a debug build, or null to use the production recognizer. */
    @Volatile
    var recognizer: ContinuousAsr? = null
}
