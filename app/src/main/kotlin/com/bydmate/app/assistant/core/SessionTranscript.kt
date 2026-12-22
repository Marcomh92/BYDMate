package com.bydmate.app.assistant.core

import com.bydmate.app.assistant.llm.LlmProviderMetadata
import com.bydmate.app.diagnostics.TraceSanitizer
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** Schema version written into every [SessionTranscript] and into the store file. */
const val SESSION_TRANSCRIPT_SCHEMA_VERSION = 1

/**
 * Size limits of one [SessionTranscript] chain and of its parts.
 *
 * Free text fields keep at most [MAX_FIELD_CHARS] characters; lists keep their newest
 * [MAX_TURNS] / [MAX_ROUNDS] / ... entries. [MAX_CHAIN_BYTES] bounds the serialized chain as a
 * whole: [SessionTranscriptCodec.bounded] drops the oldest turns and, as a last resort, shrinks
 * the newest turn until the chain fits.
 *
 * [SessionTranscriptStore.MAX] chains of [MAX_CHAIN_BYTES] fit into the store file's 2 MB cap
 * (10 * 192 KB = 1.92 MB), so the in-memory ring and the file ring never diverge.
 */
object SessionTranscriptLimits {
    /** Longest free text, tool argument/result or error message kept in a transcript field. */
    const val MAX_FIELD_CHARS = 2000

    /** Longest identifier kept (chain id, session id, route, model, tool name, call id). */
    const val MAX_ID_CHARS = 120

    /**
     * Serialized UTF-8 size cap of one chain (192 KB, so ten chains fit the store's 2 MB file).
     */
    const val MAX_CHAIN_BYTES = 192 * 1024

    /** Newest turns kept per chain; older turns are dropped first when the chain overflows. */
    const val MAX_TURNS = 100

    /** Rounds kept per turn. */
    const val MAX_ROUNDS = 64

    /** Tool entries kept per turn. */
    const val MAX_TOOLS = 64

    /** Stage events kept per turn. */
    const val MAX_STAGE_EVENTS = 200

    /** Safety decisions kept per turn. */
    const val MAX_SAFETY_DECISIONS = 64

    /** Error entries kept per turn. */
    const val MAX_ERRORS = 32

    /** Lines kept per text list (unspoken, reasoning, spoken, displayed). */
    const val MAX_LINES = 16

    /** Conversation session ids kept per chain. */
    const val MAX_SESSIONS = 32

    /** Compaction markers kept per chain. */
    const val MAX_COMPACTIONS = 16

    internal const val COMPACT_FIELD_CHARS = 300
    internal const val COMPACT_ROUNDS = 8
    internal const val COMPACT_TOOLS = 8
    internal const val COMPACT_STAGE_EVENTS = 32
    internal const val COMPACT_LINES = 4
    internal const val COMPACT_ERRORS = 8
}

/** Outcome of one sanitization pass: [text] as it may be stored and whether anything was masked. */
data class SanitizedText(val text: String, val redacted: Boolean)

/**
 * Reasoning text extracted from a round's provider metadata: the sanitized [entries] (oldest
 * first, at most [SessionTranscriptLimits.MAX_LINES] after bounding) and whether masking changed
 * any of them.
 */
data class ExtractedReasoning(val entries: List<String>, val redacted: Boolean)

/**
 * One conversation chain transcript: the conversation context that was sent to the LLM API.
 *
 * A chain starts with a conversation and survives that conversation's internal compaction
 * (compaction successors inherit the chain and add their conversation id to [sessionIds]). A new
 * chain starts when the conversation itself ends: after the `assistant_idle_minutes` idle long
 * timeout or a model-facing settings change. [turns] is chronological, oldest first; [finalized]
 * is true once a newer chain replaced this one or the chain was closed explicitly.
 *
 * The transcript keeps full debugging detail (LLM rounds, tool envelopes, reasoning, TTS lines,
 * stage timings, errors), but every text field passed through [SessionTranscriptSanitizer]:
 * phone numbers, coordinates/addresses, contact identifiers and secrets are masked, and the
 * tools whose arguments stay on the device (`contact_details`, `call`) keep only a
 * `<N chars, redacted>` placeholder. Provider metadata blobs are never stored except the
 * extracted reasoning text. The `redacted` flags mark records where something was masked.
 *
 * @property chainId Stable chain identity, inherited by compaction successors.
 * @property sessionIds Conversation ids whose rounds and turns belong to this chain, oldest first.
 * @property startedWallMs Wall-clock time (epoch ms) the chain started, 0 when unknown.
 * @property endedWallMs Wall-clock time (epoch ms) of the last recorded activity.
 * @property origin Origin of the chain's opening turn, or null before the first turn was recorded.
 * @property transport Last route, model and upstream provider that answered this chain.
 */
data class SessionTranscript(
    val schemaVersion: Int = SESSION_TRANSCRIPT_SCHEMA_VERSION,
    val chainId: String,
    val sessionIds: List<String> = emptyList(),
    val startedWallMs: Long = 0L,
    val endedWallMs: Long = 0L,
    val finalized: Boolean = false,
    val origin: TurnOrigin? = null,
    val transport: TranscriptTransport = TranscriptTransport(),
    val compactions: List<TranscriptCompaction> = emptyList(),
    val turns: List<TranscriptTurn> = emptyList(),
)

/** Route that answered a chain's LLM rounds: connection id, model and upstream provider. */
data class TranscriptTransport(
    val route: String? = null,
    val model: String? = null,
    val upstream: String? = null,
)

/** One internal compaction of the chain: wall-clock time and the deterministic digest shown to the successor. */
data class TranscriptCompaction(val atMs: Long, val digest: String)

/** The driver's side of one turn: sanitized [text], the origin label and the input kind. */
data class TranscriptInput(
    val text: String = "",
    val source: String = "",
    val kind: String = "",
    val redacted: Boolean = false,
)

/**
 * What the model produced in one turn: the final reply [text], the model texts the app did not
 * speak ([unspoken]) and the sanitized reasoning text captured from provider metadata ([reasoning]).
 */
data class TranscriptLlmOutput(
    val text: String = "",
    val unspoken: List<String> = emptyList(),
    val reasoning: List<String> = emptyList(),
    val redacted: Boolean = false,
)

/** Reply lines of one turn: lines TTS spoke ([spoken]) and lines shown on screen ([displayed]). */
data class TranscriptTts(
    val spoken: List<String> = emptyList(),
    val displayed: List<String> = emptyList(),
    val redacted: Boolean = false,
)

/**
 * One LLM round of a turn.
 *
 * @property index One-based round number within the turn.
 * @property ttftMs Time to first text delta from the round start (ms), null when the round had no text.
 * @property failure Typed failure that ended the round, or null.
 * @property httpBody Redacted, truncated provider response body of an HTTP failure, or null.
 */
data class TranscriptRound(
    val index: Int,
    val ttftMs: Long? = null,
    val durationMs: Long = 0L,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val cachedTokens: Int = 0,
    val metadataBytes: Int = 0,
    val finishReason: String? = null,
    val failure: AssistantFailure? = null,
    val httpBody: String? = null,
)

/**
 * One tool call of a turn.
 *
 * @property argumentsJson Tool arguments, masked: `<N chars, redacted>` for the tools whose
 *   arguments never leave the device (`contact_details`, `call`), personal data masked otherwise.
 * @property resultJson Model-facing result JSON with personal data masked.
 * @property errorKind Failure classification when the call failed (normally the result status code).
 * @property redacted True when the arguments or the result had to be masked or redacted.
 */
data class TranscriptTool(
    val callId: String = "",
    val name: String = "",
    val argumentsJson: String = "",
    val status: String = "",
    val ok: Boolean = false,
    val endsTurn: Boolean = false,
    val resultJson: String = "",
    val durationMs: Long = 0L,
    val errorKind: String? = null,
    val redacted: Boolean = false,
)

/** Kind of a Stage event of a turn. */
enum class TranscriptStageEventType {
    /** A spoken message was queued for TTS. */
    MESSAGE_ENQUEUED,

    /** Audio of a queued message started. */
    MESSAGE_AUDIO_STARTED,

    /** Audio of a message finished. */
    MESSAGE_AUDIO_ENDED,

    /** A card became visible. */
    CARD_SHOWN,

    /** A card was hidden. */
    CARD_HIDDEN,
}

/**
 * One Stage event of a turn: [type], monotonic [atMs], enqueue-to-audio latency when known, and
 * the card id and card kind (or hide reason) for card events.
 */
data class TranscriptStageEvent(
    val type: TranscriptStageEventType,
    val atMs: Long,
    val enqueueToAudioMs: Long? = null,
    val cardId: String = "",
    val kind: String? = null,
)

/** One sensitive-action gate or memory-guard decision of a turn. */
data class TranscriptSafetyDecision(
    val kind: String = "",
    val subject: String = "",
    val decision: String = "",
)

/**
 * One error of a turn: wall-clock time, kind (`llm`, `tool`, `turn` or a caller label), sanitized
 * [message], the typed [failure] when the error maps to one and the transport [errorKind] (simple
 * exception class name, LLM errors only).
 */
data class TranscriptError(
    val atMs: Long = 0L,
    val kind: String = "",
    val message: String = "",
    val failure: AssistantFailure? = null,
    val errorKind: String? = null,
    val redacted: Boolean = false,
)

/**
 * Turn timings (ms).
 *
 * @property inputToFirstTextMs Turn start to the first text delta, null when no text arrived.
 * @property firstAudioMs First text delta to the first audio of a spoken message, null when either is unknown.
 * @property toolMs Sum of the tool call durations of the turn.
 * @property totalMs Turn duration once ended, null otherwise.
 * @property firstAudioLatencyMs Turn start to the first audio of a spoken message, null when none played.
 */
data class TranscriptDurations(
    val inputToFirstTextMs: Long? = null,
    val firstAudioMs: Long? = null,
    val toolMs: Long = 0L,
    val totalMs: Long? = null,
    val firstAudioLatencyMs: Long? = null,
)

/**
 * One turn of a transcript chain: driver input, model output, TTS lines, LLM rounds, tool calls,
 * Stage events, safety decisions, errors and timings. [origin] is the turn's [TurnOrigin];
 * [turnId] is the live turn id as text, or `detached-<wallMs>` for a detached turn.
 * [redacted] is true when any part of the turn had personal data masked or arguments redacted.
 */
data class TranscriptTurn(
    val turnId: String = "",
    val origin: TurnOrigin,
    val startedWallMs: Long = 0L,
    val endedWallMs: Long = 0L,
    val outcome: String? = null,
    val failure: AssistantFailure? = null,
    val input: TranscriptInput = TranscriptInput(),
    val llmOutput: TranscriptLlmOutput = TranscriptLlmOutput(),
    val tts: TranscriptTts = TranscriptTts(),
    val rounds: List<TranscriptRound> = emptyList(),
    val tools: List<TranscriptTool> = emptyList(),
    val stageEvents: List<TranscriptStageEvent> = emptyList(),
    val safetyDecisions: List<TranscriptSafetyDecision> = emptyList(),
    val errors: List<TranscriptError> = emptyList(),
    val durations: TranscriptDurations = TranscriptDurations(),
    val redacted: Boolean = false,
)

/**
 * Sanitization and redaction rules of the session transcript, in the spirit of
 * [TraceSanitizer]: keep the full text for debugging, but mask what must not leave the device.
 *
 * [maskPersonalData] runs [TraceSanitizer.maskPersonalData] (links with a path or query, `geo:`
 * links, coordinates, precise numbers, international and RU phone numbers) and then masks
 * API keys / bearer tokens / secret fields, contact-id fields, address fields (whole value of
 * every address-like key, up to the closing quote or end of line; string elements of an
 * array-valued address key such as `"addresses":["..."]` are masked one by one), emails, `tel:`
 * URIs and the domestic NL/RU phone formats the trace patterns miss. No API key, auth header or
 * provider metadata blob is ever stored by the transcript.
 */
object SessionTranscriptSanitizer {
    /** Masking and capping limit of a free text field; see [SessionTranscriptLimits.MAX_FIELD_CHARS]. */
    const val MAX_FIELD_CHARS = SessionTranscriptLimits.MAX_FIELD_CHARS

    /**
     * Tools whose arguments never reach the transcript (INV-311, same set as
     * [TurnTrace.REDACTED_ARG_TOOLS]): `contact_details` and `call` carry names and phone
     * numbers, so their arguments are stored as `<N chars, redacted>`. The name is matched
     * case-insensitively, because a model-requested `Call` still has its raw arguments.
     */
    val REDACTED_ARG_TOOLS: Set<String> = setOf("contact_details", "call")

    private const val CUT_MARK = "..."
    private const val REDACTED_MARK = "<redacted>"
    private const val PHONE_MARK = "<phone>"
    private const val ADDRESS_MARK = "<address>"

    private val BEARER = Regex("(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]+")
    private val SECRET_KEY = Regex("(?i)\\bsk-[A-Za-z0-9_-]{4,}")
    private val SECRET_FIELD = Regex(
        "(?i)((?:api[_-]?key|authorization|access[_-]?token|refresh[_-]?token|secret)" +
            "[\\\"']?\\s*[:=]\\s*[\\\"']?)[^\\\"',{}\\s]+",
    )
    private val CONTACT_FIELD = Regex(
        "(?i)((?:contact[_-]?id|contactId)[\\\"']?\\s*[:=]\\s*[\\\"']?)[^\\\"',{}\\s]+",
    )

    // Address-like keys. The value is consumed whole: a double- or single-quoted JSON string up to
    // its closing quote (commas and escapes included), or a plain-text value up to the end of the
    // line (commas included). `formatted` is the key ModelViews.addressView uses for the address.
    private val ADDRESS_FIELD = Regex(
        """(?i)((?:formatted[_-]?address|address(?:es)?|formatted|street(?:[_-]?(?:name|number))?|postal[_-]?code|postcode|zip(?:code)?|house[_-]?number)["']?\s*[:=]\s*)""" +
            """(?:"((?:[^"\\\n]|\\.)*)"|'((?:[^'\\\n]|\\.)*)'|((?!(?:null|true|false)\b)[^\s{\["'\n][^\n}]*))""",
    )

    // Array-valued address keys (`"addresses": ["...", "..."]`): the scalar rule above skips a
    // `[` value, so the double-quoted elements of the array are masked one by one instead.
    private val ADDRESS_ARRAY_FIELD = Regex(
        """(?i)((?:formatted[_-]?address|address(?:es)?|street(?:[_-]?(?:name|number))?|postal[_-]?code|postcode|zip(?:code)?|house[_-]?number)["']?\s*[:=]\s*\[)([^\]\n]*)(\])""",
    )
    private val QUOTED_STRING = Regex("\"(?:[^\"\\\\\\n]|\\\\.)*\"")
    private val EMAIL = Regex("(?i)\\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}\\b")
    private val TEL_URI = Regex("(?i)\\btel:\\S+")

    // Domestic phone formats the trace patterns miss. Each needs enough digits that years, dates,
    // clock times, versions and short quantities pass untouched: `0031 6 12345678`,
    // `06 12345678`, `06-12345678`, `0612345678`, `(020) 123 4567`, `8 916 123-45-67`,
    // `31612345678`.
    private val PHONE_INTL_00 = Regex("""(?<![\d+])00[\s-]?\d(?:[\s()-]*\d){8,12}(?!\d)""")
    private val PHONE_NATIONAL = Regex("""(?<![\d+])(?:\(\s*)?0\d(?:[\s()-]*\d){7,13}(?!\d)""")
    private val PHONE_RU_LOCAL = Regex("""(?<![\d+])(?:\(\s*)?[78][\s()-]*\d{3}[\s()-]*\d{3}[\s()-]*\d{2}[\s()-]*\d{2}(?!\d)""")
    private val PHONE_LONG_DIGITS = Regex("""(?<!\d)\d{11,15}(?!\d)""")

    /**
     * Masks personal data and secrets in [text] and returns the text as it may be stored: links
     * with a path or query, `geo:` links, coordinates, precise numbers and phone numbers become
     * trace-style placeholders (`<coords>`, `<num>`, `<phone>`), bearer tokens and API keys become
     * `<redacted>`, contact-id fields and emails become `<contact>` / `<email>`, address-like
     * fields keep only `<address>`. Everything else, including non-ASCII speech text, is kept.
     */
    fun maskPersonalData(text: String): String {
        var masked = TraceSanitizer.maskPersonalData(text)
        masked = BEARER.replace(masked) { match -> match.groupValues[1] + REDACTED_MARK }
        masked = SECRET_KEY.replace(masked, REDACTED_MARK)
        masked = SECRET_FIELD.replace(masked) { match -> match.groupValues[1] + REDACTED_MARK }
        masked = CONTACT_FIELD.replace(masked) { match -> match.groupValues[1] + "<contact>" }
        masked = ADDRESS_ARRAY_FIELD.replace(masked) { match ->
            val elements = QUOTED_STRING.replace(match.groupValues[2], "\"$ADDRESS_MARK\"")
            match.groupValues[1] + elements + match.groupValues[3]
        }
        masked = ADDRESS_FIELD.replace(masked, ::maskAddressField)
        masked = TEL_URI.replace(masked, PHONE_MARK)
        masked = EMAIL.replace(masked, "<email>")
        return maskPhones(masked)
    }

    /**
     * Sanitizes [text] and clips it to [maxChars] characters with a trailing `...` when it does
     * not fit. [SanitizedText.redacted] is true only when masking replaced something, never for a
     * plain length cut.
     */
    fun sanitizeText(text: String, maxChars: Int = MAX_FIELD_CHARS): SanitizedText {
        val masked = maskPersonalData(text)
        return SanitizedText(cap(masked, maxChars), redacted = masked != text)
    }

    /**
     * Sanitizes tool arguments for the transcript: for [REDACTED_ARG_TOOLS] (matched
     * case-insensitively) the whole argument string becomes `<N chars, redacted>` with
     * `redacted = true`, otherwise [sanitizeText] runs and masks personal data in the JSON text.
     */
    fun redactArguments(name: String, arguments: String, maxChars: Int = MAX_FIELD_CHARS): SanitizedText =
        if (name.lowercase(Locale.ROOT) in REDACTED_ARG_TOOLS) {
            SanitizedText("<${arguments.length} chars, redacted>", redacted = true)
        } else {
            sanitizeText(arguments, maxChars)
        }

    /**
     * Extracts the sanitized reasoning text from a round's provider metadata; see
     * [extractReasoningDetailed].
     */
    fun extractReasoning(metadata: LlmProviderMetadata?): List<String> = extractReasoningDetailed(metadata).entries

    /**
     * Extracts the sanitized reasoning text from a round's provider metadata. Readable text is
     * read from four metadata shapes, in this order:
     * - `messageFields.reasoning_details`: plain strings or objects, first non-blank of `text`,
     *   `summary`, `content`;
     * - `messageFields._responses_reasoning`: each reasoning item's `summary` array entries
     *   (plain string or object `text`/`summary`/`content`); `encrypted_content` is never read;
     * - `messageFields._messages_thinking`: `thinking` of `type == "thinking"` blocks;
     *   `redacted_thinking`, `signature` and `data` are never read;
     * - `messageFields._gemini_parts`: `text` of `thought == true` parts without a
     *   `functionCall`; `thoughtSignature`, normal answer text and tool calls are skipped.
     *
     * Only these text fields are read, so no metadata blob is ever stored; entries share a
     * 16-entry cap and are sanitized, and blank/malformed entries are skipped. The entries are
     * empty when none of the shapes carries readable reasoning; [ExtractedReasoning.redacted] is
     * true when masking changed any entry.
     */
    fun extractReasoningDetailed(metadata: LlmProviderMetadata?): ExtractedReasoning {
        val fields = metadata?.messageFields ?: return ExtractedReasoning(emptyList(), redacted = false)
        val collector = ReasoningCollector()
        collector.addAll(reasoningDetailsTexts(fields))
        collector.addAll(responsesReasoningTexts(fields))
        collector.addAll(messagesThinkingTexts(fields))
        collector.addAll(geminiThoughtTexts(fields))
        return collector.build()
    }

    private fun maskAddressField(match: MatchResult): String {
        val prefix = match.groupValues[1]
        return when {
            match.groups[2] != null -> "$prefix\"$ADDRESS_MARK\""
            match.groups[3] != null -> "$prefix'$ADDRESS_MARK'"
            else -> prefix + ADDRESS_MARK
        }
    }

    private fun maskPhones(text: String): String {
        var masked = PHONE_INTL_00.replace(text, PHONE_MARK)
        masked = PHONE_NATIONAL.replace(masked, PHONE_MARK)
        masked = PHONE_RU_LOCAL.replace(masked, PHONE_MARK)
        return PHONE_LONG_DIGITS.replace(masked, PHONE_MARK)
    }

    private fun cap(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        val withMark = maxChars > CUT_MARK.length
        val limit = (if (withMark) maxChars - CUT_MARK.length else maxChars).coerceIn(0, text.length)
        val safe = if (limit > 0 && Character.isHighSurrogate(text[limit - 1])) limit - 1 else limit
        val prefix = text.substring(0, safe)
        return if (withMark) prefix.trimEnd() + CUT_MARK else prefix
    }
}

// Reasoning metadata keys: `reasoning_details` (OpenRouter chat-completions) and the native
// OpenCode Go codec keys (see ResponsesCodec, MessagesCodec and GeminiCodec); kept as literals
// here so the transcript layer does not depend on the wire codecs.
private const val KEY_REASONING_DETAILS = "reasoning_details"
private const val KEY_RESPONSES_REASONING = "_responses_reasoning"
private const val KEY_MESSAGES_THINKING = "_messages_thinking"
private const val KEY_GEMINI_PARTS = "_gemini_parts"
private const val MAX_REASONING_ENTRIES = SessionTranscriptLimits.MAX_LINES

/** Collects sanitized reasoning entries up to [MAX_REASONING_ENTRIES] across all metadata shapes. */
private class ReasoningCollector {
    private val entries = ArrayList<String>(MAX_REASONING_ENTRIES)
    private var redacted = false

    /** Adds [candidates] in order; [add] enforces the shared entry cap. */
    fun addAll(candidates: List<String>) {
        for (raw in candidates) add(raw)
    }

    private fun add(raw: String?) {
        if (entries.size >= MAX_REASONING_ENTRIES || raw.isNullOrBlank()) return
        val sanitized = SessionTranscriptSanitizer.sanitizeText(raw)
        if (sanitized.text.isNotBlank()) {
            entries += sanitized.text
            redacted = redacted || sanitized.redacted
        }
    }

    fun build(): ExtractedReasoning = ExtractedReasoning(entries, redacted)
}

/** Readable `reasoning_details` strings: plain string entries or object text-like fields. */
private fun reasoningDetailsTexts(fields: JSONObject): List<String> {
    val details = fields.optJSONArray(KEY_REASONING_DETAILS) ?: return emptyList()
    val texts = ArrayList<String>()
    var index = 0
    while (index < details.length() && texts.size < MAX_REASONING_ENTRIES) {
        val text = reasoningTextOf(details.opt(index))
        if (text != null) texts += text
        index += 1
    }
    return texts
}

/**
 * The first non-blank text-like field of one `reasoning_details` or Responses summary entry: a
 * plain string entry as is, or `text`, then `summary`, then `content` of an object entry; null
 * for anything else.
 */
private fun reasoningTextOf(entry: Any?): String? = when (entry) {
    is String -> entry.takeIf { it.isNotBlank() }
    is JSONObject -> entry.stringFieldOrNull("text")?.takeIf { it.isNotBlank() }
        ?: entry.stringFieldOrNull("summary")?.takeIf { it.isNotBlank() }
        ?: entry.stringFieldOrNull("content")?.takeIf { it.isNotBlank() }
    else -> null
}

private fun JSONObject.stringFieldOrNull(key: String): String? = opt(key) as? String

/**
 * Readable reasoning text from Responses `_responses_reasoning` items: each item's `summary`
 * array entries (object `text`/`summary`/`content` or plain string). `encrypted_content` is never
 * read.
 */
private fun responsesReasoningTexts(fields: JSONObject): List<String> {
    val items = fields.optJSONArray(KEY_RESPONSES_REASONING) ?: return emptyList()
    val texts = ArrayList<String>()
    var index = 0
    while (index < items.length() && texts.size < MAX_REASONING_ENTRIES) {
        val item = items.optJSONObject(index)
        index += 1
        if (item != null) addResponsesSummaryTexts(item, texts)
    }
    return texts
}

/** Appends the readable `summary` array entries of one Responses reasoning item to [texts]. */
private fun addResponsesSummaryTexts(item: JSONObject, texts: MutableList<String>) {
    val summary = item.optJSONArray("summary") ?: return
    var index = 0
    while (index < summary.length() && texts.size < MAX_REASONING_ENTRIES) {
        val text = reasoningTextOf(summary.opt(index))
        if (text != null) texts += text
        index += 1
    }
}

/**
 * Readable reasoning text from Messages `_messages_thinking` blocks: the non-blank `thinking`
 * field of `type == "thinking"` blocks only. `redacted_thinking`, `signature` and `data` are
 * never read.
 */
private fun messagesThinkingTexts(fields: JSONObject): List<String> {
    val blocks = fields.optJSONArray(KEY_MESSAGES_THINKING) ?: return emptyList()
    val texts = ArrayList<String>()
    var index = 0
    while (index < blocks.length() && texts.size < MAX_REASONING_ENTRIES) {
        val block = blocks.optJSONObject(index)
        if (block != null && block.stringFieldOrNull("type") == "thinking") {
            val thinking = block.stringFieldOrNull("thinking")
            if (!thinking.isNullOrBlank()) texts += thinking
        }
        index += 1
    }
    return texts
}

/**
 * Readable reasoning text from Gemini `_gemini_parts`: non-blank `text` of parts marked
 * `thought == true` and carrying no `functionCall`. `thoughtSignature`, normal answer text and
 * tool calls are never read.
 */
private fun geminiThoughtTexts(fields: JSONObject): List<String> {
    val parts = fields.optJSONArray(KEY_GEMINI_PARTS) ?: return emptyList()
    val texts = ArrayList<String>()
    var index = 0
    while (index < parts.length() && texts.size < MAX_REASONING_ENTRIES) {
        val part = parts.optJSONObject(index)
        if (part != null && part.optBoolean("thought", false) && part.opt("functionCall") == null) {
            val text = part.stringFieldOrNull("text")
            if (!text.isNullOrBlank()) texts += text
        }
        index += 1
    }
    return texts
}

/**
 * JSON codec of [SessionTranscript] and of the store file, plus the bounding rules in
 * [SessionTranscriptLimits].
 *
 * Decoding is defensive: a malformed field falls back to its default, an unknown enum value
 * makes the containing record unreadable (a chain with an unknown origin or schema version
 * decodes to null; a turn with an unknown origin is skipped; an unknown stage event type is
 * skipped; an unknown failure key becomes null).
 */
@Suppress("TooManyFunctions") // one encode/decode helper per transcript record
object SessionTranscriptCodec {
    private const val KEY_SCHEMA = "schemaVersion"
    private const val KEY_CHAINS = "chains"
    private const val CUT_MARK = "..."

    // Structural budgets of the cheap serialized-size upper bound; see estimateBytes.
    private const val ARRAY_BRACKETS = 2L
    private const val COMMA = 1L
    private const val QUOTES_BYTES = 2L
    private const val NULL_LITERAL_BYTES = 4L
    private const val CHAIN_FIXED = 300L
    private const val TRANSPORT_FIXED = 64L
    private const val COMPACTION_FIXED = 64L
    private const val TURN_FIXED = 400L
    private const val INPUT_FIXED = 64L
    private const val LLM_OUTPUT_FIXED = 80L
    private const val TTS_FIXED = 64L
    private const val ROUND_FIXED = 400L
    private const val TOOL_FIXED = 256L
    private const val STAGE_FIXED = 192L
    private const val SAFETY_FIXED = 64L
    private const val ERROR_FIXED = 160L
    private const val DURATIONS_FIXED = 256L

    /** Encodes [chain] as a JSON string. */
    fun encode(chain: SessionTranscript): String = toJson(chain).toString()

    /** Encodes the whole store file: the schema version plus the chains array. */
    fun encodeStore(chains: List<SessionTranscript>): String = JSONObject()
        .put(KEY_SCHEMA, SESSION_TRANSCRIPT_SCHEMA_VERSION)
        .put(KEY_CHAINS, JSONArray(chains.map(::toJson)))
        .toString()

    /** Decodes one chain; null for malformed JSON, an unknown schema version or an unknown origin. */
    fun decode(raw: String): SessionTranscript? = runCatching { fromJson(JSONObject(raw)) }.getOrNull()

    /**
     * Decodes a store file written by [encodeStore]. Throws on a malformed root object so the
     * store can log it; an unknown store schema version or missing chains array yields an empty
     * list, and unreadable individual chains are skipped.
     */
    fun decodeStore(raw: String): List<SessionTranscript> {
        val root = JSONObject(raw)
        if (root.optInt(KEY_SCHEMA, 0) != SESSION_TRANSCRIPT_SCHEMA_VERSION) return emptyList()
        val array = root.optJSONArray(KEY_CHAINS) ?: return emptyList()
        return array.mapObjects(::fromJson)
    }

    /** [chain] as a JSON object. */
    fun toJson(chain: SessionTranscript): JSONObject = JSONObject().apply {
        put(KEY_SCHEMA, chain.schemaVersion)
        put("chainId", chain.chainId)
        put("sessionIds", JSONArray(chain.sessionIds))
        put("startedWallMs", chain.startedWallMs)
        put("endedWallMs", chain.endedWallMs)
        put("finalized", chain.finalized)
        putOrNull("origin", chain.origin?.name)
        put("transport", transportToJson(chain.transport))
        put("compactions", JSONArray(chain.compactions.map(::compactionToJson)))
        put("turns", JSONArray(chain.turns.map(::turnToJson)))
    }

    /**
     * Parses one chain object. Returns null when the schema version is not
     * [SESSION_TRANSCRIPT_SCHEMA_VERSION] or the origin names an unknown [TurnOrigin].
     */
    fun fromJson(json: JSONObject): SessionTranscript? {
        val version = if (json.has(KEY_SCHEMA)) json.optInt(KEY_SCHEMA, -1) else SESSION_TRANSCRIPT_SCHEMA_VERSION
        if (version != SESSION_TRANSCRIPT_SCHEMA_VERSION) return null
        val origin = if (!json.has("origin") || json.isNull("origin")) {
            null
        } else {
            decodeOrigin(json.optString("origin")) ?: return null
        }
        return SessionTranscript(
            schemaVersion = version,
            chainId = json.optString("chainId"),
            sessionIds = json.optJSONArray("sessionIds").stringList(),
            startedWallMs = json.optLong("startedWallMs"),
            endedWallMs = json.optLong("endedWallMs"),
            finalized = json.optBoolean("finalized"),
            origin = origin,
            transport = json.optJSONObject("transport")?.let(::transportFromJson) ?: TranscriptTransport(),
            compactions = json.optJSONArray("compactions").mapObjects(::compactionFromJson),
            turns = json.optJSONArray("turns").mapObjects(::turnFromJson),
        )
    }

    /**
     * Returns [chain] within [SessionTranscriptLimits]: every text is clipped, every list keeps
     * its newest entries, and the chain is trimmed or compacted until its serialized UTF-8 size
     * fits [SessionTranscriptLimits.MAX_CHAIN_BYTES]. The oldest turns are dropped first; when a
     * single remaining turn is still too large its lists shrink and its fields shorten, and if it
     * cannot be shrunk the turn is dropped. Trimming is decided by the cheap upper-bound estimate
     * of [fitsChainBytes]; no JSON is built here.
     */
    fun bounded(chain: SessionTranscript): SessionTranscript {
        val clean = chain.copy(
            schemaVersion = SESSION_TRANSCRIPT_SCHEMA_VERSION,
            chainId = capId(chain.chainId),
            sessionIds = chain.sessionIds.map(::capId).filter { it.isNotBlank() }.distinct()
                .takeLast(SessionTranscriptLimits.MAX_SESSIONS),
            transport = boundTransport(chain.transport),
            compactions = chain.compactions.takeLast(SessionTranscriptLimits.MAX_COMPACTIONS)
                .map { it.copy(digest = cap(it.digest)) },
            turns = chain.turns.takeLast(SessionTranscriptLimits.MAX_TURNS).map(::boundTurn),
        )
        return trimToChainBytes(clean)
    }

    /**
     * True when [chain] is guaranteed to serialize to at most
     * [SessionTranscriptLimits.MAX_CHAIN_BYTES] UTF-8 bytes, decided by the cheap
     * [estimateBytes] upper bound without building JSON. Callers that already capped every field
     * and list use this to skip the bounding pass on the hot path.
     */
    internal fun fitsChainBytes(chain: SessionTranscript): Boolean =
        estimateBytes(chain) <= SessionTranscriptLimits.MAX_CHAIN_BYTES

    /**
     * True when [chain] can be published without [bounded]: [fitsChainBytes] holds and the chain
     * id and session ids already respect [SessionTranscriptLimits.MAX_ID_CHARS] and are non-blank
     * (an over-long or blank id takes the [bounded] path, which caps and filters it).
     */
    internal fun fitsPublish(chain: SessionTranscript): Boolean =
        fitsChainBytes(chain) && chain.chainId.length <= SessionTranscriptLimits.MAX_ID_CHARS &&
            chain.sessionIds.all { it.isNotBlank() && it.length <= SessionTranscriptLimits.MAX_ID_CHARS }

    // --- Encode helpers ---

    private fun transportToJson(transport: TranscriptTransport): JSONObject = JSONObject().apply {
        putOrNull("route", transport.route)
        putOrNull("model", transport.model)
        putOrNull("upstream", transport.upstream)
    }

    private fun compactionToJson(compaction: TranscriptCompaction): JSONObject = JSONObject().apply {
        put("atMs", compaction.atMs)
        put("digest", compaction.digest)
    }

    private fun turnToJson(turn: TranscriptTurn): JSONObject = JSONObject().apply {
        put("turnId", turn.turnId)
        put("origin", turn.origin.name)
        put("startedWallMs", turn.startedWallMs)
        put("endedWallMs", turn.endedWallMs)
        putOrNull("outcome", turn.outcome)
        putOrNull("failure", turn.failure?.key)
        put("input", inputToJson(turn.input))
        put("llmOutput", llmOutputToJson(turn.llmOutput))
        put("tts", ttsToJson(turn.tts))
        put("rounds", JSONArray(turn.rounds.map(::roundToJson)))
        put("tools", JSONArray(turn.tools.map(::toolToJson)))
        put("stageEvents", JSONArray(turn.stageEvents.map(::stageEventToJson)))
        put("safetyDecisions", JSONArray(turn.safetyDecisions.map(::safetyToJson)))
        put("errors", JSONArray(turn.errors.map(::errorToJson)))
        put("durations", durationsToJson(turn.durations))
        put("redacted", turn.redacted)
    }

    private fun inputToJson(input: TranscriptInput): JSONObject = JSONObject().apply {
        put("text", input.text)
        put("source", input.source)
        put("kind", input.kind)
        put("redacted", input.redacted)
    }

    private fun llmOutputToJson(output: TranscriptLlmOutput): JSONObject = JSONObject().apply {
        put("text", output.text)
        put("unspoken", JSONArray(output.unspoken))
        put("reasoning", JSONArray(output.reasoning))
        put("redacted", output.redacted)
    }

    private fun ttsToJson(tts: TranscriptTts): JSONObject = JSONObject().apply {
        put("spoken", JSONArray(tts.spoken))
        put("displayed", JSONArray(tts.displayed))
        put("redacted", tts.redacted)
    }

    private fun roundToJson(round: TranscriptRound): JSONObject = JSONObject().apply {
        put("index", round.index)
        putOrNull("ttftMs", round.ttftMs)
        put("durationMs", round.durationMs)
        put("promptTokens", round.promptTokens)
        put("completionTokens", round.completionTokens)
        put("cachedTokens", round.cachedTokens)
        put("metadataBytes", round.metadataBytes)
        putOrNull("finishReason", round.finishReason)
        putOrNull("failure", round.failure?.key)
        putOrNull("httpBody", round.httpBody)
    }

    private fun toolToJson(tool: TranscriptTool): JSONObject = JSONObject().apply {
        put("callId", tool.callId)
        put("name", tool.name)
        put("argumentsJson", tool.argumentsJson)
        put("status", tool.status)
        put("ok", tool.ok)
        put("endsTurn", tool.endsTurn)
        put("resultJson", tool.resultJson)
        put("durationMs", tool.durationMs)
        putOrNull("errorKind", tool.errorKind)
        put("redacted", tool.redacted)
    }

    private fun stageEventToJson(event: TranscriptStageEvent): JSONObject = JSONObject().apply {
        put("type", event.type.name)
        put("atMs", event.atMs)
        putOrNull("enqueueToAudioMs", event.enqueueToAudioMs)
        put("cardId", event.cardId)
        putOrNull("kind", event.kind)
    }

    private fun safetyToJson(decision: TranscriptSafetyDecision): JSONObject = JSONObject().apply {
        put("kind", decision.kind)
        put("subject", decision.subject)
        put("decision", decision.decision)
    }

    private fun errorToJson(error: TranscriptError): JSONObject = JSONObject().apply {
        put("atMs", error.atMs)
        put("kind", error.kind)
        put("message", error.message)
        putOrNull("failure", error.failure?.key)
        putOrNull("errorKind", error.errorKind)
        put("redacted", error.redacted)
    }

    private fun durationsToJson(durations: TranscriptDurations): JSONObject = JSONObject().apply {
        putOrNull("inputToFirstTextMs", durations.inputToFirstTextMs)
        putOrNull("firstAudioMs", durations.firstAudioMs)
        put("toolMs", durations.toolMs)
        putOrNull("totalMs", durations.totalMs)
        putOrNull("firstAudioLatencyMs", durations.firstAudioLatencyMs)
    }

    // --- Decode helpers ---

    private fun transportFromJson(json: JSONObject): TranscriptTransport = TranscriptTransport(
        route = json.stringOrNull("route"),
        model = json.stringOrNull("model"),
        upstream = json.stringOrNull("upstream"),
    )

    private fun compactionFromJson(json: JSONObject): TranscriptCompaction = TranscriptCompaction(
        atMs = json.optLong("atMs"),
        digest = json.optString("digest"),
    )

    private fun turnFromJson(json: JSONObject): TranscriptTurn? {
        val origin = decodeOrigin(json.optString("origin")) ?: return null
        return TranscriptTurn(
            turnId = json.optString("turnId"),
            origin = origin,
            startedWallMs = json.optLong("startedWallMs"),
            endedWallMs = json.optLong("endedWallMs"),
            outcome = json.stringOrNull("outcome"),
            failure = AssistantFailure.fromKey(json.stringOrNull("failure")),
            input = json.optJSONObject("input")?.let(::inputFromJson) ?: TranscriptInput(),
            llmOutput = json.optJSONObject("llmOutput")?.let(::llmOutputFromJson) ?: TranscriptLlmOutput(),
            tts = json.optJSONObject("tts")?.let(::ttsFromJson) ?: TranscriptTts(),
            rounds = json.optJSONArray("rounds").mapObjects(::roundFromJson),
            tools = json.optJSONArray("tools").mapObjects(::toolFromJson),
            stageEvents = json.optJSONArray("stageEvents").mapObjects(::stageEventFromJson),
            safetyDecisions = json.optJSONArray("safetyDecisions").mapObjects(::safetyFromJson),
            errors = json.optJSONArray("errors").mapObjects(::errorFromJson),
            durations = json.optJSONObject("durations")?.let(::durationsFromJson) ?: TranscriptDurations(),
            redacted = json.optBoolean("redacted"),
        )
    }

    private fun inputFromJson(json: JSONObject): TranscriptInput = TranscriptInput(
        text = json.optString("text"),
        source = json.optString("source"),
        kind = json.optString("kind"),
        redacted = json.optBoolean("redacted"),
    )

    private fun llmOutputFromJson(json: JSONObject): TranscriptLlmOutput = TranscriptLlmOutput(
        text = json.optString("text"),
        unspoken = json.optJSONArray("unspoken").stringList(),
        reasoning = json.optJSONArray("reasoning").stringList(),
        redacted = json.optBoolean("redacted"),
    )

    private fun ttsFromJson(json: JSONObject): TranscriptTts = TranscriptTts(
        spoken = json.optJSONArray("spoken").stringList(),
        displayed = json.optJSONArray("displayed").stringList(),
        redacted = json.optBoolean("redacted"),
    )

    private fun roundFromJson(json: JSONObject): TranscriptRound = TranscriptRound(
        index = json.optInt("index"),
        ttftMs = json.longOrNull("ttftMs"),
        durationMs = json.optLong("durationMs"),
        promptTokens = json.optInt("promptTokens"),
        completionTokens = json.optInt("completionTokens"),
        cachedTokens = json.optInt("cachedTokens"),
        metadataBytes = json.optInt("metadataBytes"),
        finishReason = json.stringOrNull("finishReason"),
        failure = AssistantFailure.fromKey(json.stringOrNull("failure")),
        httpBody = json.stringOrNull("httpBody"),
    )

    private fun toolFromJson(json: JSONObject): TranscriptTool = TranscriptTool(
        callId = json.optString("callId"),
        name = json.optString("name"),
        argumentsJson = json.optString("argumentsJson"),
        status = json.optString("status"),
        ok = json.optBoolean("ok"),
        endsTurn = json.optBoolean("endsTurn"),
        resultJson = json.optString("resultJson"),
        durationMs = json.optLong("durationMs"),
        errorKind = json.stringOrNull("errorKind"),
        redacted = json.optBoolean("redacted"),
    )

    private fun stageEventFromJson(json: JSONObject): TranscriptStageEvent? {
        val type = TranscriptStageEventType.entries.firstOrNull { it.name == json.optString("type") } ?: return null
        return TranscriptStageEvent(
            type = type,
            atMs = json.optLong("atMs"),
            enqueueToAudioMs = json.longOrNull("enqueueToAudioMs"),
            cardId = json.optString("cardId"),
            kind = json.stringOrNull("kind"),
        )
    }

    private fun safetyFromJson(json: JSONObject): TranscriptSafetyDecision = TranscriptSafetyDecision(
        kind = json.optString("kind"),
        subject = json.optString("subject"),
        decision = json.optString("decision"),
    )

    private fun errorFromJson(json: JSONObject): TranscriptError = TranscriptError(
        atMs = json.optLong("atMs"),
        kind = json.optString("kind"),
        message = json.optString("message"),
        failure = AssistantFailure.fromKey(json.stringOrNull("failure")),
        errorKind = json.stringOrNull("errorKind"),
        redacted = json.optBoolean("redacted"),
    )

    private fun durationsFromJson(json: JSONObject): TranscriptDurations = TranscriptDurations(
        inputToFirstTextMs = json.longOrNull("inputToFirstTextMs"),
        firstAudioMs = json.longOrNull("firstAudioMs"),
        toolMs = json.optLong("toolMs"),
        totalMs = json.longOrNull("totalMs"),
        firstAudioLatencyMs = json.longOrNull("firstAudioLatencyMs"),
    )

    private fun decodeOrigin(name: String): TurnOrigin? = TurnOrigin.entries.firstOrNull { it.name == name }

    // --- Bounding helpers ---

    private fun boundTransport(transport: TranscriptTransport): TranscriptTransport = TranscriptTransport(
        route = transport.route?.let(::capId)?.takeIf { it.isNotBlank() },
        model = transport.model?.let(::capId)?.takeIf { it.isNotBlank() },
        upstream = transport.upstream?.let(::capId)?.takeIf { it.isNotBlank() },
    )

    private fun boundTurn(turn: TranscriptTurn): TranscriptTurn = turn.copy(
        turnId = capId(turn.turnId),
        outcome = turn.outcome?.let(::capId)?.takeIf { it.isNotBlank() },
        input = turn.input.copy(text = cap(turn.input.text), source = capId(turn.input.source), kind = capId(turn.input.kind)),
        llmOutput = turn.llmOutput.copy(
            text = cap(turn.llmOutput.text),
            unspoken = turn.llmOutput.unspoken.takeLast(SessionTranscriptLimits.MAX_LINES).map(::cap),
            reasoning = turn.llmOutput.reasoning.takeLast(SessionTranscriptLimits.MAX_LINES).map(::cap),
        ),
        tts = turn.tts.copy(
            spoken = turn.tts.spoken.takeLast(SessionTranscriptLimits.MAX_LINES).map(::cap),
            displayed = turn.tts.displayed.takeLast(SessionTranscriptLimits.MAX_LINES).map(::cap),
        ),
        rounds = turn.rounds.takeLast(SessionTranscriptLimits.MAX_ROUNDS).map(::boundRound),
        tools = turn.tools.takeLast(SessionTranscriptLimits.MAX_TOOLS).map(::boundTool),
        stageEvents = turn.stageEvents.takeLast(SessionTranscriptLimits.MAX_STAGE_EVENTS).map(::boundStageEvent),
        safetyDecisions = turn.safetyDecisions.takeLast(SessionTranscriptLimits.MAX_SAFETY_DECISIONS).map(::boundSafety),
        errors = turn.errors.takeLast(SessionTranscriptLimits.MAX_ERRORS).map(::boundError),
    )

    private fun boundRound(round: TranscriptRound): TranscriptRound = round.copy(
        finishReason = round.finishReason?.let(::capId)?.takeIf { it.isNotBlank() },
        httpBody = round.httpBody?.let(::cap)?.takeIf { it.isNotBlank() },
    )

    private fun boundTool(tool: TranscriptTool): TranscriptTool = tool.copy(
        callId = capId(tool.callId),
        name = capId(tool.name),
        argumentsJson = cap(tool.argumentsJson),
        status = capId(tool.status),
        resultJson = cap(tool.resultJson),
        errorKind = tool.errorKind?.let(::capId)?.takeIf { it.isNotBlank() },
    )

    private fun boundStageEvent(event: TranscriptStageEvent): TranscriptStageEvent = event.copy(
        cardId = capId(event.cardId),
        kind = event.kind?.let(::capId)?.takeIf { it.isNotBlank() },
    )

    private fun boundSafety(decision: TranscriptSafetyDecision): TranscriptSafetyDecision = decision.copy(
        kind = capId(decision.kind),
        subject = cap(decision.subject),
        decision = cap(decision.decision),
    )

    private fun boundError(error: TranscriptError): TranscriptError = error.copy(
        kind = capId(error.kind),
        message = cap(error.message),
        errorKind = error.errorKind?.let(::capId)?.takeIf { it.isNotBlank() },
    )

    private fun trimToChainBytes(chain: SessionTranscript): SessionTranscript {
        var current = chain
        while (!fitsChainBytes(current) && current.turns.isNotEmpty()) {
            current = if (current.turns.size > 1) {
                current.copy(turns = current.turns.drop(1))
            } else {
                val compacted = compactTurn(current.turns[0])
                if (compacted == current.turns[0]) {
                    current.copy(turns = emptyList())
                } else {
                    current.copy(turns = listOf(compacted))
                }
            }
        }
        while (!fitsChainBytes(current) && current.compactions.isNotEmpty()) {
            current = current.copy(compactions = current.compactions.drop(1))
        }
        return current
    }

    // Cheap upper-bound estimate of the serialized UTF-8 size: per-string escaped byte budget plus
    // a fixed budget per record for keys, punctuation, numbers, booleans and enum names. Every
    // constant is at least the worst-case structural size of the record it covers, and `strBytes`
    // counts the three characters Android's JSONStringer escapes (`"`, `\` and `/`) as 2 bytes, so
    // `estimate <= MAX_CHAIN_BYTES` guarantees `encode(chain).toByteArray().size <= MAX_CHAIN_BYTES`.

    private fun estimateBytes(chain: SessionTranscript): Long {
        var total = CHAIN_FIXED.toLong()
        total += strBytes(chain.chainId) + arrayOfStringsBytes(chain.sessionIds)
        total += TRANSPORT_FIXED + strBytes(chain.transport.route) + strBytes(chain.transport.model) +
            strBytes(chain.transport.upstream)
        total += ARRAY_BRACKETS + chain.compactions.sumOf { COMPACTION_FIXED + strBytes(it.digest) + COMMA }
        total += ARRAY_BRACKETS + chain.turns.sumOf { estimateTurnBytes(it) + COMMA }
        return total
    }

    private fun estimateTurnBytes(turn: TranscriptTurn): Long {
        var total = TURN_FIXED.toLong()
        total += strBytes(turn.turnId) + strBytes(turn.outcome) + strBytes(turn.failure?.key)
        total += INPUT_FIXED + strBytes(turn.input.text) + strBytes(turn.input.source) + strBytes(turn.input.kind)
        total += LLM_OUTPUT_FIXED + strBytes(turn.llmOutput.text) +
            arrayOfStringsBytes(turn.llmOutput.unspoken) + arrayOfStringsBytes(turn.llmOutput.reasoning)
        total += TTS_FIXED + arrayOfStringsBytes(turn.tts.spoken) + arrayOfStringsBytes(turn.tts.displayed)
        total += ARRAY_BRACKETS + turn.rounds.sumOf { estimateRoundBytes(it) + COMMA }
        total += ARRAY_BRACKETS + turn.tools.sumOf { estimateToolBytes(it) + COMMA }
        total += ARRAY_BRACKETS + turn.stageEvents.sumOf { estimateStageBytes(it) + COMMA }
        total += ARRAY_BRACKETS + turn.safetyDecisions.sumOf { estimateSafetyBytes(it) + COMMA }
        total += ARRAY_BRACKETS + turn.errors.sumOf { estimateErrorBytes(it) + COMMA }
        total += DURATIONS_FIXED
        return total
    }

    private fun estimateRoundBytes(round: TranscriptRound): Long = ROUND_FIXED + strBytes(round.finishReason) +
        strBytes(round.failure?.key) + strBytes(round.httpBody)

    private fun estimateToolBytes(tool: TranscriptTool): Long = TOOL_FIXED + strBytes(tool.callId) +
        strBytes(tool.name) + strBytes(tool.argumentsJson) + strBytes(tool.status) +
        strBytes(tool.resultJson) + strBytes(tool.errorKind)

    private fun estimateStageBytes(event: TranscriptStageEvent): Long =
        STAGE_FIXED + strBytes(event.cardId) + strBytes(event.kind)

    private fun estimateSafetyBytes(decision: TranscriptSafetyDecision): Long =
        SAFETY_FIXED + strBytes(decision.kind) + strBytes(decision.subject) + strBytes(decision.decision)

    private fun estimateErrorBytes(error: TranscriptError): Long = ERROR_FIXED + strBytes(error.kind) +
        strBytes(error.message) + strBytes(error.failure?.key) + strBytes(error.errorKind)

    private fun arrayOfStringsBytes(items: List<String>): Long =
        ARRAY_BRACKETS + items.sumOf { strBytes(it) + COMMA }

    private fun strBytes(text: String?): Long {
        if (text == null) return NULL_LITERAL_BYTES
        var bytes = QUOTES_BYTES
        for (index in 0 until text.length) {
            val char = text[index]
            bytes += when {
                char.code < 0x20 -> 6
                char == '"' || char == '\\' || char == '/' -> 2
                char.code < 0x80 -> 1
                char == '\u2028' || char == '\u2029' -> 6
                else -> 3
            }
        }
        return bytes
    }

    private fun compactTurn(turn: TranscriptTurn): TranscriptTurn = turn.copy(
        input = turn.input.copy(text = short(turn.input.text)),
        llmOutput = turn.llmOutput.copy(
            text = short(turn.llmOutput.text),
            unspoken = turn.llmOutput.unspoken.takeLast(SessionTranscriptLimits.COMPACT_LINES).map(::short),
            reasoning = turn.llmOutput.reasoning.takeLast(SessionTranscriptLimits.COMPACT_LINES).map(::short),
        ),
        tts = turn.tts.copy(
            spoken = turn.tts.spoken.takeLast(SessionTranscriptLimits.COMPACT_LINES).map(::short),
            displayed = turn.tts.displayed.takeLast(SessionTranscriptLimits.COMPACT_LINES).map(::short),
        ),
        rounds = turn.rounds.takeLast(SessionTranscriptLimits.COMPACT_ROUNDS)
            .map { it.copy(httpBody = it.httpBody?.let(::short)) },
        tools = turn.tools.takeLast(SessionTranscriptLimits.COMPACT_TOOLS).map {
            it.copy(argumentsJson = short(it.argumentsJson), resultJson = short(it.resultJson))
        },
        stageEvents = turn.stageEvents.takeLast(SessionTranscriptLimits.COMPACT_STAGE_EVENTS),
        safetyDecisions = turn.safetyDecisions.takeLast(SessionTranscriptLimits.COMPACT_LINES),
        errors = turn.errors.takeLast(SessionTranscriptLimits.COMPACT_ERRORS).map { it.copy(message = short(it.message)) },
    )

    private fun cap(text: String): String = capTo(text, SessionTranscriptLimits.MAX_FIELD_CHARS)

    private fun capId(text: String): String = capTo(text, SessionTranscriptLimits.MAX_ID_CHARS)

    private fun short(text: String): String = capTo(text, SessionTranscriptLimits.COMPACT_FIELD_CHARS)

    private fun capTo(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        if (maxChars <= CUT_MARK.length) return safePrefix(text, maxChars)
        return safePrefix(text, maxChars - CUT_MARK.length).trimEnd() + CUT_MARK
    }

    private fun safePrefix(text: String, length: Int): String {
        val limit = length.coerceIn(0, text.length)
        val safe = if (limit > 0 && Character.isHighSurrogate(text[limit - 1])) limit - 1 else limit
        return text.substring(0, safe)
    }

    // --- JSON helpers ---

    private fun JSONObject.putOrNull(key: String, value: Any?) {
        put(key, value ?: JSONObject.NULL)
    }

    private fun JSONObject.stringOrNull(key: String): String? = if (!has(key) || isNull(key)) null else optString(key)

    private fun JSONObject.longOrNull(key: String): Long? = if (!has(key) || isNull(key)) null else optLong(key)

    private fun JSONArray?.stringList(): List<String> {
        if (this == null) return emptyList()
        val result = ArrayList<String>(length())
        for (index in 0 until length()) {
            val item = opt(index)
            if (item is String) result += item
        }
        return result
    }

    private fun <T> JSONArray?.mapObjects(decode: (JSONObject) -> T?): List<T> {
        if (this == null) return emptyList()
        val result = ArrayList<T>(length())
        for (index in 0 until length()) {
            val item = optJSONObject(index) ?: continue
            decode(item)?.let { result += it }
        }
        return result
    }
}
