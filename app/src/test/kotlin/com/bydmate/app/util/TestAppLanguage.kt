package com.bydmate.app.util

import android.content.Context
import com.bydmate.app.data.local.LocalePreferences

/**
 * Runs [block] with the app language temporarily set to [code], restoring the previously
 * stored language afterwards — clearing the key when none was stored — so one locale
 * test can never leak into another.
 */
internal suspend fun <T> withAppLanguage(
    context: Context,
    code: String,
    block: suspend () -> T,
): T {
    val locale = LocalePreferences(context)
    val previous = locale.getLanguage()
    locale.setLanguage(code)
    try {
        return block()
    } finally {
        if (previous != null) {
            locale.setLanguage(previous)
        } else {
            context.getSharedPreferences(LocalePreferences.FILE, Context.MODE_PRIVATE)
                .edit().remove(LocalePreferences.KEY_LANG).commit()
        }
    }
}
