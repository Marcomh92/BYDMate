package com.bydmate.app.agent

import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.FakeSettingsDao
import com.bydmate.app.data.remote.LlmHttpException
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.repository.SettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class LlmConnectionCheckTest {

    private val dao = FakeSettingsDao()
    private val settings = SettingsRepository(dao, mockk<LocalePreferences>(relaxed = true))
    private val resolver = LlmConnectionResolver(settings)
    private val client = mockk<OpenRouterClient>()
    private var now = 0L
    private val checker = LlmConnectionCheck(resolver, client, settings) { now }

    @Test
    fun `configured openrouter succeeds and stores Ok timestamp`() = runTest {
        dao.map[SettingsRepository.KEY_OPENROUTER_API_KEY] = "sk-or-test-key"
        dao.map[SettingsRepository.KEY_OPENROUTER_MODEL] = "openai/gpt-4o-mini"
        coEvery { client.chatRaw(any(), any(), any(), any(), any(), any(), any()) } returns
            Result.success(JSONObject("""{"content":"ok"}"""))
        now = 1000L

        val result = checker.check(LlmConnectionResolver.ID_OPENROUTER)

        assertTrue(result.isSuccess)
        assertEquals(CheckStatus.Ok(1000L), checker.status(LlmConnectionResolver.ID_OPENROUTER))
    }

    @Test
    fun `changing openrouter key invalidates status back to Unchecked`() = runTest {
        dao.map[SettingsRepository.KEY_OPENROUTER_API_KEY] = "sk-or-test-key"
        dao.map[SettingsRepository.KEY_OPENROUTER_MODEL] = "openai/gpt-4o-mini"
        coEvery { client.chatRaw(any(), any(), any(), any(), any(), any(), any()) } returns
            Result.success(JSONObject("""{"content":"ok"}"""))
        now = 1000L
        checker.check(LlmConnectionResolver.ID_OPENROUTER)

        settings.setString(SettingsRepository.KEY_OPENROUTER_API_KEY, "sk-or-changed-key")

        assertEquals(CheckStatus.Unchecked, checker.status(LlmConnectionResolver.ID_OPENROUTER))
    }

    @Test
    fun `changing openrouter model invalidates status back to Unchecked`() = runTest {
        dao.map[SettingsRepository.KEY_OPENROUTER_API_KEY] = "sk-or-test-key"
        dao.map[SettingsRepository.KEY_OPENROUTER_MODEL] = "openai/gpt-4o-mini"
        coEvery { client.chatRaw(any(), any(), any(), any(), any(), any(), any()) } returns
            Result.success(JSONObject("""{"content":"ok"}"""))
        now = 1000L
        checker.check(LlmConnectionResolver.ID_OPENROUTER)

        settings.setString(SettingsRepository.KEY_OPENROUTER_MODEL, "anthropic/claude-sonnet")

        assertEquals(CheckStatus.Unchecked, checker.status(LlmConnectionResolver.ID_OPENROUTER))
    }

    @Test
    fun `failure stores Failed timestamp and later success updates to Ok`() = runTest {
        dao.map[SettingsRepository.KEY_OPENROUTER_API_KEY] = "sk-or-test-key"
        dao.map[SettingsRepository.KEY_OPENROUTER_MODEL] = "openai/gpt-4o-mini"
        coEvery { client.chatRaw(any(), any(), any(), any(), any(), any(), any()) } returns
            Result.failure(RuntimeException("HTTP 401"))
        now = 2000L

        val failed = checker.check(LlmConnectionResolver.ID_OPENROUTER)

        assertTrue(failed.isFailure)
        assertEquals(CheckStatus.Failed(2000L), checker.status(LlmConnectionResolver.ID_OPENROUTER))

        coEvery { client.chatRaw(any(), any(), any(), any(), any(), any(), any()) } returns
            Result.success(JSONObject("""{"content":"ok"}"""))
        now = 3000L

        val recovered = checker.check(LlmConnectionResolver.ID_OPENROUTER)

        assertTrue(recovered.isSuccess)
        assertEquals(CheckStatus.Ok(3000L), checker.status(LlmConnectionResolver.ID_OPENROUTER))
    }

    @Test
    fun `checking google keeps openrouter status separate`() = runTest {
        dao.map[SettingsRepository.KEY_OPENROUTER_API_KEY] = "sk-or-test-key"
        dao.map[SettingsRepository.KEY_OPENROUTER_MODEL] = "openai/gpt-4o-mini"
        dao.map[SettingsRepository.KEY_GOOGLE_API_KEY] = "g-test-key"
        coEvery {
            client.chatRaw(LlmConnectionResolver.OPENROUTER_BASE_URL, any(), any(), any(), any(), any())
        } returns Result.success(JSONObject("""{"content":"ok"}"""))
        coEvery {
            client.chatRaw(LlmConnectionResolver.GOOGLE_BASE_URL, any(), any(), any(), any(), any())
        } returns Result.failure(RuntimeException("HTTP 403"))

        now = 1000L
        checker.check(LlmConnectionResolver.ID_OPENROUTER)
        now = 2000L
        checker.check(LlmConnectionResolver.ID_GOOGLE)

        assertEquals(CheckStatus.Ok(1000L), checker.status(LlmConnectionResolver.ID_OPENROUTER))
        assertEquals(CheckStatus.Failed(2000L), checker.status(LlmConnectionResolver.ID_GOOGLE))
    }

    @Test
    fun `unconfigured connection fails check without calling chatRaw and stays Unchecked`() = runTest {
        val result = checker.check(LlmConnectionResolver.ID_GOOGLE)

        assertTrue(result.isFailure)
        assertEquals(CheckStatus.Unchecked, checker.status(LlmConnectionResolver.ID_GOOGLE))
        coVerify(exactly = 0) { client.chatRaw(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `stored status setting never contains raw api key`() = runTest {
        dao.map[SettingsRepository.KEY_OPENROUTER_API_KEY] = "sk-or-test-key"
        dao.map[SettingsRepository.KEY_OPENROUTER_MODEL] = "openai/gpt-4o-mini"
        coEvery { client.chatRaw(any(), any(), any(), any(), any(), any(), any()) } returns
            Result.success(JSONObject("""{"content":"ok"}"""))
        now = 1000L

        checker.check(LlmConnectionResolver.ID_OPENROUTER)

        val otherValues = dao.map.filterKeys { it != SettingsRepository.KEY_OPENROUTER_API_KEY }.values
        assertTrue(otherValues.none { it.contains("sk-or-test-key") })
    }

    @Test
    fun `probe succeeds without writing any settings key`() = runTest {
        val conn = LlmConnection(
            id = LlmConnectionResolver.ID_OPENROUTER,
            label = "OpenRouter",
            baseUrl = LlmConnectionResolver.OPENROUTER_BASE_URL,
            apiKey = "sk-or-candidate",
            model = "openai/gpt-4o-mini",
        )
        coEvery { client.chatRaw(any(), any(), any(), any(), any(), any(), any()) } returns
            Result.success(JSONObject("""{"content":"ok"}"""))

        val result = checker.probe(conn)

        assertTrue(result.isSuccess)
        assertTrue(dao.map.isEmpty())
    }

    @Test
    fun `markChecked records Ok and Failed against stored values using clock`() = runTest {
        dao.map[SettingsRepository.KEY_OPENROUTER_API_KEY] = "sk-or-test-key"
        dao.map[SettingsRepository.KEY_OPENROUTER_MODEL] = "openai/gpt-4o-mini"

        now = 5000L
        checker.markChecked(LlmConnectionResolver.ID_OPENROUTER, true)
        assertEquals(CheckStatus.Ok(5000L), checker.status(LlmConnectionResolver.ID_OPENROUTER))

        now = 6000L
        checker.markChecked(LlmConnectionResolver.ID_OPENROUTER, false)
        assertEquals(CheckStatus.Failed(6000L), checker.status(LlmConnectionResolver.ID_OPENROUTER))
    }

    @Test
    fun `configured opencode go check probes the opencode endpoint with session headers`() = runTest {
        dao.map[SettingsRepository.KEY_OPENCODE_GO_API_KEY] = "oc-test-key"
        val headersSlot = slot<Map<String, String>>()
        coEvery {
            client.chatRaw(
                LlmConnectionResolver.OPENCODE_GO_BASE_URL,
                "oc-test-key",
                LlmConnectionResolver.DEFAULT_OPENCODE_GO_MODEL,
                any(),
                any(),
                any(),
                capture(headersSlot),
            )
        } returns Result.success(JSONObject("""{"content":"ok"}"""))
        now = 4000L

        val result = checker.check(LlmConnectionResolver.ID_OPENCODE_GO)

        assertTrue(result.isSuccess)
        assertEquals(CheckStatus.Ok(4000L), checker.status(LlmConnectionResolver.ID_OPENCODE_GO))
        val session = headersSlot.captured[LlmRequestHeaders.OPENCODE_GO_SESSION]
        assertTrue("probe must carry a fresh ses_ header, got $session", session!!.matches(Regex("ses_[0-9a-f]{32}")))
        assertTrue(headersSlot.captured[LlmRequestHeaders.USER_AGENT]!!.startsWith("BYDMate/"))
    }

    @Test
    fun `changing the opencode go key invalidates its check status`() = runTest {
        dao.map[SettingsRepository.KEY_OPENCODE_GO_API_KEY] = "oc-old"
        coEvery { client.chatRaw(any(), any(), any(), any(), any(), any(), any()) } returns
            Result.success(JSONObject("""{"content":"ok"}"""))
        now = 1000L
        checker.check(LlmConnectionResolver.ID_OPENCODE_GO)
        assertEquals(CheckStatus.Ok(1000L), checker.status(LlmConnectionResolver.ID_OPENCODE_GO))

        settings.setString(SettingsRepository.KEY_OPENCODE_GO_API_KEY, "oc-new")

        assertEquals(CheckStatus.Unchecked, checker.status(LlmConnectionResolver.ID_OPENCODE_GO))
    }

    @Test
    fun `probe for a non-opencode connection sends no extra headers`() = runTest {
        val conn = LlmConnection(
            id = LlmConnectionResolver.ID_GOOGLE,
            label = "Google",
            baseUrl = LlmConnectionResolver.GOOGLE_BASE_URL,
            apiKey = "g-candidate",
            model = "gemini-x",
        )
        val headersSlot = slot<Map<String, String>>()
        coEvery { client.chatRaw(any(), any(), any(), any(), any(), any(), capture(headersSlot)) } returns
            Result.success(JSONObject("""{"content":"ok"}"""))

        assertTrue(checker.probe(conn).isSuccess)
        assertTrue(headersSlot.captured.isEmpty())
    }

    @Test
    fun `changing the stored opencode protocol invalidates its check status`() = runTest {
        dao.map[SettingsRepository.KEY_OPENCODE_GO_API_KEY] = "oc-test-key"
        coEvery { client.chatRaw(any(), any(), any(), any(), any(), any(), any()) } returns
            Result.success(JSONObject("""{"content":"ok"}"""))
        now = 1000L
        checker.check(LlmConnectionResolver.ID_OPENCODE_GO)
        assertEquals(CheckStatus.Ok(1000L), checker.status(LlmConnectionResolver.ID_OPENCODE_GO))

        settings.setString(SettingsRepository.KEY_OPENCODE_GO_MODEL_PROTOCOL, "responses")

        assertEquals(CheckStatus.Unchecked, checker.status(LlmConnectionResolver.ID_OPENCODE_GO))
    }

    @Test
    fun `a stored fingerprint without the protocol suffix resets to Unchecked`() = runTest {
        dao.map[SettingsRepository.KEY_OPENROUTER_API_KEY] = "sk-or-test-key"
        dao.map[SettingsRepository.KEY_OPENROUTER_MODEL] = "openai/gpt-4o-mini"
        // Pre-protocol fingerprint: id|baseUrl|apiKey|model with no trailing wire name.
        val legacyInput = "openrouter|${LlmConnectionResolver.OPENROUTER_BASE_URL}|" +
            "sk-or-test-key|openai/gpt-4o-mini"
        val legacyFp = MessageDigest.getInstance("SHA-256")
            .digest(legacyInput.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val stored = JSONObject().put(
            LlmConnectionResolver.ID_OPENROUTER,
            JSONObject().put("fp", legacyFp).put("ok", true).put("at", 1000L),
        )
        dao.map[SettingsRepository.KEY_LLM_CONNECTION_CHECKS] = stored.toString()

        assertEquals(CheckStatus.Unchecked, checker.status(LlmConnectionResolver.ID_OPENROUTER))
    }

    private fun nativeConn(protocol: LlmWireProtocol, model: String, baseUrl: String) = LlmConnection(
        id = LlmConnectionResolver.ID_OPENCODE_GO,
        label = "OpenCode Go",
        baseUrl = baseUrl,
        apiKey = "oc-probe-key",
        model = model,
        protocol = protocol,
    )

    private fun realChecker(): LlmConnectionCheck {
        // Deliberately no baseUrlForTest override: buildRequest prefers it over the passed base
        // URL, which would mask a probe that sent the wrong base URL. The connections below
        // carry the MockWebServer URL as conn.baseUrl, so the server only sees the request
        // when probe() passes conn.baseUrl through unchanged.
        val http = OpenRouterClient(
            OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .build(),
        )
        return LlmConnectionCheck(resolver, http, settings) { now }
    }

    @Test
    fun `native probe posts the protocol payload to the native path with session headers`() = runTest {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"id":"resp_1","status":"completed","output":[]}"""))
            server.enqueue(MockResponse().setBody("""{"type":"message","content":[{"type":"text","text":"ready"}]}"""))
            server.enqueue(
                MockResponse().setBody(
                    """{"candidates":[{"content":{"parts":[{"text":"ready"}]},"finishReason":"STOP"}]}""",
                ),
            )
            val realChecker = realChecker()
            val base = server.url("/").toString().trimEnd('/')

            val responses = realChecker.probe(
                nativeConn(LlmWireProtocol.RESPONSES, "muse-ember-1.1", base),
            )
            val messages = realChecker.probe(
                nativeConn(LlmWireProtocol.MESSAGES, "claude-haiku-5-5", base),
            )
            val gemini = realChecker.probe(
                nativeConn(LlmWireProtocol.GENERATE_CONTENT, "gemini-4-argon", base),
            )

            assertTrue("responses probe: $responses", responses.isSuccess)
            assertTrue("messages probe: $messages", messages.isSuccess)
            assertTrue("gemini probe: $gemini", gemini.isSuccess)

            val responsesReq = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("/responses", responsesReq.path)
            assertEquals("Bearer oc-probe-key", responsesReq.getHeader("Authorization"))
            assertTrue(responsesReq.getHeader("x-opencode-session")!!.startsWith("ses_"))
            assertTrue(responsesReq.getHeader("User-Agent")!!.startsWith("BYDMate/"))
            val responsesBody = JSONObject(responsesReq.body.readUtf8())
            assertEquals("muse-ember-1.1", responsesBody.getString("model"))
            assertEquals("Reply with one word: ready", responsesBody.getString("input"))

            val messagesReq = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("/messages", messagesReq.path)
            val messagesBody = JSONObject(messagesReq.body.readUtf8())
            assertEquals("claude-haiku-5-5", messagesBody.getString("model"))
            assertEquals(
                "Reply with one word: ready",
                messagesBody.getJSONArray("messages").getJSONObject(0).getString("content"),
            )

            val geminiReq = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("/models/gemini-4-argon:generateContent", geminiReq.path)
            val geminiBody = JSONObject(geminiReq.body.readUtf8())
            assertEquals(
                "Reply with one word: ready",
                geminiBody.getJSONArray("contents").getJSONObject(0)
                    .getJSONArray("parts").getJSONObject(0).getString("text"),
            )
        }
    }

    @Test
    fun `native probe maps a malformed success shape to a failure`() = runTest {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("{}"))
            val realChecker = realChecker()
            val base = server.url("/").toString().trimEnd('/')

            val result = realChecker.probe(
                nativeConn(LlmWireProtocol.RESPONSES, "muse-ember-1.1", base),
            )

            assertTrue(result.isFailure)
            assertTrue(
                "expected malformed body failure, got ${result.exceptionOrNull()}",
                result.exceptionOrNull()!!.message!!.contains("malformed"),
            )
        }
    }

    @Test
    fun `native probe surfaces the http code on a non-2xx response`() = runTest {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(401))
            val realChecker = realChecker()
            val base = server.url("/").toString().trimEnd('/')

            val result = realChecker.probe(
                nativeConn(LlmWireProtocol.MESSAGES, "claude-haiku-5-5", base),
            )

            assertTrue(result.isFailure)
            val error = result.exceptionOrNull()
            assertTrue("expected LlmHttpException, got $error", error is LlmHttpException)
            assertEquals(401, (error as LlmHttpException).code)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `check does not mark new key Ok when key changed while probe was in flight`() = runTest {
        dao.map[SettingsRepository.KEY_OPENROUTER_API_KEY] = "sk-or-old"
        dao.map[SettingsRepository.KEY_OPENROUTER_MODEL] = "openai/gpt-4o-mini"
        val gate = CompletableDeferred<Unit>()
        coEvery { client.chatRaw(any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            gate.await()
            Result.success(JSONObject("""{"content":"ok"}"""))
        }

        val pending = async { checker.check(LlmConnectionResolver.ID_OPENROUTER) }
        runCurrent()

        settings.setString(SettingsRepository.KEY_OPENROUTER_API_KEY, "sk-or-new")
        now = 7000L
        gate.complete(Unit)
        pending.await()

        assertEquals(CheckStatus.Unchecked, checker.status(LlmConnectionResolver.ID_OPENROUTER))
    }
}
