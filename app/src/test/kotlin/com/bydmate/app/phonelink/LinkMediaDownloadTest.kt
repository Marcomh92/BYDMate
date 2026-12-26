package com.bydmate.app.phonelink

import com.bydmate.app.phonelink.protocol.CapabilityInfo
import com.bydmate.app.phonelink.protocol.CapabilityStatus
import com.bydmate.app.phonelink.protocol.ContractError
import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.phonelink.protocol.JsonValue
import com.bydmate.app.phonelink.protocol.MediaKind
import com.bydmate.app.phonelink.protocol.MessagesCodecs
import com.bydmate.app.phonelink.protocol.MessagesMediaRequest
import com.bydmate.app.phonelink.protocol.MessagesMediaResponse
import com.bydmate.app.phonelink.protocol.Operation
import com.bydmate.app.phonelink.protocol.SessionStatus
import com.bydmate.app.phonelink.protocol.SetupFlags
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/** [LinkMessagesSource.media]: LP.9 `messages.media` as the car has to use it (task C-1). */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class LinkMediaDownloadTest {

    /** A phone that answers each request through [answer] and records what was asked. */
    private class Phone(
        var version: Int? = 2,
        var answer: suspend (MessagesMediaRequest) -> BackendOutcome,
    ) : LinkBackend {
        val requests = mutableListOf<MessagesMediaRequest>()
        var outstanding = 0
        var mostOutstanding = 0

        override fun capabilityVersion(capability: String): Int? =
            version.takeIf { capability == ContractNames.CAP_MESSAGES }

        override suspend fun call(capability: String?, op: Operation, body: JsonValue.Obj, write: Boolean): BackendOutcome {
            assertEquals(Operation.MESSAGES_MEDIA, op)
            assertFalse("messages.media is a read", write)
            val request = MessagesCodecs.decodeMediaRequest(body)
            requests += request
            outstanding++
            mostOutstanding = maxOf(mostOutstanding, outstanding)
            try {
                return answer(request)
            } finally {
                outstanding--
            }
        }
    }

    private fun TestScope.source(phone: LinkBackend) = LinkMessagesSource(
        LinkBackendRouter(real = phone, fake = null, debugEnabled = false),
        LinkPushBus(backgroundScope),
    )

    private fun bytes(size: Int) = ByteArray(size) { (it * 31 + it / 251).toByte() }

    @Suppress("LongParameterList") // one knob per field of the response
    private fun part(
        data: ByteArray,
        total: Long,
        offset: Long = 0,
        mediaId: String = "m1",
        kind: MediaKind = MediaKind.AUDIO,
        mime: String = "audio/ogg",
        durationMs: Long? = null,
    ): BackendOutcome = BackendOutcome.Ok(
        MessagesCodecs.encodeMediaResponse(
            MessagesMediaResponse(mediaId, kind, mime, total, offset, data, durationMs),
        ),
    )

    /** Serves [media] in parts of at most [partSize] bytes. */
    private fun serving(media: ByteArray, partSize: Int, kind: MediaKind = MediaKind.AUDIO) =
        Phone { request ->
            val from = request.offset.toInt()
            part(
                media.copyOfRange(from, minOf(media.size, from + minOf(partSize, request.maxBytes))),
                media.size.toLong(),
                request.offset,
                mediaId = request.mediaId,
                kind = kind,
                durationMs = 4_200L,
            )
        }

    private fun error(code: String, reason: String? = null, missing: String? = null, retryAfterMs: Long? = null) =
        BackendOutcome.Err(
            LinkErrorMapper.map(
                ContractError(
                    code = code,
                    detail = JsonValue.Obj(
                        buildMap {
                            reason?.let { put("reason", JsonValue.Str(it)) }
                            missing?.let { put("missing", JsonValue.Arr(listOf(JsonValue.Str(it)))) }
                        },
                    ),
                    retryAfterMs = retryAfterMs,
                ),
            ),
        )

    @Test
    fun `parts shorter than asked are joined at the offset of the bytes received`() = runTest {
        val media = bytes(2_500)
        val phone = serving(media, partSize = 1_000)

        val result = source(phone).media("m1") as PhoneMediaResult.Content

        assertArrayEquals(media, result.bytes)
        assertEquals("audio/ogg", result.mime)
        assertEquals(PhoneMediaKind.AUDIO, result.kind)
        assertEquals(4_200L, result.durationMs)
        assertEquals(listOf(0L, 1_000L, 2_000L), phone.requests.map { it.offset })
        assertEquals(listOf("m1"), phone.requests.map { it.mediaId }.distinct())
        assertEquals(listOf(131_072), phone.requests.map { it.maxBytes }.distinct())
    }

    @Test
    fun `media of exactly the size limit of its kind is fetched`() = runTest {
        for ((kind, limit) in listOf(MediaKind.IMAGE to 1_048_576, MediaKind.AUDIO to 4_194_304)) {
            val media = bytes(limit)

            val result = source(serving(media, 131_072, kind)).media("m1")

            assertArrayEquals("$kind", media, (result as PhoneMediaResult.Content).bytes)
        }
    }

    @Test
    fun `media announced larger than the limit is refused after one request`() = runTest {
        val tooLarge = listOf(
            MediaKind.IMAGE to 1_048_577L,
            MediaKind.AUDIO to 4_194_305L,
            MediaKind.OTHER to 4_194_305L,
            // The largest integer the contract allows: nothing that size may be allocated.
            MediaKind.AUDIO to 9_007_199_254_740_991L,
        )
        for ((kind, total) in tooLarge) {
            val phone = Phone { part(bytes(10), total, kind = kind) }

            assertEquals("$kind $total", PhoneMediaResult.TooLarge, source(phone).media("m1"))
            assertEquals(1, phone.requests.size)
        }
    }

    @Test
    fun `media with no size is unreadable`() = runTest {
        for (total in listOf(0L, -1L)) {
            val phone = Phone { part(ByteArray(0), total) }

            assertEquals("total $total", PhoneMediaResult.Unreadable, source(phone).media("m1"))
        }
    }

    @Test
    fun `parts that do not fit the first one are unreadable and end the download`() = runTest {
        val second = mapOf<String, BackendOutcome>(
            "offset repeated" to part(bytes(10), 30, offset = 0),
            "offset skips ahead" to part(bytes(10), 30, offset = 20),
            "total grows" to part(bytes(10), 40, offset = 10),
            "total shrinks" to part(bytes(10), 20, offset = 10),
            "other media" to part(bytes(10), 30, offset = 10, mediaId = "m2"),
            "other mime" to part(bytes(10), 30, offset = 10, mime = "audio/mp4"),
            "no bytes" to part(ByteArray(0), 30, offset = 10),
            "more bytes than the total" to part(bytes(21), 30, offset = 10),
        )
        for ((name, wrong) in second) {
            var calls = 0
            val phone = Phone {
                // A car that keeps asking would get this forever; stop it from hanging the test.
                check(++calls < 10) { "endless requests" }
                if (calls == 1) part(bytes(10), 30) else wrong
            }

            assertEquals(name, PhoneMediaResult.Unreadable, source(phone).media("m1"))
            assertEquals(name, 2, phone.requests.size)
        }
    }

    @Test
    fun `a part above the max_bytes asked for is unreadable`() = runTest {
        val phone = Phone { part(bytes(131_073), 200_000) }

        assertEquals(PhoneMediaResult.Unreadable, source(phone).media("m1"))
    }

    @Test
    fun `every LP9 error has its own result, on the first part and in the middle`() = runTest {
        val cases = listOf(
            error("not_found") to PhoneMediaResult.NotFound,
            error("unavailable", reason = "media_pending", retryAfterMs = 1_500) to PhoneMediaResult.Pending(1_500),
            error("unavailable", reason = "media_pending") to PhoneMediaResult.Pending(null),
            error("permission_missing", missing = "voice_notes") to PhoneMediaResult.VoiceNotesPermissionMissing,
            error("not_allowed", reason = "media_too_large") to PhoneMediaResult.TooLarge,
            error("failed", reason = "media_unreadable") to PhoneMediaResult.Unreadable,
        )
        for ((answer, expected) in cases) {
            assertEquals(expected, source(Phone { answer }).media("m1"))

            val later = Phone { if (it.offset == 0L) part(bytes(10), 30) else answer }
            assertEquals("second part: $expected", expected, source(later).media("m1"))
        }
    }

    @Test
    fun `other errors keep their link failure`() = runTest {
        val others = listOf(
            error("bad_request"),
            error("permission_missing", missing = "notification_access"),
            error("unavailable", reason = "listener_not_connected"),
            error("failed", reason = "something_new"),
            BackendOutcome.Err(LinkErrorMapper.phoneUnavailable()),
        )
        for (answer in others) {
            val result = source(Phone { answer }).media("m1")

            assertEquals(PhoneMediaResult.LinkProblem(answer.failure), result)
        }
    }

    @Test
    fun `a response without the required fields is a link problem`() = runTest {
        val phone = Phone { BackendOutcome.Ok(JsonValue.Obj(mapOf("media_id" to JsonValue.Str("m1")))) }

        val result = source(phone).media("m1") as PhoneMediaResult.LinkProblem

        assertEquals(LinkStatus.FAILED, result.failure.status)
    }

    @Test
    fun `a phone at messages version 1 is not asked`() = runTest {
        val phone = serving(bytes(10), 10).apply { version = 1 }

        assertEquals(PhoneMediaResult.Unsupported, source(phone).media("m1"))
        assertTrue(phone.requests.isEmpty())
    }

    @Test
    fun `the version of the current session decides, read from the real link`() = runTest {
        val client = mockk<LinkClient>()
        every { client.currentStatus() } returns SessionStatus(
            phoneApp = "BYDMate Link",
            phoneVersion = "1.0.0",
            protoMinor = 0,
            androidSdk = 36,
            nowMs = 0,
            tz = "Europe/Amsterdam",
            capabilities = mapOf(ContractNames.CAP_MESSAGES to CapabilityInfo(1, CapabilityStatus.READY)),
            setup = SetupFlags(autoStart = true, notificationAccess = true),
        )
        val rpc = LinkRpc(client, LinkClockSync(wallClock = { 0L }, logWarn = {}), suspendFor = {})

        assertEquals(PhoneMediaResult.Unsupported, source(rpc).media("m1"))
        coVerify(exactly = 0) { client.request(any(), any()) }
    }

    @Test
    fun `a cancelled caller's request stays the only one until the phone answered`() = runTest {
        val answer = CompletableDeferred<Unit>()
        val phone = Phone { request ->
            if (request.mediaId == "m1") {
                answer.await()
                part(bytes(10), 30)
            } else {
                part(bytes(5), 5, mediaId = request.mediaId)
            }
        }
        val source = source(phone)
        val first = async { source.media("m1") }
        runCurrent()
        first.cancel()
        runCurrent()

        val second = async { source.media("m2") }
        runCurrent()
        assertEquals("the second caller has to wait", listOf("m1"), phone.requests.map { it.mediaId })

        answer.complete(Unit)

        assertArrayEquals(bytes(5), (second.await() as PhoneMediaResult.Content).bytes)
        assertEquals("no further part for the caller that left", listOf("m1", "m2"), phone.requests.map { it.mediaId })
        assertEquals(1, phone.mostOutstanding)
    }

    @Test
    fun `two callers never have two requests outstanding`() = runTest {
        val gates = mutableListOf<CompletableDeferred<Unit>>()
        val phone = Phone { request ->
            val gate = CompletableDeferred<Unit>().also { gates += it }
            gate.await()
            part(bytes(10), 20, request.offset, mediaId = request.mediaId)
        }
        val source = source(phone)
        val callers = listOf(async { source.media("m1") }, async { source.media("m2") })
        var released = 0
        while (released < 4) {
            runCurrent()
            assertEquals(released + 1, gates.size)
            gates[released++].complete(Unit)
        }

        for (caller in callers) assertTrue(caller.await() is PhoneMediaResult.Content)
        assertEquals(1, phone.mostOutstanding)
    }

    @Test
    fun `a request that throws does not block the next one`() = runTest {
        val phone = Phone { error("boom") }
        val source = source(phone)
        runCatching { source.media("m1") }
        phone.answer = { part(bytes(5), 5) }

        assertTrue(source.media("m1") is PhoneMediaResult.Content)
    }

    @Test
    fun `the bench phone serves injected media in parts`() = runTest {
        val bus = LinkPushBus(backgroundScope)
        val fake = FakePhoneSource(bus) { 0L }
        val router = LinkBackendRouter(real = serving(bytes(1), 1), fake = fake, debugEnabled = true)
        router.setFakeActive(true)
        val media = bytes(300_000)
        val thread = fake.injectMediaMessage("Anna", media, PhoneMediaKind.AUDIO, "audio/ogg", durationMs = 9_000)
        val announced = thread.messages.single().media!!

        val result = LinkMessagesSource(router, bus).media(announced.mediaId) as PhoneMediaResult.Content

        assertArrayEquals(media, result.bytes)
        assertEquals(announced.mime, result.mime)
        assertEquals(9_000L, result.durationMs)
        assertEquals(PhoneMediaResult.NotFound, LinkMessagesSource(router, bus).media("unknown"))
    }

    @Test
    fun `media content is in no log line and in no toString`() = runTest {
        val bus = LinkPushBus(backgroundScope)
        val fake = FakePhoneSource(bus) { 0L }
        val router = LinkBackendRouter(real = serving(bytes(1), 1), fake = fake, debugEnabled = true)
        router.setFakeActive(true)
        val content = "PRIVATE-RECORDING"
        val encoded = "UFJJVkFURS1SRUNPUkRJTkc"
        val id = fake.injectMediaMessage("Anna", content.toByteArray(), PhoneMediaKind.AUDIO, "audio/ogg")
            .messages.single().media!!.mediaId
        ShadowLog.clear()

        val result = LinkMessagesSource(router, bus).media(id)

        val shown = ShadowLog.getLogs().map { "${it.tag} ${it.msg}" } + result.toString()
        val secrets = listOf(content, encoded, content.toByteArray().joinToString(", "))
        assertTrue(result is PhoneMediaResult.Content)
        assertTrue("$shown", shown.none { line -> secrets.any { it in line } })
    }
}
