package com.bydmate.app.agent.poi

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * Brave place diagnostic line (D5.6): one line per lookup carries the source bucket and
 * `with_phone=<k>/<n>` counts only — never a business name or a phone value. Robolectric only
 * for the existing [ShadowLog] capture seam, mirroring `OverpassPoiClientTest`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class BravePlacePoiClientLogTest {

    private lateinit var server: MockWebServer
    private lateinit var client: BravePlacePoiClient

    @Before
    fun setup() {
        ShadowLog.clear()
        server = MockWebServer()
        server.start()
        client = BravePlacePoiClient(OkHttpClient(), PoiSearchCache()).also {
            it.endpoint = server.url("/res/v1/local/place_search").toString()
        }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `place search log carries the results bucket and with_phone count without values`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"results":[""" +
                    """{"id":"a","title":"SecretCafeName","coordinates":[52.0,5.0],""" +
                    """"contact":{"telephone":"+31 20 555 4242"}},""" +
                    """{"id":"b","title":"SecondSecretName","coordinates":[52.01,5.0]}]}""",
            ),
        )

        val places = client.placeSearch("key", BravePlaceQuery(query = "cafe")).getOrThrow()

        assertEquals(2, places.size)
        val lines = ShadowLog.getLogsForTag("BravePlacePoi").map { it.msg }
        assertTrue(
            "bucket and count belong on the diagnostics line: $lines",
            lines.any { it.contains("bucket=results") && it.contains("with_phone=1/2") },
        )
        assertTrue(
            "no business name or phone value may be logged: $lines",
            lines.none { it.contains("SecretCafeName") || it.contains("SecondSecretName") || it.contains("555 4242") },
        )
    }

    @Test
    fun `empty results log names the fallback bucket it read`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"results":[],"addresses":[{"pois":[""" +
                    """{"id":"a","title":"AddressSecretName","coordinates":[52.0,5.0]}]}]}""",
            ),
        )

        val places = client.placeSearch("key", BravePlaceQuery(query = "cafe")).getOrThrow()

        assertEquals(1, places.size)
        val lines = ShadowLog.getLogsForTag("BravePlacePoi").map { it.msg }
        assertTrue(
            "fallback bucket must be named: $lines",
            lines.any { it.contains("bucket=addresses") && it.contains("with_phone=0/1") },
        )
        assertTrue(lines.none { it.contains("AddressSecretName") })
    }
}
