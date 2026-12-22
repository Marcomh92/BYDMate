package com.bydmate.app.ui.assistant

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Content-type and magic-byte allowlist of the card image fetcher: only jpeg/png/webp may be
 * declared, only payloads actually starting with the matching signature sniff to a format, and
 * everything else (SVG/XML, HTML, text, GIF, octet-stream, truncated signatures) is rejected.
 * The fetcher additionally requires sniffed == declared, so a mismatched pair never decodes.
 * The decoder cases run under Robolectric (the CustomPhotoDownscalerTest PNG round-trip
 * precedent): a large PNG is downsampled inside the 512x256 cap, a small PNG keeps its exact
 * dimensions, and empty/text/truncated payloads decode to null.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class CardImageFormatsTest {

    private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

    private fun syntheticPngBytes(width: Int, height: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return try {
            ByteArrayOutputStream().use { out ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                out.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun `declaredFormat accepts the allowlisted media types with parameters and case variations`() {
        val accepted = listOf(
            "image/jpeg" to CardImageFormat.JPEG,
            "image/png" to CardImageFormat.PNG,
            "image/webp" to CardImageFormat.WEBP,
            "image/jpeg; charset=binary" to CardImageFormat.JPEG,
            " Image/PNG ; charset=binary" to CardImageFormat.PNG,
            "IMAGE/WEBP" to CardImageFormat.WEBP,
        )
        for ((contentType, expected) in accepted) {
            assertEquals("declared format of '$contentType'", expected, CardImageFormats.declaredFormat(contentType))
        }
    }

    @Test
    fun `declaredFormat rejects svg gif text octet and malformed media types`() {
        val rejected = listOf<String?>(
            null,
            "",
            "   ",
            "image/svg+xml",
            "image/gif",
            "image/jpg",
            "image/jpegx",
            "text/plain",
            "text/html",
            "application/octet-stream",
            "application/xml",
            "image",
            ";image/png",
        )
        for (contentType in rejected) {
            assertNull("expected rejection for '$contentType'", CardImageFormats.declaredFormat(contentType))
        }
    }

    @Test
    fun `sniff detects the jpeg png and webp signatures`() {
        assertEquals(CardImageFormat.JPEG, CardImageFormats.sniff(bytes(0xff, 0xd8, 0xff)))
        assertEquals(CardImageFormat.JPEG, CardImageFormats.sniff(bytes(0xff, 0xd8, 0xff, 0xe0, 0, 16)))
        assertEquals(
            CardImageFormat.PNG,
            CardImageFormats.sniff(bytes(0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0, 1)),
        )
        assertEquals(
            CardImageFormat.WEBP,
            CardImageFormats.sniff(bytes(0x52, 0x49, 0x46, 0x46, 0x24, 0, 0, 0, 0x57, 0x45, 0x42, 0x50)),
        )
    }

    @Test
    fun `sniff rejects svg xml html text gif truncated and riff-wave payloads`() {
        val rejected = listOf(
            ByteArray(0),
            "<svg xmlns=\"http://www.w3.org/2000/svg\"/>".encodeToByteArray(),
            "<?xml version=\"1.0\"?><root/>".encodeToByteArray(),
            "<html><body>boom</body></html>".encodeToByteArray(),
            "plain text payload".encodeToByteArray(),
            bytes(0x47, 0x49, 0x46, 0x38, 0x39, 0x61),
            bytes(0xff, 0xd8),
            bytes(0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a),
            bytes(0x52, 0x49, 0x46, 0x46, 0x24, 0, 0, 0, 0x57, 0x41, 0x56, 0x45),
            bytes(0x52, 0x49, 0x46, 0x46, 0x24, 0, 0, 0),
        )
        for (payload in rejected) {
            assertNull("expected no format for ${payload.size} byte payload", CardImageFormats.sniff(payload))
        }
    }

    @Test
    fun `decoder bounds constants stay at 512 by 256 pixels`() {
        assertEquals(512, CardImageDecoder.MAX_WIDTH_PX)
        assertEquals(256, CardImageDecoder.MAX_HEIGHT_PX)
    }

    @Test
    fun `decode downsamples a large png to the cap and keeps a small png exact`() {
        val large = CardImageDecoder.decode(syntheticPngBytes(1024, 512))
        assertNotNull(large)
        assertEquals(512, large?.width)
        assertEquals(256, large?.height)

        val small = CardImageDecoder.decode(syntheticPngBytes(300, 200))
        assertNotNull(small)
        assertEquals(300, small?.width)
        assertEquals(200, small?.height)
    }

    @Test
    fun `decode returns null for empty text and truncated payloads`() {
        val png = syntheticPngBytes(64, 64)
        val rejected = listOf(
            ByteArray(0),
            "not-an-image".encodeToByteArray(),
            png.copyOfRange(0, 20),
        )
        for (payload in rejected) {
            assertNull("expected null for ${payload.size} byte payload", CardImageDecoder.decode(payload))
        }
    }
}

/*
 * Logic Verified: declaredFormat accepts exactly image/jpeg, image/png and image/webp (after
 * stripping parameters, trimming and lower-casing) and rejects SVG/GIF/JPEG-alias/text/XML/
 * octet-stream/null/blank declarations; sniff recognizes the JPEG, PNG (full 8-byte) and
 * RIFF+WEBP signatures and rejects empty, SVG/XML/HTML/text/GIF/truncated and RIFF/WAVE
 * payloads; the decode cap constants remain 512x256; under Robolectric a 1024x512 PNG decodes
 * to exactly 512x256 and a 300x200 PNG keeps its size, while empty, text and truncated PNG
 * payloads decode to null. The declared==sniffed equality itself is enforced inside the
 * fetcher's private body reader and is covered end-to-end by CardImageFetcherTest.
 * Bugs Documented: none (no production defect found while writing these tests).
 * Fakes Updated: none.
 * Review Status: pending dedicated test review.
 */
