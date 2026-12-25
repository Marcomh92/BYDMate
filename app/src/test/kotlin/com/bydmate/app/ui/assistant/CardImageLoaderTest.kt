package com.bydmate.app.ui.assistant

import android.graphics.Bitmap
import com.bydmate.app.assistant.cards.CardAction
import com.bydmate.app.assistant.cards.ConfirmationAction
import com.bydmate.app.assistant.cards.ConfirmationCard
import com.bydmate.app.assistant.cards.ConfirmationCardButton
import com.bydmate.app.assistant.cards.EntityCard
import com.bydmate.app.assistant.cards.EntityCardButton
import com.bydmate.app.assistant.cards.EntityCardSubject
import com.bydmate.app.assistant.cards.ImageRefStore
import com.bydmate.app.assistant.cards.InfoCard
import com.bydmate.app.assistant.cards.ListCard
import com.bydmate.app.assistant.cards.ListCardRow
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.SensitiveActionKind
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * [CardImageLoader] outcome mapping: unknown, blank, cleared and guard-refused refs resolve to
 * [CardImageState.Unavailable] (repeatedly, without leaking flights); through the loader's
 * `dns` seam a registered image loads to [CardImageState.Ready] with a sanitized description,
 * is served from the in-memory LRU on the second load, shares one flight between concurrent
 * callers, and resolves waiters to Unavailable when the leader is cancelled (a later load
 * starts a fresh flight). Runs under Robolectric so the real PNG bytes decode. The loopback
 * MockWebServer is reached only via the injected test resolver; the production default
 * (`publicOnlyDns`) is exercised by the refused-url case and CardImageFetcherTest.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class CardImageLoaderTest {

    /** Identity resolver for tests only: hands OkHttp the system addresses (loopback here). */
    private val systemDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = Dns.SYSTEM.lookup(hostname)
    }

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
    fun `unknown and blank refs load as unavailable`() = runBlocking {
        val loader = CardImageLoader(ImageRefStore(), OkHttpClient())

        for (ref in listOf("i999", "", "   ")) {
            assertEquals("ref '$ref'", CardImageState.Unavailable, loader.load(ref))
        }
    }

    @Test
    fun `a cleared ref loads as unavailable`() = runBlocking {
        val store = ImageRefStore()
        checkNotNull(store.register("https://example.com/cat.jpg", title = "Cat"))
        val loader = CardImageLoader(store, OkHttpClient())

        store.clear()

        assertEquals(CardImageState.Unavailable, loader.load("i1"))
    }

    @Test(timeout = 15_000)
    fun `refs bound to refused urls load as unavailable twice without leaking flights`() = runBlocking {
        // IP literals are refused syntactically; localhost is refused by the default
        // publicOnlyDns before connecting. A second load starts a fresh flight and is refused
        // again, proving failed loads are neither cached nor stuck in the flight map.
        val refused = listOf("http://127.0.0.1:9/cat.jpg", "http://localhost:9/cat.jpg")
        for (url in refused) {
            val store = ImageRefStore()
            checkNotNull(store.register(url, title = "Cat"))
            val loader = CardImageLoader(store, OkHttpClient())
            assertEquals("first load of $url", CardImageState.Unavailable, loader.load("i1"))
            assertEquals("second load of $url", CardImageState.Unavailable, loader.load("i1"))
        }
    }

    @Test
    fun `load returns ready cached image with trimmed title and null description for url-shaped titles`() =
        runBlocking {
            MockWebServer().use { server ->
                server.start()
                val store = ImageRefStore()
                val loader = CardImageLoader(store, OkHttpClient(), systemDns)
                val png = syntheticPngBytes(64, 48)
                val ref = checkNotNull(
                    store.register("http://localhost:${server.port}/cat.png", title = "  Cat  "),
                )
                server.enqueue(MockResponse().setHeader("Content-Type", "image/png").setBody(Buffer().write(png)))
                val first = loader.load(ref)
                assertTrue("first load is Ready", first is CardImageState.Ready)
                val ready = first as CardImageState.Ready
                assertEquals("Cat", ready.description)
                assertEquals(64, ready.bitmap.width)
                assertEquals(48, ready.bitmap.height)

                val second = loader.load(ref)
                assertTrue("second load is the cached Ready", second is CardImageState.Ready)
                assertEquals("the LRU serves the second load without a request", 1, server.requestCount)

                val urlShapedTitles = listOf("https://evil.example/x.png", "data:image/png;base64,x", "", "See https://x")
                for ((index, title) in urlShapedTitles.withIndex()) {
                    val variantRef = checkNotNull(
                        store.register("http://localhost:${server.port}/v$index.png", title = title),
                    )
                    server.enqueue(
                        MockResponse().setHeader("Content-Type", "image/png").setBody(Buffer().write(png)),
                    )
                    val state = loader.load(variantRef)
                    assertTrue("load for title '$title' is Ready", state is CardImageState.Ready)
                    assertEquals(
                        "description for title '$title'",
                        null,
                        (state as CardImageState.Ready).description,
                    )
                }
                assertEquals(1 + urlShapedTitles.size, server.requestCount)
            }
        }

    @Test(timeout = 15_000)
    fun `concurrent loads of one ref share a single flight and one request`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val store = ImageRefStore()
            val loader = CardImageLoader(store, OkHttpClient(), systemDns)
            val ref = checkNotNull(store.register("http://localhost:${server.port}/cat.png", title = "Cat"))
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "image/png")
                    .setBody(Buffer().write(syntheticPngBytes(32, 32)))
                    .setBodyDelay(1, TimeUnit.SECONDS),
            )

            val leader = async(Dispatchers.IO) { loader.load(ref) }
            assertNotNull("leader request reaches the server", server.takeRequest(5, TimeUnit.SECONDS))
            val waiter = async(Dispatchers.IO) { loader.load(ref) }

            assertTrue(leader.await() is CardImageState.Ready)
            assertTrue(waiter.await() is CardImageState.Ready)
            assertEquals("both callers shared one fetch", 1, server.requestCount)
        }
    }

    @Test(timeout = 15_000)
    fun `cancelling the leader resolves waiters unavailable and a later load refetches`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val store = ImageRefStore()
            val loader = CardImageLoader(store, OkHttpClient(), systemDns)
            val ref = checkNotNull(store.register("http://localhost:${server.port}/cat.png", title = "Cat"))
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))

            val leader = async(Dispatchers.IO) { loader.load(ref) }
            assertNotNull("leader request reaches the server", server.takeRequest(5, TimeUnit.SECONDS))
            val waiter = async(Dispatchers.IO) { loader.load(ref) }
            delay(250)
            leader.cancel()
            leader.join()
            assertTrue(leader.isCancelled)
            assertEquals(CardImageState.Unavailable, waiter.await())
            assertEquals(1, server.requestCount)

            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "image/png")
                    .setBody(Buffer().write(syntheticPngBytes(32, 32))),
            )
            assertTrue("a fresh load after cancellation succeeds", loader.load(ref) is CardImageState.Ready)
            assertEquals("the fresh load issued a new request", 2, server.requestCount)
        }
    }

    @Test(timeout = 15_000)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `loadFullscreen leaves the card cache alone and cached returns only the card bitmap`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val store = ImageRefStore()
            val loader = CardImageLoader(store, OkHttpClient(), systemDns)
            val ref = checkNotNull(store.register("http://localhost:${server.port}/cat.png", title = "Cat"))
            val png = syntheticPngBytes(1024, 512)
            repeat(3) {
                server.enqueue(MockResponse().setHeader("Content-Type", "image/png").setBody(Buffer().write(png)))
            }
            val bounds = PixelSize(1920, 1080)

            assertEquals(1024, loader.loadFullscreen(ref, bounds)?.width)
            assertNull("a fullscreen load is not cached", loader.cached(ref))

            val card = loader.load(ref) as CardImageState.Ready
            assertEquals("the card load fetches its own decode", 2, server.requestCount)
            assertEquals(800, card.bitmap.width)

            assertEquals(1024, loader.loadFullscreen(ref, bounds)?.width)
            assertSame("the card bitmap is not replaced", card.bitmap, loader.cached(ref))
            assertEquals(3, server.requestCount)
            assertNull("unknown ref", loader.cached("i999"))
        }
    }

    @Test(timeout = 15_000)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `loadFullscreen accepts images above the card byte cap up to 3 MB`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val store = ImageRefStore()
            val loader = CardImageLoader(store, OkHttpClient(), systemDns)
            val ref = checkNotNull(store.register("http://localhost:${server.port}/big.png", title = "Big"))
            // Bytes after the PNG end chunk are ignored by the decoder, so padding sets the size.
            val png = syntheticPngBytes(64, 48)
            for (size in listOf(3 * 1024 * 1024, 3 * 1024 * 1024 + 1)) {
                server.enqueue(
                    MockResponse().setHeader("Content-Type", "image/png").setBody(Buffer().write(png.copyOf(size))),
                )
            }

            assertEquals(64, loader.loadFullscreen(ref, PixelSize(1920, 1080))?.width)
            assertNull("over 3 MB", loader.loadFullscreen(ref, PixelSize(1920, 1080)))
        }
    }

    @Test(timeout = 15_000)
    fun `loadFullscreen refuses a private host, a cross-host redirect and wrong magic bytes`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            // Every name resolves to the test server, so only the guards can stop the other host.
            val anyNameDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByName("127.0.0.1"))
            }
            val store = ImageRefStore()
            val ref = checkNotNull(store.register("http://localhost:${server.port}/cat.png", title = "Cat"))
            val bounds = PixelSize(1920, 1080)
            val png = syntheticPngBytes(32, 32)
            val image = MockResponse().setHeader("Content-Type", "image/png").setBody(Buffer().write(png))

            assertNull("private host", CardImageLoader(store, OkHttpClient()).loadFullscreen(ref, bounds))
            assertEquals(0, server.requestCount)

            val loader = CardImageLoader(store, OkHttpClient(), anyNameDns)
            server.enqueue(
                MockResponse().setResponseCode(302)
                    .setHeader("Location", "http://other.example.com:${server.port}/x.png"),
            )
            server.enqueue(image)
            assertNull("cross-host redirect", loader.loadFullscreen(ref, bounds))
            assertEquals("the redirect target is not requested", 1, server.requestCount)

            // The queued image is still pending; consume it to prove the same loader can succeed.
            assertNotNull(loader.loadFullscreen(ref, bounds))
            server.enqueue(MockResponse().setHeader("Content-Type", "image/png").setBody("<html/>"))
            assertNull("wrong magic bytes", loader.loadFullscreen(ref, bounds))
            assertEquals(3, server.requestCount)
        }
    }

    @Test
    fun `imageRefOrNull exposes the ref only for info and entity cards`() {
        val ref = EntityRef.of(EntityKind.PLACE, 1)
        val info = InfoCard(id = "k1", title = "T", imageRef = "i7")
        val entity = EntityCard(
            id = "k2",
            subject = EntityCardSubject.PLACE,
            ref = ref,
            title = "T",
            buttons = listOf(EntityCardButton("Go", CardAction.Navigate(ref), primary = true)),
            imageRef = "i9",
        )
        val list = ListCard(id = "k3", title = "T", rows = listOf(ListCardRow.Option(1, "A")))
        val confirmation = ConfirmationCard(
            id = "k4",
            title = "T",
            buttons = listOf(ConfirmationCardButton("OK", ConfirmationAction.Cancel)),
            action = SensitiveActionKind.CALL,
            target = ActionTarget.Entity(ref),
        )

        assertEquals("i7", info.imageRefOrNull())
        assertEquals("i9", entity.imageRefOrNull())
        assertNull(list.imageRefOrNull())
        assertNull(confirmation.imageRefOrNull())
        // The projection is verbatim; blank-ref suppression lives in the budget/slot gates.
        assertEquals("  ", InfoCard(id = "k5", title = "T", imageRef = "  ").imageRefOrNull())
    }
}

/*
 * Logic Verified: unknown, blank and cleared refs and refs bound to an IP-literal or loopback
 * URL load as Unavailable, twice in a row for the refused URLs (failed loads are not cached and
 * leave no flight behind); through the dns seam a PNG load returns Ready with the decoded
 * bitmap size and the trimmed title as description, a second load is served from the LRU with
 * no new request, and URL-shaped/data/blank/containing-URL titles yield a null description;
 * two concurrent loads of one ref share one flight and one server request, and cancelling the
 * leader resolves the waiter to Unavailable after which a fresh load refetches and succeeds;
 * imageRefOrNull returns the ref verbatim for InfoCard and EntityCard and null otherwise.
 * The Loading slot state and the inline slot semantics rule remain Compose-only (no pure
 * helper in production) and are not unit-tested here.
 * Bugs Documented: none (no production defect found while writing these tests).
 * Fakes Updated: MockWebServer, pass-through test Dns via the production dns seam, real
 * ImageRefStore.
 * Review Status: pending dedicated test review.
 */
