package com.bydmate.app.assistant.services

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Review follow-up gate truth table for [contactsPrewarmAllowed], the predicate both
 * [ContactsPrewarmer] triggers consult before touching a phonebook source: READ_CONTACTS
 * must be granted, the voice master switch must be on, and the assistant must not be
 * disabled for the selected voice language (`agentEnabled() || !voiceLanguage().offline`,
 * mirroring the engine-off check). The permission is stubbed on a mock context (both check
 * verbs, as ContextCompat may bottom out on either — the CompositeContactsProviderTest
 * pattern); the voice switch and language come from real [AssistantSettings] over fake
 * prefs, while the agent flag rides the production wiring — a mocked [SettingsRepository]
 * whose `isAgentEnabled()` answers, exactly the source Hilt provides in production
 * (`agent_enabled` is a Room-backed repository key, never a voice-prefs entry).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ContactsPrewarmGateTest {

    private val context = mockk<Context>()
    private var permissionAnswer = PackageManager.PERMISSION_GRANTED

    @Before fun setup() {
        permissionAnswer = PackageManager.PERMISSION_GRANTED
        every { context.checkSelfPermission(Manifest.permission.READ_CONTACTS) } answers { permissionAnswer }
        every { context.checkPermission(Manifest.permission.READ_CONTACTS, any(), any()) } answers { permissionAnswer }
    }

    private fun settings(
        voiceEnabled: Boolean,
        agentEnabled: Boolean,
        language: VoiceLanguage = VoiceLanguage.RU,
    ): AssistantSettings {
        val repository = mockk<SettingsRepository>()
        coEvery { repository.isAgentEnabled() } returns agentEnabled
        return AssistantSettings(
            FakeSharedPreferences()
                .seed(SettingsRepository.KEY_VOICE_ENABLED, voiceEnabled)
                .seed(VoiceLanguage.PREF_KEY, language.code),
            repository,
        )
    }

    @Test fun `granted permission with voice and agent on allows the prewarm`() = runTest {
        assertTrue(contactsPrewarmAllowed(context, settings(voiceEnabled = true, agentEnabled = true)))
    }

    @Test fun `denied contacts permission blocks the prewarm even with the assistant on`() = runTest {
        permissionAnswer = PackageManager.PERMISSION_DENIED

        assertFalse(contactsPrewarmAllowed(context, settings(voiceEnabled = true, agentEnabled = true)))
    }

    @Test fun `voice switch off blocks the prewarm even with the agent on`() = runTest {
        assertFalse(contactsPrewarmAllowed(context, settings(voiceEnabled = false, agentEnabled = true)))
    }

    @Test fun `agent off blocks the prewarm for an offline voice language`() = runTest {
        // RU is an offline language: agent off disables the engine outright.
        assertFalse(contactsPrewarmAllowed(context, settings(voiceEnabled = true, agentEnabled = false)))
    }

    @Test fun `agent off still allows the prewarm for a non-offline voice language`() = runTest {
        // PL has no offline pack, so the engine-off check does not disable the assistant
        // for it even with the agent switch off.
        assertTrue(
            contactsPrewarmAllowed(
                context,
                settings(voiceEnabled = true, agentEnabled = false, language = VoiceLanguage.PL),
            ),
        )
    }
}
