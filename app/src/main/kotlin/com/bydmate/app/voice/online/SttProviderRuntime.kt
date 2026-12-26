package com.bydmate.app.voice.online

import com.bydmate.app.data.remote.HttpPrewarm
import com.bydmate.app.voice.VoiceLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Connection
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.EventListener
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * One online speech-recognition client bound to its catalog provider id. Implementations own
 * their key check, non-blocking readiness cache and transcription call so adding a provider is
 * a catalog entry plus one client registration, not branches in every caller.
 */
interface OnlineSttClient {
    /** Stable provider id matching a [SttProviderCatalog] entry. */
    val providerId: String

    /**
     * Non-blocking availability cache read while picking the engine key. Updated by
     * [configured] and by each transcription attempt; never triggers I/O itself.
     */
    val lastKnownConfigured: Boolean

    /**
     * Live key probe for this provider. Performs the connection lookup and updates
     * [lastKnownConfigured] before returning.
     */
    suspend fun configured(): Boolean

    /** Opens a connection to the provider ahead of the first phrase; no request without a key. */
    suspend fun prewarm() {}

    /**
     * Transcribes [samples] with [model] at [sampleRate]; null, blank, or a catalog pseudo-model
     * means the provider's own default for [language]. Returns failure on network, HTTP, parse,
     * or missing-connection errors; callers fall back using that failure.
     */
    suspend fun transcribe(
        samples: FloatArray,
        sampleRate: Int,
        language: VoiceLanguage,
        model: String? = null,
    ): Result<String>
}

/**
 * Single provider-id → (configured, ready, transcribe) lookup table built from the registered
 * [OnlineSttClient]s. The cloud engine policy and DI wiring read only this table.
 */
internal class SttProviderRuntime(clients: List<OnlineSttClient>) {
    private val byId: Map<String, OnlineSttClient> = clients.associateBy { it.providerId }

    suspend fun configured(providerId: String): Boolean =
        byId[providerId]?.configured() == true

    fun ready(providerId: String): Boolean =
        byId[providerId]?.lastKnownConfigured == true

    suspend fun prewarm(providerId: String) {
        byId[providerId]?.prewarm()
    }

    suspend fun transcribe(
        providerId: String,
        model: String,
        samples: FloatArray,
        sampleRate: Int,
        language: VoiceLanguage,
    ): Result<String> =
        byId[providerId]?.transcribe(samples, sampleRate, language, model)
            ?: Result.failure(IllegalArgumentException("unknown STT provider $providerId"))
}

/**
 * What one recognition request cost, for the per-phrase log line. The caller puts an instance in
 * the coroutine context; the client that serves the request fills it in.
 */
internal class SttRequestStats : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<SttRequestStats>

    @Volatile var provider: String = "none"
    @Volatile var model: String = ""
    /** HTTP requests sent for the phrase. */
    @Volatile var attempts: Int = 0
    /** True when the answering request went over an already open connection. */
    @Volatile var isConnectionReused: Boolean = false
}

/** The STT server answered with a non-2xx status. [body] is read to recognise a refused request
 *  field and must not be logged. */
internal class SttHttpException(message: String, val code: Int, val body: String) : IOException(message)

/**
 * HTTP transport of one STT client. A request still unanswered after [hedgeDelayMs] is sent a
 * second time over a new connection, because a pooled connection that died in a tunnel or a
 * network switch otherwise stalls until the timeout; the first success wins and the other call is
 * cancelled. Both together stay within [CALL_TIMEOUT_SEC]. When the second attempt answers and the
 * first never did, the first one's connection is closed so no later request uses it.
 */
internal class SttTransport(http: OkHttpClient, private val hedgeDelayMs: Long = HEDGE_DELAY_MS) {
    private val pooled = http.newBuilder().callTimeout(CALL_TIMEOUT_SEC, TimeUnit.SECONDS).build()

    // Its own pool and dispatcher: the second attempt neither uses the stalled connection nor queues
    // behind the stalled calls of the per-host limit. Idle connections go after a second; a pool
    // that keeps none closes an HTTP/2 socket before a short answer has been read.
    private val fresh = http.newBuilder()
        .connectionPool(ConnectionPool(1, 1, TimeUnit.SECONDS))
        .dispatcher(Dispatcher())
        .callTimeout(TimeUnit.SECONDS.toMillis(CALL_TIMEOUT_SEC) - hedgeDelayMs, TimeUnit.MILLISECONDS)
        .build()

    /**
     * Opens a pooled connection to [url]'s host, unless [alreadyWarmedUrl] names the same host
     * (the LLM prewarm then covers it: the pool is shared).
     */
    fun prewarm(url: String, alreadyWarmedUrl: String?) {
        val host = url.toHttpUrlOrNull()?.host ?: return
        if (alreadyWarmedUrl?.toHttpUrlOrNull()?.host == host) return
        HttpPrewarm.fire(pooled, url)
    }

    /**
     * Sends [request] and returns the response body.
     *
     * @throws SttHttpException on a non-2xx answer, with "[label] HTTP <code>" as its message.
     * @throws IOException when no answer arrived in time.
     */
    suspend fun post(request: Request, label: String): String = coroutineScope {
        val firstProbe = ConnectProbe()
        val first = async { attempt(pooled, request, label, firstProbe) }
        val early = withTimeoutOrNull(hedgeDelayMs) { first.await() }
        early?.getOrThrow() ?: run {
            val second = async { attempt(fresh, request, label, ConnectProbe()) }
            hedge(first, second, firstProbe).getOrThrow()
        }
    }

    private suspend fun hedge(
        first: Deferred<Result<String>>,
        second: Deferred<Result<String>>,
        firstProbe: ConnectProbe,
    ): Result<String> {
        val (done, other) = select {
            first.onAwait { it to second }
            second.onAwait { it to first }
        }
        if (done.isSuccess) {
            other.cancel()
            if (other === first) retire(firstProbe.connection)
            return done
        }
        val later = other.await()
        if (later.isSuccess) {
            if (other === second && done.exceptionOrNull() !is SttHttpException) retire(firstProbe.connection)
            return later
        }
        // Of two failures the server's own answer says more than a timeout.
        return listOf(done, later).firstOrNull { it.exceptionOrNull() is SttHttpException } ?: done
    }

    // Cancelling an HTTP/2 call only resets its stream and evictAll() drops only idle connections,
    // so a dead one would stay pooled. Closing its socket makes the pool discard it; OkHttp retries
    // the other calls that shared it. Not awaited: closing a dead TLS socket can block.
    private fun retire(connection: Connection?) {
        pooled.connectionPool.evictAll()
        val socket = connection?.socket() ?: return
        Dispatchers.IO.asExecutor().execute { runCatching { socket.close() } }
    }

    private suspend fun attempt(
        client: OkHttpClient,
        request: Request,
        label: String,
        probe: ConnectProbe,
    ): Result<String> {
        val stats = currentCoroutineContext()[SttRequestStats]
        stats?.let { it.attempts++ }
        var refusal: SttHttpException? = null
        val result = runCatching {
            client.newBuilder().eventListener(probe).build().awaitCall(request) { response ->
                val body = runCatching { response.peekBody(MAX_ERROR_BODY_BYTES).string() }.getOrDefault("")
                val message = "$label HTTP ${response.code}"
                refusal = SttHttpException(message, response.code, body)
                message
            }
        }.onFailure { if (it is CancellationException) throw it }
        stats?.isConnectionReused = !probe.hasConnected
        return refusal?.let { Result.failure(it) } ?: result
    }

    private class ConnectProbe : EventListener() {
        @Volatile var hasConnected = false
            private set

        /** The connection the call used last; null when it never got one. */
        @Volatile var connection: Connection? = null
            private set

        override fun connectionAcquired(call: okhttp3.Call, connection: Connection) {
            this.connection = connection
        }

        override fun connectStart(call: okhttp3.Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
            hasConnected = true
        }
    }

    companion object {
        /** Per-phrase wall-clock cap, so a stalled upload cannot hang the continuous session. */
        const val CALL_TIMEOUT_SEC = 10L
        private const val HEDGE_DELAY_MS = 4_000L
        private const val MAX_ERROR_BODY_BYTES = 4_096L
    }
}
