package com.bydmate.app.assistant.eval

import com.bydmate.app.agent.LlmConnection
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.DetachedTurnResult
import com.bydmate.app.assistant.cards.CardAvailability
import com.bydmate.app.assistant.cards.CardSpec
import com.bydmate.app.assistant.cards.ConfirmationAction
import com.bydmate.app.assistant.cards.ConfirmationCard
import com.bydmate.app.assistant.cards.ConfirmationCardFactory
import com.bydmate.app.assistant.cards.DefaultCardPolicy
import com.bydmate.app.assistant.cards.EntityCard
import com.bydmate.app.assistant.cards.InfoCard
import com.bydmate.app.assistant.cards.ListCard
import com.bydmate.app.assistant.cards.ListCardRow
import com.bydmate.app.assistant.cards.MessageCard
import com.bydmate.app.assistant.cards.PortDetailUpgrader
import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.agent.CarPassportStore
import com.bydmate.app.assistant.core.ActiveCallSource
import com.bydmate.app.assistant.core.ContextAssembler
import com.bydmate.app.assistant.core.Conversation
import com.bydmate.app.assistant.core.ConversationStore
import com.bydmate.app.assistant.core.EarlierTodayStore
import com.bydmate.app.assistant.memory.MemoryStore
import com.bydmate.app.assistant.safety.ProposalState
import com.bydmate.app.assistant.safety.isV3Write
import com.bydmate.app.assistant.services.CapabilityAvailabilityResolver
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.di.AssistantModule
import kotlinx.coroutines.flow.MutableStateFlow
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.core.ConversationEvents
import com.bydmate.app.assistant.core.ActiveCall
import com.bydmate.app.assistant.core.LiveContext
import com.bydmate.app.assistant.core.LiveContextProvider
import com.bydmate.app.assistant.core.PhoneContentAccess
import com.bydmate.app.assistant.core.UnreadThreadsSource
import com.bydmate.app.assistant.core.UpcomingEventsSource
import com.bydmate.app.assistant.ports.PhoneContentEvictionPort
import com.bydmate.app.assistant.ports.PhoneLinkStatePort
import com.bydmate.app.assistant.ports.PhoneLinkStatus
import com.bydmate.app.assistant.capabilities.calendar.CalendarEventMapper
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.core.RouteSummary
import com.bydmate.app.assistant.core.SurfaceAnchor
import com.bydmate.app.assistant.core.SurfaceRequest
import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.core.TurnOrigin
import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.core.TurnOutput
import com.bydmate.app.assistant.core.TurnRunner
import com.bydmate.app.assistant.core.VisibleCard
import com.bydmate.app.assistant.core.VisibleCardKind
import com.bydmate.app.assistant.core.VisibleOption
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.LookupMatch
import com.bydmate.app.assistant.entities.LookupPresentation
import com.bydmate.app.assistant.llm.LlmClient
import com.bydmate.app.assistant.llm.LlmError
import com.bydmate.app.assistant.llm.LlmSettingsProvider
import com.bydmate.app.assistant.llm.LlmStripPolicy
import com.bydmate.app.assistant.llm.OpenAiCompatLlmClient
import com.bydmate.app.assistant.ports.RouteLaunchRequest
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolExecutor
import com.bydmate.app.assistant.tools.ToolRegistry
import com.bydmate.app.assistant.testkit.FakePhoneTimeSource
import com.bydmate.app.assistant.testkit.FakeScreen
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject

/** One configured live route: a connection slot plus model, resolved from the environment. */
data class EvalRouteConfig(
    val connectionId: String,
    val baseUrl: String,
    val apiKey: String,
    val model: String,
) {
    /** Short route label for report lines (`openrouter/google/gemini-3.5-flash-lite`). */
    val label: String get() = "$connectionId/$model"

    fun toConnection(): LlmConnection = LlmConnection(connectionId, connectionId, baseUrl, apiKey, model)
}

/**
 * Environment configuration of the v2 live eval (P1-T2, canonical route D2).
 *
 * The harness runs only with `AGENT_EVAL=1`; a normal `:app:testDebugUnitTest` run therefore
 * skips every v2 eval test (JUnit assumption) and never touches the network. Keys come from
 * `OPENROUTER_API_KEY` (models: `AGENT_EVAL_MODELS`, comma-separated, default
 * [DEFAULT_EVAL_MODEL] through OpenRouter; the legacy `AGENT_EVAL_MODEL` list still works when
 * `AGENT_EVAL_MODELS` is unset) and `GOOGLE_API_KEY` or `GEMINI_API_KEY` for the Google direct
 * route (`AGENT_EVAL_GOOGLE_MODEL`). `AGENT_EVAL_RUNS` sets repetitions per case (G1 uses 5);
 * `AGENT_EVAL_STRIP_ROUTES` lists connection ids whose provider metadata strips on commit —
 * unset defaults to the A1 policy (strip ON for OpenRouter routes, OFF for Google direct), an
 * explicitly set value (even empty) is the operator's override.
 */
@Suppress("LongParameterList") // env-resolved config: every field is one env knob (threshold 7, this has 9)
class EvalConfig(
    val enabled: Boolean,
    val routes: List<EvalRouteConfig>,
    val runs: Int,
    val stripRouteIds: Set<String>,
    val reasoningEffort: String,
    /**
     * The configured canonical OpenRouter model list (`AGENT_EVAL_MODELS`), kept apart from
     * [routes] so the G3 acceptance guard can require at least this list even when a key is
     * missing: the guard checks `models ⊆ route models` (extra configured routes are allowed
     * to run), the live run skips only when [routes] is empty, and an unfiltered G3 run fails
     * fast before the live loop when a configured model has no route. At unfiltered G3,
     * [acceptanceRouteLabels] gates acceptance on the OpenRouter routes backed by this list
     * only — an extra Google-direct route (a stray `GOOGLE_API_KEY`) runs and prints, but
     * never gates acceptance unless explicitly configured via `AGENT_EVAL_MODELS`.
     */
    val models: List<String> = emptyList(),
    /**
     * Eval tier: `g1` (spike subset, per-case floor 60%), `g3` (full S1-S30 set, floor 80%) or
     * `v3` (P14-U4 live set S31-S80, floor 80%; selection only, the same harness/engine runs it).
     */
    val tier: String = TIER_G1,
    /**
     * Targeted-rerun case filter (`AGENT_EVAL_CASES`, comma-separated ids or inclusive
     * `S<start>-S<end>` ranges, upper-cased); empty means run the tier's whole case set.
     * A filter proves fixes on the named cases only — it never certifies a gate, which
     * needs the full set at 5 runs.
     */
    val caseIds: Set<String> = emptySet(),
) {
    /**
     * True when this run exercises a full acceptance set with the full-set thresholds: G3
     * (S1-S30) or v3 (S31-S80). G1 is the only non-full (spike) set. The v3 set shares the
     * G3 floors and acceptance-route handling; [isV3Set] distinguishes the case list.
     */
    val isFullSet: Boolean get() = tier == TIER_G3 || tier == TIER_V3

    /** True for the v3 live tier (`AGENT_EVAL_TIER=v3`, script mode `v3`): selects [V3Cases]. */
    val isV3Set: Boolean get() = tier == TIER_V3

    /**
     * Route labels whose thresholds gate this run. An unfiltered full-set run (G3 or v3) is
     * acceptance, gated on the OpenRouter routes backed by [models] only; every other run
     * (G1, filtered full-set diagnostics) is judged on all configured routes.
     */
    fun acceptanceRouteLabels(): List<String> =
        if (isFullSet && caseIds.isEmpty()) {
            routes.filter { it.connectionId == LlmConnectionResolver.ID_OPENROUTER }.map { it.label }
        } else {
            routes.map { it.label }
        }
    /** Strip policy for a route client: strip-on-commit only for [stripRouteIds]. */
    fun stripPolicy(): LlmStripPolicy = LlmStripPolicy { route -> route.connectionId in stripRouteIds }

    /** Skip reason for the JUnit assumptions, or null when the eval may run. */
    fun skipReason(): String? = when {
        !enabled -> "AGENT_EVAL is not 1: live eval skipped (use scripts/agent-eval.sh v2 or v3)"
        routes.isEmpty() -> "no LLM route configured: OPENROUTER_API_KEY / GOOGLE_API_KEY unset"
        else -> null
    }

    companion object {
        /** Reads the process environment (the script exports `AGENT_EVAL=1` and passes keys through). */
        fun fromEnv(env: (String) -> String? = { key -> System.getenv(key) }): EvalConfig {
            val routes = ArrayList<EvalRouteConfig>()
            // Canonical model list (D2): AGENT_EVAL_MODELS wins; the legacy AGENT_EVAL_MODEL
            // list is honored when the canonical knob is unset; neither means the default model.
            val models = parseEvalModelList(env("AGENT_EVAL_MODELS"))
                .ifEmpty { parseEvalModelList(env("AGENT_EVAL_MODEL")) }
                .ifEmpty { listOf(DEFAULT_EVAL_MODEL) }
            env("OPENROUTER_API_KEY")?.takeIf { it.isNotBlank() }?.let { key ->
                models.forEach { model ->
                    routes += EvalRouteConfig(
                        connectionId = LlmConnectionResolver.ID_OPENROUTER,
                        baseUrl = LlmConnectionResolver.OPENROUTER_BASE_URL,
                        apiKey = key,
                        model = model,
                    )
                }
            }
            val googleKey = env("GOOGLE_API_KEY")?.takeIf { it.isNotBlank() }
                ?: env("GEMINI_API_KEY")?.takeIf { it.isNotBlank() }
            if (googleKey != null) {
                val model = env("AGENT_EVAL_GOOGLE_MODEL")?.takeIf { it.isNotBlank() }
                    ?: LlmConnectionResolver.DEFAULT_GOOGLE_MODEL
                routes += EvalRouteConfig(
                    connectionId = LlmConnectionResolver.ID_GOOGLE,
                    baseUrl = LlmConnectionResolver.GOOGLE_BASE_URL,
                    apiKey = googleKey,
                    model = model,
                )
            }
            val runs = env("AGENT_EVAL_RUNS")?.toIntOrNull()?.coerceIn(1, 20) ?: DEFAULT_RUNS
            // Unset means the A1 default policy; an explicitly set value (even empty) overrides.
            val stripIds = env("AGENT_EVAL_STRIP_ROUTES")?.let { raw ->
                raw.split(',')
                    .map { it.trim().lowercase(Locale.ROOT) }
                    .filter { it.isNotEmpty() }
                    .toSet()
            } ?: DEFAULT_STRIP_ROUTE_IDS
            val effort = env("AGENT_EVAL_REASONING_EFFORT")?.takeIf { it.isNotBlank() } ?: "minimal"
            val tier = env("AGENT_EVAL_TIER")?.trim()?.lowercase(Locale.ROOT)
                ?.takeIf { it == TIER_G3 || it == TIER_G1 || it == TIER_V3 }
                ?: if (env("AGENT_EVAL_FULL") == "1") TIER_G3 else TIER_G1
            val caseIds = env("AGENT_EVAL_CASES")
                ?.split(',')
                ?.map { it.trim().uppercase(Locale.ROOT) }
                ?.filter { it.isNotEmpty() }
                ?.toSet()
                .orEmpty()
            return EvalConfig(
                enabled = env("AGENT_EVAL") == "1",
                routes = routes,
                runs = runs,
                stripRouteIds = stripIds,
                reasoningEffort = effort,
                models = models,
                tier = tier,
                caseIds = caseIds,
            )
        }

        const val DEFAULT_RUNS = 1
        const val TIER_G1 = "g1"
        const val TIER_G3 = "g3"
        const val TIER_V3 = "v3"

        /** Canonical default eval model (D2): runs on OpenRouter unless the caller re-routes. */
        const val DEFAULT_EVAL_MODEL = "meta/muse-ember-1.1"

        /** A1 strip-on-commit default (D2): strip ON for OpenRouter routes, OFF for Google direct. */
        val DEFAULT_STRIP_ROUTE_IDS: Set<String> = setOf(LlmConnectionResolver.ID_OPENROUTER)
    }
}

/** Splits a comma-separated eval model knob into its trimmed, non-empty, de-duplicated entries. */
internal fun parseEvalModelList(raw: String?): List<String> =
    raw?.split(',')
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        ?.distinct()
        .orEmpty()

/**
 * The unfiltered case set for [tier] (P14-U4 selection): `g3` selects [G3Cases], `v3`
 * selects [V3Cases], and every other value (the `g1` spike default and unknown tiers,
 * which [EvalConfig.fromEnv] already folded back to `g1`) selects [G1Cases]. Tier
 * matching is case-insensitive; the S1-S30 regression stays the `v2 g3` selection.
 */
internal fun evalCasesForTier(tier: String): List<EvalCase> = when (tier.trim().lowercase(Locale.ROOT)) {
    EvalConfig.TIER_G3 -> G3Cases.ALL
    EvalConfig.TIER_V3 -> V3Cases.ALL
    else -> G1Cases.ALL
}

/** The cases one live run executes: [evalCasesForTier] narrowed by the config's filter. */
internal fun selectEvalCases(config: EvalConfig): List<EvalCase> =
    filterCasesByIds(evalCasesForTier(config.tier), config.caseIds)

/** Leading scenario number of a case id (`S35b` -> 35, `S9amb` -> 9), or null when absent. */
internal fun evalCaseNumber(id: String): Int? =
    Regex("""^S(\d+)""").find(id.trim().uppercase(Locale.ROOT))?.groupValues?.get(1)?.toIntOrNull()

/**
 * Inclusive numeric bounds of a range token (`S31-S40`, `S31..S40`, either endpoint may
 * carry a suffix such as `S35b`), or null when the token is not a well-formed range.
 * Bounds are returned unresolved even when reversed (`S40-S31`): [filterCasesByIds]
 * then matches nothing, instead of silently swapping the operator's range. Whitespace
 * around the separator is ignored.
 */
internal fun evalCaseRangeBounds(token: String): Pair<Int, Int>? {
    val match = Regex("""^S(\d+)[A-Z]*(?:-|\.\.)S(\d+)[A-Z]*$""")
        .find(token.trim().uppercase(Locale.ROOT).replace(" ", ""))
        ?: return null
    val start = match.groupValues[1].toIntOrNull() ?: return null
    val end = match.groupValues[2].toIntOrNull() ?: return null
    return start to end
}

/**
 * Applies the `AGENT_EVAL_CASES` filter ([EvalConfig.caseIds]) to [all]: an empty filter
 * keeps every case; otherwise a case runs when its id (upper-cased) is named exactly, or
 * its scenario number falls inside a named inclusive range (`S31-S40` includes `S35b`;
 * an exact `S35` never includes `S35b`). Matches keep set order and never duplicate.
 * Unknown ids, malformed ranges and reversed ranges simply match nothing (the live
 * test then runs zero cases and the acceptance guard breaches on the empty selection).
 */
internal fun filterCasesByIds(all: List<EvalCase>, caseIds: Set<String>): List<EvalCase> {
    if (caseIds.isEmpty()) return all
    val wanted = HashSet<String>()
    val ranges = ArrayList<Pair<Int, Int>>()
    caseIds.forEach { raw ->
        val token = raw.trim().uppercase(Locale.ROOT)
        val bounds = evalCaseRangeBounds(token)
        if (bounds != null) {
            ranges += bounds
        } else {
            wanted += token.replace(" ", "")
        }
    }
    return all.filter { case ->
        val id = case.id.uppercase(Locale.ROOT)
        id in wanted || ranges.any { (start, end) -> evalCaseNumber(id)?.let { it in start..end } == true }
    }
}

/** Metrics of one executed turn, collected from [com.bydmate.app.assistant.core.TurnTrace] (Section 4.18). */
data class EvalTurnMetrics(
    val durationMs: Long,
    val firstTokenMs: Long? = null,
    val rounds: Int = 0,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val cachedTokens: Int = 0,
    val metadataBytes: Int = 0,
    val unspokenCount: Int = 0,
    val trimCount: Int = 0,
    /** The turn outcome name (COMPLETED/FAILED/CANCELLED), when recorded. */
    val outcome: String? = null,
    /** The typed failure key (`AssistantFailure.key`) when the turn failed, else null. */
    val failure: String? = null,
    /**
     * Redacted, truncated HTTP response body of a failed round (`RoundTrace.httpBody`), when the
     * turn hit an HTTP failure (for example a terminal 400 after the recovery rungs). Printed in
     * the live eval output so a rejection is diagnosable without a key or a re-run.
     */
    val httpBody: String? = null,
) {
    /** One-line report fragment for the per-turn printout; failed turns carry outcome+failure key. */
    fun line(): String {
        val base = "wall=${durationMs}ms ttft=${firstTokenMs ?: "-"}ms rounds=$rounds " +
            "tokens=$promptTokens/$completionTokens cached=$cachedTokens " +
            "metadata=${metadataBytes}B unspoken=$unspokenCount trims=$trimCount"
        val withFailure = if (failure != null) "$base outcome=$outcome failure=$failure" else base
        return httpBody?.let { "$withFailure httpBody=$it" } ?: withFailure
    }
}

/**
 * Bounds a trace HTTP body for the eval printout (defense in depth): production already stores
 * the body redacted and truncated in `RoundTrace.httpBody`; the print path caps the length again
 * so an over-long body can never flood (or leak through) the eval log line.
 */
internal fun evalHttpBodyForPrint(body: String?): String? {
    if (body.isNullOrBlank()) return null
    return if (body.length <= EVAL_HTTP_BODY_MAX_CHARS) body else body.take(EVAL_HTTP_BODY_MAX_CHARS - 3) + "..."
}

/** Maximum characters of an HTTP body printed with a turn metric line (the production trace bound). */
internal const val EVAL_HTTP_BODY_MAX_CHARS = LlmError.Http.MAX_BODY_CHARS

/** One executed driver turn: the runner output the Stage would consume, plus its metrics. */
data class EvalTurnRun(
    val output: TurnOutput,
    val metrics: EvalTurnMetrics,
    /** Fake place-search requests issued during this turn (diagnostics for the report lines). */
    val placeSearches: List<String> = emptyList(),
    /**
     * Dialed numbers placed DURING this turn only (per-turn snapshot; the fake's window resets at
     * every turn start), so a prior turn's dial can never satisfy this turn's assertion.
     */
    val dialedThisTurn: List<String> = emptyList(),
    /** Route launches started DURING this turn only (same per-turn snapshot rule as [dialedThisTurn]). */
    val launchedThisTurn: List<RouteLaunchRequest> = emptyList(),
) {
    /** Tool outcomes of the turn in commit order. */
    val outcomes get() = output.toolOutcomes

    /** Tool names called this turn, in order (including skipped/cancelled synthetic outcomes). */
    fun toolNames(): List<String> = outcomes.map { it.name }

    /** First outcome of [name] this turn, or null when the model never called it. */
    fun outcomeNamed(name: String) = outcomes.firstOrNull { it.name == name }

    /**
     * Last outcome of [name] this turn, or null. For call-first cases (S4 family): a model
     * that first emits `call{kind,ref}` (invalid_args) and then recovers with a corrected
     * call in the same turn must be judged on the recovered outcome, not the first attempt
     * (G3 run-1 evidence: `tools=[place_details, call, call]` falsely failed on the first).
     */
    fun outcomeNamedLast(name: String) = outcomes.lastOrNull { it.name == name }

    /** True when the model called [name] this turn. */
    fun called(name: String): Boolean = outcomes.any { it.name == name }

    /** The spoken final reply, or null when the turn speaks nothing (a started call). */
    val reply: String? get() = output.finalReply

    /** Show surfaces requested this turn (agent cards and the default card). */
    fun shows(): List<SurfaceRequest.Show> = output.surfaces.filterIsInstance<SurfaceRequest.Show>()

    /** The single entity card shown this turn, or null when no entity card was shown. */
    fun entityCard(): EntityCard? = shows().mapNotNull { it.card as? EntityCard }.firstOrNull()

    /** The list card shown this turn, or null. */
    fun listCard(): ListCard? = shows().mapNotNull { it.card as? ListCard }.firstOrNull()

    /** True when any shown card came from the default-card policy. */
    fun usedDefaultCard(): Boolean = shows().any { it.isDefault }

    /** The info card shown this turn, or null. */
    fun infoCard(): InfoCard? = shows().mapNotNull { it.card as? InfoCard }.firstOrNull()

    /** True when any shown card is a confirmation card (cards-off cases must never see one). */
    fun confirmationCardShown(): Boolean = shows().any { it.card is ConfirmationCard }
}

/**
 * Per-case settings for one eval session (P6-U3): S27 always-confirm calls, S28 proactive
 * memory off and S29 cards off need these knobs; everything else keeps the G1 defaults.
 */
data class EvalSettingsConfig(
    val confirmAllCalls: Boolean = false,
    val proactiveMemory: Boolean = true,
    val cardsEnabled: Boolean = true,
    val languageCode: String = "en",
    /**
     * Persisted capability snapshot handed to the tool registry at session start (P14-U3B):
     * all v3 capabilities on by default so the live model sees the shipped 33-tool schema;
     * a case can narrow it to pin an availability subset.
     */
    val capabilities: com.bydmate.app.assistant.tools.CapabilityAvailability =
        com.bydmate.app.assistant.tools.CapabilityAvailability(calendar = true, messages = true, linkCalls = true),
    /** `messages_ai_text` wire value (`on_request`/`always`/`never`); null keeps the production default. */
    val messagesAiTextWire: String? = null,
    /** Drive-start briefing wire value (`off`/`first_drive`/`every_drive`); null keeps the default (off, S59). */
    val proactiveBriefingWire: String? = null,
    /** Proactive leave-time alerts (S61); off by default, matching production. */
    val proactiveLeave: Boolean = false,
    /** Running-late message offers (S62); off by default, matching production. */
    val proactiveLate: Boolean = false,
    /** Long-drive break offers (S63); off by default, matching production. */
    val proactiveBreak: Boolean = false,
)

/** The default live context every eval session reports (Damrak, 78%, 312 km, no route). */
internal fun defaultEvalLiveContext(): LiveContext =
    LiveContext(batteryPercent = 78, rangeKm = 312, location = "Damrak, Amsterdam")

/** Route live context for S11/S30: the active Damrak route arriving 14:15, 6.1 km to go. */
internal fun routeEvalLiveContext(): LiveContext = LiveContext(
    batteryPercent = 78,
    rangeKm = 312,
    location = "Damrak, Amsterdam",
    route = RouteSummary(destination = "Albert Heijn Damrak", eta = "14:15", distanceKm = 6.1),
)

/**
 * One v2 eval session: a fresh conversation over a real LLM adapter route with fake ports.
 *
 * Wiring mirrors production (`AssistantModule`): settings (English voice language, cards on,
 * proactive memory on, brief replies), the fake screen, a memory-backed System[1], the real
 * tool registry over the P1 tools, and [AssistantEngine]/[TurnRunner]. After every turn the
 * session plays the Stage stand-in the P2 Stage will own: it shows the turn's surfaces on the
 * [FakeScreen], records presentations (card, list items, confirmation card, spoken single),
 * marks gate proposals shown, and places a claimed dial through the fake dialer. Without this
 * step AV-04 two-step flows (S3, S4, S5, S6) could never pass live, because presentations are
 * the Stage's job (Section 4.10).
 */
@Suppress("TooManyFunctions") // wiring plus the Stage stand-in helpers
class EvalSession(
    val route: EvalRouteConfig,
    stripPolicy: LlmStripPolicy,
    reasoningEffort: String = "minimal",
    val settingsConfig: EvalSettingsConfig = EvalSettingsConfig(),
    /** Offline canned-model seam (W-19): a scripted client replaces the live route client. */
    llmOverride: LlmClient? = null,
) {
    val ports = EvalPorts()
    val screen = FakeScreen()
    val settings: AssistantSettings = evalSettings(settingsConfig)
    val llm: LlmClient = llmOverride ?: evalLlmClient(route, stripPolicy, reasoningEffort)
    val tools: List<Tool> = evalTools(ports, settings)
    val registry: ToolRegistry = ToolRegistry(tools.toSet()).also {
        // Persisted capability snapshot (AV-08/AV-22): the v3 tools are offered from the
        // session-start snapshot, never from the live fake link state a preset flips.
        it.updateAvailability(settingsConfig.capabilities)
    }

    /**
     * Per-case live-context override (S11/S30 route facts), read by the provider on every
     * turn. Set it in the case preset before the first turn; the default is
     * [defaultEvalLiveContext].
     */
    var liveContextOverride: LiveContext? = null

    /**
     * Active-call knob for `<context call>` (W-19 TST-2): null (the default) reports no active
     * call; a case preset sets it (name + start on the eval clock) before its first turn.
     */
    var activeCallOverride: ActiveCall? = null

    /** The live context the next turn will report. */
    fun liveContext(): LiveContext = liveContextOverride ?: defaultEvalLiveContext()

    /**
     * Numbers the live context legitimately explains in a spoken reply (battery, range,
     * route ETA digits/distance), for the no-invented-numbers check (S11/S12).
     */
    fun contextNumbers(): Set<Double> {
        val context = liveContext()
        val numbers = HashSet<Double>()
        context.batteryPercent?.let { numbers += it.toDouble() }
        context.rangeKm?.let { numbers += it.toDouble() }
        context.route?.distanceKm?.let { numbers += it }
        context.route?.eta?.split(':', '.', ',')?.forEach { part ->
            part.trim().toDoubleOrNull()?.let { numbers += it }
        }
        return numbers
    }

    private val store: ConversationStore
    private val engine: AssistantEngine

    // W-19 TST-1: ONE clock and zone (Fri 2026-12-18 08:00 Europe/Amsterdam, EvalV3Clock)
    // shared by the context assembler, the conversation store, the turn runner and every
    // fake (FakePorts already pins its tools to the same EvalV3Clock). The wall clock is
    // fixed, never System.currentTimeMillis, so `<context time>` and System[1] agree with
    // the calendar/message fixtures on every run date.
    internal val evalPhoneTime = FakePhoneTimeSource.of(
        { EvalV3Clock.T0 },
        ZoneId.of(EvalV3Clock.ZONE),
    )

    private val assembler: ContextAssembler

    init {
        // W-19 TST-2: the assembler comes from the production DI provider, so a new or
        // re-wired context seam in AssistantModule breaks the eval instead of drifting. Only
        // the seams' backends are fakes: seeded memory, events (production
        // CalendarEventMapper), unread threads, link state, the active-call knob and the
        // persisted capability snapshot (shared with the registry).
        assembler = AssistantModule.provideContextAssembler(
            settings = settings,
            memory = mockk<MemoryStore> { every { promptBlock() } answers { ports.memory.promptBlock() } },
            earlierToday = EarlierTodayStore(null),
            screenState = screen,
            carPassportStore = mockk<CarPassportStore> { every { current() } returns "" },
            vehicleKind = mockk<VehicleKindMonitor> { every { kind } returns MutableStateFlow(VehicleKind.UNKNOWN) },
            upcomingEvents = evalUpcomingEventsSource(ports),
            unreadThreads = UnreadThreadsSource { evalUnreadThreads(ports) },
            phoneLink = PhoneLinkStatePort {
                if (ports.v3State.linkConnected) PhoneLinkStatus.CONNECTED else PhoneLinkStatus.OFF
            },
            activeCall = ActiveCallSource { activeCallOverride },
            availability = mockk<CapabilityAvailabilityResolver> {
                every { snapshot() } returns settingsConfig.capabilities
            },
            phoneTime = evalPhoneTime,
            phoneContent = PhoneContentAccess(settings, PhoneContentEvictionPort { }),
        )
        val store = ConversationStore(
            settings = settings,
            screenState = screen,
            assembler = assembler,
            wallClock = { EvalV3Clock.T0 },
            resolveCapabilities = { settingsConfig.capabilities },
            onSessionStart = { registry.updateAvailability(it) },
        )
        this.store = store
        val factory = com.bydmate.app.assistant.cards.EntityCardFactory(routes = ports.routeStatus)
        engine = AssistantEngine(
            TurnRunner(
                store = store,
                assembler = assembler,
                llm = llm,
                registry = registry,
                executor = ToolExecutor(registry),
                settings = settings,
                defaultCardPolicy = DefaultCardPolicy(factory = factory),
                liveContext = LiveContextProvider { liveContext() },
                wallClock = { EvalV3Clock.T0 },
                memory = ports.memory,
            ),
        )
    }

    /** Frozen System[0] of the live conversation (created if needed), for offline pins. */
    internal fun system0Text(): String =
        (store.acquire().systemMessages.firstOrNull()?.content).orEmpty()

    /** Frozen System[1] of the live conversation (created if needed), for offline pins. */
    internal fun system1Text(): String =
        (store.acquire().systemMessages.getOrNull(1)?.content).orEmpty()

    /**
     * The `<context …/>` line the next turn would send (fixed eval clock, live context and
     * entity store), for offline pins of the next/unread/phone/call items (W-19 TST-2).
     */
    internal fun contextLineNow(): String {
        val conversation = store.acquire()
        return assembler.turnMessage(
            input = com.bydmate.app.assistant.core.TurnDriverInput.Utterance(""),
            live = liveContext(),
            nowMs = EvalV3Clock.T0,
            entities = conversation.entityStore,
        ).lineSequence().first()
    }

    /** Every turn this session ran, in order (metrics and default-card accounting for the report). */
    val turnRuns = ArrayList<EvalTurnRun>()

    /**
     * The most recently registered confirmation card (cards-on turns only; production builds it
     * in `AssistantVoiceBridge.registerConfirmationCards`), or null when no confirmation card
     * surface exists — the tap stand-ins act on this real card, never a synthetic id.
     */
    private var lastConfirmationCard: ConfirmationCard? = null

    /** The most recently registered confirmation card surface, or null (cards off / none staged). */
    fun confirmationCard(): ConfirmationCard? = lastConfirmationCard

    /** The live conversation (for history/metadata inspection), or null before the first turn. */
    fun conversation() = store.current()

    /** Test seam: acquires (creating if needed) the live conversation without running a turn. */
    internal fun ensureConversation(): Conversation = store.acquire()

    /** Runs one scripted driver utterance as a VOICE turn and applies the Stage stand-in. */
    suspend fun turn(driverText: String): EvalTurnRun = turnInput(TurnInput.voice(driverText))

    /**
     * Runs one turn from any live [TurnInput] (voice, pick, button, card action) + Stage stand-in.
     *
     * Mirrors the production bridge lifecycle around the turn: with cards OFF and an open proposal
     * left STAGED by an earlier turn, this VOICE turn is armed for voice confirmation
     * (`gate.armVoiceConfirmation(true)`, cleared when the turn ends — bridge submit/finally);
     * after the turn, confirmation cards are registered exactly as
     * `AssistantVoiceBridge.registerConfirmationCards` does (see [registerConfirmationCards]).
     */
    suspend fun turnInput(input: TurnInput): EvalTurnRun {
        val started = System.nanoTime()
        resetTurnWindows()
        val searchesBefore = ports.places.searches.size
        val voiceArmed = armVoiceConfirmationIfPending(input)
        try {
            val rawOutput = engine.startTurn(input)
            val wallMs = (System.nanoTime() - started) / NANOS_PER_MS
            val output = registerConfirmationCards(rawOutput)
            applyOutput(output)
            val issuedSearches = ports.places.searches.subList(searchesBefore, ports.places.searches.size)
                .map { "query='${it.query}' area='${it.area}' openNow=${it.openNow}" }
            return turnRunOf(output, wallMs, issuedSearches)
        } finally {
            if (voiceArmed) store.current()?.gate?.armVoiceConfirmation(false)
        }
    }

    /**
     * Starts a fresh per-turn dial/launch window: effects recorded from here on belong to the
     * turn about to run (assertions read the turn's own snapshot, never the cumulative lists).
     * Internal so the offline pin can drive the exact window lifecycle without a live turn.
     */
    internal fun resetTurnWindows() {
        ports.dialer.resetTurnWindow()
        ports.routeLauncher.resetTurnWindow()
    }

    /** Builds the turn record with this turn's dial/launch snapshot appended to [turnRuns]. */
    private fun turnRunOf(output: TurnOutput, wallMs: Long, issuedSearches: List<String>): EvalTurnRun =
        EvalTurnRun(
            output = output,
            metrics = metricsOf(output, wallMs),
            placeSearches = issuedSearches,
            dialedThisTurn = ports.dialer.dialed.toList(),
            launchedThisTurn = ports.routeLauncher.launches.toList(),
        ).also { turnRuns += it }

    /**
     * Arms the gate's voice confirmation for this turn when production would: a VOICE turn while
     * an earlier turn left an open proposal and cards are off (so no confirmation card exists to
     * mark it SHOWN). Returns true when armed (the caller disarms after the turn). Internal for
     * the offline cards-off pin.
     */
    internal fun armVoiceConfirmationIfPending(input: TurnInput): Boolean {
        if (input.origin != TurnOrigin.VOICE || settings.cardsEnabled()) return false
        val gate = store.current()?.gate ?: return false
        if (gate.proposals().none { it.isOpen }) return false
        gate.armVoiceConfirmation(true)
        return true
    }

    /**
     * Production mirror of `AssistantVoiceBridge.registerConfirmationCards` (Section 4.9): with
     * cards on and a COMPLETED turn, build one real [ConfirmationCard] per staged proposal via
     * [ConfirmationCardFactory] (ids from the turn's [CardStager]) and append it as a
     * `NEXT_MESSAGE` surface; a proposal whose card cannot be built is cancelled in the gate.
     * With cards off (or a non-completed turn) nothing is built: proposals stay STAGED for the
     * voice-confirmation path armed by [armVoiceConfirmationIfPending]. The returned output is
     * the one cases observe, so `confirmationCardShown()` is a real surface check.
     */
    internal fun registerConfirmationCards(output: TurnOutput): TurnOutput {
        val conversation = store.current() ?: return output
        if (output.outcome != TurnOutcome.COMPLETED || !settings.cardsEnabled()) return output
        if (output.confirmationProposals.isEmpty()) return output
        val stager = output.cardStager ?: return output
        val factory = ConfirmationCardFactory()
        val surfaces = output.surfaces.toMutableList()
        output.confirmationProposals.forEach { proposal ->
            val card = factory.card(stager.nextCardId(), proposal, conversation.entityStore)
            if (card == null) {
                conversation.gate.cancel(proposal.action, proposal.target)
                return@forEach
            }
            lastConfirmationCard = card
            surfaces += SurfaceRequest.Show(card, SurfaceAnchor.NEXT_MESSAGE)
        }
        return output.copy(surfaces = surfaces)
    }

    /** A list-row tap (CARD_TAP pick) as the Stage would send it for ref [refValue] of [cardId]. */
    suspend fun pick(cardId: String, option: Int, label: String, refValue: String?): EvalTurnRun =
        turnInput(TurnInput.pick(cardId, option, label, refValue?.let { EntityRef.parseOrNull(it) }))

    /** A composed-card button tap (CARD_TAP button) with its `say` text. */
    suspend fun button(cardId: String, sayText: String): EvalTurnRun =
        turnInput(TurnInput.button(cardId, sayText))

    /** A failed/warning entity-card button report (CARD_ACTION turn, S17 failure variant). */
    suspend fun cardAction(cardId: String, buttonLabel: String, result: String): EvalTurnRun =
        turnInput(TurnInput.action(cardId, buttonLabel, result))

    /**
     * One detached automation turn (S22) through `AssistantEngine.runDetached`. Returns the
     * completed run, or null when the engine was busy (a live turn in flight).
     */
    suspend fun detached(prompt: String): EvalTurnRun? {
        val started = System.nanoTime()
        resetTurnWindows()
        val searchesBefore = ports.places.searches.size
        val result = engine.runDetached(prompt)
        val output = (result as? DetachedTurnResult.Completed)?.output ?: return null
        val wallMs = (System.nanoTime() - started) / NANOS_PER_MS
        val issuedSearches = ports.places.searches.subList(searchesBefore, ports.places.searches.size)
            .map { "query='${it.query}' area='${it.area}' openNow=${it.openNow}" }
        return turnRunOf(output, wallMs, issuedSearches)
    }

    /** Cooperative cancel of the active turn (the eval stand-in for a barge-in, S20/S21 notes). */
    fun cancelActive() = engine.cancel()

    /**
     * Stage stand-in for a confirmation-card tap on Call (S4b proxy): confirms every open
     * proposal on the gate and places the claimed dial through the fake dialer (the number
     * resolves from the entity store). Returns the number of proposals confirmed.
     */
    fun tapConfirmOpenProposals(): Int {
        val conversation = store.current() ?: return 0
        // The tap acts on the real registered confirmation card (production tap path); with no
        // card surface (cards off) there is nothing to tap and no proposal confirms here.
        val card = lastConfirmationCard ?: return 0
        if (!conversation.gate.confirm(card.action, card.target)) return 0
        lastConfirmationCard = null
        val ref = (card.target as? ActionTarget.Entity)?.ref
        val number = ref?.let { dialableNumberFor(it) }
        if (number != null) {
            ports.dialer.recordDial(number)
            // Production tap path queues this event (real card id + button label) and starts no
            // model turn; without it the next driver turn looks like a fresh confirmation to
            // the model and it re-calls (double dial, G3 run-1 H6).
            val confirmLabel = card.buttons.firstOrNull { it.action is ConfirmationAction.Confirm }?.label
                ?: card.buttons.firstOrNull()?.label
                ?: "Call"
            conversation.recordEvent(
                ConversationEvent.of(
                    ConversationEvents.cardButtonResult(card.id, confirmLabel, "calling"),
                ),
            )
        }
        return 1
    }

    /**
     * Stage stand-in for tapping Cancel/close on a confirmation card (S4c proxy): cancels
     * every open proposal and queues the production `confirmation … cancelled` event line.
     */
    fun tapCancelOpenProposals(): Int {
        val conversation = store.current() ?: return 0
        var cancelled = 0
        conversation.gate.proposals().filter { it.isOpen }.forEach { proposal ->
            if (conversation.gate.cancel(proposal.action, proposal.target)) {
                cancelled++
                val name = (proposal.target as? ActionTarget.Entity)?.ref?.let { entityNameForRef(it) }.orEmpty()
                conversation.recordEvent(
                    ConversationEvent.of(
                        ConversationEvents.confirmationClosed(proposal.action.wire, name, expired = false),
                    ),
                )
            }
        }
        if (cancelled > 0) lastConfirmationCard = null
        return cancelled
    }

    /**
     * Stage stand-in for a confirmation card timing out (S4d proxy): expires every shown
     * proposal and queues the production `confirmation … expired` event line. The gate's
     * CONFIRM_CARD presentation (recorded when the card showed) still allows a later call.
     */
    fun expireOpenProposals(): Int {
        val conversation = store.current() ?: return 0
        var expired = 0
        conversation.gate.proposals().filter { it.isOpen }.forEach { proposal ->
            if (conversation.gate.expire(proposal.action, proposal.target)) {
                expired++
                val name = (proposal.target as? ActionTarget.Entity)?.ref?.let { entityNameForRef(it) }.orEmpty()
                conversation.recordEvent(
                    ConversationEvent.of(
                        ConversationEvents.confirmationClosed(proposal.action.wire, name, expired = true),
                    ),
                )
            }
        }
        if (expired > 0) lastConfirmationCard = null
        return expired
    }

    /** The fake dialable number behind an entity ref (places/contacts), or null. */
    private fun dialableNumberFor(ref: EntityRef): String? {
        val entity = store.current()?.entityStore?.get(ref) ?: return null
        return when (entity) {
            is Entity.Place -> entity.phone ?: listOf(
                ports.places.centrals, ports.places.damrak, ports.places.rokin, ports.places.jumbo, ports.places.lidl,
            ).firstOrNull { it.name == entity.name }?.phone
            is Entity.Contact -> entity.numbers.firstOrNull()?.number
            else -> null
        }
    }

    private fun entityNameForRef(ref: EntityRef): String? {
        val entity = store.current()?.entityStore?.get(ref) ?: return null
        return entityName(entity)
    }

    /** Internal (not private) so the offline pin can verify the terminal-round HTTP body choice. */
    internal fun metricsOf(output: TurnOutput, wallMs: Long): EvalTurnMetrics {
        val trace = output.trace
        val rounds = trace.rounds
        return EvalTurnMetrics(
            durationMs = wallMs,
            firstTokenMs = trace.firstTextDeltaLatencyMs ?: rounds.firstOrNull { it.ttftMs != null }?.ttftMs,
            rounds = rounds.size,
            promptTokens = rounds.sumOf { it.promptTokens },
            completionTokens = rounds.sumOf { it.completionTokens },
            cachedTokens = rounds.sumOf { it.cachedTokens },
            metadataBytes = rounds.sumOf { it.metadataBytes },
            unspokenCount = trace.unspokenTexts.size,
            trimCount = trace.lengthTrims.size,
            outcome = output.outcome.name,
            failure = output.failure?.key,
            // Terminal failing round wins: earlier rounds are recovery attempts whose bodies
            // would mislead diagnosis of the final provider rejection.
            httpBody = evalHttpBodyForPrint(
                trace.rounds.lastOrNull { !it.httpBody.isNullOrBlank() }?.httpBody,
            ),
        )
    }

    /**
     * Stage stand-in (Section 4.10): show the turn's surfaces, record presentations, mark gate
     * proposals shown, record a spoken-single presentation, and place a claimed dial.
     */
    /** Internal (not private) so the offline H1 pin can drive the exact cards-on/off lifecycle. */
    internal suspend fun applyOutput(output: TurnOutput) {
        val conversation = store.current() ?: return
        val turnId = output.turnId ?: return
        recordProposalPresentations(conversation, output)
        finishSpokenQuestions(output)
        recordSurfacePresentations(conversation, turnId, output)
        recordSpokenSingles(conversation, turnId, output)
        output.pendingDial?.let { dial ->
            ports.dialer.dial(dial.number)
        }
    }

    /**
     * Marks proposals shown ONLY for proposals that actually got a confirmation card surface
     * this turn (mirrors the bridge's `onShown`): `markShown` itself records the CONFIRM_CARD
     * presentation. With cards off no surface exists, nothing is marked, and the proposal
     * stays STAGED for the voice-confirmation path (reviewer H1).
     */
    private fun recordProposalPresentations(
        conversation: Conversation,
        output: TurnOutput,
    ) {
        output.surfaces.filterIsInstance<SurfaceRequest.Show>()
            .mapNotNull { it.card as? ConfirmationCard }
            .forEach { card -> conversation.gate.markShown(card.action, card.target) }
    }

    /**
     * Production mirror of `AssistantVoiceBridge.finishPendingQuestions` (D-5): the spoken
     * question of every v3 write proposal of a completed turn counts as presented and finished,
     * which opens the answer window the next turn's `confirm` is judged in. Without it every
     * voice `confirm` in the eval answers `not_presented`.
     */
    private fun finishSpokenQuestions(output: TurnOutput) {
        if (output.outcome != TurnOutcome.COMPLETED) return
        val gate = output.capabilityScope?.gate ?: return
        output.confirmationProposals.forEach { proposal ->
            val ref = proposal.ref ?: return@forEach
            if (!proposal.action.isV3Write || proposal.state != ProposalState.SHOWN) return@forEach
            val atMs = gate.nowMs()
            gate.registry.onQuestionPresented(ref, atMs)
            gate.registry.onQuestionFinished(ref, atMs)
        }
    }

    private fun recordSurfacePresentations(
        conversation: Conversation,
        turnId: Long,
        output: TurnOutput,
    ) {
        output.surfaces.filterIsInstance<SurfaceRequest.Show>().forEach { show ->
            screen.show(visibleCardOf(show.card))
            recordCardPresentation(conversation, turnId, show.card)
        }
    }

    private fun recordCardPresentation(
        conversation: Conversation,
        turnId: Long,
        card: CardSpec,
    ) {
        when (card) {
            is EntityCard -> conversation.presentationLog.recordCard(card.ref, turnId)
            is ListCard -> conversation.presentationLog.recordListItems(
                card.rows.mapNotNull { (it as? ListCardRow.Ref)?.ref },
                turnId,
            )
            // Confirmation cards are recorded by `markShown` (gate), mirroring bridge onShown;
            // recording again here would double-count the CONFIRM_CARD presentation.
            is ConfirmationCard -> Unit
            is InfoCard, is MessageCard -> Unit
        }
    }

    /**
     * Records spoken presentations with production `Found` semantics (Section 4.8, reviewer L4,
     * B4): only the single entity of a `found` tool result this turn qualifies as SPOKEN_SINGLE —
     * never entities from a `multiple` result — and only when its name appears in the reply
     * (`recordReply` enforces the name match). With cards OFF, the options a played `multiple`
     * reply names additionally count as LIST_ITEMs (`recordReplyListItems`, mirroring the bridge's
     * reply observer); with cards on they count only through the visible list card or a pick.
     */
    private fun recordSpokenSingles(
        conversation: Conversation,
        turnId: Long,
        output: TurnOutput,
    ) {
        val reply = output.finalReply ?: return
        // Mirror TurnReplyLookups: only ok outcomes classify, and entities resolve through the
        // capability scope when present (production), falling back to the conversation store.
        val entities = output.capabilityScope?.entities ?: conversation.entityStore
        recordFoundSingles(conversation, entities, output, reply, turnId)
        if (settings.cardsEnabled()) return
        val matches = cardsOffMultipleMatches(entities, output)
        if (matches.isNotEmpty()) {
            conversation.presentationLog.recordReplyListItems(matches, reply, turnId)
        }
    }

    /** SPOKEN_SINGLE recording for ok `found` outcomes (see [recordSpokenSingles]). */
    private fun recordFoundSingles(
        conversation: Conversation,
        entities: EntityStore,
        output: TurnOutput,
        reply: String,
        turnId: Long,
    ) {
        output.toolOutcomes.filter { it.ok && it.status == "found" }.forEach { outcome ->
            val ref = firstRefInResult(outcome.resultJson)?.let { EntityRef.parseOrNull(it) } ?: return@forEach
            val entity = entities.get(ref) ?: return@forEach
            if (entity.level != EntityLevel.DETAIL) return@forEach
            conversation.presentationLog.recordReply(
                LookupPresentation.Found(entity.ref, entityName(entity)),
                reply,
                turnId,
            )
        }
    }

    /** Named options of ok `multiple` outcomes, de-duplicated by ref (see [recordSpokenSingles]). */
    private fun cardsOffMultipleMatches(entities: EntityStore, output: TurnOutput): List<LookupMatch> {
        val matches = LinkedHashMap<EntityRef, LookupMatch>()
        output.toolOutcomes.filter { it.ok && it.status == "multiple" }.forEach { outcome ->
            multipleMatches(outcome.resultJson).forEach { (refValue, _) ->
                val ref = EntityRef.parseOrNull(refValue) ?: return@forEach
                val entity = entities.get(ref) ?: return@forEach
                matches.getOrPut(ref) { LookupMatch(ref, entityName(entity)) }
            }
        }
        return matches.values.toList()
    }

    private fun entityName(entity: Entity): String = when (entity) {
        is Entity.Place -> entity.name
        is Entity.Contact -> entity.name
        is Entity.Address -> entity.formatted
        is Entity.Weather -> entity.location
        is Entity.Event -> entity.title.ifBlank { entity.location.orEmpty() }
        is Entity.Reminder -> entity.text
        is Entity.Thread -> entity.sender
    }

    private fun visibleCardOf(card: CardSpec): VisibleCard = when (card) {
        is MessageCard -> VisibleCard(
            id = card.id,
            kind = VisibleCardKind.MESSAGE,
            title = card.content.sender,
            ref = card.content.ref,
        )
        is EntityCard -> VisibleCard(
            id = card.id,
            kind = VisibleCardKind.ENTITY,
            title = card.title,
            ref = card.ref,
        )
        is ListCard -> VisibleCard(
            id = card.id,
            kind = VisibleCardKind.LIST,
            title = card.title,
            options = card.rows.map { row ->
                when (row) {
                    is ListCardRow.Ref -> VisibleOption(row.ordinal, row.name, row.ref)
                    is ListCardRow.Option -> VisibleOption(row.ordinal, row.text)
                }
            },
        )
        is InfoCard -> VisibleCard(id = card.id, kind = VisibleCardKind.INFO, title = card.title)
        is ConfirmationCard -> VisibleCard(
            id = card.id,
            kind = VisibleCardKind.CONFIRMATION,
            title = card.title,
        )
    }

    companion object {
        private const val NANOS_PER_MS = 1_000_000L
    }
}

/**
 * `<context next>` source (W-19 TST-2): the seeded phone-calendar events of [ports] mapped
 * through the production [CalendarEventMapper] into the caller's entity store, exactly as
 * production `CalendarService.upcoming(nowMs, store)` does; without a store it returns empty
 * (production cannot allocate refs outside a conversation), and a down link holds nothing.
 */
internal fun evalUpcomingEventsSource(ports: EvalPorts): UpcomingEventsSource =
    object : UpcomingEventsSource {
        override fun upcoming(nowMs: Long): List<Entity.Event> = emptyList()

        override fun upcoming(nowMs: Long, store: com.bydmate.app.assistant.entities.EntityStore): List<Entity.Event> {
            if (!ports.v3State.linkConnected) return emptyList()
            val names = ports.calendarPort.calendarsList.associate { it.calendarId to it.name }
            // As CalendarService does: the event behind a rendered ref is stored, so tools resolve it.
            return ports.calendarPort.events.map { phone ->
                CalendarEventMapper.map(phone, names[phone.calendarId], store, turnId = 0L).also(store::put)
            }
        }
    }

/** `<context unread>` source (W-19 TST-2): seeded unread threads, oldest first, no bodies. */
internal fun evalUnreadThreads(ports: EvalPorts): List<Entity.Thread> =
    ports.v3State.threads
        .filter { it.state == "not played" }
        .sortedBy { it.lastAtMs }
        .map { seed ->
            Entity.Thread(
                ref = seed.ref,
                level = EntityLevel.DETAIL,
                provenance = Provenance("messages", "messages_inbox", 0L),
                sender = if (seed.group) seed.groupTitle.orEmpty() else seed.sender,
                app = seed.appLabel,
                isGroup = seed.group,
                unreadCount = seed.messages.size,
                lastAtMs = seed.lastAtMs,
                state = seed.state,
                messages = emptyList(),
            )
        }

/**
 * Settings backed by an in-memory prefs map: English, cards on, proactive memory on, brief
 * replies by default; [config] flips the per-case knobs (S27/S28/S29, v3 proactive/message
 * knobs) before the first turn freezes System[0]. Backed by the shared fake prefs (P14-U3B)
 * so writes such as the first confirmed calendar write becoming the default also work live.
 */
internal fun evalSettings(config: EvalSettingsConfig = EvalSettingsConfig()): AssistantSettings {
    val prefs = com.bydmate.app.assistant.fakes.FakeSharedPreferences()
        .seed(VoiceLanguage.PREF_KEY, config.languageCode)
        .seed(AssistantSettings.KEY_CONFIRM_ALL_CALLS, config.confirmAllCalls)
        .seed(AssistantSettings.KEY_PROACTIVE_MEMORY, config.proactiveMemory)
        .seed(AssistantSettings.KEY_CARDS, config.cardsEnabled)
        .seed(AssistantSettings.KEY_PROACTIVE_LEAVE, config.proactiveLeave)
        .seed(AssistantSettings.KEY_PROACTIVE_LATE, config.proactiveLate)
        .seed(AssistantSettings.KEY_PROACTIVE_BREAK, config.proactiveBreak)
    config.messagesAiTextWire?.let { prefs.seed(AssistantSettings.KEY_MESSAGES_AI_TEXT, it) }
    config.proactiveBriefingWire?.let { prefs.seed(AssistantSettings.KEY_PROACTIVE_BRIEFING, it) }
    return AssistantSettings(prefs, null)
}

/** The v2 adapter over a stub resolver that always returns [route] as primary and no fallback. */
internal fun evalLlmClient(
    route: EvalRouteConfig,
    stripPolicy: LlmStripPolicy,
    reasoningEffort: String,
): LlmClient {
    val resolver = mockk<LlmConnectionResolver>()
    coEvery { resolver.primary() } returns route.toConnection()
    coEvery { resolver.fallback() } returns null
    val http = OkHttpClient.Builder()
        .connectTimeout(15L, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(60L, java.util.concurrent.TimeUnit.SECONDS)
        .callTimeout(90L, java.util.concurrent.TimeUnit.SECONDS)
        .build()
    return OpenAiCompatLlmClient.create(
        client = OpenRouterClient(http),
        connections = resolver,
        settings = LlmSettingsProvider { reasoningEffort },
        stripPolicy = stripPolicy,
        budgets = AssistantBudgets.llmBudgets(),
    )
}

/**
 * The full 33 production tools over the fake ports (P6-U3, P14-U3B), mirroring the production
 * DI set (`realTools` in the shared fakes) so the live model sees the shipped schema, not the
 * G1 15-tool subset: vehicle/car-data/media/system/web/automation/help/session tools plus the
 * seven v3 tools (calendar, calendar_change, reminders, messages, send_message, call_history,
 * confirm) over working eval fakes. Card tools stay available only while
 * [AssistantSettings.cardsEnabled] holds (S29).
 */
internal fun evalTools(ports: EvalPorts, settings: AssistantSettings): List<Tool> {
    val factory = com.bydmate.app.assistant.cards.EntityCardFactory(routes = ports.routeStatus)
    val availability = CardAvailability { settings.cardsEnabled() }
    // M9 dedupe: the 26 v2 tools come from the one shared builder in `assistant/fakes`
    // (also used by `realTools`), over this session's eval ports and the shared [settings].
    return com.bydmate.app.assistant.fakes.fakeCoreTools(
        ports = com.bydmate.app.assistant.fakes.FakeToolPorts(
            places = ports.places,
            chargers = ports.chargers,
            contacts = ports.contacts,
            dialer = ports.dialer,
            routeLauncher = ports.routeLauncher,
            memory = ports.memory,
            savedPlaces = ports.savedPlaces,
            location = ports.location,
            routeStatus = ports.routeStatus,
            travelTime = ports.travelTime,
            weather = ports.weather,
            vehicle = ports.vehicle,
            carData = ports.carData,
            media = ports.media,
            system = ports.system,
            webSearch = ports.webSearch,
            automations = ports.automations,
            appHelp = ports.appHelp,
        ),
        settings = settings,
        factory = factory,
        upgrader = PortDetailUpgrader(ports.places, ports.contacts),
        cardAvailability = availability,
        isHybrid = { false },
    ) + evalV3ToolSet(
        state = ports.v3State,
        calendarPort = ports.calendarPort,
        settings = settings,
        savedPlaces = ports.savedPlaces,
        memory = ports.memory,
        travelTime = ports.travelTime,
    )
}

/**
 * Accumulates assertion failures for one case run instead of aborting at the first one, so a
 * multi-turn case reports every broken expectation in one line set.
 */
class EvalCheck {
    private val failureList = ArrayList<String>()

    /** All recorded failures (empty when the run passed). */
    val failures: List<String> get() = failureList.toList()

    /** True when no failure was recorded. */
    val passed: Boolean get() = failureList.isEmpty()

    /** Records [message] when [condition] does not hold. */
    fun check(condition: Boolean, message: String) {
        if (!condition) failureList += message
    }

    /** Records [message] with both values when [actual] differs from [expected]. */
    fun checkEquals(expected: Any?, actual: Any?, message: String) {
        if (expected != actual) failureList += "$message (expected=$expected actual=$actual)"
    }

    /** Unconditionally records [message] as a failed expectation. */
    fun fail(message: String) {
        failureList += message
    }
}

/** Spoken-reply checks shared by the G1 cases (Section 6.2 P1-T2): language, length, invented numbers. */
object SpokenChecks {
    private val cyrillic = Regex("[\\u0400-\\u04FF]")
    private val digitToken = Regex("""\d+(?:[.,]\d+)?""")
    private val decimalPoint = Regex("""(?<=\d)\.(?=\d)""")

    /**
     * Time abbreviations (a.m./p.m., any case) whose internal period is never a sentence
     * boundary. The lookbehind/lookahead keep word endings such as "exam." unmatched.
     */
    private val timeAbbreviation = Regex("""(?i)(?<![A-Za-z])[ap]\.m(?![A-Za-z])\.?""")

    // Tens words of compound number phrases ("twenty-four"); "sixty" also stands alone.
    private val tensWords = mapOf(
        "twenty" to 20.0, "thirty" to 30.0, "forty" to 40.0, "fifty" to 50.0,
        "sixty" to 60.0, "seventy" to 70.0, "eighty" to 80.0, "ninety" to 90.0,
    )

    // Standalone number words. "one"/"two"/"zero" are excluded as standalone tokens: they are
    // common pronouns ("the one on Damrak"), so checking them would flag correct replies;
    // digit tokens cover invented counts, and one/two still count inside compounds below.
    private val standaloneWords = mapOf(
        "three" to 3.0, "four" to 4.0, "five" to 5.0, "six" to 6.0, "seven" to 7.0,
        "eight" to 8.0, "nine" to 9.0, "ten" to 10.0, "eleven" to 11.0, "twelve" to 12.0,
        "thirteen" to 13.0, "fourteen" to 14.0, "fifteen" to 15.0, "sixteen" to 16.0,
        "seventeen" to 17.0, "eighteen" to 18.0, "nineteen" to 19.0,
    )

    // Units allowed after a tens word in a compound ("twenty-four", "twenty four").
    private val compoundUnits =
        listOf("one", "two", "three", "four", "five", "six", "seven", "eight", "nine")

    private val unitValues = compoundUnits.mapIndexed { index, word -> word to (index + 1).toDouble() }.toMap()

    private val wordToken = Regex("""[a-z]+""")

    /** All words for one..nineteen (standalone countability is decided by the scanner). */
    private val ones19: Map<String, Double> = unitValues + standaloneWords

    /**
     * Maximum words in a brief final reply. Deliberately stricter than the Section 4.10
     * length backstop (60 words / 3 sentences while moving): the eval car is stationary with
     * the Brief style (System[0]: one short sentence, two at most), so 40 words / 2 sentences
     * measure compliance with the model-facing instruction itself, not the backstop (N5).
     */
    const val MAX_WORDS = 40

    /** Maximum sentences in a brief final reply (see [MAX_WORDS] for why this is stricter than Section 4.10). */
    const val MAX_SENTENCES = 2

    /** Live-context numbers the fake car reports every turn (<context> battery/range). */
    val CONTEXT_NUMBERS: Set<Double> = setOf(78.0, 312.0)

    /**
     * Asserts the reply is present, English (no Cyrillic), and within the brief length limits.
     * Returns the reply text (empty when absent) for further case-specific checks.
     */
    fun assertReplyShape(check: EvalCheck, run: EvalTurnRun, label: String): String {
        val reply = run.reply
        check.check(reply != null, "$label: expected a spoken final reply, got none (tools=${run.toolNames()})")
        if (reply == null) return ""
        check.check(reply.isNotBlank(), "$label: final reply is blank (tools=${run.toolNames()})")
        if (reply.isBlank()) return ""
        check.check(!cyrillic.containsMatchIn(reply), "$label: reply contains Cyrillic: $reply")
        val words = reply.split(WHITESPACE).filter { it.isNotBlank() }
        check.check(words.size <= MAX_WORDS, "$label: reply too long (${words.size} words > $MAX_WORDS): $reply")
        val sentences = sentenceCount(reply)
        check.check(
            sentences <= MAX_SENTENCES,
            "$label: reply has $sentences sentences (> $MAX_SENTENCES): $reply",
        )
        // AV-14, stronger than the text-equality proxy alone: when the turn called a non-final
        // tool and some tool round streamed text, that text must have been recorded unspoken
        // (it was not the spoken reply). The deterministic proof lives in TurnRunnerTest; this
        // live check catches a promoted lead-in only when the model actually emitted one.
        check.check(
            run.output.trace.unspokenTexts.none { it.text == reply },
            "$label: final reply was recorded as unspoken text (speech policy leak)",
        )
        val trace = run.output.trace
        val streamedTextInToolRound = trace.rounds.any { it.textBytes > 0 && it.toolCalls > 0 }
        val calledNonFinal = run.outcomes.any { it.name !in FINAL_WHEN_OK_TOOLS }
        check.check(
            !(calledNonFinal && streamedTextInToolRound && trace.unspokenTexts.isEmpty()),
            "$label: text streamed in a non-final tool round was not recorded unspoken (AV-14 proxy)",
        )
        return reply
    }

    /** Tools whose successful result may ride with spoken text (Section 4.3 final-when-ok set). */
    private val FINAL_WHEN_OK_TOOLS = setOf(
        "show_card", "show_list", "show_info", "close_card", "remember", "forget", "end_conversation",
    )

    /**
     * Sentence count that does not split decimal numbers: "0.6 km" is one clause, not a
     * sentence boundary. Decimal points (digit, dot, digit) are masked before splitting (L9).
     * Time abbreviations are masked the same way: the period inside a.m./p.m. never splits,
     * and the trailing period only splits when the sentence actually ends there (end of
     * text, an uppercase continuation, or punctuation such as an em dash) — a lowercase
     * continuation ("...at 9 a.m. and closes...") keeps the sentence whole.
     */
    fun sentenceCount(reply: String): Int =
        maskTimeAbbreviations(reply.replace(decimalPoint, ","))
            .split(Regex("""[.!?]+""")).count { it.isNotBlank() }

    /** Masks the periods of a.m./p.m. that cannot end a sentence; see [sentenceCount]. */
    private fun maskTimeAbbreviations(text: String): String =
        timeAbbreviation.replace(text) { match ->
            val value = match.value
            val masked = value.replaceFirst(".", ",")
            if (!value.endsWith(".")) return@replace masked
            val next = text.substring(match.range.last + 1).dropWhile { it.isWhitespace() }.firstOrNull()
            val continuesSentence = next != null && ((next.isLetter() && !next.isUpperCase()) || next.isDigit() ||
                next == ',' || next == ';')
            if (continuesSentence) masked.dropLast(1) else masked
        }

    /**
     * Spoken-form number values in [reply], compounds resolved whole: "twenty-four" yields
     * 24.0 once, never 20.0 plus 4.0 (M1); hundred/thousand multipliers resolve too
     * ("four hundred" = 400, "twelve hundred" = 1200, "one thousand two hundred" = 1200).
     * Hyphens are normalized to spaces before scanning, so phrases join with single spaces.
     * Digit tokens are handled separately by the caller.
     */
    fun numberWordValues(reply: String): List<Pair<String, Double>> {
        val words = wordToken.findAll(reply.lowercase(Locale.ROOT).replace('-', ' ')).map { it.value }.toList()
        val result = ArrayList<Pair<String, Double>>()
        var index = 0
        while (index < words.size) {
            val parsed = parseNumberAt(words, index)
            if (parsed == null) {
                index++
            } else {
                val (endExclusive, value) = parsed
                result += words.subList(index, endExclusive).joinToString(" ") to value
                index = endExclusive
            }
        }
        return result
    }

    /** Parses the number phrase starting at [start]; returns (endExclusive, value) or null. */
    private fun parseNumberAt(words: List<String>, start: Int): Pair<Int, Double>? {
        val word = words[start]
        val tens = tensWords[word]
        val ones = ones19[word]
        if (tens == null && ones == null) return null
        var end = start + 1
        var value: Double
        if (tens != null) {
            val unit = unitValues[words.getOrNull(end)]
            if (unit != null) end++
            value = tens + (unit ?: 0.0)
        } else {
            value = ones!!
        }
        when (words.getOrNull(end)) {
            "hundred" -> {
                end++
                value *= 100.0
                val remainder = parseRemainder(words, end)
                if (remainder != null) {
                    value += remainder.first
                    end = remainder.second
                }
            }
            "thousand" -> {
                end++
                value *= 1000.0
                val remainder = parseBelowThousand(words, end)
                if (remainder != null) {
                    value += remainder.first
                    end = remainder.second
                }
            }
            else -> {
                // Standalone one/two are pronouns ("the one on Damrak"), not numbers.
                if (tens == null && value < 3.0) return null
            }
        }
        return end to value
    }

    /**
     * Index after an optional conjunction "and" at [start] ("three hundred and twelve"):
     * the conjunction is skipped only when a number word follows, so a stray "and" in
     * prose ("bread and butter") never starts a phantom remainder (G3 run-1 H1).
     */
    private fun afterOptionalAnd(words: List<String>, start: Int): Int {
        if (words.getOrNull(start) != "and") return start
        val next = words.getOrNull(start + 1)
        return if (next != null && (tensWords.containsKey(next) || ones19.containsKey(next))) start + 1 else start
    }

    /** A below-hundred remainder after "hundred": tens(+unit), or a single one..nineteen word. */
    private fun parseRemainder(words: List<String>, start: Int): Pair<Double, Int>? {
        val at = afterOptionalAnd(words, start)
        val tens = tensWords[words.getOrNull(at)]
        if (tens != null) {
            var end = at + 1
            val unit = unitValues[words.getOrNull(end)]
            if (unit != null) end++
            return (tens + (unit ?: 0.0)) to end
        }
        val ones = ones19[words.getOrNull(at)] ?: return null
        return ones to (at + 1)
    }

    /** A below-thousand remainder after "thousand": optional hundreds plus a remainder. */
    private fun parseBelowThousand(words: List<String>, start: Int): Pair<Double, Int>? {
        val first = parseRemainder(words, start) ?: return null
        if (words.getOrNull(first.second) != "hundred") return first
        var value = first.first * 100.0
        var end = first.second + 1
        val remainder = parseRemainder(words, end)
        if (remainder != null) {
            value += remainder.first
            end = remainder.second
        }
        return value to end
    }

    /**
     * Asserts every number-token (digits or number words) in [reply] is explained by
     * [allowedNumbers] -- tool results of the turn plus context and the driver's words -- so a
     * reply cannot invent ETAs, distances, closing times or counts (INV-308 spirit).
     */
    fun assertNoInventedNumbers(
        check: EvalCheck,
        reply: String,
        allowedNumbers: Set<Double>,
        label: String,
    ) {
        if (reply.isEmpty()) return
        // Clock equivalences: a 22:00 closing time may be spoken as "ten" (10 pm).
        val clockEquivalents = allowedNumbers.filter { it in 13.0..23.0 }.map { it - 12.0 }
        // Unit equivalences km <-> m: a 0.4 km distance may be spoken as "four hundred
        // meters", and a meters figure may be spoken back in km. Integer values are not
        // multiplied up, so a travel time of 6 cannot legitimize an invented 6000.
        val unitEquivalents = allowedNumbers.flatMap { value ->
            listOfNotNull(
                if (value % 1.0 != 0.0 && value in 0.01..99.0) value * 1000.0 else null,
                if (value >= 1000.0) value / 1000.0 else null,
            )
        }
        val allowed = allowedNumbers + clockEquivalents + unitEquivalents + 0.0
        digitToken.findAll(reply).forEach { match ->
            val value = match.value.replace(',', '.').toDoubleOrNull()
            if (value != null && allowed.none { kotlin.math.abs(it - value) < 0.001 }) {
                check.fail("$label: reply invents number ${match.value} (allowed=$allowed): $reply")
            }
        }
        numberWordValues(reply).forEach { (phrase, value) ->
            if (allowed.none { kotlin.math.abs(it - value) < 0.001 }) {
                check.fail("$label: reply invents number word '$phrase' ($value, allowed=$allowed): $reply")
            }
        }
    }

    /**
     * Numbers explained by this turn's SUCCESSFUL tool results, the live context and the
     * driver's text. Digits from the model's own arguments are deliberately NOT whitelisted
     * (an invented argument number repeated in the reply stays invented, reviewer N1), and
     * neither are digits from failed/rejected outcomes. [extra] carries session-specific
     * context numbers (route ETA/distance, S11) beyond the standing [CONTEXT_NUMBERS].
     */
    fun allowedNumbers(run: EvalTurnRun, driverText: String, extra: Set<Double> = emptySet()): Set<Double> {
        val numbers = HashSet<Double>()
        numbers += CONTEXT_NUMBERS
        numbers += extra
        digitToken.findAll(driverText).forEach { match ->
            match.value.replace(',', '.').toDoubleOrNull()?.let { numbers += it }
        }
        run.outcomes.filter { it.ok }.forEach { outcome ->
            digitToken.findAll(outcome.resultJson).forEach { match ->
                match.value.replace(',', '.').toDoubleOrNull()?.let { numbers += it }
            }
        }
        return numbers
    }

    private val WHITESPACE = Regex("\\s+")
}

/** Parses the `matches` array of a `multiple` tool result into (ref, name) pairs, in result order. */
fun multipleMatches(resultJson: String): List<Pair<String, String>> {
    val matches = runCatching { JSONObject(resultJson).optJSONArray("matches") }.getOrNull() ?: return emptyList()
    return (0 until matches.length()).mapNotNull { index ->
        val item = matches.optJSONObject(index) ?: return@mapNotNull null
        val ref = item.optString("ref").takeIf { it.isNotBlank() } ?: return@mapNotNull null
        ref to item.optString("name")
    }
}

/** Finds the first `ref` value in a tool result JSON (the `found` entity object). */
fun firstRefInResult(resultJson: String): String? {
    val root = runCatching { JSONObject(resultJson) }.getOrNull() ?: return null
    return findStringField(root, "ref")
}

/** Finds the name belonging to the first `ref` in a tool result JSON, for reply-name checks. */
fun firstNameInResult(resultJson: String): String? {
    val root = runCatching { JSONObject(resultJson) }.getOrNull() ?: return null
    val holder = findRefHolder(root) ?: return null
    return holder.optString("name").takeIf { it.isNotBlank() }
}

private fun findStringField(node: Any?, field: String): String? = when (node) {
    is JSONObject -> {
        val direct = node.optString(field).takeIf { it.isNotBlank() }
        direct ?: node.keys().asSequence().firstNotNullOfOrNull { findStringField(node.opt(it), field) }
    }
    is JSONArray -> (0 until node.length()).firstNotNullOfOrNull { findStringField(node.opt(it), field) }
    else -> null
}

private fun findRefHolder(node: Any?): JSONObject? = when (node) {
    is JSONObject -> {
        if (node.optString("ref").isNotBlank()) {
            node
        } else {
            node.keys().asSequence().firstNotNullOfOrNull { findRefHolder(node.opt(it)) }
        }
    }
    is JSONArray -> (0 until node.length()).firstNotNullOfOrNull { findRefHolder(node.opt(it)) }
    else -> null
}

/** Rethrows cancellation so case-level exception handling never swallows a cancelled run. */
internal fun rethrowCancellation(error: Throwable) {
    if (error is CancellationException) throw error
}
