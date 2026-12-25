package com.bydmate.app.assistant.cards

import com.bydmate.app.assistant.capabilities.capabilityScope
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

/** Result statuses of `close_card` (Appendix A). */
enum class CloseCardStatus {
    /** The visible card is closed and this turn's default card is suppressed. */
    CLOSED,
}

/**
 * `close_card`: closes the visible card and skips the automatic default card for this turn
 * (Sections 4.7 and 4.11; Appendix A).
 *
 * The card on screen closes while the tool runs, through the turn's
 * [com.bydmate.app.assistant.core.VisibleCardCloser], so a following action finds it gone. The
 * request is recorded on the conversation's [CardStager] ([CardStager.closeVisibleCard]), which
 * passes the suppression to [DefaultCardPolicy] and keeps a close for the turn's reply when one is
 * still due (a confirmation card, or a card staged earlier in this turn). Success is
 * `{"ok":true,"status":"closed"}`.
 *
 * The card stager is read from the [ToolContext] attachment [CardAttachments.CARDS]. The tool is
 * unavailable while cards are off ([availability]).
 */
class CloseCardTool(
    private val availability: CardAvailability = CardAvailability.AlwaysOn,
) : Tool {
    override val name: String = "close_card"

    override val description: String =
        "Keep the screen clear: closes the visible card and skips the automatic card for this turn."

    override val schema: ToolSchema = ToolSchema { }

    override val policy: ToolPolicy = ToolPolicy(
        risk = ToolRisk.UI,
        concurrency = ToolConcurrency.EXCLUSIVE,
        automation = ToolAutomation.DENIED,
        finalWhenOk = true,
    )

    override suspend fun available(ctx: AvailabilityContext): Boolean = availability.isEnabled()

    override suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        val stager = ctx.cardStager() ?: return ToolResult.internalError()
        val appliedNow = ctx.capabilityScope()?.screenCards?.closeForRequest() == true
        stager.closeVisibleCard(appliedNow)
        return ToolResult.ok(CloseCardStatus.CLOSED)
    }
}
