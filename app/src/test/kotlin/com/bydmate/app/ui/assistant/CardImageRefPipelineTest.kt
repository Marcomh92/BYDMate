package com.bydmate.app.ui.assistant

import android.content.Context
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.agent.BraveSearchClient
import com.bydmate.app.agent.ExaSearchClient
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.assistant.capabilities.web.WebSearchTool
import com.bydmate.app.assistant.cards.CardStager
import com.bydmate.app.assistant.cards.CardValidation
import com.bydmate.app.assistant.cards.CardValidator
import com.bydmate.app.assistant.cards.EntityCard
import com.bydmate.app.assistant.cards.EntityCardFactory
import com.bydmate.app.assistant.cards.ImageRefStore
import com.bydmate.app.assistant.cards.InfoCard
import com.bydmate.app.assistant.cards.ShowCardTool
import com.bydmate.app.assistant.cards.ShowInfoTool
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.fakes.ScopeFixture
import com.bydmate.app.assistant.fakes.Section5Fixtures
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.ports.PlaceRecord
import com.bydmate.app.assistant.services.WebSearchService
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.repository.SettingsRepository
import io.mockk.coEvery
import io.mockk.mockk
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * End-to-end image-ref pipeline (D4 / item 3 / I3): one shared [ImageRefStore] instance is the
 * producer store inside the real [WebSearchService] behind [WebSearchTool], the constructor
 * store of both card tools, the [CardValidator] store, and the [CardImageLoader] store - the
 * direct-construction equivalent of the Hilt `@Singleton` wiring verified by the I3 review.
 * The Brave backend and its key are fakes; the image bytes come from a loopback
 * MockWebServer reached only through the injected test [Dns]. No case asserts a raw image or
 * page URL in any model-facing JSON: the first case feeds the Brave blank-title substitution
 * (title equal to the page URL), which must fall back to the page host.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class CardImageRefPipelineTest {

    /** Identity resolver for tests only: hands OkHttp the system addresses (loopback here). */
    private val systemDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = Dns.SYSTEM.lookup(hostname)
    }

    private data class ProducedRef(
        val store: ImageRefStore,
        val ref: String,
        val searchJson: String,
        val imageUrl: String,
    )

    private suspend fun produceRef(server: MockWebServer, pageUrl: String, title: String): ProducedRef {
        val store = ImageRefStore()
        val imageUrl = "http://localhost:${server.port}/cat.png"
        val settings = mockk<SettingsRepository>()
        val brave = mockk<BraveSearchClient>()
        coEvery { settings.getString(SettingsRepository.KEY_BRAVE_API_KEY, "") } returns FAKE_BRAVE_KEY
        val body = """{"results":[{"title":"$title","url":"$pageUrl","image":"$imageUrl"}]}"""
        coEvery { brave.imageSearch(any(), any(), any()) } returns Result.success(body)
        val context: Context = ApplicationProvider.getApplicationContext()
        val service = WebSearchService(
            settings,
            brave,
            mockk<ExaSearchClient>(),
            mockk<LlmConnectionResolver>(),
            mockk<OpenRouterClient>(),
            context,
            store,
        )
        val tool = WebSearchTool(service)
        val result = tool.execute(
            validatedArgs(tool, """{"query":"cats","kind":"image"}"""),
            ScopeFixture().context(),
        )
        assertEquals("results", result.status)
        val ref = JSONObject(result.json).getJSONArray("results").getJSONObject(0).getString("image_ref")
        return ProducedRef(store, ref, result.json, imageUrl)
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

    private fun assertNoRawUrl(field: String, value: String, vararg rawUrls: String) {
        assertFalse("$field must not contain a scheme: $value", value.contains("://"))
        assertFalse("$field must not contain http: $value", value.contains("http"))
        for (raw in rawUrls) {
            assertFalse("$field must not leak a raw url: $value", value.contains(raw))
        }
    }

    private fun putPlace(scope: ScopeFixture, record: PlaceRecord): Entity.Place {
        val ref = scope.entities.allocate(EntityKind.PLACE)
        val entity = Entity.Place(
            ref = ref,
            level = EntityLevel.DETAIL,
            provenance = Provenance("place_details", "fake-places", scope.turnId),
            name = record.name,
            address = record.address,
            lat = record.lat,
            lon = record.lon,
            phone = record.phone,
            hours = record.hours,
            openNow = record.openNow,
            closesAt = record.closesAt,
            opensAt = record.opensAt,
            distanceKm = record.distanceKm,
            travelMin = record.travelMin,
            providerId = record.providerId,
        )
        scope.entities.put(entity)
        return entity
    }

    @Test(timeout = 15_000)
    fun `produced opaque ref stages info card and loads ready through the shared store`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val pageUrl = "https://example.com/cat-page"
            // Title equal to the page URL (the Brave blank-title substitution) attacks the
            // raw-URL leak: the model-facing title must fall back to the page host.
            val produced = produceRef(server, pageUrl, title = pageUrl)
            assertEquals("i1", produced.ref)
            assertTrue("ref is opaque i<n>: ${produced.ref}", produced.ref.matches(Regex("i\\d+")))
            assertNoRawUrl("search result", produced.searchJson, produced.imageUrl, pageUrl)
            assertEquals("image search registers without fetching the image", 0, server.requestCount)
            val entry = checkNotNull(produced.store.resolve(produced.ref))
            assertEquals(produced.imageUrl, entry.url)
            assertEquals("example.com", entry.title)
            val item = JSONObject(produced.searchJson).getJSONArray("results").getJSONObject(0)
            assertEquals(produced.ref, item.getString("image_ref"))
            assertFalse("camelCase imageRef must not be emitted", item.has("imageRef"))
            assertFalse("no raw url key reaches the model", item.has("url"))
            assertFalse("no raw image key reaches the model", item.has("image"))

            val scope = ScopeFixture()
            val stager = CardStager().apply { startTurn() }
            val infoTool = ShowInfoTool(imageRefs = produced.store)
            val stagedResult = infoTool.execute(
                validatedArgs(infoTool, """{"title":"Cat","image_ref":"${produced.ref}"}"""),
                scope.context(stager = stager),
            )
            assertEquals("staged", stagedResult.status)
            assertNoRawUrl("show_info result", stagedResult.json, produced.imageUrl, pageUrl)
            val staged = stager.stagedCards().single() as InfoCard
            assertEquals(produced.ref, staged.imageRef)
            assertEquals(produced.ref, staged.imageRefOrNull())
            val validated = CardValidator.validate(staged, produced.store) as CardValidation.Valid
            assertEquals(produced.ref, (validated.card as InfoCard).imageRef)

            server.enqueue(
                MockResponse().setHeader("Content-Type", "image/png")
                    .setBody(Buffer().write(syntheticPngBytes(64, 48))),
            )
            val state = CardImageLoader(produced.store, OkHttpClient(), systemDns).load(produced.ref)
            assertTrue("shared-store loader resolves the produced ref: $state", state is CardImageState.Ready)
            val ready = state as CardImageState.Ready
            assertEquals("example.com", ready.description)
            assertEquals(64, ready.bitmap.width)
            assertEquals(48, ready.bitmap.height)
            assertEquals(1, server.requestCount)
            assertEquals("/cat.png", checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)).path)
        }
    }

    @Test
    fun `produced ref stages entity card while tampered refs are rejected`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val produced = produceRef(server, "https://example.com/cat-page", title = "Sleeping cat")
            val scope = ScopeFixture()
            val place = putPlace(scope, Section5Fixtures.ahDamrak)
            val stager = CardStager().apply { startTurn() }
            val ctx = scope.context(stager = stager)
            val tool = ShowCardTool(factory = EntityCardFactory(), imageRefs = produced.store)

            val result = tool.execute(
                validatedArgs(tool, """{"ref":"${place.ref.value}","image_ref":"${produced.ref}"}"""),
                ctx,
            )
            assertEquals("staged", result.status)
            val staged = stager.stagedCards().single() as EntityCard
            assertEquals(produced.ref, staged.imageRef)
            assertEquals(produced.ref, staged.imageRefOrNull())

            // Unknown shape-valid, the registered raw URL itself, a data: SVG, an svg-shaped
            // suffix and an oversize ref all fail the whitelist with the pinned hint.
            val tampered = listOf(
                "i999",
                produced.imageUrl,
                "data:image/svg+xml;base64,AAAA",
                "i1.svg",
                "i" + "9".repeat(24),
            )
            for (bad in tampered) {
                val validation = CardValidator.validate(staged.copy(imageRef = bad), produced.store)
                assertTrue("ref <$bad> must be invalid: $validation", validation is CardValidation.Invalid)
                assertEquals("image ref not found", (validation as CardValidation.Invalid).hint)
            }

            val rejected = tool.execute(
                validatedArgs(tool, """{"ref":"${place.ref.value}","image_ref":"i999"}"""),
                ctx,
            )
            assertEquals("invalid_args", rejected.status)
            assertEquals("image ref not found", rejected.hint)
            assertEquals("a rejected show_card stages nothing new", 1, stager.stagedCards().size)
        }
    }

    @Test(timeout = 15_000)
    fun `loader and validator reject the produced ref for a foreign or cleared store`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val produced = produceRef(server, "https://example.com/cat-page", title = "Sleeping cat")
            assertNotNull("the producing store resolves its ref", produced.store.resolve(produced.ref))

            val foreignLoader = CardImageLoader(ImageRefStore(), OkHttpClient(), systemDns)
            assertEquals(CardImageState.Unavailable, foreignLoader.load(produced.ref))
            assertEquals(CardImageState.Unavailable, foreignLoader.load("i999"))
            assertEquals("a foreign store instance sends no request", 0, server.requestCount)

            produced.store.clear()
            assertNull(produced.store.resolve(produced.ref))
            val clearedLoader = CardImageLoader(produced.store, OkHttpClient(), systemDns)
            assertEquals(CardImageState.Unavailable, clearedLoader.load(produced.ref))
            assertEquals("a cleared store sends no request", 0, server.requestCount)
            val validation = CardValidator.validate(
                InfoCard(id = "k1", title = "Cat", imageRef = produced.ref),
                produced.store,
            )
            assertTrue("a cleared ref fails validation: $validation", validation is CardValidation.Invalid)
            assertEquals("image ref not found", (validation as CardValidation.Invalid).hint)
        }
    }

    @Test(timeout = 15_000)
    fun `valid staged ref loads unavailable when the fetched body breaks the allowlist`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val produced = produceRef(server, "https://example.com/cat-page", title = "Sleeping cat")
            val scope = ScopeFixture()
            val stager = CardStager().apply { startTurn() }
            val infoTool = ShowInfoTool(imageRefs = produced.store)
            val stagedResult = infoTool.execute(
                validatedArgs(infoTool, """{"title":"Cat","image_ref":"${produced.ref}"}"""),
                scope.context(stager = stager),
            )
            assertEquals("staged", stagedResult.status)
            val staged = stager.stagedCards().single() as InfoCard
            assertTrue(
                "the card is valid before the fetch gate runs",
                CardValidator.validate(staged, produced.store) is CardValidation.Valid,
            )

            server.enqueue(
                MockResponse().setHeader("Content-Type", "image/svg+xml")
                    .setBody("<svg xmlns='http://www.w3.org/2000/svg'></svg>"),
            )
            val state = CardImageLoader(produced.store, OkHttpClient(), systemDns).load(produced.ref)
            assertEquals(
                "an svg body is outside the type allowlist even for a valid ref",
                CardImageState.Unavailable,
                state,
            )
            assertEquals(1, server.requestCount)
        }
    }

    private companion object {
        const val FAKE_BRAVE_KEY: String = "test-brave-key"
    }
}

/*
 * Logic Verified: a real WebSearchService behind WebSearchTool registers a Brave image result
 * whose title equals the page URL in one shared ImageRefStore and exposes only the opaque
 * i<n> ref (snake_case image_ref, no url/image keys, no scheme/host/raw URL anywhere in the
 * search or show_info JSON, zero fetches during search); that ref stages an InfoCard through
 * ShowInfoTool and an EntityCard through ShowCardTool with the same store instance, passes
 * CardValidator, and resolves in a CardImageLoader over the same store to a Ready bitmap
 * (sanitized host description, one bounded request to the registered path); tampered refs
 * (unknown, the raw registered URL, data: SVG, svg-suffixed, oversize) are rejected by the
 * validator and by show_card with the pinned hint; a loader or validator bound to a foreign
 * or cleared store rejects the produced ref without any request; and a valid staged ref whose
 * server body is SVG loads Unavailable through the fetcher allowlist.
 * Gaps: the Hilt @Singleton binding itself is not exercised (no Hilt test harness exists; the
 * I3 review verified the generated component) - this suite pins the same-instance contract by
 * direct construction. Compose slot rendering and the Loading state are not asserted (no pure
 * JVM seam); the loader Ready/Unavailable states are the fetch/render-state contract. The
 * 3 s / 512 KB bounds are pinned by CardImageFetcherTest; here the shared fetcher is exercised
 * only through the loader.
 * Bugs Documented: none (no production defect found while writing these tests).
 * Fakes Updated: none - reused MockWebServer, the Dns seam, MockK Brave/settings fakes, real
 * ImageRefStore/CardStager/EntityStore (ScopeFixture) and Section5Fixtures.
 * Review Status: pending dedicated test review.
 */
