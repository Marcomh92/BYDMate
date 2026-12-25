package com.bydmate.app.ui.assistant

import java.net.InetAddress
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [CardImageFetcher] behaviour against a local MockWebServer. Negative paths run under the
 * production default (`publicOnlyDns`): IP literals and loopback hostnames never reach the
 * server. Positive paths inject [systemDns] through the fetcher's `dns` seam, so the allowlist,
 * byte cap, redirect and timeout logic is exercised end-to-end over a real socket; the
 * production default resolver is unchanged. No sleeps: the only real wait is the fetcher's own
 * 3 s budget in the timeout case, bounded by the JUnit timeout.
 */
class CardImageFetcherTest {

    /** Identity resolver for tests only: hands OkHttp the system addresses (loopback here). */
    private val systemDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = Dns.SYSTEM.lookup(hostname)
    }

    @Test
    fun `fetch of ip literal urls returns null and sends no request even with a permissive dns`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val fetcher = CardImageFetcher(OkHttpClient(), systemDns)
            val literals = listOf(
                "http://127.0.0.1:${server.port}/cat.jpg",
                "http://[::1]:${server.port}/cat.jpg",
            )
            for (url in literals) {
                assertNull("expected null for $url", fetcher.fetch(url))
            }
            assertEquals("the literal guard must refuse before connecting", 0, server.requestCount)
        }
    }

    @Test(timeout = 15_000)
    fun `fetch of a loopback hostname returns null under the default dns and sends no request`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setHeader("Content-Type", "image/png").setBody("png-bytes"))
            val url = "http://localhost:${server.port}/cat.png"

            val result = CardImageFetcher(OkHttpClient()).fetch(url)

            assertNull(result)
            assertEquals("publicOnlyDns must refuse loopback addresses before connecting", 0, server.requestCount)
        }
    }

    @Test
    fun `fetch of malformed userinfo and non-http urls returns null without throwing`() = runBlocking {
        val fetcher = CardImageFetcher(OkHttpClient(), systemDns)
        val rejected = listOf(
            "",
            "   ",
            "not a url",
            "file:///etc/passwd",
            "ftp://example.com/cat.jpg",
            "https://user:pass@localhost/cat.jpg",
            "http://127.0.0.1/cat.jpg",
            "http://[::1]/cat.jpg",
        )
        for (raw in rejected) {
            assertNull("expected null for '$raw'", fetcher.fetch(raw))
        }
    }

    @Test
    fun `fetch returns the body for allowlisted jpeg png and webp responses`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val fetcher = CardImageFetcher(OkHttpClient(), systemDns)
            val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 16, 0x4A, 0x46)
            val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 1)
            val webp = byteArrayOf(0x52, 0x49, 0x46, 0x46, 0x24, 0, 0, 0, 0x57, 0x45, 0x42, 0x50)
            val cases = listOf("image/jpeg" to jpeg, "image/png" to png, "image/webp" to webp)
            for ((index, case) in cases.withIndex()) {
                val (mimeType, body) = case
                server.enqueue(MockResponse().setHeader("Content-Type", mimeType).setBody(Buffer().write(body)))
                val fetched = fetcher.fetch("http://localhost:${server.port}/img$index")
                assertArrayEquals("body for $mimeType", body, checkNotNull(fetched) { "expected bytes for $mimeType" })
            }
            assertEquals("one request per format", cases.size, server.requestCount)
        }
    }

    @Test
    fun `fetch rejects declared-versus-magic mismatches empty bodies and error statuses`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val fetcher = CardImageFetcher(OkHttpClient(), systemDns)
            val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0x00)
            val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            val cases = listOf(
                "declared png with jpeg magic" to MockResponse()
                    .setHeader("Content-Type", "image/png").setBody(Buffer().write(jpeg)),
                "declared jpeg with png magic" to MockResponse()
                    .setHeader("Content-Type", "image/jpeg").setBody(Buffer().write(png)),
                "declared text/html" to MockResponse().setHeader("Content-Type", "text/html").setBody("<html/>"),
                "declared svg" to MockResponse().setHeader("Content-Type", "image/svg+xml").setBody("<svg/>"),
                "empty jpeg body" to MockResponse()
                    .setHeader("Content-Type", "image/jpeg").setBody(Buffer().write(ByteArray(0))),
                "status 404" to MockResponse()
                    .setResponseCode(404).setHeader("Content-Type", "image/jpeg").setBody(Buffer().write(jpeg)),
                "status 500" to MockResponse()
                    .setResponseCode(500).setHeader("Content-Type", "image/jpeg").setBody(Buffer().write(jpeg)),
            )
            for ((index, case) in cases.withIndex()) {
                server.enqueue(case.second)
                assertNull(case.first, fetcher.fetch("http://localhost:${server.port}/img$index"))
            }
            assertEquals("one request per rejected case", cases.size, server.requestCount)
        }
    }

    @Test
    fun `fetch accepts exactly 512kb and rejects larger declared and streamed bodies`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val fetcher = CardImageFetcher(OkHttpClient(), systemDns)
            val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0x00)
            val tooBig = ByteArray(512 * 1024 + 1).also { jpeg.copyInto(it) }
            // Declared Content-Length already over the cap: refused before the body is read.
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "image/jpeg")
                    .setBody(Buffer().write(jpeg))
                    .setHeader("Content-Length", (512 * 1024 + 1).toString()),
            )
            assertNull("declared length over cap", fetcher.fetch("http://localhost:${server.port}/declared"))
            // Chunked (no declared length): the streamed read cap refuses the oversized body.
            // Chunked framing ends the body with a terminating chunk; removing Content-Length
            // from a setBody response would leave it unframed on the keep-alive connection.
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "image/jpeg")
                    .setChunkedBody(Buffer().write(tooBig), 8 * 1024),
            )
            assertNull("streamed body over cap", fetcher.fetch("http://localhost:${server.port}/streamed"))
            // Exactly at the cap the chunked body is returned whole.
            val exact = ByteArray(512 * 1024).also { jpeg.copyInto(it) }
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "image/jpeg")
                    .setChunkedBody(Buffer().write(exact), 8 * 1024),
            )
            val fetched = checkNotNull(fetcher.fetch("http://localhost:${server.port}/exact"))
            assertEquals(512 * 1024, fetched.size)
            assertEquals(3, server.requestCount)
        }
    }

    @Test
    fun `fetch honours a custom byte cap for declared and streamed bodies`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val fetcher = CardImageFetcher(OkHttpClient(), systemDns, maxBytes = 16)
            val exact = ByteArray(16).also { byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()).copyInto(it) }
            val over = exact.copyOf(17)
            val jpegResponse = MockResponse().setHeader("Content-Type", "image/jpeg")
            server.enqueue(jpegResponse.clone().setBody(Buffer().write(exact)))
            server.enqueue(jpegResponse.clone().setBody(Buffer().write(over)))
            server.enqueue(jpegResponse.clone().setChunkedBody(Buffer().write(over), 4))

            assertArrayEquals(exact, fetcher.fetch("http://localhost:${server.port}/exact"))
            assertNull("declared over cap", fetcher.fetch("http://localhost:${server.port}/declared"))
            assertNull("streamed over cap", fetcher.fetch("http://localhost:${server.port}/streamed"))
        }
    }

    @Test
    fun `fetch follows same-host redirects up to three hops and rejects a fourth cross-host and literal`() =
        runBlocking {
            MockWebServer().use { server ->
                server.start()
                val fetcher = CardImageFetcher(OkHttpClient(), systemDns)
                val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0x00)
                // Three same-host hops (relative, absolute, relative) then the body.
                server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/r1"))
                server.enqueue(
                    MockResponse().setResponseCode(301)
                        .setHeader("Location", "http://localhost:${server.port}/r2"),
                )
                server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/final"))
                server.enqueue(
                    MockResponse().setHeader("Content-Type", "image/jpeg").setBody(Buffer().write(jpeg)),
                )
                val fetched = fetcher.fetch("http://localhost:${server.port}/start")
                assertArrayEquals(jpeg, checkNotNull(fetched) { "expected body after 3 redirects" })
                assertEquals(4, server.requestCount)
                // A fourth redirect response is not followed.
                repeat(4) { index ->
                    server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/loop$index"))
                }
                assertNull("fourth redirect", fetcher.fetch("http://localhost:${server.port}/start"))
                assertEquals(8, server.requestCount)
                // Cross-host targets are refused without contacting the other host.
                server.enqueue(
                    MockResponse().setResponseCode(302).setHeader("Location", "http://other.example.com/x.jpg"),
                )
                assertNull("cross-host redirect", fetcher.fetch("http://localhost:${server.port}/start"))
                assertEquals(9, server.requestCount)
                // IP-literal targets are refused by the same-host guard.
                server.enqueue(
                    MockResponse().setResponseCode(302)
                        .setHeader("Location", "http://127.0.0.1:${server.port}/x.jpg"),
                )
                assertNull("ip-literal redirect", fetcher.fetch("http://localhost:${server.port}/start"))
                assertEquals(10, server.requestCount)
            }
        }

    @Test(timeout = 10_000)
    fun `fetch of a never-responding server returns null inside the three second budget`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))

            val result = CardImageFetcher(OkHttpClient(), systemDns).fetch("http://localhost:${server.port}/hang")

            assertNull(result)
            assertEquals(1, server.requestCount)
        }
    }
}

/*
 * Logic Verified: under the production default DNS an IP-literal URL (even with a permissive
 * injected resolver) and a loopback hostname return null with zero requests reaching the
 * server, and malformed/userinfo/non-http inputs return null without throwing; through the
 * dns seam the fetcher returns exact bytes for jpeg/png/webp declared+magic matches, rejects
 * declared-versus-magic mismatches, svg/text declarations, empty bodies and 404/500 statuses,
 * accepts a body of exactly 512 KiB while rejecting a larger declared Content-Length and a
 * larger streamed body, follows same-host redirects (relative and absolute) up to three hops
 * and refuses a fourth redirect, a cross-host target and an IP-literal target, and returns
 * null within the 3 s budget for a never-responding server (@Test timeout 10 s).
 * Bugs Documented: none (no production defect found while writing these tests).
 * Fakes Updated: MockWebServer plus a pass-through test Dns via the production dns seam.
 * Review Status: pending dedicated test review.
 */
