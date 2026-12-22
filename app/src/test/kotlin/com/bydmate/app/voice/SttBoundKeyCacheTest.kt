package com.bydmate.app.voice

import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * [SttBoundKeyCache] serves the per-PCM-chunk bound-key check from a per-language cache:
 * repeated reads do not re-snapshot prefs, and any preference edit invalidates the cache
 * through the registered change listener. [FakeSharedPreferences.seed] bypasses the editor
 * (and therefore the listener), which is how a silent backing change is simulated.
 */
class SttBoundKeyCacheTest {

    private fun prefsWithLocalFallback(value: Boolean): FakeSharedPreferences =
        FakeSharedPreferences().seed(AssistantSettings.KEY_STT_LOCAL_FALLBACK, value)

    @Test
    fun `key equals the one-snapshot bound key from prefs`() {
        val prefs = prefsWithLocalFallback(true)
        val cache = SttBoundKeyCache(prefs)
        assertEquals(
            AssistantSettings.sttBoundKeyFromPrefs(prefs, VoiceLanguage.RU),
            cache.key(VoiceLanguage.RU),
        )
    }

    @Test
    fun `repeated reads serve the cached key without re-reading prefs`() {
        val prefs = prefsWithLocalFallback(true)
        val cache = SttBoundKeyCache(prefs)
        val first = cache.key(VoiceLanguage.RU)

        // Silent backing change: no editor flush, so no listener notification.
        prefs.seed(AssistantSettings.KEY_STT_LOCAL_FALLBACK, false)

        assertEquals(first, cache.key(VoiceLanguage.RU))
        // The uncached snapshot really did change underneath.
        assertFalse(AssistantSettings.sttBoundKeyFromPrefs(prefs, VoiceLanguage.RU) == first)
    }

    @Test
    fun `an editor change invalidates the cached key`() {
        val prefs = prefsWithLocalFallback(true)
        val cache = SttBoundKeyCache(prefs)
        val first = cache.key(VoiceLanguage.RU)

        prefs.edit().putBoolean(AssistantSettings.KEY_STT_LOCAL_FALLBACK, false).apply()

        val refreshed = cache.key(VoiceLanguage.RU)
        assertFalse(first == refreshed)
        assertEquals(AssistantSettings.sttBoundKeyFromPrefs(prefs, VoiceLanguage.RU), refreshed)
    }

    @Test
    fun `an unrelated editor change also invalidates because the listener is global`() {
        val prefs = prefsWithLocalFallback(true)
        val cache = SttBoundKeyCache(prefs)
        val first = cache.key(VoiceLanguage.EN)

        prefs.seed(AssistantSettings.KEY_STT_LOCAL_FALLBACK, false)
        assertEquals(first, cache.key(VoiceLanguage.EN))

        prefs.edit().putString("unrelated_key", "x").apply()
        assertFalse(cache.key(VoiceLanguage.EN) == first)
    }

    @Test
    fun `a same-value editor write does not invalidate the cached key`() {
        // Platform contract: storing the value already present notifies no listener, so the
        // cache entry survives even when a later silent seed changes the backing value.
        val prefs = prefsWithLocalFallback(true)
        val cache = SttBoundKeyCache(prefs)
        val first = cache.key(VoiceLanguage.RU)

        prefs.edit().putBoolean(AssistantSettings.KEY_STT_LOCAL_FALLBACK, true).apply()
        prefs.seed(AssistantSettings.KEY_STT_LOCAL_FALLBACK, false)

        assertEquals(first, cache.key(VoiceLanguage.RU))
    }

    @Test
    fun `VoiceModule wires the cache into the continuous ASR bound key`() {
        // Source pin (repo convention): the per-chunk gate must read the listener-backed
        // cache, never the one-snapshot prefs reader directly.
        val module = listOf(
            File("src/main/kotlin/com/bydmate/app/di/VoiceModule.kt"),
            File("app/src/main/kotlin/com/bydmate/app/di/VoiceModule.kt"),
        ).firstOrNull { it.isFile } ?: error("VoiceModule.kt not found from ${System.getProperty("user.dir")}")
        val source = module.readText()
        assertTrue(source.contains("SttBoundKeyCache(prefs())"))
        assertTrue(source.contains("boundKey = boundKeys::key"))
    }

    @Test
    fun `keys are cached per language`() {
        val prefs = prefsWithLocalFallback(true)
        val cache = SttBoundKeyCache(prefs)
        val ruFirst = cache.key(VoiceLanguage.RU)
        val enFirst = cache.key(VoiceLanguage.EN)
        assertFalse(ruFirst == enFirst)

        prefs.seed(AssistantSettings.sttOfflineModelKey(VoiceLanguage.RU), "parakeet-tdt-v3")
        assertEquals(ruFirst, cache.key(VoiceLanguage.RU))
        assertEquals(enFirst, cache.key(VoiceLanguage.EN))
    }
}
