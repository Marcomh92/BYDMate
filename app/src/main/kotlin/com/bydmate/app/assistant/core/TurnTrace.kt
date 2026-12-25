package com.bydmate.app.assistant.core

import com.bydmate.app.assistant.llm.LlmProviderMetadata
import com.bydmate.app.assistant.llm.LlmUsage
import com.bydmate.app.assistant.safety.ActionOrigin
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.GateDecision
import com.bydmate.app.assistant.safety.MemoryWriteDecision
import com.bydmate.app.assistant.safety.SensitiveActionKind
import org.json.JSONObject

/** One LLM round of a turn (Section 4.18). */
data class RoundTrace(
    val index: Int,
    /** Time to first text delta from the round start (ms), or null when the round produced no text. */
    val ttftMs: Long? = null,
    val durationMs: Long = 0L,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val cachedTokens: Int = 0,
    /** Approximate UTF-8 bytes of the provider metadata kept on the assistant message for replay. */
    val metadataBytes: Int = 0,
    val finishReason: String? = null,
    /** UTF-8 bytes of the reply text the round produced. */
    val textBytes: Int = 0,
    /** Number of tool calls the round requested. */
    val toolCalls: Int = 0,
    /** Typed failure when the round ended in an error or interruption. */
    val failure: AssistantFailure? = null,
    /** Redacted, truncated provider response body of an HTTP failure, or null. */
    val httpBody: String? = null,
)

/** One tool call executed in a turn; [args] is already redacted per INV-311. */
data class ToolCallTrace(
    val name: String,
    val args: String,
    val durationMs: Long,
    /** Outcome code as the tool reported it (for example `found`, `needs_confirmation`, `skipped`). */
    val status: String,
    val ok: Boolean,
)

/** Kind of safety decision recorded in the trace. */
enum class SafetyDecisionKind(val wire: String) {
    /** [SensitiveActionGate][com.bydmate.app.assistant.safety.SensitiveActionGate] decision. */
    GATE("gate"),

    /** [MemoryWriteGuard][com.bydmate.app.assistant.safety.MemoryWriteGuard] decision. */
    GUARD("guard"),
}

/** One gate or memory guard decision of a turn (Section 4.18). */
data class SafetyDecisionTrace(val kind: SafetyDecisionKind, val subject: String, val decision: String)

/** Model text a response produced but the app did not speak (AV-07, AV-14), with the reason. */
data class UnspokenTextTrace(val text: String, val reason: String)

/** A spoken reply shortened by the length backstop (Section 4.10). */
data class LengthTrimTrace(val originalChars: Int, val keptChars: Int, val reason: String)

/** Stage events of a turn: message enqueue to audio latency and card show/hide (Sections 4.10, 4.18). */
sealed interface StageTraceEvent {
    /** Monotonic time (ms) of the event. */
    val atMs: Long

    /** A spoken message was queued for TTS. */
    data class MessageEnqueued(override val atMs: Long, val messageId: String, val chars: Int) : StageTraceEvent

    /** Audio of a queued message started; [enqueueToAudioMs] is the latency since [MessageEnqueued]. */
    data class MessageAudioStarted(
        override val atMs: Long,
        val messageId: String,
        val enqueueToAudioMs: Long? = null,
    ) : StageTraceEvent

    /** Audio of a message finished. */
    data class MessageAudioEnded(override val atMs: Long, val messageId: String) : StageTraceEvent

    /** A card became visible; [replaces] is the card it replaced, if any. */
    data class CardShown(
        override val atMs: Long,
        val cardId: String,
        val kind: VisibleCardKind,
        val replaces: String? = null,
    ) : StageTraceEvent

    /** A card was hidden; [reason] is the lifecycle reason (closed, expired, replaced, session ended). */
    data class CardHidden(override val atMs: Long, val cardId: String, val reason: String) : StageTraceEvent
}

/** Lifecycle point of one initiative recorded in the trace (Section 4.8.5). */
enum class InitiativeTraceKind(val wire: String) {
    CREATED("created"),
    HELD("held"),
    DROPPED("dropped"),
    DELIVERED("delivered"),
    DELIVERED_LATE("delivered late"),
}

/**
 * One initiative event: [id] identifies the initiative (never content), [reason] carries the
 * hold or drop reason, and [heldMs] the hold duration.
 */
data class InitiativeTraceEvent(
    val id: String,
    val kind: InitiativeTraceKind,
    val reason: String? = null,
    val heldMs: Long? = null,
)

/** Lifecycle point of one proposal recorded in the trace (Appendix B). */
enum class ProposalTraceKind(val wire: String) {
    CREATED("created"),
    CONFIRMED("confirmed"),
    CONFIRMED_BY_TAP("confirmed by tap"),
    CANCELLED("cancelled"),
    EXPIRED("expired"),
    SUPERSEDED("superseded"),
    FAILED("failed"),
}

/** One proposal event of a turn: the model-facing ref `x<n>`, its kind and an optional non-content action label. */
data class ProposalTraceEvent(val ref: String, val kind: ProposalTraceKind, val action: String? = null)

/** Point of the notification strip lifecycle recorded in the trace (Section 4.6.3). */
enum class StripTraceKind(val wire: String) {
    QUEUED("queued"),
    SHOWN("shown"),
    WAITED("waited"),
    PLAYED("played"),
    DISMISSED("dismissed"),
    EXPIRED("expired"),
    REPLACED("replaced"),
}

/**
 * One notification-strip event: [strip] is the strip kind (`message`, `earlier_messages`,
 * `missed_call`), [ref] the thread or contact ref, and [reason] an optional wait or dismiss reason.
 */
data class StripTraceEvent(
    val atMs: Long,
    val kind: StripTraceKind,
    val strip: String,
    val ref: String? = null,
    val reason: String? = null,
)

/** One link RPC timing: the contract op name, its latency and payload sizes, never content. */
data class LinkRpcTraceEvent(
    val op: String,
    val latencyMs: Long,
    val requestBytes: Int = 0,
    val responseBytes: Int = 0,
    val ok: Boolean = true,
    val error: String? = null,
)

/**
 * One redaction of tool arguments in a trace (Section 4.10 item 17): [tool] and the redacted
 * [field] with the [chars] length that replaced its text. [WHOLE_ARGUMENTS] marks arguments
 * replaced as a whole.
 */
data class RedactionTraceEvent(val tool: String, val field: String, val chars: Int) {
    companion object {
        /** Field name used when the whole argument object was replaced by its length. */
        const val WHOLE_ARGUMENTS = "*"
    }
}

/** A redacted argument string and the redaction events it produced. */
private data class RedactedArguments(val text: String, val redactions: List<RedactionTraceEvent>)

/**
 * Diagnostic trace of one assistant turn (Section 4.18).
 *
 * Records the origin, per-round TTFT/duration/tokens/cached tokens/provider-metadata bytes, tool
 * calls with redacted arguments (INV-311), gate and guard decisions, unspoken text and length
 * trims, Stage events (message enqueue-to-audio latency, card show/hide), notification strip
 * lifecycle events ([stripEvents], recorded through [strip]), initiative events ([initiatives]),
 * proposal events ([proposals]), link RPC timings ([linkRpcs]), argument redactions
 * ([redactions]) and the first-audio latency. Logs ops, sizes, timings and refs, never content
 * (Section 4.14). [lines] and [dump] render it as English text for the voice journal and the
 * debug chat. All times come from [clock] (monotonic milliseconds).
 *
 * Safe to call from the turn coroutine and from Stage callbacks on the main thread.
 */
@Suppress("TooManyFunctions", "LongParameterList") // one recorder method per traced event kind
class TurnTrace(
    val origin: ActionOrigin,
    val turnId: Long? = null,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val roundList = mutableListOf<RoundTrace>()
    private val toolList = mutableListOf<ToolCallTrace>()
    private val safetyList = mutableListOf<SafetyDecisionTrace>()
    private val unspokenList = mutableListOf<UnspokenTextTrace>()
    private val trimList = mutableListOf<LengthTrimTrace>()
    private val stageList = mutableListOf<StageTraceEvent>()
    private val stripList = mutableListOf<StripTraceEvent>()
    private val initiativeList = mutableListOf<InitiativeTraceEvent>()
    private val proposalList = mutableListOf<ProposalTraceEvent>()
    private val linkRpcList = mutableListOf<LinkRpcTraceEvent>()
    private val redactionList = mutableListOf<RedactionTraceEvent>()
    private val enqueuedAtMs = LinkedHashMap<String, Long>()

    private var startedAtMs: Long? = null
    private var endedAtMs: Long? = null
    private var firstTextDeltaAtMs: Long? = null
    private var firstAudioAtMs: Long? = null
    private var roundStartMs: Long? = null
    private var roundTextStartMs: Long? = null
    private var roundIndex = 0
    private var outcome = "running"

    /** Snapshot of the recorded rounds, in order. */
    val rounds: List<RoundTrace>
        @Synchronized get() = roundList.toList()

    /** Snapshot of the recorded tool calls, in execution order. */
    val toolCalls: List<ToolCallTrace>
        @Synchronized get() = toolList.toList()

    /** Snapshot of the gate and guard decisions, in order. */
    val safetyDecisions: List<SafetyDecisionTrace>
        @Synchronized get() = safetyList.toList()

    /** Snapshot of the unspoken model texts. */
    val unspokenTexts: List<UnspokenTextTrace>
        @Synchronized get() = unspokenList.toList()

    /** Snapshot of the length trims. */
    val lengthTrims: List<LengthTrimTrace>
        @Synchronized get() = trimList.toList()

    /** Snapshot of the Stage events. */
    val stageEvents: List<StageTraceEvent>
        @Synchronized get() = stageList.toList()

    /** Snapshot of the initiative events, in order. */
    val initiatives: List<InitiativeTraceEvent>
        @Synchronized get() = initiativeList.toList()

    /** Snapshot of the proposal events, in order. */
    val proposals: List<ProposalTraceEvent>
        @Synchronized get() = proposalList.toList()

    /** Snapshot of the notification-strip events, in order. */
    val stripEvents: List<StripTraceEvent>
        @Synchronized get() = stripList.toList()

    /** Snapshot of the link RPC timings, in order. */
    val linkRpcs: List<LinkRpcTraceEvent>
        @Synchronized get() = linkRpcList.toList()

    /** Snapshot of the argument redaction events, in order. */
    val redactions: List<RedactionTraceEvent>
        @Synchronized get() = redactionList.toList()

    /** The monotonic clock of this trace, for callers that time a tool call themselves. */
    fun now(): Long = clock()

    /** Latency from turn start to the first text delta (ms), or null when none arrived. */
    val firstTextDeltaLatencyMs: Long?
        @Synchronized get() = startedAtMs?.let { start -> firstTextDeltaAtMs?.minus(start) }

    /** Latency from turn start to the first audio of a spoken message (ms), or null when none played. */
    val firstAudioLatencyMs: Long?
        @Synchronized get() = startedAtMs?.let { start -> firstAudioAtMs?.minus(start) }

    /** Total turn duration (ms) once [turnEnded] was called, otherwise null. */
    val totalMs: Long?
        @Synchronized get() = startedAtMs?.let { start -> endedAtMs?.minus(start) }

    /** Final outcome label once set by [turnEnded] (for example `done`, `cancelled`, `failed`); `running` before. */
    val outcomeLabel: String
        @Synchronized get() = outcome

    /** Marks the turn start; the first call wins (a turn may start its clock before the first round). */
    @Synchronized
    fun turnStarted(atMs: Long = clock()) {
        if (startedAtMs == null) startedAtMs = atMs
    }

    /** Starts the next LLM round; [roundStarted] also starts the turn clock when no [turnStarted] preceded it. */
    @Synchronized
    fun roundStarted(atMs: Long = clock()) {
        if (startedAtMs == null) startedAtMs = atMs
        roundIndex += 1
        roundStartMs = atMs
        roundTextStartMs = null
    }

    /** Records a text delta of the current round: fixes the round TTFT and the turn's first-text latency. */
    @Synchronized
    fun roundTextDelta(atMs: Long = clock()) {
        if (roundStartMs == null) return
        if (roundTextStartMs == null) roundTextStartMs = atMs
        if (firstTextDeltaAtMs == null) firstTextDeltaAtMs = atMs
    }

    /** Finishes the current round with its usage, finish reason and provider metadata. */
    @Synchronized
    fun roundFinished(
        usage: LlmUsage = LlmUsage(),
        finishReason: String? = null,
        metadata: LlmProviderMetadata? = null,
        textBytes: Int = 0,
        toolCallCount: Int = 0,
        atMs: Long = clock(),
    ) {
        val start = roundStartMs ?: return
        roundList += RoundTrace(
            index = roundIndex,
            ttftMs = roundTextStartMs?.let { it - start },
            durationMs = (atMs - start).coerceAtLeast(0L),
            promptTokens = usage.promptTokens,
            completionTokens = usage.completionTokens,
            cachedTokens = usage.cachedTokens,
            metadataBytes = providerMetadataBytes(metadata),
            finishReason = finishReason,
            textBytes = textBytes,
            toolCalls = toolCallCount,
        )
        roundStartMs = null
        roundTextStartMs = null
    }

    /**
     * Finishes the current round with a typed failure (error, timeout or cancellation);
     * [textBytes] is the UTF-8 size of the partial text the round had streamed.
     */
    @Synchronized
    fun roundFailed(
        failure: AssistantFailure,
        textBytes: Int = 0,
        atMs: Long = clock(),
        httpBody: String? = null,
    ) {
        val start = roundStartMs ?: return
        roundList += RoundTrace(
            index = roundIndex,
            ttftMs = roundTextStartMs?.let { it - start },
            durationMs = (atMs - start).coerceAtLeast(0L),
            textBytes = textBytes,
            failure = failure,
            httpBody = httpBody,
        )
        roundStartMs = null
        roundTextStartMs = null
    }

    /** Records one finished tool call; [arguments] is redacted here for [REDACTED_ARG_TOOLS]. */
    @Synchronized
    fun toolFinished(
        name: String,
        arguments: String,
        status: String,
        ok: Boolean,
        startedAtMs: Long,
        atMs: Long = clock(),
    ) {
        val redacted = redact(name, arguments)
        redactionList += redacted.redactions
        toolList += ToolCallTrace(
            name = name,
            args = redacted.text,
            durationMs = (atMs - startedAtMs).coerceAtLeast(0L),
            status = status,
            ok = ok,
        )
    }

    /** Records one sensitive-action gate decision. */
    fun gateDecision(action: SensitiveActionKind, target: ActionTarget, decision: GateDecision) {
        val subject = "${action.wire} ${describeTarget(target)}"
        val verdict = when (decision) {
            GateDecision.Allowed -> "allowed"
            is GateDecision.ConfirmationRequired ->
                "${decision.status.wire} (proposal ${decision.proposal.id})"
            is GateDecision.Denied -> "denied: ${decision.reason.wire}"
        }
        recordSafety(SafetyDecisionKind.GATE, subject, verdict)
    }

    /** Records one memory guard decision for [action] (and an optional [target] such as a fact id). */
    fun guardDecision(action: String, decision: MemoryWriteDecision, target: String? = null) {
        val subject = if (target.isNullOrBlank()) action else "$action ${sanitize(target, MAX_IDENTIFIER_CHARS)}"
        recordSafety(SafetyDecisionKind.GUARD, subject, decision.wire)
    }

    /** Records model text that the app did not speak (AV-07) and why. */
    @Synchronized
    fun unspoken(text: String, reason: String) {
        unspokenList += UnspokenTextTrace(sanitize(text), reason)
    }

    /** Records a length-backstop trim of a spoken reply (Section 4.10). */
    @Synchronized
    fun lengthTrim(originalChars: Int, keptChars: Int, reason: String) {
        trimList += LengthTrimTrace(originalChars, keptChars, reason)
    }

    /** Ends the turn with [outcome] (`done`, `cancelled`, `failed`, ...). */
    @Synchronized
    fun turnEnded(outcome: String = "done", atMs: Long = clock()) {
        endedAtMs = atMs
        this.outcome = outcome
    }

    /** Records that a message was queued to the speech sink. */
    @Synchronized
    fun messageEnqueued(messageId: String, chars: Int, atMs: Long = clock()) {
        enqueuedAtMs[messageId] = atMs
        stageList += StageTraceEvent.MessageEnqueued(atMs, messageId, chars)
    }

    /** Records audio start of a message and its enqueue-to-audio latency; fixes the first-audio latency. */
    @Synchronized
    fun messageAudioStarted(messageId: String, atMs: Long = clock()) {
        val latency = enqueuedAtMs[messageId]?.let { (atMs - it).coerceAtLeast(0L) }
        if (firstAudioAtMs == null) firstAudioAtMs = atMs
        stageList += StageTraceEvent.MessageAudioStarted(atMs, messageId, latency)
    }

    /** Records audio end of a message. */
    @Synchronized
    fun messageAudioEnded(messageId: String, atMs: Long = clock()) {
        stageList += StageTraceEvent.MessageAudioEnded(atMs, messageId)
    }

    /** Records that a card became visible; [replaces] is the card it replaced, if any. */
    @Synchronized
    fun cardShown(cardId: String, kind: VisibleCardKind, replaces: String? = null, atMs: Long = clock()) {
        stageList += StageTraceEvent.CardShown(atMs, cardId, kind, replaces)
    }

    /** Records that a card was hidden with [reason]. */
    @Synchronized
    fun cardHidden(cardId: String, reason: String, atMs: Long = clock()) {
        stageList += StageTraceEvent.CardHidden(atMs, cardId, reason)
    }

    /**
     * Records one initiative lifecycle event (Section 4.8.5): created, held (with [reason] and
     * [heldMs]), dropped (expired, rate-limited or setting off) or delivered (late).
     */
    @Synchronized
    fun initiative(id: String, kind: InitiativeTraceKind, reason: String? = null, heldMs: Long? = null) {
        initiativeList += InitiativeTraceEvent(
            id = clean(id),
            kind = kind,
            reason = reason?.let(::clean),
            heldMs = heldMs,
        )
    }

    /** Records one proposal lifecycle event (Appendix B): created, confirmed, cancelled, expired or superseded. */
    @Synchronized
    fun proposal(ref: String, kind: ProposalTraceKind, action: String? = null) {
        proposalList += ProposalTraceEvent(ref = clean(ref), kind = kind, action = action?.let(::clean))
    }

    /** Records one notification-strip lifecycle event (Section 4.6.3); never carries message text. */
    @Synchronized
    fun strip(
        stripKind: String,
        kind: StripTraceKind,
        ref: String? = null,
        reason: String? = null,
        atMs: Long = clock(),
    ) {
        stripList += StripTraceEvent(
            atMs = atMs,
            kind = kind,
            strip = clean(stripKind),
            ref = ref?.let(::clean),
            reason = reason?.let(::clean),
        )
    }

    /** Records one link RPC timing (Section 4.16): op, latency and sizes only, never content. */
    @Synchronized
    fun linkRpc(
        op: String,
        latencyMs: Long,
        requestBytes: Int = 0,
        responseBytes: Int = 0,
        ok: Boolean = true,
        error: String? = null,
    ) {
        linkRpcList += LinkRpcTraceEvent(
            op = clean(op),
            latencyMs = latencyMs,
            requestBytes = requestBytes,
            responseBytes = responseBytes,
            ok = ok,
            error = error?.let(::clean),
        )
    }

    /** Records one argument redaction (Section 4.10 item 17): tool and field with the length that replaced the text. */
    @Synchronized
    fun redaction(tool: String, field: String, chars: Int) {
        redactionList += RedactionTraceEvent(clean(tool), clean(field), chars)
    }

    /** Renders the trace as English text lines for the voice journal and the debug chat. */
    @Synchronized
    fun lines(): List<String> {
        val result = mutableListOf<String>()
        result += headerLine()
        roundList.forEach { round -> result += roundLine(round) }
        toolList.forEach { call -> result += toolLine(call) }
        safetyList.forEach { decision -> result += "${decision.kind.wire} ${decision.subject}: ${decision.decision}" }
        unspokenList.forEach { item -> result += "unspoken \"${item.text}\" (${item.reason})" }
        trimList.forEach { item -> result += "trim ${item.originalChars} -> ${item.keptChars} chars (${item.reason})" }
        stageList.forEach { event -> result += stageLine(event) }
        stripList.forEach { event -> result += stripLine(event) }
        initiativeList.forEach { event -> result += initiativeLine(event) }
        proposalList.forEach { event -> result += proposalLine(event) }
        linkRpcList.forEach { event -> result += linkRpcLine(event) }
        redactionList.forEach { event -> result += redactionLine(event) }
        return result
    }

    /** Renders [lines] as one newline-joined block. */
    fun dump(): String = lines().joinToString("\n")

    @Synchronized
    private fun recordSafety(kind: SafetyDecisionKind, subject: String, decision: String) {
        safetyList += SafetyDecisionTrace(kind, sanitize(subject), sanitize(decision))
    }

    @Synchronized
    private fun headerLine(): String = buildString {
        append("turn origin=").append(origin.name)
        turnId?.let { append(" id=").append(it) }
        append(" outcome=").append(outcome)
        totalMs?.let { append(" total=").append(it).append("ms") }
        firstTextDeltaLatencyMs?.let { append(" firstText=").append(it).append("ms") }
        firstAudioLatencyMs?.let { append(" firstAudio=").append(it).append("ms") }
    }

    private fun roundLine(round: RoundTrace): String = buildString {
        append("round ").append(round.index)
        round.ttftMs?.let { append(" ttft=").append(it).append("ms") }
        append(" duration=").append(round.durationMs).append("ms")
        append(" tokens=").append(round.promptTokens).append('/').append(round.completionTokens)
        append(" cached=").append(round.cachedTokens)
        append(" metadata=").append(round.metadataBytes).append('B')
        append(" text=").append(round.textBytes).append('B')
        append(" tools=").append(round.toolCalls)
        round.finishReason?.let { append(" finish=").append(it) }
        round.failure?.let { append(" failure=").append(it.key) }
        round.httpBody?.let { append(" httpBody=").append(it) }
    }

    private fun toolLine(call: ToolCallTrace): String {
        val verdict = if (call.ok) "ok" else "fail"
        return "tool ${call.name} args=${call.args} -> $verdict ${call.status} ${call.durationMs}ms"
    }

    private fun stageLine(event: StageTraceEvent): String = when (event) {
        is StageTraceEvent.MessageEnqueued ->
            "stage message ${event.messageId} enqueued (${event.chars} chars)"
        is StageTraceEvent.MessageAudioStarted -> {
            val latency = event.enqueueToAudioMs?.let { " enqueue-to-audio=${it}ms" }.orEmpty()
            "stage message ${event.messageId} audio start$latency"
        }
        is StageTraceEvent.MessageAudioEnded -> "stage message ${event.messageId} audio end"
        is StageTraceEvent.CardShown -> {
            val replaces = event.replaces?.let { " replaces $it" }.orEmpty()
            "stage card ${event.cardId} ${event.kind.wire} shown$replaces"
        }
        is StageTraceEvent.CardHidden -> "stage card ${event.cardId} hidden: ${event.reason}"
    }

    private fun stripLine(event: StripTraceEvent): String = buildString {
        append("strip ").append(event.strip).append(' ').append(event.kind.wire)
        event.ref?.let { append(" ref=").append(it) }
        event.reason?.let { append(" reason=").append(it) }
    }

    private fun initiativeLine(event: InitiativeTraceEvent): String = buildString {
        append("initiative ").append(event.id).append(' ').append(event.kind.wire)
        event.reason?.let { append(" reason=").append(it) }
        event.heldMs?.let { append(" held=").append(it).append("ms") }
    }

    private fun proposalLine(event: ProposalTraceEvent): String = buildString {
        append("proposal ").append(event.ref).append(' ').append(event.kind.wire)
        event.action?.let { append(" action=").append(it) }
    }

    private fun linkRpcLine(event: LinkRpcTraceEvent): String = buildString {
        append("link ").append(event.op).append(' ').append(event.latencyMs).append("ms")
        append(" req=").append(event.requestBytes).append('B')
        append(" resp=").append(event.responseBytes).append('B')
        append(if (event.ok) " ok" else " fail")
        event.error?.let { append(" error=").append(it) }
    }

    private fun redactionLine(event: RedactionTraceEvent): String =
        "redacted ${event.tool}.${event.field} ${event.chars} chars"

    private fun describeTarget(target: ActionTarget): String = when (target) {
        is ActionTarget.Entity -> target.ref.value
        is ActionTarget.VehicleCommand ->
            if (target.value != null) "${target.command} ${ContextSanitizer.maskPhoneNumbers(target.value)}" else target.command
        ActionTarget.ForgetAll -> "all"
        is ActionTarget.CalendarWrite -> ContextSanitizer.maskPhoneNumbers(target.key)
        is ActionTarget.MessageWrite -> ContextSanitizer.maskPhoneNumbers(target.key)
        is ActionTarget.ReminderWrite -> ContextSanitizer.maskPhoneNumbers(target.key)
    }

    companion object {
        /** Maximum characters of free text or tool arguments in a trace line. */
        const val TRACE_TEXT_CHARS = 200

        private val FULL_REDACTED_ARG_TOOLS: Set<String> = setOf("contact_details", "call", "reminders", "confirm")

        private const val SEND_MESSAGE_TOOL = "send_message"
        private const val CALENDAR_CHANGE_TOOL = "calendar_change"

        private val FIELD_REDACTED_ARG_FIELDS: Map<String, List<String>> = mapOf(
            SEND_MESSAGE_TOOL to listOf("text"),
            CALENDAR_CHANGE_TOOL to listOf("title", "location"),
        )

        /**
         * Tools whose arguments never reach a trace in clear text: their arguments are recorded
         * with lengths instead (INV-311 and Section 4.10 item 17). `contact_details`, `call`,
         * `reminders` and `confirm` are replaced by `<N chars, redacted>`; for `send_message`
         * the `text` field is replaced by `<N chars>`, and for `calendar_change` the `title`
         * and `location` fields are, keeping the other arguments readable.
         */
        val REDACTED_ARG_TOOLS: Set<String> = FULL_REDACTED_ARG_TOOLS + FIELD_REDACTED_ARG_FIELDS.keys

        private const val MAX_IDENTIFIER_CHARS = 60
        private val WHITESPACE = Regex("\\s+")

        /** Redacts tool arguments for traces: always for [REDACTED_ARG_TOOLS], otherwise clipped free text. */
        fun redactArguments(name: String, arguments: String): String = redact(name, arguments).text

        /**
         * Redacts tool arguments for [name] and returns the string plus the redaction events it
         * produced. Field-level redaction edits the parsed top-level members, so a nested key of
         * the same name cannot steer it; a listed field is replaced whatever its JSON value type;
         * unparseable arguments fall back to the whole-argument marker.
         */
        private fun redact(name: String, arguments: String): RedactedArguments = when {
            name in FULL_REDACTED_ARG_TOOLS -> wholeArgumentRedaction(name, arguments)
            name in FIELD_REDACTED_ARG_FIELDS -> redactFields(name, arguments, FIELD_REDACTED_ARG_FIELDS.getValue(name))
            else -> RedactedArguments(sanitize(arguments), emptyList())
        }

        private fun redactFields(tool: String, arguments: String, fields: List<String>): RedactedArguments {
            val json = runCatching { JSONObject(arguments) }.getOrNull()
                ?: return wholeArgumentRedaction(tool, arguments)
            val lengths = LinkedHashMap<String, Int>()
            for (field in fields) {
                val value = if (json.has(field)) json.opt(field) else null
                // Any JSON value type is replaced, so text cannot hide in a wrong-typed value.
                if (value != null) lengths[field] = value.toString().length
            }
            if (lengths.isEmpty()) return RedactedArguments(sanitize(arguments), emptyList())
            val redactions = ArrayList<RedactionTraceEvent>(lengths.size)
            for ((field, chars) in lengths) {
                json.put(field, "<$chars chars>")
                redactions += RedactionTraceEvent(tool, field, chars)
            }
            return RedactedArguments(sanitize(json.toString()), redactions)
        }

        private fun wholeArgumentRedaction(tool: String, arguments: String): RedactedArguments =
            RedactedArguments(
                fullRedactionMarker(arguments.length),
                listOf(RedactionTraceEvent(tool, RedactionTraceEvent.WHOLE_ARGUMENTS, arguments.length)),
            )

        private fun fullRedactionMarker(chars: Int): String = "<$chars chars, redacted>"

        /** Collapses whitespace and clips a trace identifier or label to [MAX_IDENTIFIER_CHARS]. */
        private fun clean(value: String): String = sanitize(value, MAX_IDENTIFIER_CHARS)

        /** Collapses whitespace and clips the text to [maxChars] (default [TRACE_TEXT_CHARS]) with a trailing `...`. */
        fun sanitize(text: String, maxChars: Int = TRACE_TEXT_CHARS): String {
            val oneLine = ContextSanitizer.maskPhoneNumbers(text.replace(WHITESPACE, " ").trim())
            if (oneLine.length <= maxChars) return oneLine
            return oneLine.take((maxChars - 3).coerceAtLeast(0)).trimEnd() + "..."
        }
    }
}

/** UTF-8 byte size of [text]; the unit used by [TurnTrace] metadata bytes and [Compactor.historyBytes]. */
internal fun utf8Length(text: String): Int = text.toByteArray(Charsets.UTF_8).size

/**
 * Approximate UTF-8 bytes of the provider metadata replayed for one assistant message: the JSON
 * of `messageFields` plus every `toolCallFields` entry with its tool call id. Keys are counted,
 * so metadata carried in field names is not read as zero; the value is for diagnostics and the
 * compaction budget, not an exact wire-size measurement.
 */
internal fun providerMetadataBytes(metadata: LlmProviderMetadata?): Int {
    if (metadata == null) return 0
    var total = metadata.messageFields?.let { utf8Length(it.toString()) } ?: 0
    metadata.toolCallFields.forEach { (callId, fields) ->
        total += utf8Length(callId) + utf8Length(fields.toString())
    }
    return total
}
