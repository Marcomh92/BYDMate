package com.bydmate.app.assistant.fakes

import android.content.SharedPreferences

/**
 * In-memory [SharedPreferences] for assistant v2 tests.
 *
 * Writes buffer in the editor and flush on `apply()`/`commit()`, mirroring the platform
 * contract `AssistantSettings` relies on. `getAll()` returns a copy holding the stored
 * values with their original types, because the settings readers type-check from it.
 */
class FakeSharedPreferences(
    private val backing: MutableMap<String, Any?> = mutableMapOf(),
) : SharedPreferences {

    /** Snapshot of the raw backing values, for direct test assertions. */
    val values: Map<String, Any?> get() = backing.toMap()

    /** Seeds [key] with [value] directly, bypassing the editor. */
    fun seed(key: String, value: Any?): FakeSharedPreferences = apply { backing[key] = value }

    override fun getAll(): MutableMap<String, *> = HashMap(backing)

    override fun getString(key: String, defValue: String?): String? =
        backing[key] as? String ?: defValue

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
        (backing[key] as? Set<String>)?.toMutableSet() ?: defValues

    override fun getInt(key: String, defValue: Int): Int = backing[key] as? Int ?: defValue

    override fun getLong(key: String, defValue: Long): Long = backing[key] as? Long ?: defValue

    override fun getFloat(key: String, defValue: Float): Float = backing[key] as? Float ?: defValue

    override fun getBoolean(key: String, defValue: Boolean): Boolean =
        backing[key] as? Boolean ?: defValue

    override fun contains(key: String): Boolean = backing.containsKey(key)

    override fun edit(): SharedPreferences.Editor = FakeEditor()

    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) = Unit

    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) = Unit

    private inner class FakeEditor : SharedPreferences.Editor {
        private val pending = LinkedHashMap<String, Any?>()
        private val removals = LinkedHashSet<String>()
        private var cleared = false

        override fun putString(key: String, value: String?): SharedPreferences.Editor = stage(key, value)

        override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor =
            stage(key, values?.toSet())

        override fun putInt(key: String, value: Int): SharedPreferences.Editor = stage(key, value)

        override fun putLong(key: String, value: Long): SharedPreferences.Editor = stage(key, value)

        override fun putFloat(key: String, value: Float): SharedPreferences.Editor = stage(key, value)

        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = stage(key, value)

        override fun remove(key: String): SharedPreferences.Editor = apply {
            pending.remove(key)
            removals += key
        }

        override fun clear(): SharedPreferences.Editor = apply { cleared = true }

        override fun commit(): Boolean {
            flush()
            return true
        }

        override fun apply() = flush()

        private fun stage(key: String, value: Any?): SharedPreferences.Editor = apply {
            removals.remove(key)
            pending[key] = value
        }

        private fun flush() {
            if (cleared) {
                backing.clear()
                cleared = false
            }
            backing.keys.removeAll(removals)
            backing.putAll(pending)
        }
    }
}
