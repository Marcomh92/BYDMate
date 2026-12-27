package com.bydmate.app.assistant.memory

import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.capabilities.capabilityScope
import com.bydmate.app.assistant.capabilities.toActionOrigin
import com.bydmate.app.assistant.ports.ComfortPreference
import com.bydmate.app.assistant.ports.MemoryPort
import com.bydmate.app.assistant.ports.MemoryTopic
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.RememberOutcome
import com.bydmate.app.assistant.safety.MemoryWriteDecision
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolAutomation
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolPolicy
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.assistant.tools.ToolRisk
import com.bydmate.app.assistant.tools.ToolSchema
import com.bydmate.app.assistant.tools.ValidatedArgs
import com.bydmate.app.voice.SpeakerSeat
import javax.inject.Inject

/** Wire statuses of `remember` (Section 4.7, Section 4.12, Appendix A). */
enum class RememberStatus {
    SAVED,
    UPDATED,
    DUPLICATE,
    BLOCKED_UNTRUSTED,
    MEMORY_FULL,
    NOT_FOUND,
    NOT_IN_AUTOMATION,
    NOT_THE_DRIVER,
    UNAVAILABLE,
    FAILED,
}

/**
 * `remember`: saves a new fact, updates an existing fact by `id`, or stores a comfort preference
 * with `applies_to` (Section 4.12, Appendix A).
 *
 * The tool is final when ok, so a successful save ends the turn without another model round.
 * Before any write it asks the `MemoryWriteGuard`: a turn that has received untrusted content,
 * or the turn after it, fails with `blocked_untrusted`, and automation turns are denied. The
 * fact's source is the driver's utterance from the turn's [com.bydmate.app.assistant.capabilities.CapabilityScope];
 * the model supplies no quote (AV-09).
 *
 * With `heard`, `text` is a name and `heard` what speech recognition wrote for it; the pair joins the
 * NAMES block so the model recognises the name next time.
 *
 * Comfort preferences are the driver's: offline commands apply them without asking who is meant. So
 * one told by the passenger is refused and can only be saved as an ordinary fact.
 */
class RememberTool @Inject constructor(
    private val memory: MemoryPort,
) : Tool {
    override val name: String = "remember"

    override val description: String =
        "Save or update a lasting fact the driver told you: a preference, a person or relation, a " +
            "routine. id updates an existing fact. applies_to marks the preferred cabin temperature " +
            "or seat heating, which voice commands then use. heard saves a misheard name: text is only " +
            "the right name as in the contacts. Places go to set_place."

    override val schema: ToolSchema = ToolSchema {
        string("text", "Short fact in the driver's language, e.g. \"Wife: Anna\"", maxLength = 160)
        enumString("topic", listOf("preference", "person", "routine", "vehicle", "other"))
        string("id")
        enumString("applies_to", listOf("climate", "seat"))
        string("heard", "What speech recognition wrote instead of the name in text", maxLength = 60)
        required("text")
    }

    override val policy: ToolPolicy = ToolPolicy(
        risk = ToolRisk.ACT,
        timeoutMs = 10_000L,
        automation = ToolAutomation.DENIED,
        finalWhenOk = true,
    )

    override suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        val scope = ctx.capabilityScope() ?: return ToolResult.internalError()
        when (scope.memoryGuard.check(ctx.origin.toActionOrigin())) {
            MemoryWriteDecision.BLOCKED_UNTRUSTED ->
                return ToolResult.fail(RememberStatus.BLOCKED_UNTRUSTED, hint = BLOCKED_UNTRUSTED_HINT)
            MemoryWriteDecision.DENIED_AUTOMATION ->
                return ToolResult.fail(RememberStatus.NOT_IN_AUTOMATION, hint = NOT_IN_AUTOMATION_HINT)
            MemoryWriteDecision.ALLOWED -> return write(args, scope)
        }
    }

    private suspend fun write(args: ValidatedArgs, scope: CapabilityScope): ToolResult {
        val text = args.string("text")?.trim().orEmpty()
        if (text.isEmpty()) return ToolResult.invalidArgs("Parameter \"text\" must not be blank.")
        val comfort = ComfortPreference.fromWire(args.enumValue("applies_to"))
        val id = args.string("id")?.trim()?.takeIf { it.isNotEmpty() }
        if (comfort != null && id != null) {
            return ToolResult.invalidArgs("Use either \"id\" or \"applies_to\", not both.")
        }
        if (comfort != null && scope.speaker == SpeakerSeat.PASSENGER) {
            return ToolResult.fail(RememberStatus.NOT_THE_DRIVER, hint = NOT_THE_DRIVER_HINT)
        }
        val heard = args.string("heard")?.trim()?.takeIf { it.isNotEmpty() }
        if (heard != null) return rememberHeard(text, heard, alone = comfort == null && id == null)
        val source = scope.driverSource.take(MAX_SOURCE_LENGTH).trim()
        val topicArg = args.enumValue("topic")
        val outcome = when {
            comfort != null -> memory.setComfort(comfort, text, source)
            id != null -> memory.updateFact(id, text, topicArg?.let { MemoryTopic.fromWire(it) }, source)
            else -> memory.rememberFact(text, MemoryTopic.fromWire(topicArg), source)
        }
        return result(outcome, comfort)
    }

    private suspend fun rememberHeard(name: String, heard: String, alone: Boolean): ToolResult =
        if (alone) {
            when (val outcome = memory.rememberHeardName(name, heard)) {
                is RememberOutcome.MemoryFull -> ToolResult.fail(RememberStatus.MEMORY_FULL, hint = NAMES_FULL_HINT)
                else -> result(outcome, comfort = null)
            }
        } else {
            ToolResult.invalidArgs("Use \"heard\" only with \"text\", the right name.")
        }

    private fun result(outcome: RememberOutcome, comfort: ComfortPreference?): ToolResult = when (outcome) {
        is RememberOutcome.Saved -> ToolResult.ok(
            RememberStatus.SAVED,
            "id" to outcome.id,
            "applies_to" to comfort?.wire,
        )
        is RememberOutcome.Updated -> ToolResult.ok(
            RememberStatus.UPDATED,
            "id" to outcome.id,
            "applies_to" to comfort?.wire,
        )
        RememberOutcome.Duplicate -> ToolResult.ok(RememberStatus.DUPLICATE, "applies_to" to comfort?.wire)
        is RememberOutcome.MemoryFull -> ToolResult.fail(
            RememberStatus.MEMORY_FULL,
            hint = memoryFullHint(outcome.oldestIds),
        )
        is RememberOutcome.Failure -> failure(outcome.reason)
    }

    private fun failure(reason: PortFailure): ToolResult = when (reason) {
        PortFailure.NOT_FOUND -> ToolResult.fail(RememberStatus.NOT_FOUND, hint = FACT_NOT_FOUND_HINT)
        PortFailure.UNAVAILABLE -> ToolResult.fail(RememberStatus.UNAVAILABLE)
        else -> ToolResult.fail(RememberStatus.FAILED)
    }

    private companion object {
        const val MAX_SOURCE_LENGTH = 160
        const val NAMES_FULL_HINT =
            "The list of names is full, so this one was not saved. Do not forget anything yourself; the driver " +
                "can delete a name in Settings."
        const val BLOCKED_UNTRUSTED_HINT =
            "Nothing was saved: memory can't be changed in this turn or the next after web results."
        const val NOT_IN_AUTOMATION_HINT = "Memory tools are not available in automation turns."
        const val NOT_THE_DRIVER_HINT =
            "applies_to is for the driver's own preference and the passenger is speaking. Save it without " +
                "applies_to, as a fact that says it is the passenger's."
        const val FACT_NOT_FOUND_HINT = "No fact has this id. Use an id from the memory block or save it as a new fact."
    }
}

/**
 * Model-facing hint for a `memory_full` refusal shared by the memory tools: names the oldest
 * fact ids to forget first (at most [MemoryStore.OLDEST_IDS_IN_HINT]), or asks for any old fact
 * to be forgotten when memory holds no facts.
 */
internal fun memoryFullHint(oldestIds: List<String>): String {
    val listed = oldestIds.take(MemoryStore.OLDEST_IDS_IN_HINT)
    if (listed.isEmpty()) return "Memory is full. Forget an old fact first."
    return "Memory is full. Forget one of the oldest facts first: ${listed.joinToString(", ")}."
}
