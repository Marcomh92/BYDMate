package com.bydmate.app.ui.assistant

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BrokenImage
import androidx.compose.material.icons.outlined.Image as ImageIcon
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import com.bydmate.app.R
import com.bydmate.app.assistant.cards.CardSpec
import com.bydmate.app.assistant.cards.EntityCard
import com.bydmate.app.assistant.cards.ImageRefEntry
import com.bydmate.app.assistant.cards.ImageRefStore
import com.bydmate.app.assistant.cards.InfoCard
import com.bydmate.app.assistant.cards.MessageCard
import com.bydmate.app.assistant.cards.MessageImage
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.CardTextSize
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.util.appLocalizedContext
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * State of the optional fixed card image slot, hoisted by [CardWindow] and rendered by
 * [CardImageSlot]. A card without an `imageRef`, or one whose show-time budget kept no slot
 * tier, shows no slot and carries no state.
 */
internal sealed interface CardImageState {
    /** No image is available yet; the slot shows the static placeholder icon. */
    data object Loading : CardImageState

    /**
     * The decoded image filling the slot. [description] is the sanitized result title used
     * for accessibility; when it is blank or equals the card title the image is decorative.
     */
    data class Ready(val bitmap: ImageBitmap, val description: String?) : CardImageState

    /** The image could not be resolved, fetched or decoded; the slot shows the static error icon. */
    data object Unavailable : CardImageState
}

/** The optional image ref carried by an [InfoCard] or [EntityCard]; other card kinds have none. */
internal fun CardSpec.imageRefOrNull(): String? = when (this) {
    is InfoCard -> imageRef
    is EntityCard -> imageRef
    else -> null
}

/**
 * Show-time height budget of the optional card image slot. Heights are dp; text line heights
 * are sp multiplied by the effective text scale. The tier is chosen once when the card is
 * shown and stays fixed while the card is visible.
 */
internal object CardImageBudget {
    /**
     * Effective sp multiplier of the card: the system [fontScale] times
     * [AssistantSettings.CARD_TEXT_LARGE_SCALE] when [cardTextSize] is Large, otherwise the
     * system font scale alone.
     */
    fun effectiveTextScale(fontScale: Float, cardTextSize: CardTextSize): Float {
        val system = fontScale.takeIf { it > 0f && it.isFinite() } ?: 1f
        val large = if (cardTextSize == CardTextSize.LARGE) AssistantSettings.CARD_TEXT_LARGE_SCALE else 1f
        return system * large
    }

    /**
     * Height in dp of the image slot tier for [card] under a height cap of [maxHeightDp]:
     * [CardDimens.ImageSlotHeight] when the estimated card height without an image plus that tier
     * and one [CardDimens.SectionGap] fits, else [CardDimens.ImageSlotCompactHeight], even when
     * that overflows because the card body scrolls. 0 (no slot) without an image ref or with a
     * non-positive cap. A message card always gets a tier, since its picture may arrive later.
     */
    fun slotHeightDp(
        card: CardSpec,
        titleMaxLines: Int,
        effectiveTextScale: Float,
        maxHeightDp: Float,
    ): Float {
        val hasImage = card is MessageCard || !card.imageRefOrNull().isNullOrBlank()
        if (!hasImage || maxHeightDp <= 0f) return 0f
        val worst = worstCaseHeightDp(card, titleMaxLines, effectiveTextScale)
        val gap = CardDimens.SectionGap.value
        val standard = CardDimens.ImageSlotHeight.value
        return if (worst + standard + gap <= maxHeightDp) standard else CardDimens.ImageSlotCompactHeight.value
    }

    /**
     * Estimated height in dp of [card] rendered without an image slot, counting one line per
     * text: header, body (metrics or rows / lines and the button grid) and the frame's bottom
     * padding.
     */
    fun worstCaseHeightDp(card: CardSpec, titleMaxLines: Int, effectiveTextScale: Float): Float {
        val body = when (card) {
            is InfoCard -> infoBodyHeightDp(card, effectiveTextScale)
            is EntityCard -> entityBodyHeightDp(card, effectiveTextScale)
            else -> 0f
        }
        return headerHeightDp(titleMaxLines, effectiveTextScale) + body + CardDimens.CardPaddingBottom.value
    }

    private fun headerHeightDp(titleMaxLines: Int, scale: Float): Float {
        val lines = titleMaxLines.coerceAtLeast(1)
        val title = CardDimens.TitleTopPadding.value + lines * CardType.Title.lineHeight.value * scale
        // CardCloseRing is a 64 dp tap target sharing the header row with the title.
        return CardDimens.CardPaddingTop.value + maxOf(title, CLOSE_RING_DP)
    }

    private fun metricTileHeightDp(scale: Float): Float {
        val content = CardDimens.TilePadding.value * 2f +
            CardType.Metric.lineHeight.value * scale +
            CardDimens.LineGap.value +
            CardType.Secondary.lineHeight.value * scale
        return maxOf(CardDimens.TileMinHeight.value, content)
    }

    private fun rowPanelHeightDp(scale: Float): Float =
        CardDimens.PanelPaddingVertical.value * 2f +
            CardType.Secondary.lineHeight.value * scale +
            CardDimens.LineGap.value +
            CardType.Primary.lineHeight.value * scale

    private fun infoBodyHeightDp(card: InfoCard, scale: Float): Float {
        val hasMetrics = card.metrics.isNotEmpty()
        val hasRows = card.rows.isNotEmpty()
        var height = 0f
        if (hasMetrics) {
            height += CardDimens.TitleBodyGap.value + metricTileHeightDp(scale)
        }
        if (hasRows) {
            val gap = if (hasMetrics) CardDimens.RowGap.value else CardDimens.TitleBodyGap.value
            val count = card.rows.size
            height += gap + count * rowPanelHeightDp(scale) +
                (count - 1).coerceAtLeast(0) * CardDimens.RowGap.value
        }
        if (card.buttons.isNotEmpty()) {
            val gap = if (hasMetrics || hasRows) CardDimens.SectionGap.value else CardDimens.TitleBodyGap.value
            val rows = cardButtonRowCount(card.buttons.size, leadingPrimary = false)
            height += gap + buttonGridHeightDp(rows, scale)
        }
        return height
    }

    private fun entityBodyHeightDp(card: EntityCard, scale: Float): Float {
        val hasPrimary = !card.primaryLine.isNullOrBlank()
        val secondaryCount = card.secondaryLines.count { it.isNotBlank() }
        val hasLines = hasPrimary || secondaryCount > 0
        var height = 0f
        if (hasLines) {
            val lineCount = (if (hasPrimary) 1 else 0) + secondaryCount
            val linesHeight = (if (hasPrimary) CardType.Primary.lineHeight.value * scale else 0f) +
                secondaryCount * CardType.Secondary.lineHeight.value * scale
            height += CardDimens.TitleBodyGap.value + linesHeight +
                (lineCount - 1).coerceAtLeast(0) * CardDimens.LineGap.value
        }
        if (card.buttons.isNotEmpty()) {
            val gap = if (hasLines) CardDimens.SectionGap.value else CardDimens.TitleBodyGap.value
            val rows = cardButtonRowCount(card.buttons.size, card.buttons.first().primary)
            height += gap + buttonGridHeightDp(rows, scale)
        }
        return height
    }

    /** Height in dp of [rows] button rows including the [CardDimens.ButtonGap] between them. */
    private fun buttonGridHeightDp(rows: Int, scale: Float): Float {
        if (rows <= 0) return 0f
        return rows * buttonHeightDp(scale) + (rows - 1) * CardDimens.ButtonGap.value
    }

    private fun buttonHeightDp(scale: Float): Float {
        val twoLines = CardDimens.ButtonPaddingVertical.value * 2f + CardType.Button.lineHeight.value * 2f * scale
        return maxOf(CardDimens.MinTargetHeight.value, twoLines)
    }
}

/**
 * Hoists the image state for the card currently shown: [CardImageState.Loading] while the
 * image behind [imageRef] loads, then [CardImageState.Ready] or [CardImageState.Unavailable];
 * null when the card has no slot ([imageRef] blank or [slotHeightDp] zero). The state is keyed
 * on the card id, ref and slot tier, and the load is cancelled when the card changes or
 * leaves composition. It is returned as [State] so only [CardImageSlot] reads it and
 * recomposes when the load settles; the window chrome never observes image state changes.
 */
@Composable
internal fun rememberCardImageState(
    context: Context,
    cardId: String,
    imageRef: String?,
    slotHeightDp: Float,
): State<CardImageState?> {
    val hasSlot = !imageRef.isNullOrBlank() && slotHeightDp > 0f
    val state = remember(cardId, imageRef, slotHeightDp) {
        mutableStateOf<CardImageState?>(if (hasSlot) CardImageState.Loading else null)
    }
    LaunchedEffect(cardId, imageRef, slotHeightDp) {
        val ref = imageRef
        if (!hasSlot) {
            state.value = null
            return@LaunchedEffect
        }
        state.value = CardImageState.Loading
        state.value = CardImageLoaderHolder.get(context)?.load(ref) ?: CardImageState.Unavailable
    }
    return state
}

/**
 * [rememberCardImageState] for the picture of a message card, whose bytes are already in memory:
 * decoded off the main thread, bounded like any card image and never cached. Null without a
 * picture or a slot.
 */
@Composable
internal fun rememberPictureState(
    cardId: String,
    image: MessageImage?,
    slotHeightDp: Float,
): State<CardImageState?> {
    val hasSlot = image != null && slotHeightDp > 0f
    val state = remember(cardId, image, slotHeightDp) {
        mutableStateOf<CardImageState?>(if (hasSlot) CardImageState.Loading else null)
    }
    LaunchedEffect(cardId, image, slotHeightDp) {
        if (!hasSlot || image !is MessageImage.Picture) return@LaunchedEffect
        state.value = decodePicture(image.bytes)
    }
    return state
}

@Suppress("TooGenericExceptionCaught", "SwallowedException") // decode failures are an unavailable image
private suspend fun decodePicture(bytes: ByteArray): CardImageState = withContext(Dispatchers.Default) {
    val bitmap = try {
        CardImageDecoder.decode(bytes)
    } catch (ignored: RuntimeException) {
        null
    }
    bitmap?.let { CardImageState.Ready(it, description = null) } ?: CardImageState.Unavailable
}

/**
 * The fixed-height card image slot: one full-width rounded [slotHeight] box on the raised
 * card surface with a 1 dp outline. [imageState] is read here so only the slot recomposes
 * when the image becomes ready or unavailable; every state keeps the same box, so the card
 * height never changes. Loading and Unavailable show a decorative 32 dp icon; Ready fits the
 * whole bitmap inside the box at its own aspect ratio. With [onOpen], a Ready slot is a button
 * that passes it the image description. A non-blank description that differs from [title]
 * becomes part of the slot's accessibility description; a slot with neither that nor a tap
 * action is decorative. The image URL and source host are never part of the semantics tree.
 */
@Composable
internal fun CardImageSlot(
    imageState: State<CardImageState?>?,
    slotHeight: Dp,
    title: String,
    modifier: Modifier = Modifier,
    onOpen: ((description: String?) -> Unit)? = null,
) {
    val colors = BydTheme.colors
    val shape = RoundedCornerShape(CardDimens.ControlRadius)
    val state = imageState?.value ?: CardImageState.Loading
    val description = (state as? CardImageState.Ready)?.description?.trim()
        ?.takeIf { it.isNotEmpty() && it != title.trim() }
    val open = onOpen?.takeIf { state is CardImageState.Ready }
    val openLabel = open?.let {
        LocalContext.current.appLocalizedContext().resources.getString(R.string.assistant_card_open_image)
    }
    val spoken = listOfNotNull(description, openLabel).joinToString(". ")
    val semanticsModifier = if (spoken.isEmpty()) {
        Modifier.clearAndSetSemantics {}
    } else {
        Modifier.semantics { contentDescription = spoken }
    }
    val tapModifier = if (open == null) {
        Modifier
    } else {
        Modifier.clickable(role = Role.Button) { open(description) }
    }
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .fillMaxWidth()
            .height(slotHeight)
            .clip(shape)
            .background(colors.cardSurfaceElevated, shape)
            .cardOutline(CardDimens.BorderWidth, colors.cardBorder, shape)
            .then(tapModifier)
            .then(semanticsModifier),
    ) {
        when (state) {
            is CardImageState.Ready -> Image(
                bitmap = state.bitmap,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                alignment = Alignment.Center,
                modifier = Modifier
                    .fillMaxSize()
                    .clip(shape),
            )
            CardImageState.Loading -> CardImageIcon(Icons.Outlined.ImageIcon, colors.textSecondary)
            CardImageState.Unavailable -> CardImageIcon(Icons.Outlined.BrokenImage, colors.textSecondary)
        }
    }
}

@Composable
private fun CardImageIcon(imageVector: ImageVector, tint: Color) {
    Icon(
        imageVector = imageVector,
        contentDescription = null,
        tint = tint,
        modifier = Modifier.size(CardDimens.ImageSlotIconSize),
    )
}

/** Image formats a card image may declare and contain; SVG/XML/octet payloads are rejected. */
internal enum class CardImageFormat(val mimeType: String) {
    JPEG("image/jpeg"),
    PNG("image/png"),
    WEBP("image/webp"),
}

/**
 * Content-type and magic-byte checks of a card image response: the declared media type must
 * be jpeg, png or webp and the first bytes must carry the same format's signature, which
 * rejects SVG/XML, HTML and arbitrary octet payloads.
 */
internal object CardImageFormats {
    /** Allowlisted format named by the `Content-Type` header, or null for anything else. */
    fun declaredFormat(contentType: String?): CardImageFormat? {
        val mediaType = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT) ?: return null
        return CardImageFormat.entries.firstOrNull { it.mimeType == mediaType }
    }

    /** Format whose magic bytes start [bytes], or null when it is none of the allowlisted formats. */
    fun sniff(bytes: ByteArray): CardImageFormat? = when {
        matchesAt(bytes, 0, JPEG_MAGIC) -> CardImageFormat.JPEG
        matchesAt(bytes, 0, PNG_MAGIC) -> CardImageFormat.PNG
        matchesAt(bytes, 0, RIFF_MAGIC) && matchesAt(bytes, 8, WEBP_MAGIC) -> CardImageFormat.WEBP
        else -> null
    }

    private fun matchesAt(bytes: ByteArray, offset: Int, magic: ByteArray): Boolean {
        if (bytes.size < offset + magic.size) return false
        return magic.indices.all { bytes[offset + it] == magic[it] }
    }

    private val JPEG_MAGIC = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
    private val PNG_MAGIC = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    private val RIFF_MAGIC = byteArrayOf(0x52, 0x49, 0x46, 0x46)
    private val WEBP_MAGIC = byteArrayOf(0x57, 0x45, 0x42, 0x50)
}

/**
 * Decodes card image bytes into a bitmap capped at [MAX_WIDTH_PX] by [MAX_HEIGHT_PX] pixels:
 * payloads without an allowlisted magic signature or shorter than that format's mandatory
 * header are rejected before decoding; bounds are read first and the decode shrinks while
 * reading, so a small compressed payload cannot expand into a huge allocation. The cap covers
 * the card's image slot at the head unit's density.
 */
internal object CardImageDecoder {
    const val MAX_WIDTH_PX = 960
    const val MAX_HEIGHT_PX = 400
    private const val MAX_SAMPLED_AREA_FACTOR = 4L
    private const val JPEG_HEADER_BYTES = 6
    private const val PNG_HEADER_BYTES = 33
    private const val WEBP_HEADER_BYTES = 20

    /** Returns the bitmap shrunk to fit the card cap, or null when [bytes] are not a decodable image. */
    fun decode(bytes: ByteArray): ImageBitmap? =
        decodeFitted(bytes, PixelSize(MAX_WIDTH_PX, MAX_HEIGHT_PX), Bitmap.Config.ARGB_8888)

    /**
     * Decodes [bytes] for the fullscreen viewer: shrunk to fit [maxSize] (never upscaled), in
     * RGB_565 unless the image has transparency, in which case the platform keeps 4 bytes per
     * pixel. Returns null when [bytes] are not a decodable image, or its proportions are so
     * extreme that the sampled decode would still exceed four times the pixel count of [maxSize].
     */
    fun decodeFullscreen(bytes: ByteArray, maxSize: PixelSize): ImageBitmap? =
        decodeFitted(bytes, maxSize, Bitmap.Config.RGB_565)

    private fun decodeFitted(bytes: ByteArray, maxSize: PixelSize, config: Bitmap.Config): ImageBitmap? {
        if (!hasCompleteHeader(bytes)) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val source = PixelSize(bounds.outWidth, bounds.outHeight)
        val target = ViewerDecodeSize.target(source, maxSize)
        val sample = ViewerDecodeSize.sampleSize(source, target)
        val sampledPixels = (source.width / sample).toLong() * (source.height / sample)
        if (sampledPixels > MAX_SAMPLED_AREA_FACTOR * maxSize.width * maxSize.height) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = config
            // Density scaling closes the gap between the power-of-two sample and the target. It
            // follows the longer side: the shorter one of a very narrow image rounds too coarsely.
            val isWide = source.width >= source.height
            val sampledSide = (if (isWide) source.width else source.height) / sample
            val targetSide = if (isWide) target.width else target.height
            if (sampledSide > targetSide) {
                inScaled = true
                inDensity = sampledSide
                inTargetDensity = targetSide
            }
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
    }

    /**
     * True when [bytes] carry an allowlisted format's magic bytes and at least that format's
     * mandatory header: PNG signature plus IHDR chunk (33 bytes), JPEG SOI plus one marker
     * segment header (6 bytes), or WebP RIFF header plus chunk header (20 bytes). Rejecting
     * truncated payloads here keeps the null contract independent of how lenient the platform
     * `BitmapFactory` is.
     */
    private fun hasCompleteHeader(bytes: ByteArray): Boolean {
        val minimumBytes = when (CardImageFormats.sniff(bytes)) {
            CardImageFormat.JPEG -> JPEG_HEADER_BYTES
            CardImageFormat.PNG -> PNG_HEADER_BYTES
            CardImageFormat.WEBP -> WEBP_HEADER_BYTES
            null -> return false
        }
        return bytes.size >= minimumBytes
    }
}

/**
 * Process-memory LRU of decoded card images: at most [MAX_BITMAPS] bitmaps and [MAX_BYTES]
 * bytes of pixels, keyed by the resolved image URL. Nothing is written to disk or prefs; all
 * operations are synchronized.
 */
internal class CardImageMemoryCache {
    private class Entry(val state: CardImageState.Ready, val bytes: Int)

    private val entries = LinkedHashMap<String, Entry>(MAX_BITMAPS, LOAD_FACTOR, true)

    /** Cached ready state for [key], or null on a miss. */
    @Synchronized
    fun get(key: String): CardImageState.Ready? = entries[key]?.state

    /** Stores [state] under [key], evicting least-recently-used entries to stay inside both limits. */
    @Synchronized
    fun put(key: String, state: CardImageState.Ready) {
        val bytes = state.bitmap.width * state.bitmap.height * BYTES_PER_PIXEL
        // Re-insert so an updated URL moves to the newest slot in the access-order map.
        entries.remove(key)
        entries[key] = Entry(state, bytes)
        trim()
    }

    private fun trim() {
        while (entries.size > MAX_BITMAPS || totalBytes() > MAX_BYTES) {
            val iterator = entries.entries.iterator()
            if (!iterator.hasNext()) return
            iterator.next()
            iterator.remove()
        }
    }

    private fun totalBytes(): Int = entries.values.sumOf { it.bytes }

    companion object {
        const val MAX_BITMAPS = 8
        const val MAX_BYTES = 4 * 1024 * 1024
        private const val BYTES_PER_PIXEL = 4
        private const val LOAD_FACTOR = 0.75f
    }
}

/**
 * SSRF guard for card image fetches: only absolute http(s) URLs without userinfo on hostnames
 * are accepted. IP-literal hosts are rejected syntactically (IPv6 literals, decimal/dotted,
 * octal and hex `0x` numeric forms) because OkHttp skips its [Dns] lookup for host forms it
 * parses as IP addresses; hex forms OkHttp would treat as a name are rejected anyway.
 * Hostname DNS uses [publicOnlyDns] (or the fetcher's injected [Dns]), which fails closed
 * unless every resolved address is public.
 * Rejected addresses cover loopback, private, carrier-grade NAT, link-local, multicast and
 * reserved IPv4 prefixes (0/8, 10/8, 100.64/10, 127/8, 169.254/16, 172.16/12, 192.0.0/24,
 * 192.0.2/24, 192.88.99/24, 192.168/16, 198.18/15, 198.51.100/24, 203.0.113/24, 224/3); IPv6
 * unique local (fc00::/7), IPv4-compatible (::/96), IPv4-mapped (::ffff:0:0/96), NAT64
 * (64:ff9b::/96) and documentation (2001:db8::/32); plus the platform's any-local,
 * site-local, link-local, multicast and loopback checks.
 */
internal object CardImageHostGuard {
    private val IPV4_COMPATIBLE_PREFIX = ByteArray(12)
    private val IPV4_MAPPED_PREFIX = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte())
    private val NAT64_PREFIX = byteArrayOf(0x00, 0x64, 0xFF.toByte(), 0x9B.toByte(), 0, 0, 0, 0, 0, 0, 0, 0)
    private val DOCUMENTATION_IPV6_PREFIX = byteArrayOf(0x20, 0x01, 0x0D, 0xB8.toByte())

    /**
     * IPv4 special-use prefixes rejected as image hosts, as (network address, prefix bits):
     * 0/8, 10/8, 100.64/10 carrier-grade NAT, 127/8, 169.254/16 link-local, 172.16/12,
     * 192.0.0/24, 192.0.2/24 documentation, 192.88.99/24 6to4 relay, 192.168/16,
     * 198.18/15 benchmark, 198.51.100/24 documentation, 203.0.113/24 documentation and
     * 224/3 multicast and reserved.
     */
    private val BLOCKED_IPV4_PREFIXES: List<Pair<Int, Int>> = listOf(
        0x00000000.toInt() to 8,
        0x0A000000.toInt() to 8,
        0x64400000.toInt() to 10,
        0x7F000000.toInt() to 8,
        0xA9FE0000.toInt() to 16,
        0xAC100000.toInt() to 12,
        0xC0000000.toInt() to 24,
        0xC0000200.toInt() to 24,
        0xC0586300.toInt() to 24,
        0xC0A80000.toInt() to 16,
        0xC6120000.toInt() to 15,
        0xC6336400.toInt() to 24,
        0xCB007100.toInt() to 24,
        0xE0000000.toInt() to 3,
    )

    /** DNS resolver that fails closed when any resolved address is not public. */
    val publicOnlyDns: Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val addresses = Dns.SYSTEM.lookup(hostname)
            if (addresses.isEmpty() || addresses.any { !CardImageHostGuard.isPublicAddress(it) }) {
                throw UnknownHostException(hostname)
            }
            return addresses
        }
    }

    /**
     * Parses [raw] as an absolute HTTP(S) URL whose host equals [requiredHost] when that is
     * non-null, has no userinfo and is not an IP literal; null when the URL is rejected.
     * Syntax-only and non-blocking: DNS is never resolved here, so the check is safe inside
     * the 3 s fetch budget; resolved addresses of hostnames are validated by [publicOnlyDns]
     * when OkHttp connects under its call timeout.
     */
    fun allowedHttpUrl(raw: String, requiredHost: String?): HttpUrl? {
        val url = raw.toHttpUrlOrNull() ?: return null
        if (url.scheme != "http" && url.scheme != "https") return null
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
        if (requiredHost != null && !url.host.equals(requiredHost, ignoreCase = true)) return null
        return url.takeUnless { isIpLiteralHost(it.host) }
    }

    /**
     * True when [host] is an IP literal or a numeric form OkHttp treats as an address: any
     * host containing ':' (IPv6), an all-digits/dots host (decimal, octal or dotted forms
     * such as `2130706433`, `0177.0.0.1`, `127.0.0.1`), or dotted labels that are each
     * decimal or `0x`-hex (such as `0x7f000001`, `0x7f.0.0.1`). Syntactic only, so it never
     * triggers DNS resolution.
     */
    private fun isIpLiteralHost(host: String): Boolean {
        if (host.contains(':')) return true
        if (host.isNotEmpty() && host.all { it.isDigit() || it == '.' }) return true
        return host.isNotEmpty() && host.split('.').all { isNumericHostLabel(it) }
    }

    /** True when [label] is a non-empty decimal integer or `0x`-prefixed hexadecimal integer. */
    private fun isNumericHostLabel(label: String): Boolean {
        if (label.isEmpty()) return false
        if (label.all { it.isDigit() }) return true
        if (!label.startsWith("0x", ignoreCase = true)) return false
        val hexDigits = label.substring(2)
        return hexDigits.isNotEmpty() && hexDigits.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    }

    private fun isPublicAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress) return false
        if (address.isSiteLocalAddress || address.isMulticastAddress) return false
        val bytes = address.address
        return when (bytes.size) {
            4 -> isPublicIpv4(bytes)
            16 -> isPublicIpv6(bytes)
            else -> false
        }
    }

    private fun isPublicIpv4(bytes: ByteArray): Boolean {
        val ip = ((bytes[0].toInt() and 0xFF) shl 24) or
            ((bytes[1].toInt() and 0xFF) shl 16) or
            ((bytes[2].toInt() and 0xFF) shl 8) or
            (bytes[3].toInt() and 0xFF)
        return BLOCKED_IPV4_PREFIXES.none { (network, prefixBits) ->
            val mask = 0xFFFFFFFF.toInt() shl (32 - prefixBits)
            (ip and mask) == network
        }
    }

    private fun isPublicIpv6(bytes: ByteArray): Boolean {
        val first = bytes[0].toInt() and 0xFF
        if ((first and 0xFE) == 0xFC) return false // fc00::/7 unique local addresses
        if (matchesPrefix(bytes, IPV4_COMPATIBLE_PREFIX)) return false // ::/96
        if (matchesPrefix(bytes, IPV4_MAPPED_PREFIX)) return false // ::ffff:0:0/96
        if (matchesPrefix(bytes, NAT64_PREFIX)) return false // 64:ff9b::/96
        if (matchesPrefix(bytes, DOCUMENTATION_IPV6_PREFIX)) return false // 2001:db8::/32
        return true
    }

    private fun matchesPrefix(bytes: ByteArray, prefix: ByteArray): Boolean =
        bytes.size >= prefix.size && prefix.indices.all { bytes[it] == prefix[it] }
}

/**
 * Bounded image downloader over the app's shared OkHttp client: a 3 s total budget enforced by
 * `withTimeoutOrNull` around the whole redirect chain plus OkHttp's 3 s connect/read/call
 * timeouts, redirects followed manually only to HTTP(S) URLs on the same host (at most
 * [MAX_REDIRECTS] hops), bodies streamed to at most [maxBytes] bytes, and an allowlisted
 * content type whose magic bytes match. Connection-failure retries stay enabled so a route
 * that a cancelled call recorded as failed is retried on the next address within the same
 * call; the 3 s budget still bounds the whole fetch because the call is cancelled when it
 * expires. URL checks are syntax-only and never block the calling coroutine: userinfo and
 * IP-literal hosts are rejected up front, and hostname DNS resolution happens inside OkHttp
 * via [dns], which defaults to [CardImageHostGuard.publicOnlyDns], so loopback, private and
 * link-local addresses are rejected under the call timeout. Any failure, timeout or rejection
 * returns null.
 */
internal class CardImageFetcher(
    http: OkHttpClient,
    dns: Dns = CardImageHostGuard.publicOnlyDns,
    private val maxBytes: Int = MAX_BYTES,
) {
    private val client: OkHttpClient = http.newBuilder()
        .connectTimeout(TOTAL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(TOTAL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .callTimeout(TOTAL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .followRedirects(false)
        .followSslRedirects(false)
        .dns(dns)
        .build()

    private sealed interface HopResult {
        data class Body(val bytes: ByteArray) : HopResult
        data class Redirect(val url: HttpUrl) : HopResult
        data object Failed : HopResult
    }

    /** Downloads [url] within the 3 s budget, returning validated image bytes or null. */
    suspend fun fetch(url: String): ByteArray? = withTimeoutOrNull(TOTAL_TIMEOUT_MS) {
        fetchWithRedirects(url)
    }

    private suspend fun fetchWithRedirects(start: String): ByteArray? {
        var current = CardImageHostGuard.allowedHttpUrl(start, requiredHost = null) ?: return null
        repeat(MAX_REDIRECTS + 1) { hop ->
            when (val result = executeHop(current)) {
                is HopResult.Body -> return result.bytes
                is HopResult.Redirect -> {
                    if (hop == MAX_REDIRECTS) return null
                    current = result.url
                }
                HopResult.Failed -> return null
            }
        }
        return null
    }

    @Suppress("TooGenericExceptionCaught", "SwallowedException") // OkHttp callback boundary: every failure is null
    private suspend fun executeHop(url: HttpUrl): HopResult = suspendCancellableCoroutine { cont ->
        val request = Request.Builder().url(url).header("Accept", ACCEPT).build()
        val call = client.newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resume(HopResult.Failed)
            }

            override fun onResponse(call: Call, response: Response) {
                val outcome = try {
                    response.use { handleResponse(it, url) }
                } catch (ignored: Exception) {
                    HopResult.Failed
                }
                if (cont.isActive) cont.resume(outcome)
            }
        })
    }

    private fun handleResponse(response: Response, requestUrl: HttpUrl): HopResult = when {
        response.code in 300..399 -> redirectOf(response, requestUrl)
        !response.isSuccessful -> HopResult.Failed
        else -> readImageBody(response)
    }

    /** Resolves a redirect only to an HTTP(S) URL on the same host as [requestUrl]. */
    private fun redirectOf(response: Response, requestUrl: HttpUrl): HopResult {
        val location = response.header("Location")?.takeIf { it.isNotBlank() } ?: return HopResult.Failed
        val next = requestUrl.resolve(location) ?: return HopResult.Failed
        val allowed = CardImageHostGuard.allowedHttpUrl(next.toString(), requiredHost = requestUrl.host)
        return allowed?.let { HopResult.Redirect(it) } ?: HopResult.Failed
    }

    private fun readImageBody(response: Response): HopResult {
        val declared = CardImageFormats.declaredFormat(response.header("Content-Type")) ?: return HopResult.Failed
        val body = response.body ?: return HopResult.Failed
        if (body.contentLength() > maxBytes) return HopResult.Failed
        val bytes = body.byteStream().use { readLimited(it) } ?: return HopResult.Failed
        if (CardImageFormats.sniff(bytes) != declared) return HopResult.Failed
        return HopResult.Body(bytes)
    }

    private fun readLimited(stream: InputStream): ByteArray? {
        val buffer = ByteArray(READ_BUFFER_BYTES)
        val out = ByteArrayOutputStream()
        var total = 0
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) return null
            out.write(buffer, 0, read)
        }
        return if (total == 0) null else out.toByteArray()
    }

    private companion object {
        const val TOTAL_TIMEOUT_MS = 3_000L
        const val MAX_BYTES = 512 * 1024
        const val MAX_REDIRECTS = 3
        const val READ_BUFFER_BYTES = 8 * 1024
        const val ACCEPT = "image/jpeg,image/png,image/webp"
    }
}

/**
 * Resolves an opaque image ref through [ImageRefStore] and returns the card image state: a
 * memory-cache hit, or the image fetched, validated and decoded off the main thread while the
 * caller is active (cancellation cancels the HTTP call). Concurrent loads of one URL share a
 * single fetch. Raw URLs live only inside the loader and its cache; they are never logged or
 * exposed in UI state, semantics or model-facing data. [dns] resolves hostnames for the
 * fetcher and defaults to [CardImageHostGuard.publicOnlyDns]; tests can inject a fake resolver.
 */
internal class CardImageLoader(
    private val imageRefs: ImageRefStore,
    http: OkHttpClient,
    dns: Dns = CardImageHostGuard.publicOnlyDns,
) {
    private val cache = CardImageMemoryCache()
    private val fetcher = CardImageFetcher(http, dns)
    private val fullscreenFetcher = CardImageFetcher(http, dns, maxBytes = FULLSCREEN_MAX_BYTES)
    private val flights = HashMap<String, CompletableDeferred<CardImageState>>()

    /** The card-sized bitmap of [ref] when it is still in the memory cache, else null. */
    fun cached(ref: String): ImageBitmap? = imageRefs.resolve(ref)?.let { cache.get(it.url)?.bitmap }

    /**
     * Fetches the image behind [ref] again and decodes it to fit [maxSize], with the same URL,
     * redirect, content and timeout guards as [load] but a byte cap of 3 MB. The result is not
     * cached; the caller holds the only reference. Returns null on any failure.
     */
    @Suppress("TooGenericExceptionCaught", "SwallowedException") // decode failures are an unavailable image
    suspend fun loadFullscreen(ref: String, maxSize: PixelSize): ImageBitmap? = withContext(Dispatchers.IO) {
        val entry = imageRefs.resolve(ref) ?: return@withContext null
        val bytes = fullscreenFetcher.fetch(entry.url) ?: return@withContext null
        try {
            CardImageDecoder.decodeFullscreen(bytes, maxSize)
        } catch (ignored: RuntimeException) {
            null
        }
    }

    /** Loads the image registered under [ref]; failures map to [CardImageState.Unavailable]. */
    @Suppress("TooGenericExceptionCaught", "SwallowedException") // an unexpected leader failure still resolves waiters
    suspend fun load(ref: String): CardImageState = withContext(Dispatchers.IO) {
        val entry = imageRefs.resolve(ref) ?: return@withContext CardImageState.Unavailable
        cache.get(entry.url)?.let { return@withContext it }
        var leader = false
        val flight = synchronized(flights) {
            flights[entry.url] ?: CompletableDeferred<CardImageState>().also {
                flights[entry.url] = it
                leader = true
            }
        }
        if (!leader) return@withContext flight.await()
        val outcome = try {
            fetchAndDecode(entry)
        } catch (e: CancellationException) {
            completeFlight(entry.url, flight, CardImageState.Unavailable)
            throw e
        } catch (ignored: RuntimeException) {
            CardImageState.Unavailable
        }
        completeFlight(entry.url, flight, outcome)
        outcome
    }

    @Suppress("TooGenericExceptionCaught", "SwallowedException") // decode failures are an unavailable image
    private suspend fun fetchAndDecode(entry: ImageRefEntry): CardImageState {
        val bytes = fetcher.fetch(entry.url) ?: return CardImageState.Unavailable
        val bitmap = try {
            CardImageDecoder.decode(bytes)
        } catch (ignored: RuntimeException) {
            null
        } ?: return CardImageState.Unavailable
        // The result title is sanitized at registration; URL-shaped values are still kept out of semantics.
        val description = entry.title.trim()
            .takeIf { it.isNotEmpty() && !it.contains("://") && !it.startsWith("data:", ignoreCase = true) }
        val ready = CardImageState.Ready(bitmap, description)
        cache.put(entry.url, ready)
        return ready
    }

    private fun completeFlight(url: String, flight: CompletableDeferred<CardImageState>, outcome: CardImageState) {
        flight.complete(outcome)
        synchronized(flights) {
            if (flights[url] === flight) flights.remove(url)
        }
    }

    private companion object {
        const val FULLSCREEN_MAX_BYTES = 3 * 1024 * 1024
    }
}

/**
 * Hilt entry point of the app-scoped card image dependencies, used by the card window content
 * without injecting into [CardWindow] so its context-only constructor stays unchanged.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface CardImageEntryPoint {
    fun imageRefStore(): ImageRefStore
    fun okHttpClient(): OkHttpClient
}

/**
 * App-process holder of the single [CardImageLoader], so its in-memory LRU survives card
 * changes. Built lazily from [CardImageEntryPoint]; null when Hilt is unavailable (plain test
 * harnesses), in which case the slot renders [CardImageState.Unavailable] instead of crashing.
 */
internal object CardImageLoaderHolder {
    @Volatile
    private var loader: CardImageLoader? = null

    fun get(context: Context): CardImageLoader? {
        loader?.let { return it }
        return synchronized(this) {
            loader ?: create(context.applicationContext)?.also { loader = it }
        }
    }

    @Suppress("TooGenericExceptionCaught", "SwallowedException") // Hilt entry points are absent in plain harnesses
    private fun create(appContext: Context): CardImageLoader? = try {
        val entryPoint = EntryPointAccessors.fromApplication(appContext, CardImageEntryPoint::class.java)
        CardImageLoader(entryPoint.imageRefStore(), entryPoint.okHttpClient())
    } catch (e: RuntimeException) {
        Log.w(TAG, "card image loader unavailable: ${e.javaClass.simpleName}")
        null
    }
}

private const val TAG = "CardImage"

// CardCloseRing is a 64 dp tap target (ui/overlay/CardCountdownRing.kt) sharing the header row.
private const val CLOSE_RING_DP = 64f
