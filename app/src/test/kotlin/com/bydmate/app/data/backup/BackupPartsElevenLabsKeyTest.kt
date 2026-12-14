package com.bydmate.app.data.backup

import com.bydmate.app.data.repository.SettingsRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupPartsElevenLabsKeyTest {

    // The settings part is "every key not listed elsewhere": a secret missing from the keys
    // list would silently travel with the ordinary settings a user may share.
    @Test fun `the ElevenLabs API key travels only with the keys part`() {
        val key = SettingsRepository.KEY_ELEVENLABS_API_KEY
        assertTrue(key in BackupParts.KEYS_SETTINGS_KEYS)
        assertFalse(key in BackupParts.RUNTIME_SETTINGS_KEYS)
        assertFalse(key in BackupParts.TABLES_SETTINGS_KEYS)
    }

    @Test fun `every settings key filter binds one placeholder per argument`() {
        for (part in BackupPart.entries) {
            val (condition, args) = BackupParts.settingsKeyFilter(part)
            assertEquals("$part: placeholders must match args", args.size, condition.count { it == '?' })
        }
    }
}
