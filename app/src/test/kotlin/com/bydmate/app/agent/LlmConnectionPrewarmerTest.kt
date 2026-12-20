package com.bydmate.app.agent

import com.bydmate.app.data.remote.OpenRouterClient
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B5: push-to-talk LLM connection prewarm (`LlmConnectionPrewarmer`). The HEAD itself is
 * pinned by `HttpPrewarmTest`; here the contract is the resolver/client wiring:
 * warm only a fully configured primary, never throw into the voice path, and propagate
 * cancellation without firing the request.
 */
class LlmConnectionPrewarmerTest {

    private val connection = LlmConnection(
        id = LlmConnectionResolver.ID_CUSTOM,
        label = "Custom",
        baseUrl = "https://example.test/v1",
        apiKey = "k",
        model = "m",
    )

    private fun resolverReturning(primary: LlmConnection?): LlmConnectionResolver =
        mockk<LlmConnectionResolver>().also { resolver ->
            coEvery { resolver.primary() } returns primary
        }

    @Test
    fun `prewarm warms the primary connection base url exactly once`() = runTest {
        val client = mockk<OpenRouterClient>(relaxed = true)
        val resolver = mockk<LlmConnectionResolver>()
        coEvery { resolver.primary() } returns connection
        val prewarmer = LlmConnectionPrewarmer(resolver, client)

        prewarmer.prewarm()

        verify(exactly = 1) { client.prewarm(connection.baseUrl) }
        coVerify(exactly = 1) { resolver.primary() }
    }

    @Test
    fun `prewarm is a no-op without a configured connection`() = runTest {
        val client = mockk<OpenRouterClient>(relaxed = true)
        val prewarmer = LlmConnectionPrewarmer(resolverReturning(null), client)

        prewarmer.prewarm()

        verify(exactly = 0) { client.prewarm(any()) }
    }

    @Test
    fun `a failed settings lookup skips the warmup without throwing`() = runTest {
        val client = mockk<OpenRouterClient>(relaxed = true)
        val resolver = mockk<LlmConnectionResolver>()
        coEvery { resolver.primary() } throws RuntimeException("settings unavailable")
        val prewarmer = LlmConnectionPrewarmer(resolver, client)

        prewarmer.prewarm() // must complete normally: failures never reach the voice path

        verify(exactly = 0) { client.prewarm(any()) }
    }

    @Test
    fun `a failed enqueue is swallowed`() = runTest {
        val client = mockk<OpenRouterClient>(relaxed = true)
        every { client.prewarm(any()) } throws RuntimeException("enqueue failed")
        val prewarmer = LlmConnectionPrewarmer(resolverReturning(connection), client)

        prewarmer.prewarm() // must complete normally

        verify(exactly = 1) { client.prewarm(connection.baseUrl) }
    }

    @Test
    fun `cancellation from the lookup propagates and no request fires`() = runTest {
        val client = mockk<OpenRouterClient>(relaxed = true)
        val resolver = mockk<LlmConnectionResolver>()
        coEvery { resolver.primary() } throws CancellationException("scope gone")
        val prewarmer = LlmConnectionPrewarmer(resolver, client)

        val thrown: CancellationException? = try {
            prewarmer.prewarm()
            null
        } catch (e: CancellationException) {
            e
        }

        assertTrue("CancellationException must propagate, not be swallowed: $thrown", thrown != null)
        verify(exactly = 0) { client.prewarm(any()) }
    }

    @Test
    fun `cancelling during the lookup prevents the request`() = runTest {
        val client = mockk<OpenRouterClient>(relaxed = true)
        val resolver = mockk<LlmConnectionResolver>()
        coEvery { resolver.primary() } coAnswers {
            delay(Long.MAX_VALUE).let { connection }
        }
        val prewarmer = LlmConnectionPrewarmer(resolver, client)

        val job = launch { prewarmer.prewarm() }
        testScheduler.runCurrent() // let the lookup actually suspend before cancelling
        job.cancel()
        job.join()

        assertTrue(job.isCancelled)
        verify(exactly = 0) { client.prewarm(any()) }
    }

    @Test
    fun `cancelling between the lookup and the enqueue fires nothing`() = runTest {
        val client = mockk<OpenRouterClient>(relaxed = true)
        val resolver = mockk<LlmConnectionResolver>()
        lateinit var job: Job
        coEvery { resolver.primary() } coAnswers {
            job.cancel() // the cancel lands after the lookup, before the HEAD is enqueued
            connection
        }
        val prewarmer = LlmConnectionPrewarmer(resolver, client)

        job = launch { prewarmer.prewarm() }
        job.join()

        assertTrue(job.isCancelled)
        verify(exactly = 0) { client.prewarm(any()) }
    }
}
