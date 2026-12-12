package com.bydmate.app.split

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/** An installed launcher app shown in the split pickers. */
data class LauncherAppEntry(val pkg: String, val label: String, val icon: Bitmap)

/** Launcher icon raster size for the picker grids (on-car-adjust). */
private const val ICON_SIZE_PX = 64

/**
 * Single source of installed launcher apps for the split UI: the pill picker and the Settings
 * app-switcher list both read from here, so the PackageManager query and icon rasterisation are
 * implemented once.
 *
 * BYDMate itself is excluded (it cannot fill a pane), one entry is kept per package, and the
 * result is sorted by label so an unordered selection still reads alphabetically.
 */
@Singleton
class SplitAppCatalog @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    /** Loads every launcher app, on the IO dispatcher. */
    suspend fun loadLauncherApps(): List<LauncherAppEntry> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("QueryPermissionsNeeded")
        val resolved = pm.queryIntentActivities(intent, 0)
        resolved
            .distinctBy { it.activityInfo.packageName }
            .filter { it.activityInfo.packageName != context.packageName }
            .map { res ->
                val pkg = res.activityInfo.packageName
                val label = res.loadLabel(pm).toString()
                val icon = try { res.loadIcon(pm) } catch (_: Exception) { pm.defaultActivityIcon }
                LauncherAppEntry(pkg, label, drawableToBitmap(icon, ICON_SIZE_PX, ICON_SIZE_PX))
            }
            .sortedBy { it.label.lowercase() }
    }
}

/** Renders a [Drawable] to a [Bitmap] scaled to [w]×[h] pixels. */
internal fun drawableToBitmap(drawable: Drawable, w: Int, h: Int): Bitmap {
    val bitmap = Bitmap.createBitmap(w.coerceAtLeast(1), h.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    drawable.setBounds(0, 0, canvas.width, canvas.height)
    drawable.draw(canvas)
    return bitmap
}
