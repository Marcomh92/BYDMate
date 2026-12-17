package com.bydmate.app.ui.overlay

import android.content.ContentResolver
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Loads a contact photo from its `ContactsContract` [uri] off the main thread and downsamples it
 * for the Contact card; null until loaded and whenever the photo cannot be opened or decoded.
 *
 * Uses the platform `ContentResolver`/`BitmapFactory` only (no image library). A missing photo,
 * revoked contact permission or stripped contact row simply yields null so the card hides the
 * photo instead of showing a placeholder or failing.
 */
@Composable
internal fun rememberContactPhoto(uri: String?): ImageBitmap? {
    val resolver = LocalContext.current.contentResolver
    val photo = remember(uri) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(uri, resolver) {
        photo.value = if (uri.isNullOrBlank()) {
            null
        } else {
            withContext(Dispatchers.IO) { decodeContactPhoto(resolver, uri) }
        }
    }
    return photo.value
}

/**
 * Decodes [uri] to a bitmap downsampled by [sampleSize] so its larger side stays below
 * `2 * [MAX_PHOTO_PX]`; returns null when the stream cannot be opened (missing permission/stale
 * row) or the bounds are invalid.
 */
@Suppress("TooGenericExceptionCaught", "SwallowedException") // content-resolver boundary: failures hide the photo, never crash the card
private fun decodeContactPhoto(resolver: ContentResolver, uri: String): ImageBitmap? {
    return try {
        val parsed = Uri.parse(uri)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(parsed)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, MAX_PHOTO_PX)
        }
        val bitmap = resolver.openInputStream(parsed)?.use { BitmapFactory.decodeStream(it, null, options) }
        bitmap?.asImageBitmap()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }
}

/**
 * Power-of-two downsample factor (`inSampleSize`) without upscaling: each decoded side stays
 * below `2 * maxPx`, and a source side of at least [maxPx] lands in `[maxPx, 2 * maxPx)`.
 */
private fun sampleSize(width: Int, height: Int, maxPx: Int): Int {
    var sample = 1
    while (width / (sample * 2) >= maxPx || height / (sample * 2) >= maxPx) sample *= 2
    return sample
}

private const val MAX_PHOTO_PX = 256
