package com.bydmate.app.phonelink.protocol

import com.bydmate.app.phonelink.FakePhoneServer
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * LP.14 car-role tests 1-10 against [FakePhoneServer], the scripted phone written from
 * Appendix C. The shuttle is synchronous: car outbound bodies go straight into the fake and
 * its replies straight back into the car state machines.
 *
 * Logic verified: pairing vector values + commit_mismatch; wrong P -> bad_proof with Q never
 * sent; unknown_peer (+ version) recovery; strict-JSON and secure-frame violations; unknown
 * pushes/fields/enums/error codes; write re-issue with the same op_key; liveness ping/close;
 * session.closing unpaired; posted+active carrying the same thread; late response discarded.
 * Bugs documented: none.
 */
class Lp14CarRoleTest {

    private fun newCarPairing(): CarPairing = CarPairing(
        carId = Lp14Vectors.carId,
        carName = Lp14Vectors.CAR_NAME,
        keyPair = P256KeyPair.fromPrivateScalar(Lp14Vectors.dCar),
        carNonce = Lp14Vectors.nCar,
    )

    /** Drives pairing until CodeReady; returns the code result. */
    private fun pairToCode(car: CarPairing, fake: FakePhoneServer): PairingResult.CodeReady {
        car.start(NOW)
        val commit = fake.onPlainBody(car.pollOutbound()!!)!!
        assertNull(car.onPlainFrame(commit, NOW + 1))
        val reveal = fake.onPlainBody(car.pollOutbound()!!)!!
        val result = car.onPlainFrame(reveal, NOW + 2)
        return result as PairingResult.CodeReady
    }

    private fun completePairing(car: CarPairing, fake: FakePhoneServer): PairingRecord {
        pairToCode(car, fake)
        assertNull(car.confirmByUser())
        val phoneConfirm = fake.onPlainBody(car.pollOutbound()!!)!!
        val done = car.onPlainFrame(phoneConfirm, NOW + 3)
        return (done as PairingResult.Completed).record
    }

    private fun newHandshake(record: PairingRecord, fake: FakePhoneServer): Pair<CarHandshake, SessionKeys> {
        val hs = CarHandshake(record.pairingKeyCopy(), Lp14Vectors.carId, Lp14Vectors.phoneId, Lp14Vectors.a)
        hs.start(NOW + 10)
        // auth_hello must be the normative plain frame (length prefix included).
        val helloBody = hs.pollOutbound()!!
        assertArrayEquals(Lp14Vectors.authHelloPlainFrame, Lp14Vectors.framed(helloBody, secure = false))
        val challenge = fake.onPlainBody(helloBody)!!
        assertNull(hs.onPlainFrame(challenge, NOW + 11))
        val proofBody = hs.pollOutbound()!!
        val ok = fake.onPlainBody(proofBody)!!
        val ready = hs.onPlainFrame(ok, NOW + 12) as HandshakeResult.Ready
        return hs to ready.keys
    }

    /** A fully established session (pairing + handshake + hello) at [NOW] on vector inputs. */
    private fun establishedSession(fake: FakePhoneServer = FakePhoneServer()): Pair<CarSession, FakePhoneServer> {
        val record = completePairing(newCarPairing(), fake)
        val (_, keys) = newHandshake(record, fake)
        val session = CarSession(keys, SessionHelloRequest(carVersion = "3.0.0", carName = Lp14Vectors.CAR_NAME))
        session.start(NOW)
        val helloFrame = fake.onSecureBody(session.pollOutbound()!!).single()
        val events = session.onSecureFrame(helloFrame, NOW)
        assertEquals(listOf("HelloAccepted"), events.map { it::class.simpleName })
        assertTrue(session.isEstablished)
        return session to fake
    }

    private fun decryptCarFrame(body: ByteArray, seq: Long): JsonValue.Obj {
        val plain = LinkCrypto.decrypt(Lp14Vectors.kCp, LinkCrypto.secureNonce(1, seq), body)!!
        return StrictJson.parseObject(plain.copyOfRange(1, plain.size))
    }

    private fun threadBody(): JsonValue.Obj = MessagesCodecs.encodePostedPush(
        MessagesPostedPush(
            LinkThread(
                threadId = "t-7f3a",
                app = "com.whatsapp",
                appLabel = "WhatsApp",
                group = false,
                title = "Zo\u00EB",
                messages = listOf(ThreadMessage(1797638460000L, "Zo\u00EB", "Bin gleich da \uD83D\uDC4B \u2013 10 min")),
                canReply = true,
                canMarkRead = true,
            ),
        ),
    )

    // --- LP.14 car-role test 1: pairing vectors + commit_mismatch ---

    @Test
    fun `car-role 1 - pairing with vector inputs yields vector SAS, K and M_car`() {
        val fake = FakePhoneServer()
        val car = newCarPairing()
        val code = pairToCode(car, fake)
        assertEquals(Lp14Vectors.SAS, code.sas)
        assertEquals(Lp14Vectors.SAS_DISPLAYED, code.sasDisplayed)
        assertEquals(Lp14Vectors.PHONE_NAME, code.peerName)
        assertNull(car.confirmByUser())
        val confirmBody = car.pollOutbound()!!
        // The car's own confirmation MAC on the wire is the vector M_car.
        val sentMac = Base64Url.decode(StrictJson.parseObject(confirmBody).requireString(ContractNames.F_MAC))!!
        assertArrayEquals(Lp14Vectors.mCar, sentMac)
        val phoneConfirm = fake.onPlainBody(confirmBody)!!
        assertTrue(fake.acceptedCarConfirm)
        val completed = car.onPlainFrame(phoneConfirm, NOW + 3) as PairingResult.Completed
        assertArrayEquals(Lp14Vectors.pairingKeyK, completed.record.pairingKeyCopy())
        assertArrayEquals(Lp14Vectors.phoneId, completed.record.peerIdCopy())
        assertEquals(Lp14Vectors.SAS, completed.record.sas)
        assertTrue(car.isFinished)
    }

    @Test
    fun `car-role 1 - a reveal that does not match the commitment answers commit_mismatch`() {
        val fake = FakePhoneServer().also { it.badCommit = true }
        val car = newCarPairing()
        car.start(NOW)
        val commit = fake.onPlainBody(car.pollOutbound()!!)!!
        assertNull(car.onPlainFrame(commit, NOW + 1))
        val reveal = fake.onPlainBody(car.pollOutbound()!!)!!
        val failed = car.onPlainFrame(reveal, NOW + 2) as PairingResult.Failed
        assertEquals(PairingFailureReason.COMMIT_MISMATCH, failed.failure.reason)
        assertTrue(car.isClosed)
        val abort = car.pollOutbound()!!
        assertEquals(
            ContractNames.REASON_COMMIT_MISMATCH,
            StrictJson.parseObject(abort).requireString(ContractNames.F_REASON),
        )
    }

    @Test
    fun `car-role 1 - a wrong phone confirmation MAC answers bad_confirm and nothing is stored`() {
        val fake = FakePhoneServer().also { it.badPhoneConfirmMac = true }
        val car = newCarPairing()
        pairToCode(car, fake)
        assertNull(car.confirmByUser())
        val phoneConfirm = fake.onPlainBody(car.pollOutbound()!!)!!
        val failed = car.onPlainFrame(phoneConfirm, NOW + 3) as PairingResult.Failed
        assertEquals(PairingFailureReason.BAD_CONFIRM, failed.failure.reason)
        assertTrue(car.isClosed)
        assertFalse(car.isFinished)
    }

    @Test
    fun `negative MAC b - the phone refuses M_car_bad with bad_confirm and accepts nothing`() {
        // LP.14 vector (b): M_car with its first byte flipped. The scripted phone must refuse
        // it exactly as the real phone role would; the car's own M_car is proven above.
        val fake = FakePhoneServer()
        val car = newCarPairing()
        pairToCode(car, fake)
        val badConfirm = jsonObject {
            put(ContractNames.F_T, ContractNames.T_PAIR_CONFIRM)
            put(ContractNames.F_MAC, Base64Url.encode(Lp14Vectors.mCarBad))
        }
        val reply = fake.onPlainBody(StrictJson.writeBytes(badConfirm))!!
        assertEquals(ContractNames.T_PAIR_ABORT, StrictJson.parseObject(reply).requireString(ContractNames.F_T))
        assertEquals(
            ContractNames.REASON_BAD_CONFIRM,
            StrictJson.parseObject(reply).requireString(ContractNames.F_REASON),
        )
        assertFalse(fake.acceptedCarConfirm)
    }

    @Test
    fun `negative public keys a to e - every reveal answers invalid_key`() {
        Lp14Vectors.negativeKeys.forEachIndexed { index, key ->
            val fake = FakePhoneServer().also { it.revealPublicKeyOverride = key }
            val car = newCarPairing()
            car.start(NOW)
            val commit = fake.onPlainBody(car.pollOutbound()!!)!!
            assertNull(car.onPlainFrame(commit, NOW + 1))
            val reveal = fake.onPlainBody(car.pollOutbound()!!)!!
            val failed = car.onPlainFrame(reveal, NOW + 2) as PairingResult.Failed
            assertEquals("negative key #${index + 1}", PairingFailureReason.INVALID_KEY, failed.failure.reason)
            // Wire level: the car answers with a pair_abort carrying invalid_key (mirrors the
            // negative-MAC wire assertion above), not just the internal failure reason.
            val abort = car.pollOutbound()!!
            val abortJson = StrictJson.parseObject(abort)
            assertEquals("negative key #${index + 1}", ContractNames.T_PAIR_ABORT, abortJson.requireString(ContractNames.F_T))
            assertEquals(
                "negative key #${index + 1}",
                ContractNames.REASON_INVALID_KEY,
                abortJson.requireString(ContractNames.F_REASON),
            )
        }
    }

    // --- LP.14 car-role test 2: wrong P -> bad_proof, Q never sent ---

    @Test
    fun `car-role 2 - wrong phone proof P answers bad_proof, Q is never sent, recovery is pair-again`() {
        val fake = FakePhoneServer().also { it.badProofP = true }
        val record = completePairing(newCarPairing(), fake)
        val hs = CarHandshake(record.pairingKeyCopy(), Lp14Vectors.carId, Lp14Vectors.phoneId, Lp14Vectors.a)
        hs.start(NOW + 10)
        val hello = hs.pollOutbound()!!
        val challenge = fake.onPlainBody(hello)!!
        val failed = hs.onPlainFrame(challenge, NOW + 11) as HandshakeResult.Failed
        assertEquals(HandshakeFailureReason.BAD_PROOF, failed.failure.reason)
        assertEquals(HandshakeRecovery.STOP_PAIR_AGAIN, failed.failure.reason.recovery)
        // The only outbound frame is auth_fail/bad_proof; auth_proof (Q) is never sent.
        val sent = StrictJson.parseObject(hs.pollOutbound()!!)
        assertEquals(ContractNames.T_AUTH_FAIL, sent.requireString(ContractNames.F_T))
        assertEquals(ContractNames.REASON_BAD_PROOF, sent.requireString(ContractNames.F_REASON))
        assertNull(hs.pollOutbound())
        assertFalse(fake.receivedPlainTypes.contains(ContractNames.T_AUTH_PROOF))
        assertTrue(hs.isClosed)
    }

    @Test
    fun `handshake with honest P sends vector Q and derives vector session keys`() {
        val fake = FakePhoneServer()
        val record = completePairing(newCarPairing(), fake)
        val (_, keys) = newHandshake(record, fake)
        assertArrayEquals(Lp14Vectors.kCp, keys.carToPhoneKeyCopy())
        assertArrayEquals(Lp14Vectors.kPc, keys.phoneToCarKeyCopy())
        // The auth_proof the fake received carries the vector Q.
        val proofBody = fake.receivedPlainBodies.last { it.requireString(ContractNames.F_T) == ContractNames.T_AUTH_PROOF }
        assertArrayEquals(Lp14Vectors.proofQ, Base64Url.decode(proofBody.requireString(ContractNames.F_MAC))!!)
        assertTrue(fake.handshakeComplete)
    }

    // --- LP.14 car-role test 3: unknown_peer stops automatic connecting ---

    @Test
    fun `car-role 3 - unknown_peer maps to the pair-again recovery`() {
        val fake = FakePhoneServer().also { it.authFailReason = ContractNames.REASON_UNKNOWN_PEER }
        val record = completePairing(newCarPairing(), fake)
        val hs = CarHandshake(record.pairingKeyCopy(), Lp14Vectors.carId, Lp14Vectors.phoneId, Lp14Vectors.a)
        hs.start(NOW + 10)
        val failBody = fake.onPlainBody(hs.pollOutbound()!!)!!
        val failed = hs.onPlainFrame(failBody, NOW + 11) as HandshakeResult.Failed
        assertEquals(HandshakeFailureReason.UNKNOWN_PEER, failed.failure.reason)
        assertEquals(HandshakeRecovery.STOP_PAIR_AGAIN, failed.failure.reason.recovery)
        assertEquals(ContractNames.REASON_UNKNOWN_PEER, failed.failure.rawReason)
    }

    @Test
    fun `car-role 3 - version maps to the stop-until-updated recovery`() {
        val fake = FakePhoneServer().also { it.authFailReason = ContractNames.REASON_VERSION }
        val record = completePairing(newCarPairing(), fake)
        val hs = CarHandshake(record.pairingKeyCopy(), Lp14Vectors.carId, Lp14Vectors.phoneId, Lp14Vectors.a)
        hs.start(NOW + 10)
        val failBody = fake.onPlainBody(hs.pollOutbound()!!)!!
        val failed = hs.onPlainFrame(failBody, NOW + 11) as HandshakeResult.Failed
        assertEquals(HandshakeFailureReason.VERSION, failed.failure.reason)
        assertEquals(HandshakeRecovery.STOP_VERSION, failed.failure.reason.recovery)
    }

    // --- LP.14 car-role test 4: strict-JSON and secure-frame cases ---

    @Test
    fun `car-role 4 - plain frame over 4096 bytes is rejected by the frame reader, 4096 is accepted`() {
        val tooLong = ByteArrayOutputStream().also { out ->
            val len = 4097
            out.write(byteArrayOf((len ushr 24).toByte(), (len ushr 16).toByte(), (len ushr 8).toByte(), len.toByte()))
            out.write(ByteArray(len) { 0x61 })
        }.toByteArray()
        val thrown = runCatching { FrameReader(ByteArrayInputStream(tooLong)).readPlainFrame() }.exceptionOrNull()
        assertTrue("expected LinkFrameException, got $thrown", thrown is LinkFrameException)

        val exact = ByteArray(4096) { 0x61 }
        val framed = Lp14Vectors.framed(exact, secure = false)
        assertArrayEquals(exact, FrameReader(ByteArrayInputStream(framed)).readPlainFrame())
        val writeThrown = runCatching { FrameWriter(ByteArrayOutputStream()).writePlainFrame(ByteArray(4097)) }.exceptionOrNull()
        assertTrue(writeThrown is LinkFrameException)
    }

    @Test
    fun `car-role 4 - comment, trailing comma and duplicate key close pairing silently`() {
        val bodies = listOf(
            """{"t":"pair_commit","phone_id":"x" /* comment */}""",
            """{"t":"pair_commit","phone_id":"x",}""",
            """{"t":"pair_commit","t":"pair_commit"}""",
            """{"t":"pair_commit","\u0074":"pair_commit"}""",
        )
        bodies.forEachIndexed { index, text ->
            val car = newCarPairing()
            car.start(NOW)
            car.pollOutbound()
            val failed = car.onPlainFrame(text.toByteArray(Charsets.UTF_8), NOW + 1) as PairingResult.Failed
            assertEquals("case $index", PairingFailureReason.PROTOCOL_ERROR, failed.failure.reason)
            assertTrue("case $index must close silently (no abort frame)", car.pollOutbound() == null)
            assertTrue(car.isClosed)
        }
    }

    @Test
    fun `car-role 4 - one flipped bit in a secure frame closes with DECRYPT_FAILED`() {
        val (session, fake) = establishedSession()
        val frame = fake.push(ContractNames.PUSH_MESSAGES_POSTED, threadBody())
        val flipped = frame.copyOf().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 0x01).toByte() }
        val events = session.onSecureFrame(flipped, NOW + 1)
        assertEquals(listOf(SessionCloseReason.DECRYPT_FAILED), events.filterIsInstance<SessionEvent.Closed>().map { it.reason })
        assertTrue(session.isClosed)
    }

    @Test
    fun `car-role 4 - a skipped sequence number closes with DECRYPT_FAILED`() {
        val (session, fake) = establishedSession()
        val first = fake.push(ContractNames.PUSH_MESSAGES_POSTED, threadBody()) // pc seq 1
        fake.push(ContractNames.PUSH_MESSAGES_POSTED, threadBody()) // pc seq 2, never delivered first
        // Deliver seq 2's frame by sealing one more and feeding the third: seq tracking must
        // reject the gap. Simpler and exact: feed a fresh frame twice with a gap in between.
        val events = session.onSecureFrame(first, NOW + 1)
        assertTrue(events.single() is SessionEvent.PushReceived)
        val third = fake.push(ContractNames.PUSH_MESSAGES_POSTED, threadBody()) // pc seq 3
        // seq 2 was consumed by the fake but never fed to the car, so seq 3 cannot decrypt.
        val closed = session.onSecureFrame(third, NOW + 2)
        assertEquals(SessionCloseReason.DECRYPT_FAILED, (closed.single() as SessionEvent.Closed).reason)
    }

    @Test
    fun `car-role 4 - a repeated sequence number closes with DECRYPT_FAILED`() {
        val (session, fake) = establishedSession()
        val frame = fake.push(ContractNames.PUSH_MESSAGES_POSTED, threadBody())
        assertTrue(session.onSecureFrame(frame, NOW + 1).single() is SessionEvent.PushReceived)
        val events = session.onSecureFrame(frame, NOW + 2)
        assertEquals(SessionCloseReason.DECRYPT_FAILED, (events.single() as SessionEvent.Closed).reason)
    }

    @Test
    fun `car-role 4 - a reserved plaintext type byte closes with RESERVED_TYPE`() {
        val (session, fake) = establishedSession()
        val frame = fake.sealPlaintext(byteArrayOf(0x02) + "{}".toByteArray(Charsets.UTF_8))
        val events = session.onSecureFrame(frame, NOW + 1)
        assertEquals(SessionCloseReason.RESERVED_TYPE, (events.single() as SessionEvent.Closed).reason)
    }

    @Test
    fun `car-role 4 - envelope violations close with ENVELOPE_VIOLATION`() {
        val violations = listOf(
            """{"kind":"teleport","id":1,"body":{}}""",
            """{"kind":"response","id":0,"body":{}}""",
            """{"kind":"response","id":2147483648,"body":{}}""",
            """{"kind":"push","op":"Messages.Posted","body":{}}""",
            """{"kind":"push","op":"messages.posted"}""",
            """{"kind":"request","id":1,"op":"session.hello"}""",
        )
        violations.forEachIndexed { index, json ->
            val (session, fake) = establishedSession()
            val events = session.onSecureFrame(fake.sealJsonText(json), NOW + 1)
            assertEquals(
                "violation $index: $json",
                SessionCloseReason.ENVELOPE_VIOLATION,
                (events.single() as SessionEvent.Closed).reason,
            )
        }
    }

    // --- LP.14 car-role test 5: unknown content ---

    @Test
    fun `car-role 5 - unknown push is delivered as an event and ignored downstream`() {
        val (session, fake) = establishedSession()
        val events = session.onSecureFrame(fake.push("future.thing", JsonValue.Obj(emptyMap())), NOW + 1)
        val push = events.single() as SessionEvent.PushReceived
        assertEquals("future.thing", push.op)
        assertNull(PushCodec.decode(push.op, push.body))
        assertFalse(session.isClosed)
    }

    @Test
    fun `car-role 5 - unknown fields in the hello response do not break the session`() {
        val fake = FakePhoneServer()
        val bodyWithFuture = JsonValue.Obj(
            SessionCodecs.encodeStatusResponse(fake.status).fields + ("future_field" to JsonValue.Num("7")),
        )
        fake.scriptedResponses[ContractNames.OP_SESSION_HELLO] = bodyWithFuture
        val (session, _) = establishedSession(fake)
        assertTrue(session.isEstablished)
        assertFalse(session.isClosed)
    }

    @Test
    fun `car-role 5 - unknown enum values decode as OTHER`() {
        assertEquals(CapabilityStatus.OTHER, CapabilityStatus.fromWire("future_state"))
        assertEquals(ClosingReason.OTHER, ClosingReason.fromWire("exploded"))
        val statusBody = JsonValue.Obj(
            SessionCodecs.encodeStatusResponse(Lp14Vectors.vectorStatus()).fields.toMutableMap().also { fields ->
                val caps = (fields[ContractNames.F_CAPABILITIES] as JsonValue.Obj).fields.toMutableMap()
                val messages = (caps["messages"] as JsonValue.Obj).fields.toMutableMap()
                messages[ContractNames.F_STATE] = JsonValue.Str("shiny_new_state")
                caps["messages"] = JsonValue.Obj(messages)
                fields[ContractNames.F_CAPABILITIES] = JsonValue.Obj(caps)
            },
        )
        val decoded = SessionCodecs.decodeStatusResponse(statusBody)
        assertEquals(CapabilityStatus.OTHER, decoded.stateOf("messages"))
        assertEquals(CapabilityStatus.UNSUPPORTED, decoded.stateOf("not_a_capability"))
    }

    @Test
    fun `car-role 5 - an unknown error code is treated as failed`() {
        val (session, fake) = establishedSession()
        fake.scriptedErrors[ContractNames.OP_SESSION_STATUS] = ContractError("brand_new_code")
        val id = session.sendRequest(ContractNames.OP_SESSION_STATUS, JsonValue.Obj(emptyMap()), NOW + 1)!!
        val frames = fake.onSecureBody(session.pollOutbound()!!)
        val events = session.onSecureFrame(frames.single(), NOW + 2)
        val received = events.single() as SessionEvent.ErrorReceived
        assertEquals(id, received.id)
        assertEquals(ErrorCodeKind.FAILED, received.error.kind)
    }

    // --- LP.14 car-role test 6: write retries reuse the op_key ---

    @Test
    fun `car-role 6 - a timed-out write is re-issued with the identical op_key and body`() {
        val (session, fake) = establishedSession()
        val body = MessagesCodecs.encodeReplyRequest(MessagesReplyRequest("op-key-1", "t-7f3a", "invented reply"))
        val firstId = session.sendRequest(ContractNames.OP_MESSAGES_REPLY, body, NOW + 1)!!
        val firstFrame = session.pollOutbound()!!
        fake.droppedOps += ContractNames.OP_MESSAGES_REPLY
        fake.onSecureBody(firstFrame)
        // messages.reply deadline 8000 + 2000 grace: the car gives up, outcome unknown.
        val timedOut = session.onTick(NOW + 1 + 10_000)
        assertTrue(timedOut.filterIsInstance<SessionEvent.RequestTimedOut>().any { it.id == firstId })
        assertFalse(session.isClosed)
        // A retry reuses the same body object (hence the same op_key); the envelope id differs.
        val secondId = session.sendRequest(ContractNames.OP_MESSAGES_REPLY, body, NOW + 10_001)
        // The given-up request still occupies a slot, but a second send is allowed (8 max).
        assertTrue(secondId != null && secondId != firstId)
        val second = decryptCarFrame(session.pollOutbound()!!, seq = 2)
        val secondBody = second.requireObject(ContractNames.F_BODY)
        assertEquals("op-key-1", secondBody.requireString(ContractNames.F_OP_KEY))
        assertEquals("invented reply", secondBody.requireString(ContractNames.F_TEXT))
    }

    // --- LP.14 car-role test 7: liveness ---

    @Test
    fun `car-role 7 - ping after 30 s idle and close 10 s after an unanswered ping`() {
        val (session, _) = establishedSession()
        assertTrue(session.onTick(NOW + 29_999).isEmpty())
        assertNull(session.pollOutbound())
        assertTrue(session.onTick(NOW + 30_000).isEmpty())
        val ping = decryptCarFrame(session.pollOutbound()!!, seq = 1)
        assertEquals(ContractNames.OP_SESSION_PING, ping.requireString(ContractNames.F_OP))
        assertTrue(session.onTick(NOW + 39_999).isEmpty())
        val closed = session.onTick(NOW + 40_000)
        assertEquals(SessionCloseReason.LIVENESS_TIMEOUT, (closed.single() as SessionEvent.Closed).reason)
    }

    @Test
    fun `car-role 7 - any received frame clears the pending ping deadline`() {
        val (session, fake) = establishedSession()
        session.onTick(NOW + 30_000)
        session.pollOutbound() // the ping itself
        val pushFrame = fake.push(ContractNames.PUSH_MESSAGES_POSTED, threadBody())
        assertTrue(session.onSecureFrame(pushFrame, NOW + 35_000).single() is SessionEvent.PushReceived)
        // 10 s after the ping would have closed an unanswered ping; traffic cleared it.
        assertTrue(session.onTick(NOW + 40_000).none { it is SessionEvent.Closed })
        assertFalse(session.isClosed)
    }

    // --- LP.14 car-role test 8: session.closing unpaired ---

    @Test
    fun `car-role 8 - session_closing unpaired is received and decodes to UNPAIRED`() {
        val (session, fake) = establishedSession()
        val events = session.onSecureFrame(
            fake.push(ContractNames.PUSH_SESSION_CLOSING, SessionCodecs.encodeClosingPush(ClosingReason.UNPAIRED)),
            NOW + 1,
        )
        val push = events.single() as SessionEvent.PushReceived
        assertEquals(ContractNames.PUSH_SESSION_CLOSING, push.op)
        assertEquals(ClosingReason.UNPAIRED, SessionCodecs.decodeClosingPush(push.body))
    }

    // --- LP.14 car-role test 9: posted + active duplicate ---

    @Test
    fun `car-role 9 - the same thread via messages_posted and messages_active carries one thread_id`() {
        // P11 GAP (explicit): dedup to a single use is the MessagesService rule (P11) and is
        // NOT testable at this protocol layer - no production dedup identity exists here yet.
        // At the protocol layer both deliveries must arrive intact and name the same
        // thread_id/identity so the service can use it once; keep this assertion until P11
        // lands a real single-use dedup test.
        val (session, fake) = establishedSession()
        val postedEvents = session.onSecureFrame(
            fake.push(ContractNames.PUSH_MESSAGES_POSTED, threadBody()),
            NOW + 1,
        )
        val posted = (postedEvents.single() as SessionEvent.PushReceived)
        val postedThread = MessagesCodecs.decodePostedPush(posted.body).thread

        fake.scriptedResponses[ContractNames.OP_MESSAGES_ACTIVE] = MessagesCodecs.encodeActiveResponse(
            MessagesActiveResponse(threads = listOf(postedThread), truncated = false),
        )
        val id = session.sendRequest(
            ContractNames.OP_MESSAGES_ACTIVE,
            MessagesCodecs.encodeActiveRequest(MessagesActiveRequest(maxAgeMin = 15)),
            NOW + 2,
        )!!
        val replyFrames = fake.onSecureBody(session.pollOutbound()!!)
        val response = (session.onSecureFrame(replyFrames.single(), NOW + 3).single() as SessionEvent.ResponseReceived)
        assertEquals(id, response.id)
        val activeThreads = MessagesCodecs.decodeActiveResponse(response.body).threads
        assertEquals(listOf("t-7f3a"), activeThreads.map { it.threadId })
        assertEquals(postedThread.threadId, activeThreads.single().threadId)
    }

    // --- LP.14 car-role test 10: late response discarded ---

    @Test
    fun `car-role 10 - a response after the car gave up is discarded and the session stays open`() {
        val (session, fake) = establishedSession()
        val id = session.sendRequest(ContractNames.OP_SESSION_STATUS, JsonValue.Obj(emptyMap()), NOW + 1)!!
        val carFrame = session.pollOutbound()!!
        // session.status deadline 5000 + 2000 grace.
        val timedOut = session.onTick(NOW + 1 + 7_000)
        assertTrue(timedOut.filterIsInstance<SessionEvent.RequestTimedOut>().any { it.id == id })
        assertEquals(1, session.outstandingCount)
        val lateFrames = fake.onSecureBody(carFrame)
        val events = session.onSecureFrame(lateFrames.single(), NOW + 8_000)
        assertTrue("late response must produce no event, got $events", events.isEmpty())
        assertEquals(0, session.outstandingCount)
        assertFalse(session.isClosed)
        assertTrue(session.isEstablished)
    }

    @Test
    fun `session hello on the wire is exactly frame_1`() {
        val fake = FakePhoneServer()
        val record = completePairing(newCarPairing(), fake)
        val (_, keys) = newHandshake(record, fake)
        // The LP.14 vectors keep proto_minor 0 on purpose.
        val hello = SessionHelloRequest(carVersion = "3.0.0", carName = Lp14Vectors.CAR_NAME, protoMinor = 0)
        val session = CarSession(keys, hello)
        session.start(NOW)
        assertArrayEquals(Lp14Vectors.frame1, Lp14Vectors.framed(session.pollOutbound()!!))
    }

    @Test
    fun `outstanding limit - a ninth request is refused without consuming a sequence number`() {
        val (session, _) = establishedSession()
        repeat(8) { index ->
            val id = session.sendRequest(ContractNames.OP_SESSION_STATUS, JsonValue.Obj(emptyMap()), NOW + index)
            assertTrue("request $index must be queued", id != null)
            session.pollOutbound()
        }
        assertNull(session.sendRequest(ContractNames.OP_SESSION_STATUS, JsonValue.Obj(emptyMap()), NOW + 100))
        assertEquals(8, session.outstandingCount)
    }

    private companion object {
        const val NOW: Long = 1_000_000L
    }
}
