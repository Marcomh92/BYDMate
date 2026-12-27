package com.bydmate.app.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Daemon body of TX_SET_AUTO_VOICE (#353): the reflection call and its three outcomes. */
class AutoVoiceStateTest {

    class RecordingAudio {
        val calls = mutableListOf<Triple<Boolean, Boolean, String>>()
        fun setAutoVoiceActiveState(a: Boolean, b: Boolean, pkg: String) {
            calls += Triple(a, b, pkg)
        }
    }

    @Suppress("UnusedParameter")
    class ThrowingAudio {
        fun setAutoVoiceActiveState(a: Boolean, b: Boolean, pkg: String) {
            error("denied")
        }
    }

    @Suppress("UnusedParameter")
    class OldAudio {
        fun setSomethingElse(a: Boolean) = Unit
    }

    @Suppress("UnusedParameter")
    class OneFlagAudio {
        val calls = mutableListOf<List<Any>>()
        fun setAutoVoiceActiveState(a: Boolean, pkg: String) {
            calls += listOf(a, pkg)
        }
    }

    @Suppress("UnusedParameter")
    class UnknownParameterAudio {
        var calls = 0
        fun setAutoVoiceActiveState(a: Boolean, zone: Int) {
            calls++
        }

        fun requestVoiceDuck(on: Boolean) = Unit
    }

    @Test fun `another parameter list is filled with the flag and the stock package`() {
        val audio = OneFlagAudio()

        val result = setAutoVoiceActive(true, { null }, { audio })

        assertEquals(HelperBinderProtocol.AUTO_VOICE_APPLIED, result.outcome)
        assertEquals(listOf(listOf<Any>(true, "com.byd.autovoice")), audio.calls)
    }

    @Test fun `an unknown parameter type is not called and the related signatures are reported`() {
        val audio = UnknownParameterAudio()

        val result = setAutoVoiceActive(true, { null }, { audio })

        assertEquals(HelperBinderProtocol.AUTO_VOICE_UNSUPPORTED, result.outcome)
        assertEquals(0, audio.calls)
        assertTrue(result.detail, result.detail.contains("setAutoVoiceActiveState(boolean,int)"))
        assertTrue(result.detail, result.detail.contains("requestVoiceDuck(boolean)"))
    }

    @Test fun `a throwing method reports the related signatures too`() {
        val result = setAutoVoiceActive(true, { null }, { ThrowingAudio() })

        assertTrue(result.detail, result.detail.contains("setAutoVoiceActiveState(boolean,boolean,String)"))
    }

    @Test fun `the dumpsys stream section drops the focus stack of other apps`() {
        val dump = "Audio Focus stack\n  pack: com.other.app\nStream volumes\n- STREAM_MUSIC\nRinger mode: \n  x"

        assertEquals("Stream volumes\n- STREAM_MUSIC", streamSection(dump))
        assertEquals("", streamSection("Audio Focus stack\n  pack: com.other.app"))
    }

    @Test fun `method present - applied with both flags and the stock package`() {
        val audio = RecordingAudio()
        val on = setAutoVoiceActive(true, { null }, { audio })
        val off = setAutoVoiceActive(false, { null }, { audio })

        assertEquals(HelperBinderProtocol.AUTO_VOICE_APPLIED, on.outcome)
        assertEquals(HelperBinderProtocol.AUTO_VOICE_APPLIED, off.outcome)
        assertEquals(
            listOf(Triple(true, true, "com.byd.autovoice"), Triple(false, false, "com.byd.autovoice")),
            audio.calls,
        )
    }

    @Test fun `method absent - unsupported`() {
        val r = setAutoVoiceActive(true, { null }, { OldAudio() })
        assertEquals(HelperBinderProtocol.AUTO_VOICE_UNSUPPORTED, r.outcome)
    }

    @Test fun `method throwing - failed with the real cause in the detail`() {
        val r = setAutoVoiceActive(true, { null }, { ThrowingAudio() })
        assertEquals(HelperBinderProtocol.AUTO_VOICE_FAILED, r.outcome)
        assertTrue(r.detail, r.detail.contains("IllegalStateException: denied"))
    }

    @Test fun `audio service lookup throwing - failed`() {
        val r = setAutoVoiceActive(true, { null }, { error("audio service null") })
        assertEquals(HelperBinderProtocol.AUTO_VOICE_FAILED, r.outcome)
        assertTrue(r.detail, r.detail.contains("audio service null"))
    }

    @Test fun `amp type changes the detail only, never the outcome`() {
        val results = listOf<() -> String?>({ null }, { "3" }, { error("no prop") }).map { amp ->
            val audio = RecordingAudio()
            setAutoVoiceActive(true, amp, { audio }).also { assertEquals(1, audio.calls.size) }
        }
        results.forEach { assertEquals(HelperBinderProtocol.AUTO_VOICE_APPLIED, it.outcome) }
        assertTrue(results[0].detail, results[0].detail.contains("amp=none"))
        assertTrue(results[1].detail, results[1].detail.contains("amp=3"))
        assertTrue(results[2].detail, results[2].detail.contains("amp=none"))
    }
}
