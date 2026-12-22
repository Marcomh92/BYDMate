package com.bydmate.app.ui.setup

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.R
import com.bydmate.app.di.failureReasonRes
import com.bydmate.app.voice.TtsGender
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.online.OnlineTtsFailureKind
import com.bydmate.app.voice.online.OnlineVoiceCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The online tile expansion contract that needs no composition: when a tile advertises its model
 * and voice choice, the Gemini tile label strings that [geminiTileDescription] picks from, and the
 * toast sentence per online failure kind.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en")
class OnlineSourceExpansionTest {

    private fun hint(source: String, pickerShown: Boolean = true, selected: Boolean = false) =
        onlineChoiceHint(source, TtsGender.MALE, VoiceLanguage.EN, pickerShown, selected)

    @Test
    fun `an unselected Gemini tile offers the model and voice affordance`() {
        assertNotNull(hint(OnlineVoiceCatalog.GEMINI))
    }

    @Test
    fun `the selected tile shows its expansion instead of the affordance`() {
        assertNull(hint(OnlineVoiceCatalog.GEMINI, selected = true))
    }

    @Test
    fun `a chooser without a picker shows no affordance`() {
        assertNull(hint(OnlineVoiceCatalog.GEMINI, pickerShown = false))
    }

    @Test
    fun `a source with nothing to choose shows no affordance`() {
        assertNull(hint("not-a-source"))
    }

    // geminiTileDescription is a stringResource wrapper over these three resources: the
    // choice among them is covered on device; here the texts the owner reads are pinned.
    @Test
    fun `Gemini tile descriptions name the key that carries the request`() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val google = ctx.getString(R.string.setup_voice_gemini_meta_google)
        val openRouter = ctx.getString(R.string.setup_voice_gemini_meta)
        val either = ctx.getString(R.string.setup_voice_gemini_meta_either)
        assertTrue(google, google.contains("Google") && !google.contains("OpenRouter"))
        assertTrue(openRouter, openRouter.contains("OpenRouter") && !openRouter.contains("Google"))
        assertTrue(either, either.contains("Google") && either.contains("OpenRouter"))
    }

    @Test
    fun `every online failure kind has its own toast sentence`() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val res = OnlineTtsFailureKind.entries.map { failureReasonRes(it) }
        assertEquals("distinct resource per kind", res.size, res.toSet().size)
        val texts = res.map { ctx.getString(it) }
        assertTrue(texts.all { it.isNotBlank() })
        assertEquals("distinct sentence per kind", texts.size, texts.toSet().size)
        assertEquals(R.string.tts_online_failed_other, failureReasonRes(OnlineTtsFailureKind.OTHER))
    }

    @Test
    fun `the partial outcome sentence exists and is distinct from the reason sentences`() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val partial = ctx.getString(R.string.tts_online_failed_partial)
        assertTrue(partial, partial.isNotBlank())
        assertTrue(partial, partial.contains("mid-answer"))
        val reasons = OnlineTtsFailureKind.entries.map { ctx.getString(failureReasonRes(it)) }
        assertFalse(partial in reasons)
        // The sibling outcome sentences the partial outcome sits beside stay wired too.
        assertTrue(ctx.getString(R.string.tts_online_failed_spoken_local).isNotBlank())
        assertTrue(ctx.getString(R.string.tts_online_failed_silent).isNotBlank())
    }
}
