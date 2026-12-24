package com.bydmate.app.assistant.cards

import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.tools.AvailabilityContext
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolAutomation
import com.bydmate.app.assistant.tools.ToolConcurrency
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolPolicy
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.assistant.tools.ToolRisk
import com.bydmate.app.assistant.tools.ToolSchema
import com.bydmate.app.assistant.tools.ValidatedArgs
import com.bydmate.app.assistant.tools.stringItem

/** Result statuses of `show_list` (Appendix A). */
enum class ShowListStatus {
    /** The list card is staged for the reply's anchor. */
    STAGED,
}

/**
 * `show_list{title, refs | options}`: stages a numbered list card holding the question the agent
 * asks aloud (Sections 4.7 and 4.11; Appendix A).
 *
 * Exactly one of `refs` (2-4 refs that must exist in the conversation's entity store; the app
 * writes each row: a place row `name` with `distance · open status`, a contact row `name` with its
 * number labels, an address row its formatted address, an event row `09:30 Dentist` with its place
 * and leave-by, a reminder row its text with the trigger line, a message thread row
 * `Anna · WhatsApp` with `2 new · 14:05`) or `options` (2-4 short texts) is accepted.
 * Structural problems fail with `invalid_args` and a precise hint: both or neither of `refs` and
 * `options`, an unknown ref, or the wrong number of items. A title over 28 characters and an
 * option over 28 characters are shortened with an ellipsis and reported in the result's `warnings`
 * (`"title shortened"`, `"option shortened"`). Success is `{"ok":true,"status":"staged",
 * "card":"k<n>","warnings":[...]}` (`warnings` only when text was shortened).
 *
 * The entity store and the card stager are read from the turn's [ToolContext] attachments through
 * [entityStore] and [cardStager]; a turn without them fails with `internal_error`. The tool is
 * unavailable while cards are off ([availability]).
 */
class ShowListTool(
    private val factory: EntityCardFactory = EntityCardFactory(),
    private val availability: CardAvailability = CardAvailability.AlwaysOn,
) : Tool {
    override val name: String = "show_list"

    override val description: String =
        "Show 2-4 numbered options with the question you ask aloud, in the same response as this call. refs: " +
            "matches from a result, or event (e), reminder (r) or message thread (t) refs (the app writes each " +
            "row). options: short texts for other choices, not phone numbers for a call (the call confirmation " +
            "card already shows the numbers; ask aloud, don't use show_list for numbers). The driver answers " +
            "by name or number, or taps."

    override val schema: ToolSchema = ToolSchema {
        string("title", description = "Short question, e.g. \"Which Albert Heijn?\"", maxLength = 28, truncate = true)
        array("refs", stringItem(), minItems = 2, maxItems = 4)
        array("options", stringItem(maxLength = 28, truncate = true), minItems = 2, maxItems = 4)
        required("title")
        exactlyOneOf("refs", "options")
    }

    override val policy: ToolPolicy = ToolPolicy(
        risk = ToolRisk.UI,
        concurrency = ToolConcurrency.EXCLUSIVE,
        automation = ToolAutomation.DENIED,
        finalWhenOk = true,
    )

    override suspend fun available(ctx: AvailabilityContext): Boolean = availability.isEnabled()

    override suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        val stager = ctx.cardStager() ?: return ToolResult.internalError()
        val store = ctx.entityStore() ?: return ToolResult.internalError()
        stager.recordCardToolCall()
        val rawTitle = args.string("title") ?: return ToolResult.invalidArgs(MISSING_TITLE_HINT)
        val refs = args.strings("refs")
        val options = args.strings("options")
        if ((refs == null) == (options == null)) return ToolResult.invalidArgs(EXACTLY_ONE_HINT)
        val warnings = linkedSetOf<String>()
        val title = restoreTruncated(rawTitle, args.wasTruncated("title"), warnings, CardValidator.WARNING_TITLE)
        val outcome = if (refs != null) {
            refRows(refs, store)
        } else {
            optionRows(options.orEmpty(), args.wasTruncated("options"), warnings)
        }
        val rows = when (outcome) {
            is RowOutcome.Invalid -> return ToolResult.invalidArgs(outcome.hint)
            is RowOutcome.Built -> outcome.rows
        }
        val card = ListCard(id = stager.nextCardId(), title = title, rows = rows)
        return stageCard(card, stager, ShowListStatus.STAGED, warnings.toList())
    }

    private fun refRows(refs: List<String>, store: EntityStore): RowOutcome {
        if (refs.size !in CardValidator.MIN_LIST_ROWS..CardValidator.MAX_LIST_ROWS) {
            return RowOutcome.Invalid("refs needs 2 to 4 refs; got ${refs.size}.")
        }
        val rows = ArrayList<ListCardRow>(refs.size)
        refs.forEachIndexed { index, rawRef ->
            val entity = resolveRef(rawRef, store)
                ?: return RowOutcome.Invalid(unknownRefHint(rawRef))
            rows.add(factory.listRow(index + 1, entity))
        }
        return RowOutcome.Built(rows)
    }

    private fun optionRows(
        rawOptions: List<String>,
        truncated: Boolean,
        warnings: MutableCollection<String>,
    ): RowOutcome {
        if (rawOptions.size !in CardValidator.MIN_LIST_ROWS..CardValidator.MAX_LIST_ROWS) {
            return RowOutcome.Invalid("options needs 2 to 4 short texts; got ${rawOptions.size}.")
        }
        val rows = ArrayList<ListCardRow>(rawOptions.size)
        rawOptions.forEachIndexed { index, rawOption ->
            // The argument validator cuts over-length strings to the schema maxLength without an
            // ellipsis and reports only the array, so an option still at the limit was the cut one.
            val wasCut = truncated && rawOption.length == CardValidator.MAX_LIST_OPTION_CHARS
            val text = restoreTruncated(rawOption, wasCut, warnings, CardValidator.WARNING_OPTION).trim()
            if (text.isEmpty()) return RowOutcome.Invalid("Option ${index + 1} must not be blank.")
            rows.add(ListCardRow.Option(index + 1, text))
        }
        return RowOutcome.Built(rows)
    }
}

private sealed interface RowOutcome {
    data class Built(val rows: List<ListCardRow>) : RowOutcome

    data class Invalid(val hint: String) : RowOutcome
}

private const val MISSING_TITLE_HINT = "Missing required parameter \"title\"."
private const val EXACTLY_ONE_HINT = "Provide exactly one of \"refs\" or \"options\"."
private const val MAX_ECHOED_REF_CHARS = 32

private fun resolveRef(raw: String, store: EntityStore): Entity? {
    val ref = EntityRef.parseOrNull(raw.trim()) ?: return null
    if (ref.isRoute) return null
    return store.get(ref)
}

private fun unknownRefHint(raw: String): String =
    "Ref \"${raw.take(MAX_ECHOED_REF_CHARS)}\" in refs is unknown; use refs from an earlier result."
