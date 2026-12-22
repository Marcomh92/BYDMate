package com.bydmate.app.voice.online

import com.bydmate.app.agent.LlmConnection
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.voice.TtsGender
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Chirp 3: HD over Cloud TTS REST. The backend posts to the fixed global [SYNTHESIZE_URL], so
 * the test client rewrites scheme/host to the MockWebServer and the global constant itself is
 * asserted separately.
 */
class CloudTtsChirpBackendTest {

    private lateinit var server: MockWebServer
    private val connections = mockk<LlmConnectionResolver>()
    private val fakeKey = "AIza-fake-google-key-for-chirp-test"

    @Before fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After fun tearDown() { server.shutdown() }

    private fun backend(
        language: VoiceLanguage = VoiceLanguage.EN,
        voiceFor: (TtsGender) -> String = { if (it == TtsGender.MALE) "Charon" else "Kore" },
        http: OkHttpClient = OkHttpClient(),
        withKey: Boolean = true,
    ): CloudTtsChirpBackend {
        coEvery { connections.get(LlmConnectionResolver.ID_GOOGLE) } returns
            if (withKey) {
                LlmConnection(LlmConnectionResolver.ID_GOOGLE, "Google", "https://unused.test", fakeKey, "")
            } else {
                null
            }
        val rewriting = http.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .addInterceptor(Interceptor { chain ->
                val request = chain.request()
                val rewritten = request.newBuilder()
                    .url(request.url.newBuilder().scheme("http").host("127.0.0.1").port(server.port).build())
                    .build()
                chain.proceed(rewritten)
            })
            .build()
        return CloudTtsChirpBackend(
            voiceFor = voiceFor,
            languageFor = { language },
            http = rewriting,
            connections = connections,
        )
    }

    private fun wavResponse(samples: FloatArray = FloatArray(200) { (it % 17 - 8) / 16f }, rate: Int = 24_000): MockResponse {
        val wav = WavCodec.encodeWav(samples, rate)
        val body = JSONObject().put("audioContent", Base64.getEncoder().encodeToString(wav)).toString()
        return MockResponse().setBody(body)
    }

    @Test
    fun `global synthesize url is the Cloud Text to Speech REST endpoint`() {
        assertEquals(
            "https://texttospeech.googleapis.com/v1/text:synthesize",
            CloudTtsChirpBackend.SYNTHESIZE_URL,
        )
        assertEquals(OnlineProviderCatalog.CHIRP, backend().id)
    }

    @Test
    fun `synthesize posts google key header, full voice name, linear16 at 24k and decodes wav`() = runTest {
        server.enqueue(wavResponse())
        val backend = backend(language = VoiceLanguage.AR)

        val pcm = backend.bind(TtsGender.FEMALE).synthesize("hello")

        val req = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals(fakeKey, req.getHeader("x-goog-api-key"))
        assertEquals("POST", req.method)
        assertTrue("path was ${req.path}", req.path!!.endsWith("/v1/text:synthesize"))
        val sent = JSONObject(req.body.readUtf8())
        assertEquals("hello", sent.getJSONObject("input").getString("text"))
        assertEquals("ar-XA", sent.getJSONObject("voice").getString("languageCode"))
        assertEquals("ar-XA-Chirp3-HD-Kore", sent.getJSONObject("voice").getString("name"))
        val config = sent.getJSONObject("audioConfig")
        assertEquals("LINEAR16", config.getString("audioEncoding"))
        assertEquals(24_000, config.getInt("sampleRateHertz"))
        assertEquals(24_000, pcm.sampleRate)
        assertEquals(200, pcm.samples.size)
    }

    @Test
    fun `voice locale map covers every chirp language with ar-XA for arabic`() {
        val expected = mapOf(
            VoiceLanguage.RU to "ru-RU",
            VoiceLanguage.EN to "en-US",
            VoiceLanguage.ES to "es-ES",
            VoiceLanguage.PL to "pl-PL",
            VoiceLanguage.RO to "ro-RO",
            VoiceLanguage.UK to "uk-UA",
            VoiceLanguage.AR to "ar-XA",
            VoiceLanguage.DE to "de-DE",
            VoiceLanguage.TR to "tr-TR",
            VoiceLanguage.NL to "nl-NL",
        )
        expected.forEach { (lang, locale) ->
            assertEquals(lang.name, locale, CloudTtsChirpBackend.chirpLocale(lang))
            assertEquals(
                lang.name,
                "$locale-Chirp3-HD-Charon",
                CloudTtsChirpBackend.fullVoiceName("Charon", lang),
            )
        }
    }

    @Test
    fun `wav at a mismatched rate is resampled to 24k`() = runTest {
        server.enqueue(wavResponse(samples = FloatArray(160) { 0.25f }, rate = 16_000))

        val pcm = backend().bind(TtsGender.MALE).synthesize("hello")

        assertEquals(24_000, pcm.sampleRate)
        // 16k -> 24k upsampling of 160 frames lands near 240 frames; the resampler may trim
        // the tail frame, so assert the band rather than an exact count.
        assertTrue("resampled size was ${pcm.samples.size}", pcm.samples.size in 230..245)
        assertTrue(pcm.samples.all { kotlin.math.abs(it - 0.25f) < 0.01f })
    }

    @Test
    fun `403 SERVICE_DISABLED becomes a typed setup exception without the key`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(403).setBody(
                """{"error":{"code":403,"message":"API $fakeKey not enabled","status":"PERMISSION_DENIED",""" +
                    """"details":[{"reason":"SERVICE_DISABLED"}]}}""",
            ),
        )

        val error = try {
            backend().bind(TtsGender.MALE).synthesize("hello")
            error("expected IOException")
        } catch (e: IOException) {
            e
        }

        assertTrue("was $error", error is GoogleSetupException)
        assertEquals(GoogleSetupReason.SERVICE_DISABLED, (error as GoogleSetupException).reason)
        assertFalse(error.message!!.contains(fakeKey))
    }

    @Test
    fun `every Google setup reason at 401 and 403 reaches the caller as a typed exception`() = runTest {
        for (reason in GoogleSetupReason.entries) {
            for (code in listOf(401, 403)) {
                server.enqueue(
                    MockResponse().setResponseCode(code).setBody(
                        """{"error":{"code":$code,"message":"echo $fakeKey","details":[{"reason":"${reason.code}"}]}}""",
                    ),
                )
                val error = try {
                    backend().bind(TtsGender.MALE).synthesize("hello")
                    error("expected failure")
                } catch (e: GoogleSetupException) {
                    e
                }
                assertEquals("$reason@$code", reason, error.reason)
                assertFalse(error.message!!.contains(fakeKey))
            }
        }
    }

    @Test
    fun `plain-text 403 naming a reason still maps, a 500 with the same text stays generic`() = runTest {
        server.enqueue(MockResponse().setResponseCode(403).setBody("Forbidden: API_KEY_SERVICE_BLOCKED"))
        val setup = try {
            backend().bind(TtsGender.MALE).synthesize("hello")
            error("expected failure")
        } catch (e: GoogleSetupException) {
            e
        }
        assertEquals(GoogleSetupReason.API_KEY_SERVICE_BLOCKED, setup.reason)

        server.enqueue(MockResponse().setResponseCode(500).setBody("API_KEY_SERVICE_BLOCKED"))
        val generic = try {
            backend().bind(TtsGender.MALE).synthesize("hello")
            error("expected failure")
        } catch (e: IOException) {
            e
        }
        assertFalse(generic is GoogleSetupException)
        assertTrue(generic.message!!.startsWith("Chirp TTS HTTP 500"))
    }

    @Test
    fun `chirp reports whole-message chunks so the router grants the longer first-chunk budget`() = runTest {
        val bound = backend().bind(TtsGender.MALE)
        val caps = bound.capabilities!!
        assertTrue(caps.wholeMessagePerChunk)
        assertEquals(24_000, caps.sampleRate)
        assertEquals(TtsTimeouts.UNARY_MS, bound.firstChunkDeadlineMs)
    }

    @Test
    fun `other http errors are bounded and redact the key if echoed`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom $fakeKey ${"x".repeat(3_000)}"))

        val error = try {
            backend().bind(TtsGender.MALE).synthesize("hello")
            error("expected IOException")
        } catch (e: IOException) {
            e
        }

        assertTrue(error.message!!.startsWith("Chirp TTS HTTP 500"))
        assertFalse("error must never carry the key", error.message!!.contains(fakeKey))
        assertTrue(error.message!!.contains("[redacted]"))
        assertTrue("message was ${error.message!!.length} chars", error.message!!.length <= 2_100)
    }

    @Test
    fun `synthesizeStream delivers exactly one chunk for the whole message`() = runTest {
        server.enqueue(wavResponse())
        val chunks = Collections.synchronizedList(mutableListOf<SpeechChunk>())

        backend().bind(TtsGender.MALE).synthesizeStream(
            SpeechRequest(text = "hello clause", messageId = 7),
            SpeechChunkSink { chunk -> chunks += chunk },
        )

        assertEquals(1, chunks.size)
        assertEquals(7, chunks[0].messageId)
        assertEquals(0, chunks[0].chunkIndex)
        assertEquals(24_000, chunks[0].sampleRate)
        assertEquals(200, chunks[0].samples.size)
        assertTrue(chunks[0].samples.isNotEmpty())
    }

    // The request carries no voice: the bound speech's captured voice decides, even if the
    // voice preference flips after bind.
    @Test
    fun `bound speech keeps the voice captured at bind when voiceFor flips afterwards`() = runTest {
        server.enqueue(wavResponse())
        val chunks = Collections.synchronizedList(mutableListOf<SpeechChunk>())
        var female = "Kore"
        val backend = backend(voiceFor = { if (it == TtsGender.MALE) "Charon" else female })
        val bound = backend.bind(TtsGender.FEMALE)
        female = "Puck"

        bound.synthesizeStream(
            SpeechRequest(text = "hello clause", messageId = 3),
            SpeechChunkSink { chunk -> chunks += chunk },
        )

        val req = server.takeRequest(5, TimeUnit.SECONDS)!!
        val sent = JSONObject(req.body.readUtf8())
        assertEquals("en-US-Chirp3-HD-Kore", sent.getJSONObject("voice").getString("name"))
        assertEquals("chirp|texttospeech|en-US-Chirp3-HD-Kore|linear16|24000", bound.identity)
        assertEquals(1, chunks.size)
    }

    @Test
    fun `bound capability advertises 24k whole-message-per-chunk for prefetch`() = runTest {
        val bound = backend().bind(TtsGender.MALE)

        assertEquals(OnlineProviderCatalog.CHIRP, bound.backendId)
        assertEquals(StreamCapabilities(24_000, wholeMessagePerChunk = true), bound.capabilities)
    }

    @Test
    fun `configured follows the google connection only`() = runTest {
        assertTrue(backend(withKey = true).configured())
        assertFalse(backend(withKey = false).configured())
    }

    @Test
    fun `bind without a google connection fails before any request`() = runTest {
        val error = try {
            backend(withKey = false).bind(TtsGender.MALE)
            error("expected IOException")
        } catch (e: IOException) {
            e
        }

        assertTrue(error.message!!.contains("Google API key not configured"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `bound identity carries the full voice name and changes with voice and language`() = runTest {
        val enMale = backend(language = VoiceLanguage.EN).bind(TtsGender.MALE).identity
        val enFemale = backend(language = VoiceLanguage.EN).bind(TtsGender.FEMALE).identity
        val ruMale = backend(language = VoiceLanguage.RU).bind(TtsGender.MALE).identity

        assertEquals("chirp|texttospeech|en-US-Chirp3-HD-Charon|linear16|24000", enMale)
        assertEquals("chirp|texttospeech|en-US-Chirp3-HD-Kore|linear16|24000", enFemale)
        assertEquals("chirp|texttospeech|ru-RU-Chirp3-HD-Charon|linear16|24000", ruMale)
        assertNotEquals(enMale, enFemale)
        assertNotEquals(enMale, ruMale)
        assertFalse("identity must never carry key material", enMale!!.contains(fakeKey))
    }

    @Test
    fun `malformed response and missing audio fail with chirp errors`() = runTest {
        server.enqueue(MockResponse().setBody("not json"))
        val first = try {
            backend().bind(TtsGender.MALE).synthesize("hello")
            error("expected IOException")
        } catch (e: IOException) {
            e
        }
        assertEquals("Chirp TTS: malformed response", first.message)

        server.enqueue(MockResponse().setBody("""{"audioContent":""}"""))
        val second = try {
            backend().bind(TtsGender.MALE).synthesize("hello")
            error("expected IOException")
        } catch (e: IOException) {
            e
        }
        assertEquals("Chirp TTS: response carried no audio", second.message)
    }

    @Test
    fun `cancelling synthesis cancels the underlying http call promptly`() = runBlocking {
        val wavJson = JSONObject()
            .put("audioContent", Base64.getEncoder().encodeToString(WavCodec.encodeWav(FloatArray(200) { 0.1f }, 24_000)))
            .toString()
        server.enqueue(
            MockResponse()
                .setBody(wavJson)
                .setBodyDelay(5, TimeUnit.SECONDS),
        )
        val callCanceled = CountDownLatch(1)
        val http = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val request = chain.request()
                chain.proceed(
                    request.newBuilder()
                        .url(request.url.newBuilder().scheme("http").host("127.0.0.1").port(server.port).build())
                        .build(),
                )
            })
            .eventListener(object : EventListener() {
                override fun canceled(call: Call) {
                    callCanceled.countDown()
                }
            })
            .build()
        val chirp = backend(http = http)

        val job = launch(Dispatchers.IO) { chirp.bind(TtsGender.MALE).synthesize("hello") }
        assertTrue("server never received request", server.takeRequest(5, TimeUnit.SECONDS) != null)
        delay(200)
        job.cancel()
        job.join()

        // The 5 s body delay means only cancellation can finish this fast; the latch proves it
        // without a wall-clock bound that host jitter could break.
        assertTrue("expected OkHttp call cancellation", callCanceled.await(2, TimeUnit.SECONDS))
    }
}
