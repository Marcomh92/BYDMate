package com.bydmate.app.phonelink

import com.bydmate.app.phonelink.protocol.CallLogQueryRequest
import com.bydmate.app.phonelink.protocol.CallsCodecs
import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.phonelink.protocol.Operation

/**
 * Call operations over the phone link (`call_log.query` and `call_control.*`, LP.9; plan section
 * 4.3.5).
 *
 * Call-log entries and call states are phone content: keep them in memory only (AV-16).
 */
class LinkCallsSource internal constructor(private val backend: LinkBackendRouter) {

    /**
     * Call-log entries matching [query], newest first (`call_log.query`).
     *
     * [PhoneCallLogQuery.types] defaults to missed calls only; [PhoneCallLogQuery.limit] is 1..50
     * and the phone may return fewer entries.
     */
    suspend fun query(query: PhoneCallLogQuery = PhoneCallLogQuery()): LinkResult<List<PhoneCallLogEntry>> =
        backend.encodeExecute(
            capability = CAPABILITY,
            op = Operation.CALL_LOG_QUERY,
            write = false,
            encode = {
                CallsCodecs.encodeQueryRequest(
                    CallLogQueryRequest(
                        types = query.types.map { it.toProtocol() },
                        limit = query.limit,
                        sinceMs = query.sinceMs,
                    ),
                )
            },
            decode = { body -> CallsCodecs.decodeQueryResponse(body).calls.map { it.toPhone() } },
        )

    /** Answers the ringing call (`call_control.answer`). */
    suspend fun answer(): LinkResult<Unit> = control(Operation.CALL_CONTROL_ANSWER)

    /** Declines the ringing call (`call_control.decline`). */
    suspend fun decline(): LinkResult<Unit> = control(Operation.CALL_CONTROL_DECLINE)

    /** Ends the active call (`call_control.hangup`). */
    suspend fun hangup(): LinkResult<Unit> = control(Operation.CALL_CONTROL_HANGUP)

    private suspend fun control(op: Operation): LinkResult<Unit> = backend.encodeExecute(
        capability = CONTROL_CAPABILITY,
        op = op,
        write = false,
        encode = { CallsCodecs.encodeControlRequest() },
        decode = { CallsCodecs.decodeControlResponse(it); Unit },
    )

    companion object {
        /** Capability of `call_log.query`. */
        const val CAPABILITY = ContractNames.CAP_CALL_LOG

        /** Capability of `call_control.*`. */
        const val CONTROL_CAPABILITY = ContractNames.CAP_CALL_CONTROL
    }
}
