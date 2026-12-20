package com.bydmate.app.data.backup

import com.bydmate.app.data.repository.SettingsRepository
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupPartsOpenCodeGoKeyTest {

    // Like the Google key, the OpenCode Go key must travel only with the keys part: the
    // settings part is shared as ordinary settings and must never carry the secret.
    @Test fun `the OpenCode Go API key travels only with the keys part`() {
        val key = SettingsRepository.KEY_OPENCODE_GO_API_KEY
        assertTrue(key in BackupParts.KEYS_SETTINGS_KEYS)
        assertTrue(key in BackupParts.settingsKeyFilter(BackupPart.KEYS).second)
        assertTrue(key in BackupParts.settingsKeyFilter(BackupPart.SETTINGS).second)
    }

    @Test fun `the OpenCode Go model is not a secret and stays with ordinary settings`() {
        val model = SettingsRepository.KEY_OPENCODE_GO_MODEL
        assertTrue(model !in BackupParts.KEYS_SETTINGS_KEYS)
    }
}
