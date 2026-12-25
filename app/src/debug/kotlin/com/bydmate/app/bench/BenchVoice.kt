package com.bydmate.app.bench

/**
 * Process-wide scripted speech and recognition of the bench mode (W-01).
 *
 * [BenchVoiceInstaller], declared in the debug manifest, installs these two instances into the
 * production `DebugVoiceSeam` at process start, and `VoiceModule` uses that seam in debug builds,
 * so the app's real voice graph speaks and hears through them. The bench control receiver drives
 * the same instances.
 */
object BenchVoice {
    /** Scripted speech engine of debug builds. */
    val ttsEngine: ScriptedTtsEngine by lazy { ScriptedTtsEngine() }

    /** Scripted recognizer of debug builds; lines come from the `say` bench command. */
    val recognizer: ScriptedRecognizer by lazy { ScriptedRecognizer() }
}
