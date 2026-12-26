package com.bydmate.app.phonelink

import com.bydmate.app.BuildConfig
import com.bydmate.app.phonelink.protocol.ContractFieldException
import com.bydmate.app.phonelink.protocol.JsonValue
import com.bydmate.app.phonelink.protocol.Operation
import com.bydmate.app.phonelink.protocol.SessionCodecs
import com.bydmate.app.phonelink.protocol.SessionHelloRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Outcome of one operation sent through the link or the debug fake phone. */
sealed interface BackendOutcome {
    /**
     * The phone answered with [body]; [replayed] is true when a write returned an earlier result
     * (LP.6), which [LinkResult.status] reports as [LinkStatus.ALREADY_DONE].
     */
    data class Ok(val body: JsonValue.Obj, val replayed: Boolean = false) : BackendOutcome

    /** The operation failed with [failure]. */
    data class Err(val failure: LinkFailure) : BackendOutcome
}

/**
 * The transport-agnostic operation channel the link sources call.
 *
 * [capability] is the LP.7 capability the operation belongs to, or null for `session.*`
 * operations; [op] is the LP.9 operation; [body] is its encoded request object; [write] marks
 * write operations (they carry `op_key` and can end in `outcome_unknown`).
 */
interface LinkBackend {
    suspend fun call(capability: String?, op: Operation, body: JsonValue.Obj, write: Boolean): BackendOutcome

    /** The version the phone of the current session reports for [capability], or null when unknown. */
    fun capabilityVersion(capability: String): Int? = null
}

/**
 * Routes every link operation either to the real phone ([real]) or, in debug builds only, to the
 * fake phone ([fake]) while [fakeActive] is on.
 *
 * In debug builds the fake phone keeps one session: switching fake mode on sends `session.hello`
 * to it and switching it off sends `session.unpair`, so the strict LP.6 rule of the fake admits
 * the operations that follow. [scope] runs those session transitions; when it is null the first
 * fake operation opens the session itself. In release builds [fakeAvailable] is false and fake
 * mode is ignored.
 */
class LinkBackendRouter(
    private val real: LinkBackend,
    private val fake: LinkBackend? = null,
    private val debugEnabled: Boolean = BuildConfig.DEBUG,
    private val scope: CoroutineScope? = null,
    private val helloRequest: SessionHelloRequest = SessionHelloRequest(carVersion = BuildConfig.VERSION_NAME),
) : LinkBackend {
    private val _fakeActive = MutableStateFlow(false)

    /** Whether operations go to the fake phone; always false in release builds. */
    val fakeActive: StateFlow<Boolean> = _fakeActive.asStateFlow()

    /** Whether the fake phone can be switched on in this build. */
    val fakeAvailable: Boolean get() = debugEnabled && fake != null

    /** Serializes fake-session transitions with fake operations so no operation precedes hello. */
    private val fakeSessionMutex = Mutex()

    /** Whether the router opened the fake phone's session and has not ended it yet. */
    private var fakeSessionOpen = false

    /**
     * Switches operations to the fake phone; ignored in release builds.
     *
     * Turning fake mode on opens the fake phone's session with `session.hello` and turning it off
     * ends it with `session.unpair` ([scope] runs both when set). The first fake operation also
     * opens a still-closed session, so no operation reaches the fake before its hello.
     */
    fun setFakeActive(enabled: Boolean) {
        if (!fakeAvailable) return
        if (_fakeActive.value == enabled) return
        _fakeActive.value = enabled
        scope?.launch { onFakeActiveChanged(enabled) }
    }

    override suspend fun call(capability: String?, op: Operation, body: JsonValue.Obj, write: Boolean): BackendOutcome {
        val fakeBackend = fake
        if (!fakeAvailable || !_fakeActive.value || fakeBackend == null) {
            return real.call(capability, op, body, write)
        }
        return fakeSessionMutex.withLock {
            if (!_fakeActive.value) return@withLock real.call(capability, op, body, write)
            openFakeSessionLocked(fakeBackend)
            if (op == Operation.SESSION_UNPAIR) fakeSessionOpen = false
            fakeBackend.call(capability, op, body, write)
        }
    }

    override fun capabilityVersion(capability: String): Int? {
        val fakeBackend = fake
        if (!fakeAvailable || !_fakeActive.value || fakeBackend == null) return real.capabilityVersion(capability)
        return fakeBackend.capabilityVersion(capability)
    }

    /** Applies the session transition of a toggle once the fake mode is still in that state. */
    private suspend fun onFakeActiveChanged(enabled: Boolean) {
        val fakeBackend = fake ?: return
        fakeSessionMutex.withLock {
            if (_fakeActive.value != enabled) return
            if (enabled) openFakeSessionLocked(fakeBackend) else closeFakeSessionLocked(fakeBackend)
        }
    }

    /** Sends `session.hello` to the fake phone once per opened fake session. */
    private suspend fun openFakeSessionLocked(fakeBackend: LinkBackend) {
        if (fakeSessionOpen) return
        val helloBody = runCatching { SessionCodecs.encodeHelloRequest(helloRequest) }.getOrNull() ?: return
        val outcome = fakeBackend.call(null, Operation.SESSION_HELLO, helloBody, write = false)
        fakeSessionOpen = outcome is BackendOutcome.Ok
    }

    /** Ends the fake phone's session with `session.unpair` when the router opened one. */
    private suspend fun closeFakeSessionLocked(fakeBackend: LinkBackend) {
        if (!fakeSessionOpen) return
        fakeSessionOpen = false
        runCatching {
            fakeBackend.call(null, Operation.SESSION_UNPAIR, SessionCodecs.encodeEmptyBody(), write = false)
        }
    }

    /**
     * Encodes a request with [encode], calls [op] and decodes a successful response with [decode].
     *
     * An encoding [ContractFieldException] means the caller built an invalid request; a decoding
     * one means a malformed response. Both become [LinkStatus.FAILED] without a request round trip.
     * The replay flag of a write response is kept on [LinkResult.Ok], so [LinkResult.status] is
     * [LinkStatus.ALREADY_DONE] for a replayed write (S74).
     */
    internal suspend fun <T> encodeExecute(
        capability: String?,
        op: Operation,
        write: Boolean,
        encode: () -> JsonValue.Obj,
        decode: (JsonValue.Obj) -> T,
    ): LinkResult<T> {
        val body = try {
            encode()
        } catch (e: ContractFieldException) {
            return LinkResult.Err(
                LinkFailure(
                    status = LinkStatus.FAILED,
                    hint = "The car built an invalid ${op.wire} request (field ${e.field}).",
                    detailReason = "bad_request",
                ),
            )
        }
        return when (val outcome = call(capability, op, body, write)) {
            is BackendOutcome.Err -> LinkResult.Err(outcome.failure)
            is BackendOutcome.Ok -> try {
                LinkResult.Ok(decode(outcome.body), outcome.replayed)
            } catch (e: ContractFieldException) {
                LinkResult.Err(
                    LinkFailure(
                        status = LinkStatus.FAILED,
                        hint = "The phone sent a malformed ${op.wire} response (field ${e.field}).",
                        detailReason = "bad_response",
                    ),
                )
            }
        }
    }
}
