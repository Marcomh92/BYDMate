package com.bydmate.app.phonelink

import com.bydmate.app.BuildConfig
import com.bydmate.app.phonelink.protocol.ContractFieldException
import com.bydmate.app.phonelink.protocol.JsonValue
import com.bydmate.app.phonelink.protocol.Operation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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
}

/**
 * Routes every link operation either to the real phone ([real]) or, in debug builds only, to the
 * fake phone ([fake]) while [fakeActive] is on.
 */
class LinkBackendRouter(
    private val real: LinkBackend,
    private val fake: LinkBackend? = null,
    private val debugEnabled: Boolean = BuildConfig.DEBUG,
) : LinkBackend {
    private val _fakeActive = MutableStateFlow(false)

    /** Whether operations go to the fake phone; always false in release builds. */
    val fakeActive: StateFlow<Boolean> = _fakeActive.asStateFlow()

    /** Whether the fake phone can be switched on in this build. */
    val fakeAvailable: Boolean get() = debugEnabled && fake != null

    /** Switches operations to the fake phone; ignored in release builds. */
    fun setFakeActive(enabled: Boolean) {
        if (!fakeAvailable) return
        _fakeActive.value = enabled
    }

    override suspend fun call(capability: String?, op: Operation, body: JsonValue.Obj, write: Boolean): BackendOutcome {
        val fakeBackend = fake
        if (fakeAvailable && _fakeActive.value && fakeBackend != null) return fakeBackend.call(capability, op, body, write)
        return real.call(capability, op, body, write)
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
