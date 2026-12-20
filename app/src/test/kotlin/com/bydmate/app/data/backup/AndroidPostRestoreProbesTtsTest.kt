package com.bydmate.app.data.backup

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.dao.FakeSettingsDao
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.voice.online.OnlineProviderCatalog
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The post-restore TTS probes classify sources through the provider catalog
 * (`OnlineProviderCatalog.ALL`): every catalogued online source restores as
 * online, while `offline`, unknown ids and an absent pref restore as offline.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class AndroidPostRestoreProbesTtsTest {

    private fun probes(): AndroidPostRestoreProbes {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        return AndroidPostRestoreProbes(
            ctx,
            SettingsRepository(FakeSettingsDao(), mockk(relaxed = true)),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
        )
    }

    private fun ttsOffline(ttsSource: String): Boolean {
        var offline = false
        runTest {
            val ctx: Context = ApplicationProvider.getApplicationContext()
            ctx.getSharedPreferences("voice", Context.MODE_PRIVATE).edit()
                .putString("tts_source", ttsSource)
                .commit()
            offline = probes().toggles().ttsOffline
        }
        return offline
    }

    @Test fun `every catalogued online source restores as online`() {
        // Anti-vacuity guard: the loop below derives from the catalog, so a provider
        // silently dropped from the catalog must fail here instead of passing quietly.
        assertEquals(
            listOf("gemini", "chirp", "seed", "minimax", "elevenlabs"),
            OnlineProviderCatalog.ALL.map { it.id },
        )
        OnlineProviderCatalog.ALL.map { it.id }.forEach { source ->
            assertFalse(source, ttsOffline(source))
        }
    }

    @Test fun `offline and unknown sources restore as offline`() {
        assertTrue(ttsOffline("offline"))
        assertTrue(ttsOffline("mystery-cloud"))
    }

    @Test fun `an absent tts source restores as offline`() {
        var offline = false
        runTest {
            val ctx: Context = ApplicationProvider.getApplicationContext()
            ctx.getSharedPreferences("voice", Context.MODE_PRIVATE).edit()
                .remove("tts_source")
                .commit()
            offline = probes().toggles().ttsOffline
        }
        assertTrue(offline)
    }
}
