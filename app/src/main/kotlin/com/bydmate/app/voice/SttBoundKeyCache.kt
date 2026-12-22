package com.bydmate.app.voice

import android.content.SharedPreferences
import com.bydmate.app.assistant.core.AssistantSettings
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Caches the readiness-independent STT selection identity per language for the audio capture
 * path, where [LanguageRoutedAsr] reads it for every PCM chunk. A preference change invalidates
 * the cache (the prefs listener runs on the main thread); a read already in flight may still
 * return the previous key.
 */
internal class SttBoundKeyCache(private val prefs: SharedPreferences) {
    private data class Entry(val version: Long, val key: String)

    private val cached = ConcurrentHashMap<String, Entry>()
    private val version = AtomicLong()

    // Strongly referenced: SharedPreferences keeps only a weak listener reference.
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        version.incrementAndGet()
        cached.clear()
    }

    init {
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    fun key(language: VoiceLanguage): String {
        val code = language.code
        val currentVersion = version.get()
        cached[code]?.takeIf { it.version == currentVersion }?.let { return it.key }
        val computed = AssistantSettings.sttBoundKeyFromPrefs(prefs, language)
        // Cache only when preferences did not change while the snapshot was being read.
        if (version.get() == currentVersion) cached[code] = Entry(currentVersion, computed)
        return computed
    }
}
