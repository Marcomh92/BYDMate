package com.bydmate.app.voice

import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.AudioManager
import com.bydmate.app.split.fakeSplitSharedPrefs
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U1: [VoiceAudioPrefs] keys, defaults, enum fallbacks, pure resolvers and pref accessors.
 *
 * Adversary angles: unknown/null/wrong-typed persisted values must fail closed to the safe
 * defaults (DUCK / AUTO / 100), never throw and never surface a corrupt value to the audio path.
 */
class VoiceAudioPrefsTest {

    // --- Keys and defaults (acceptance criterion U1.1, shared contracts) ---

    @Test fun `prefs file and keys match the shared contract`() {
        assertEquals("voice", VoiceAudioPrefs.PREFS_NAME)
        assertEquals("assistant_volume", VoiceAudioPrefs.KEY_ASSISTANT_VOLUME)
        assertEquals("assistant_output_route", VoiceAudioPrefs.KEY_ASSISTANT_OUTPUT_ROUTE)
        assertEquals("media_on_listen", VoiceAudioPrefs.KEY_MEDIA_ON_LISTEN)
        assertEquals("media_on_speak", VoiceAudioPrefs.KEY_MEDIA_ON_SPEAK)
    }

    @Test fun `defaults fail closed to duck and auto at full gain`() {
        assertEquals(100, VoiceAudioPrefs.DEFAULT_ASSISTANT_VOLUME)
        assertEquals(MediaAction.DUCK, VoiceAudioPrefs.DEFAULT_MEDIA_ACTION)
        assertEquals(AssistantOutputRoute.AUTO, VoiceAudioPrefs.DEFAULT_OUTPUT_ROUTE)
    }

    // --- MediaAction.fromPref (U1.2) ---

    @Test fun `media action resolves each persisted value`() {
        assertEquals(MediaAction.DUCK, MediaAction.fromPref("duck"))
        assertEquals(MediaAction.MUTE, MediaAction.fromPref("mute"))
        assertEquals(MediaAction.PAUSE, MediaAction.fromPref("pause"))
    }

    @Test fun `media action fails closed to DUCK on null unknown or empty`() {
        assertEquals(MediaAction.DUCK, MediaAction.fromPref(null))
        assertEquals(MediaAction.DUCK, MediaAction.fromPref("shout"))
        assertEquals(MediaAction.DUCK, MediaAction.fromPref(""))
        assertEquals(MediaAction.DUCK, MediaAction.fromPref("DUCK"))
    }

    // --- AssistantOutputRoute.fromPref (U1.3) ---

    @Test fun `output route resolves each persisted value`() {
        assertEquals(AssistantOutputRoute.AUTO, AssistantOutputRoute.fromPref("auto"))
        assertEquals(AssistantOutputRoute.VOICE, AssistantOutputRoute.fromPref("voice"))
        assertEquals(AssistantOutputRoute.NAVIGATION, AssistantOutputRoute.fromPref("nav"))
        assertEquals(AssistantOutputRoute.NOTIFICATION, AssistantOutputRoute.fromPref("notifications"))
    }

    @Test fun `output route fails closed to AUTO on null unknown or near-miss`() {
        assertEquals(AssistantOutputRoute.AUTO, AssistantOutputRoute.fromPref(null))
        assertEquals(AssistantOutputRoute.AUTO, AssistantOutputRoute.fromPref("media"))
        assertEquals(AssistantOutputRoute.AUTO, AssistantOutputRoute.fromPref(""))
        // The singular form was never a persisted value; it must not map anywhere surprising.
        assertEquals(AssistantOutputRoute.AUTO, AssistantOutputRoute.fromPref("notification"))
    }

    // --- clampVolumePercent / gainFraction (U1.4) ---

    @Test fun `clamp keeps the interior untouched and pins both rails`() {
        assertEquals(0, VoiceAudioPrefs.clampVolumePercent(0))
        assertEquals(50, VoiceAudioPrefs.clampVolumePercent(50))
        assertEquals(100, VoiceAudioPrefs.clampVolumePercent(100))
        assertEquals(0, VoiceAudioPrefs.clampVolumePercent(-1))
        assertEquals(100, VoiceAudioPrefs.clampVolumePercent(101))
    }

    @Test fun `clamp survives int extremes without wrapping`() {
        assertEquals(0, VoiceAudioPrefs.clampVolumePercent(Int.MIN_VALUE))
        assertEquals(100, VoiceAudioPrefs.clampVolumePercent(Int.MAX_VALUE))
    }

    @Test fun `gain fraction maps percent to a 0f to 1f attenuation`() {
        assertEquals(0f, VoiceAudioPrefs.gainFraction(0))
        assertEquals(0.5f, VoiceAudioPrefs.gainFraction(50))
        assertEquals(1f, VoiceAudioPrefs.gainFraction(100))
        assertEquals(1f, VoiceAudioPrefs.gainFraction(200))
        assertEquals(0f, VoiceAudioPrefs.gainFraction(-20))
    }

    // --- volumeTarget (U1.2) ---

    @Test fun `volume target mutes to zero and ducks or degrades to the near-zero index`() {
        assertEquals(0, VoiceAudioPrefs.volumeTarget(MediaAction.MUTE))
        assertEquals(AudioCapture.DUCK_VOLUME_INDEX, VoiceAudioPrefs.volumeTarget(MediaAction.DUCK))
        assertEquals(AudioCapture.DUCK_VOLUME_INDEX, VoiceAudioPrefs.volumeTarget(MediaAction.PAUSE))
    }

    // --- outputRouteCandidates (U1.3) ---

    @Test fun `auto on modern units keeps the voice stream then the accessibility usage`() {
        assertEquals(
            listOf(
                RouteCandidate.Stream(SherpaTtsEngine.BYD_STREAM_BTTS),
                RouteCandidate.Usage(SherpaTtsEngine.TTS_USAGE),
            ),
            VoiceAudioPrefs.outputRouteCandidates(AssistantOutputRoute.AUTO, legacyHeadUnit = false),
        )
    }

    @Test fun `auto on android 10 head units keeps the navigation stream then guidance usage`() {
        assertEquals(
            listOf(
                RouteCandidate.Stream(SherpaTtsEngine.BYD_STREAM_NAVI),
                RouteCandidate.Usage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE),
            ),
            VoiceAudioPrefs.outputRouteCandidates(AssistantOutputRoute.AUTO, legacyHeadUnit = true),
        )
    }

    @Test fun `explicit voice on modern units dedups to the auto chain itself`() {
        // The preferred stream IS the AUTO primary, so distinct() must collapse the list
        // instead of probing the same rejected stream twice at track creation.
        assertEquals(
            listOf(
                RouteCandidate.Stream(SherpaTtsEngine.BYD_STREAM_BTTS),
                RouteCandidate.Usage(SherpaTtsEngine.TTS_USAGE),
            ),
            VoiceAudioPrefs.outputRouteCandidates(AssistantOutputRoute.VOICE, legacyHeadUnit = false),
        )
    }

    @Test fun `explicit voice on legacy units prepends ahead of the navigation chain`() {
        assertEquals(
            listOf(
                RouteCandidate.Stream(SherpaTtsEngine.BYD_STREAM_BTTS),
                RouteCandidate.Stream(SherpaTtsEngine.BYD_STREAM_NAVI),
                RouteCandidate.Usage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE),
            ),
            VoiceAudioPrefs.outputRouteCandidates(AssistantOutputRoute.VOICE, legacyHeadUnit = true),
        )
    }

    @Test fun `explicit navigation on legacy units dedups to the navigation chain itself`() {
        // The preferred stream IS the legacy AUTO primary, so distinct() must collapse the
        // list instead of probing the same rejected stream twice at track creation.
        assertEquals(
            listOf(
                RouteCandidate.Stream(SherpaTtsEngine.BYD_STREAM_NAVI),
                RouteCandidate.Usage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE),
            ),
            VoiceAudioPrefs.outputRouteCandidates(AssistantOutputRoute.NAVIGATION, legacyHeadUnit = true),
        )
    }

    @Test fun `explicit navigation on modern units tries navi first then the voice chain`() {
        assertEquals(
            listOf(
                RouteCandidate.Stream(SherpaTtsEngine.BYD_STREAM_NAVI),
                RouteCandidate.Stream(SherpaTtsEngine.BYD_STREAM_BTTS),
                RouteCandidate.Usage(SherpaTtsEngine.TTS_USAGE),
            ),
            VoiceAudioPrefs.outputRouteCandidates(AssistantOutputRoute.NAVIGATION, legacyHeadUnit = false),
        )
    }

    @Test fun `notification route uses usage 10 with the auto chain as fallback`() {
        val modern = VoiceAudioPrefs.outputRouteCandidates(AssistantOutputRoute.NOTIFICATION, legacyHeadUnit = false)
        assertEquals(
            listOf(
                RouteCandidate.Usage(10),
                RouteCandidate.Stream(SherpaTtsEngine.BYD_STREAM_BTTS),
                RouteCandidate.Usage(SherpaTtsEngine.TTS_USAGE),
            ),
            modern,
        )
        // 10 is USAGE_NOTIFICATION_EVENT; the literal stays so this resolver runs on the JVM.
        assertEquals(AudioAttributes.USAGE_NOTIFICATION_EVENT, (modern.first() as RouteCandidate.Usage).usage)
    }

    @Test fun `notification route on legacy units falls back to the navigation chain`() {
        assertEquals(
            listOf(
                RouteCandidate.Usage(10),
                RouteCandidate.Stream(SherpaTtsEngine.BYD_STREAM_NAVI),
                RouteCandidate.Usage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE),
            ),
            VoiceAudioPrefs.outputRouteCandidates(AssistantOutputRoute.NOTIFICATION, legacyHeadUnit = true),
        )
    }

    // --- earconStreamType (U1.4) ---

    @Test fun `earcon follows the assistant route onto its stream`() {
        assertEquals(17, VoiceAudioPrefs.earconStreamType(AssistantOutputRoute.AUTO, legacyHeadUnit = false))
        assertEquals(14, VoiceAudioPrefs.earconStreamType(AssistantOutputRoute.AUTO, legacyHeadUnit = true))
        assertEquals(17, VoiceAudioPrefs.earconStreamType(AssistantOutputRoute.VOICE, legacyHeadUnit = true))
        assertEquals(14, VoiceAudioPrefs.earconStreamType(AssistantOutputRoute.NAVIGATION, legacyHeadUnit = false))
        assertEquals(5, VoiceAudioPrefs.earconStreamType(AssistantOutputRoute.NOTIFICATION, legacyHeadUnit = false))
        assertEquals(AudioManager.STREAM_NOTIFICATION, VoiceAudioPrefs.earconStreamType(AssistantOutputRoute.NOTIFICATION, legacyHeadUnit = true))
    }

    @Test fun `earcon pins explicit voice and navigation streams on either unit generation`() {
        // The AUTO test above pins the legacy branch; explicit routes ignore the generation.
        assertEquals(17, VoiceAudioPrefs.earconStreamType(AssistantOutputRoute.VOICE, legacyHeadUnit = false))
        assertEquals(14, VoiceAudioPrefs.earconStreamType(AssistantOutputRoute.NAVIGATION, legacyHeadUnit = true))
    }

    // --- Pref accessors with wrong-type fail-soft (U1.5) ---

    /** A prefs store whose getters throw ClassCastException on a type mismatch, like the real one. */
    private fun throwingPrefs(): SharedPreferences = mockk<SharedPreferences>().also {
        every { it.getInt(any(), any()) } throws ClassCastException("wrong type")
        every { it.getString(any(), any()) } throws ClassCastException("wrong type")
    }

    @Test fun `volume percent clamps a corrupt persisted value and survives a wrong type`() {
        assertEquals(100, VoiceAudioPrefs.volumePercent(fakeSplitSharedPrefs(mutableMapOf())))
        assertEquals(35, VoiceAudioPrefs.volumePercent(fakeSplitSharedPrefs(mutableMapOf("assistant_volume" to 35))))
        assertEquals(100, VoiceAudioPrefs.volumePercent(fakeSplitSharedPrefs(mutableMapOf("assistant_volume" to 500))))
        assertEquals(0, VoiceAudioPrefs.volumePercent(fakeSplitSharedPrefs(mutableMapOf("assistant_volume" to -5))))
        assertEquals(100, VoiceAudioPrefs.volumePercent(throwingPrefs()))
    }

    @Test fun `output route reads the persisted value and survives a wrong type`() {
        assertEquals(
            AssistantOutputRoute.AUTO,
            VoiceAudioPrefs.outputRoute(fakeSplitSharedPrefs(mutableMapOf())),
        )
        assertEquals(
            AssistantOutputRoute.NOTIFICATION,
            VoiceAudioPrefs.outputRoute(fakeSplitSharedPrefs(mutableMapOf("assistant_output_route" to "notifications"))),
        )
        assertEquals(AssistantOutputRoute.AUTO, VoiceAudioPrefs.outputRoute(throwingPrefs()))
    }

    @Test fun `media actions read their own keys and survive a wrong type`() {
        val prefs = fakeSplitSharedPrefs(mutableMapOf("media_on_listen" to "mute", "media_on_speak" to "pause"))
        assertEquals(MediaAction.MUTE, VoiceAudioPrefs.mediaOnListen(prefs))
        assertEquals(MediaAction.PAUSE, VoiceAudioPrefs.mediaOnSpeak(prefs))
        // Each accessor reads only its own key: a speak value never leaks into the listen read.
        val crossed = fakeSplitSharedPrefs(mutableMapOf("media_on_speak" to "mute"))
        assertEquals(MediaAction.DUCK, VoiceAudioPrefs.mediaOnListen(crossed))
        assertEquals(MediaAction.DUCK, VoiceAudioPrefs.mediaOnListen(throwingPrefs()))
        assertEquals(MediaAction.DUCK, VoiceAudioPrefs.mediaOnSpeak(throwingPrefs()))
    }

    // --- speechOutputStreamType (A8) ---

    @Test fun `speech output stream resolves the notification primary to the notification stream`() {
        // Primary-first resolution: the appended AUTO fallback (BYD stream 14/17) must not
        // poison an explicit stock-usage route into STREAM_MUSIC.
        assertEquals(5, VoiceAudioPrefs.speechOutputStreamType(AssistantOutputRoute.NOTIFICATION, legacyHeadUnit = true))
        assertEquals(
            AudioManager.STREAM_NOTIFICATION,
            VoiceAudioPrefs.speechOutputStreamType(AssistantOutputRoute.NOTIFICATION, legacyHeadUnit = false),
        )
    }

    @Test fun `speech output stream conservatively resolves unmapped byd primaries to music`() {
        // On this plain JVM the AudioAttributes device lookup cannot run, so the BYD custom
        // primaries (14/17) are unmapped and must conservatively report STREAM_MUSIC: the
        // speak-phase guard stays active whenever the framework cannot prove a separate stream.
        for (route in listOf(AssistantOutputRoute.AUTO, AssistantOutputRoute.VOICE, AssistantOutputRoute.NAVIGATION)) {
            for (legacy in listOf(true, false)) {
                assertEquals(
                    "route $route legacy $legacy",
                    AudioManager.STREAM_MUSIC,
                    VoiceAudioPrefs.speechOutputStreamType(route, legacyHeadUnit = legacy),
                )
            }
        }
    }

    @Test fun `byd streams keep their place though they read as media, and the saved method goes first`() {
        for (route in AssistantOutputRoute.entries) {
            for (legacy in listOf(true, false)) {
                assertEquals(
                    "route $route legacy $legacy",
                    VoiceAudioPrefs.outputRouteCandidates(route, legacy),
                    VoiceAudioPrefs.trackCandidates(route, legacy),
                )
            }
        }

        val saved = AssistantOutputMethod.CALL_USAGE
        val plain = VoiceAudioPrefs.trackCandidates(AssistantOutputRoute.VOICE, false)
        assertEquals(
            listOf(saved.candidate) + plain,
            VoiceAudioPrefs.trackCandidates(AssistantOutputRoute.VOICE, false, saved),
        )
    }

    @Test fun `only a communication method is set aside during a call`() {
        fun usable(value: String, isCall: Boolean) = VoiceAudioPrefs.usableMethod(
            fakeSplitSharedPrefs(
                mutableMapOf("assistant_output_route" to "voice", "assistant_output_method_voice" to value),
            ),
            isCall,
        )

        assertNull(usable("communication_speaker", isCall = true))
        assertEquals(AssistantOutputMethod.CALL_USAGE_SPEAKER, usable("communication_speaker", isCall = false))
        assertEquals(AssistantOutputMethod.STREAM_17, usable("stream_17", isCall = true))
    }

    @Test fun `a saved method counts only for its own channel and only when known`() {
        val key = "assistant_output_method_voice"
        fun saved(value: Any?) = VoiceAudioPrefs.savedMethod(
            fakeSplitSharedPrefs(mutableMapOf(key to value)),
            AssistantOutputRoute.VOICE,
        )

        assertEquals(AssistantOutputMethod.STREAM_17, saved("stream_17"))
        assertNull(saved("stream_99"))
        assertNull("a navigation method under the voice key", saved("stream_14"))
        assertNull(VoiceAudioPrefs.savedMethod(throwingPrefs(), AssistantOutputRoute.VOICE))
    }
    @Test fun `accessibility usage falls back to stream ten and stream eleven is not a known legacy stream`() {
        // The pure fallback has no public route with an accessibility primary, so pin its
        // constants directly: USAGE_ASSISTANCE_ACCESSIBILITY (11) maps to STREAM_ACCESSIBILITY
        // (10), and legacy candidate 11 is NOT treated as a stock stream id.
        assertEquals(10, invokePureResolver("usageStreamType", AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY))
        assertEquals(10, invokePureResolver("legacyStreamForCandidate", 10))
        assertEquals(AudioManager.STREAM_MUSIC, invokePureResolver("legacyStreamForCandidate", 11))
    }

    private fun invokePureResolver(name: String, arg: Int): Int {
        val method = VoiceAudioPrefs::class.java.getDeclaredMethod(name, Int::class.javaPrimitiveType).apply {
            isAccessible = true
        }
        return method.invoke(VoiceAudioPrefs, arg) as Int
    }

    @Test fun `isMediaActionKey matches exactly the two media keys`() {
        assertTrue(VoiceAudioPrefs.isMediaActionKey(VoiceAudioPrefs.KEY_MEDIA_ON_LISTEN))
        assertTrue(VoiceAudioPrefs.isMediaActionKey(VoiceAudioPrefs.KEY_MEDIA_ON_SPEAK))
        assertFalse(VoiceAudioPrefs.isMediaActionKey(VoiceAudioPrefs.KEY_ASSISTANT_VOLUME))
        assertFalse(VoiceAudioPrefs.isMediaActionKey(VoiceAudioPrefs.KEY_ASSISTANT_OUTPUT_ROUTE))
        assertFalse(VoiceAudioPrefs.isMediaActionKey(null))
    }
}
