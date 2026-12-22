package com.bydmate.app.assistant.cards

import com.bydmate.app.assistant.tools.ToolContext
import java.net.URI
import java.net.URISyntaxException
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One image registered in [ImageRefStore] under its opaque [ref] (`i1`, `i2`, ...).
 *
 * [url] is the raw image address the UI fetches; it stays inside the app and never reaches the
 * model. [sourceHost] is the result page host shown as the item source, [title] the result
 * title and [fetchedAtMs] the wall-clock registration time.
 */
data class ImageRefEntry(
    val ref: String,
    val url: String,
    val sourceHost: String,
    val title: String,
    val fetchedAtMs: Long,
)

/**
 * App-scoped in-memory registry of images the assistant may attach to a card.
 *
 * An image search registers every found image URL here and returns only the opaque ref
 * (`i1`, `i2`, ...), so raw image URLs never reach the model. Card tools pass the ref on
 * [InfoCard.imageRef] or [EntityCard.imageRef]; [CardValidator] rejects an unknown or
 * URL-shaped ref, and the UI resolves an accepted ref with [resolve] to fetch the address
 * itself.
 *
 * Entries live for the process only: nothing is persisted and a new process starts empty. Entries
 * keep insertion order and the store holds at most [MAX_ENTRIES] entries; registering when full
 * evicts the oldest registered entry first. Refs are never reused within a process, so an evicted
 * ref never resolves to a later image. Only absolute `http` or `https` URLs with a host are
 * accepted; [register] returns null for anything else and stores nothing. All functions are
 * thread-safe.
 */
@Singleton
class ImageRefStore @Inject constructor() {
    private val entries = LinkedHashMap<String, ImageRefEntry>()
    private var nextNumber = 1

    /**
     * Registers [url] under the next opaque ref and returns the ref, or returns null when [url]
     * is not an absolute `http`/`https` URL with a host (nothing is stored then).
     *
     * [sourceHost] is the result page host; when blank, the host of [url] without a leading
     * `www.` is used. [title] is the result title and [fetchedAtMs] the registration time.
     */
    @Synchronized
    fun register(
        url: String,
        sourceHost: String = "",
        title: String = "",
        fetchedAtMs: Long = System.currentTimeMillis(),
    ): String? {
        val normalized = normalizeHttpUrl(url) ?: return null
        val host = sourceHost.trim().lowercase(Locale.ROOT).removePrefix("www.")
            .ifEmpty { hostOf(normalized) }
        if (entries.size >= MAX_ENTRIES) {
            entries.keys.firstOrNull()?.let { entries.remove(it) }
        }
        val ref = "i${nextNumber++}"
        entries[ref] = ImageRefEntry(
            ref = ref,
            url = normalized,
            sourceHost = host,
            title = title.trim(),
            fetchedAtMs = fetchedAtMs,
        )
        return ref
    }

    /** The entry registered under [ref], or null when [ref] is unknown or was evicted. */
    @Synchronized
    fun resolve(ref: String): ImageRefEntry? = entries[ref.trim()]

    /**
     * Drops every registered entry. The ref counter keeps advancing, so an old ref stays
     * unknown after a clear instead of resolving to a later image.
     */
    @Synchronized
    fun clear() {
        entries.clear()
    }

    private fun normalizeHttpUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val uri = try {
            URI(trimmed)
        } catch (ignored: URISyntaxException) {
            return null
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") return null
        if (uri.host.isNullOrBlank()) return null
        return trimmed
    }

    private fun hostOf(url: String): String = try {
        URI(url).host.orEmpty().lowercase(Locale.ROOT).removePrefix("www.")
    } catch (ignored: URISyntaxException) {
        ""
    }

    companion object {
        /** Maximum entries held at once; registering another evicts the oldest entry. */
        const val MAX_ENTRIES: Int = 32
    }
}

/**
 * Attachment key of the app-scoped [ImageRefStore] on a turn's [ToolContext]. Per-turn card
 * attachments live in `CardAttachments`; this key sits beside the store until `CardStager.kt`
 * is editable again and can fold the two together.
 */
const val IMAGE_REFS_ATTACHMENT: String = "image_refs"

/** The app-scoped [ImageRefStore] attached to this turn's context, or null when none is attached. */
fun ToolContext.imageRefStore(): ImageRefStore? =
    attachment(IMAGE_REFS_ATTACHMENT, ImageRefStore::class.java)
