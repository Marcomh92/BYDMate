package com.bydmate.app.bench

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import com.bydmate.app.ui.debug.HeadUnitSpikeWakeWatch

/**
 * Debug-only startup hook (W-25) that resumes the head-unit spike wake watch when it was armed
 * from the spike screen, so the first sample after a wake or quickboot is recorded without the
 * screen being opened.
 *
 * Declared only in `app/src/debug/AndroidManifest.xml`, so a release APK never contains it. The
 * provider serves no data; its only purpose is running [onCreate] at process start.
 */
class SpikeWakeInstaller : ContentProvider() {
    override fun onCreate(): Boolean {
        runCatching {
            context?.applicationContext?.let { HeadUnitSpikeWakeWatch.resumeIfArmed(it) }
        }
        return true
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}
