package com.bydmate.app.diagnostics

import android.content.Context
import android.os.Build
import com.bydmate.app.BuildConfig
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.voice.AssistantOutputRoute
import com.bydmate.app.voice.AutoVoiceDuck
import com.bydmate.app.voice.OutputCheck
import com.bydmate.app.voice.VoiceAudioPrefs

/**
 * The header of an audio monitor export: the app, the firmware and the settings that decide how
 * the assistant is heard. A value that cannot be read is written as `unreadable`.
 */
internal fun audioMonitorHeader(context: Context): List<String> {
    val prefs = context.getSharedPreferences(VoiceAudioPrefs.PREFS_NAME, Context.MODE_PRIVATE)
    fun line(name: String, read: () -> Any?): String =
        "$name: ${runCatching { read() }.getOrElse { "unreadable" }}"

    val settings = listOf(
        line("app") { "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})" },
        line("android") { "${Build.VERSION.RELEASE} sdk ${Build.VERSION.SDK_INT}" },
        line("device") { "${Build.MANUFACTURER} ${Build.MODEL}" },
        line("firmware") { "${Build.DISPLAY} ${Build.FINGERPRINT}" },
        line("output channel") { VoiceAudioPrefs.outputRoute(prefs).prefValue },
        line("saved methods") {
            AssistantOutputRoute.values().joinToString(", ") {
                "${it.prefValue}=${VoiceAudioPrefs.savedMethod(prefs, it)?.prefValue ?: "none"}"
            }
        },
        line("media while listening") { VoiceAudioPrefs.mediaOnListen(prefs).prefValue },
        line("media while speaking") { VoiceAudioPrefs.mediaOnSpeak(prefs).prefValue },
        line("assistant volume") { VoiceAudioPrefs.volumePercent(prefs) },
        line("speaker detection") { AssistantSettings.speakerSeatsEnabledFromPrefs(prefs) },
        line("voice mode marker") { prefs.getBoolean(AutoVoiceDuck.KEY_MARKER, false) },
        line("voice mode may be on") { prefs.all[AutoVoiceDuck.KEY_MAYBE_ON] ?: "unknown" },
        line("voice mode last answer") { prefs.getString(AutoVoiceDuck.KEY_LAST, null) ?: "none" },
    )
    val report = OutputCheck.lastReport(prefs)?.lines() ?: listOf("none")
    // Only the report is masked: it holds log lines, while masking would eat the firmware build number.
    return settings + "last output check report:" + report.map(AudioMonitorFormat::maskDump)
}
