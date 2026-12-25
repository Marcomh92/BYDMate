package com.bydmate.app.ui.automation

import android.content.Context
import android.content.SharedPreferences
import com.bydmate.app.phonelink.LinkOpKeys
import java.security.MessageDigest

/**
 * Persists the `calendar.create` idempotency key of a replaced reminder series together with a
 * fingerprint of the content it belongs to (REM-19).
 *
 * A key is reused only for the same replacement content, so a key that answered `outcome_unknown`
 * is never replayed for an edited title or time. The key lives in preferences rather than screen
 * memory, so a retry after the tab was closed or the process restarted keeps the same key. Only a
 * SHA-256 fingerprint is stored; the reminder text never reaches the preferences.
 */
internal class ReminderReplaceKeys(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** The stored key for [rowId] when it belongs to [content], else a fresh key stored with it. */
    fun keyFor(rowId: Long, content: String): String {
        val fingerprint = fingerprint(content)
        val storedKey = prefs.getString(keyName(rowId), null)
        if (storedKey != null && prefs.getString(fingerprintName(rowId), null) == fingerprint) return storedKey
        val key = LinkOpKeys.newOpKey()
        prefs.edit().putString(keyName(rowId), key).putString(fingerprintName(rowId), fingerprint).apply()
        return key
    }

    /** Forgets the stored key of [rowId] after the replacement finished or definitively failed. */
    fun clear(rowId: Long) {
        prefs.edit().remove(keyName(rowId)).remove(fingerprintName(rowId)).apply()
    }

    private fun fingerprint(content: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(content.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    private companion object {
        const val PREFS_NAME = "reminder_replace_keys"
        fun keyName(rowId: Long) = "$rowId.key"
        fun fingerprintName(rowId: Long) = "$rowId.fingerprint"
    }
}
