package com.bydmate.app.voice.online

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** The hedged second attempt of [SttTransport]. Real time: OkHttp runs on its own threads. */
class SttTransportTest {

    private val server = MockWebServer()

    @After
    fun tearDown() = server.shutdown()

    private fun request() = Request.Builder()
        .url(server.url("/stt"))
        .post("audio".toRequestBody("text/plain".toMediaType()))
        .build()

    @Test
    fun `a silent first attempt is sent again after the hedge delay and the answer wins`() = runBlocking {
        server.start()
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.enqueue(MockResponse().setBody("second"))
        val stats = SttRequestStats()

        val body = kotlinx.coroutines.withContext(stats) {
            SttTransport(OkHttpClient(), hedgeDelayMs = 150).post(request(), "STT")
        }

        assertEquals("second", body)
        assertEquals(2, server.requestCount)
        assertEquals(2, stats.attempts)
    }

    @Test
    fun `an HTTP error before the hedge delay is not sent again`() = runBlocking {
        server.start()
        server.enqueue(MockResponse().setResponseCode(503))

        val failure = runCatching {
            SttTransport(OkHttpClient(), hedgeDelayMs = 5_000).post(request(), "STT")
        }.exceptionOrNull()

        assertEquals(503, (failure as SttHttpException).code)
        assertEquals(1, server.requestCount)
    }

    // HTTP/2, because there cancelling a call only resets its stream: the connection stays pooled.
    @Test
    fun `after the second attempt wins, the next request does not reuse the silent connection`() = runBlocking {
        server.protocols = listOf(Protocol.H2_PRIOR_KNOWLEDGE)
        server.start()
        server.enqueue(MockResponse().setHeadersDelay(5, TimeUnit.SECONDS).setBody("too late"))
        server.enqueue(MockResponse().setBody("second"))
        server.enqueue(MockResponse().setBody("third"))
        val firstSocket = AtomicReference<Socket?>()
        val http = OkHttpClient.Builder()
            .protocols(listOf(Protocol.H2_PRIOR_KNOWLEDGE))
            .addNetworkInterceptor { chain ->
                firstSocket.compareAndSet(null, chain.connection()!!.socket())
                chain.proceed(chain.request())
            }
            .build()
        val transport = SttTransport(http, hedgeDelayMs = 150)

        assertEquals("second", transport.post(request(), "STT"))
        // The socket is closed off the caller's thread.
        val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (!firstSocket.get()!!.isClosed && System.nanoTime() < deadlineNs) delay(10)
        assertTrue("the silent connection is closed", firstSocket.get()!!.isClosed)
        assertEquals("third", transport.post(request(), "STT"))

        server.takeRequest()
        server.takeRequest()
        assertEquals("the third request opened its own connection", 0, server.takeRequest().sequenceNumber)
    }
}
