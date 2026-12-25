package com.bydmate.app.bench

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import com.bydmate.app.assistant.signals.DebugAudioActivitySeam
import com.bydmate.app.voice.DebugVoiceSeam

/**
 * Debug-only startup hook (W-01): when bench mode is armed ([BenchMode]), installs the scripted
 * speech engine and recognizer of [BenchVoice] into [DebugVoiceSeam], and the bench
 * navigation-prompt predicate into [DebugAudioActivitySeam], before the application builds its
 * singleton graph. Unarmed, a debug build keeps the real voice, microphone and audio detection.
 *
 * Declared only in `app/src/debug/AndroidManifest.xml`, so a release APK never contains it. The
 * provider serves no data; its only purpose is running [onCreate] at process start.
 */
class BenchVoiceInstaller : ContentProvider() {
    override fun onCreate(): Boolean {
        val appContext = context ?: return true
        if (!BenchMode.isArmed(appContext)) return true
        DebugVoiceSeam.ttsEngine = BenchVoice.ttsEngine
        DebugVoiceSeam.recognizer = BenchVoice.recognizer
        DebugAudioActivitySeam.navigationPromptPlaying = { BenchCar.isNavigationPromptPlaying() }
        return true
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}
