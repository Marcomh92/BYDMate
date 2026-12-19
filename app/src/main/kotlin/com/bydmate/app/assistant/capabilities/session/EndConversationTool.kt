package com.bydmate.app.assistant.capabilities.session

import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolAutomation
import com.bydmate.app.assistant.tools.ToolConcurrency
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolPolicy
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.assistant.tools.ToolRisk
import com.bydmate.app.assistant.tools.ToolSchema
import com.bydmate.app.assistant.tools.ValidatedArgs
import javax.inject.Inject

/** Wire statuses of `end_conversation` (Appendix A). */
enum class EndConversationStatus {
    /** The turn runner marks the output as ending the voice session after the reply. */
    CLOSED,
}

/**
 * `end_conversation`: close the voice session after the reply, when the driver says goodbye or
 * needs nothing more (Section 4.7, Appendix A).
 *
 * The tool performs no service call: its successful result has `endsTurn = true`, and TurnRunner
 * recognizes the `end_conversation` call as the session-closing signal
 * (`TurnOutput.endConversation`). The Stage closes the session once the reply's speech drains.
 */
class EndConversationTool @Inject constructor() : Tool {
    override val name: String = "end_conversation"

    override val description: String =
        "Close the voice session after your reply, when the driver says goodbye or needs nothing more."

    override val schema: ToolSchema = ToolSchema { }

    override val policy: ToolPolicy = ToolPolicy(
        risk = ToolRisk.ACT,
        concurrency = ToolConcurrency.EXCLUSIVE,
        automation = ToolAutomation.ALLOWED,
        finalWhenOk = true,
    )

    override suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult =
        ToolResult.ok(EndConversationStatus.CLOSED, endsTurn = true)
}
