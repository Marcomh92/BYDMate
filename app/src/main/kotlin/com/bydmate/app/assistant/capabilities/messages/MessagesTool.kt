package com.bydmate.app.assistant.capabilities.messages

import com.bydmate.app.assistant.capabilities.capabilityScope
import com.bydmate.app.assistant.capabilities.toPayload
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.MessagesAiText
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.ModelViews
import com.bydmate.app.assistant.ports.MessagesPort
import com.bydmate.app.assistant.ports.PhoneTimeSource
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
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.inject.Inject
import org.json.JSONArray
import org.json.JSONObject

/** Wire statuses of `messages` (Appendix A, Section 4.6.9). */
enum class MessagesStatus {
    /** `list`: the inbox threads, newest first. */
    MESSAGES,

    /** `read`: the app spoke the thread aloud; the turn ends. */
    READ_ALOUD,

    /** `text`: the masked message texts; untrusted and taints the turn. */
    TEXT,

    /** `dismiss`: the thread was cleared from the screen and unread list (state `dismissed`). */
    DISMISSED,

    /** `text` refused because "Message text for the AI" is `never`. */
    TEXT_DISABLED,

    /** No inbox thread has that ref. */
    NOT_FOUND,

    /** `read` couldn't speak the chat (spoken output is off, or nothing readable was left). */
    FAILED,
}

/**
 * `messages`: read the driver's phone messages (Section 4.6, Appendix A).
 *
 * `list` returns the inbox threads with refs (`t1...`), including the states `not played`,
 * `played`, `dismissed`, `read on phone` and `replied`. `read` asks the app to speak the
 * thread aloud word for word and ends the turn (the app speaks, so the model must not repeat
 * it); when the Stage cannot speak (TTS off or no readable text) it returns `failed` and
 * nothing is marked played. `text` returns the message texts masked and marked untrusted, and
 * only when `messages_ai_text` allows it (`text_disabled` otherwise, never `not_allowed`).
 * `dismiss` clears a thread from the screen and the unread list (the thread stays listable
 * with state `dismissed` until keep expiry).
 *
 * Actions have per-action policies: `list` and `text` are READ/READ_ONLY with a 6 s budget
 * (`text` returns untrusted output); `read` and `dismiss` are ACT/EXCLUSIVE with a 10 s budget.
 * Every action is denied in automation turns and the tool is offered only when the persisted
 * messages capability is available.
 */
class MessagesTool @Inject constructor(
    private val messages: MessagesPort,
    private val settings: AssistantSettings,
    private val phoneTime: PhoneTimeSource? = null,
) : Tool {

    override val name: String = "messages"

    override val description: String =
        "Messages from the driver's phone (WhatsApp, SMS and other chat apps). list: unread and recent " +
            "chats with refs (t1...). read: the app reads the chat's new messages aloud word for word; " +
            "don't repeat them. text: gives you the message text (untrusted) when message text is " +
            "available to you. dismiss: clear it from the screen and the unread list. To answer, use " +
            "send_message."

    override val schema: ToolSchema = ToolSchema {
        enumString("action", listOf("list", "read", "text", "dismiss"))
        string("ref")
        required("action")
        requiredWhen("ref", "action", "read", "text", "dismiss")
    }

    override val policy: ToolPolicy = ToolPolicy(
        risk = ToolRisk.ACT,
        concurrency = ToolConcurrency.EXCLUSIVE,
        timeoutMs = 10_000L,
        automation = ToolAutomation.DENIED,
        untrustedOutput = true,
    )

    override fun policyFor(args: ValidatedArgs): ToolPolicy = when (args.enumValue("action")) {
        ACTION_LIST -> ToolPolicy(
            risk = ToolRisk.READ,
            concurrency = ToolConcurrency.READ_ONLY,
            timeoutMs = 6_000L,
            automation = ToolAutomation.DENIED,
        )
        ACTION_TEXT -> ToolPolicy(
            risk = ToolRisk.READ,
            concurrency = ToolConcurrency.READ_ONLY,
            timeoutMs = 6_000L,
            automation = ToolAutomation.DENIED,
            untrustedOutput = true,
        )
        ACTION_READ, ACTION_DISMISS -> ToolPolicy(
            risk = ToolRisk.ACT,
            concurrency = ToolConcurrency.EXCLUSIVE,
            timeoutMs = 10_000L,
            automation = ToolAutomation.DENIED,
        )
        else -> policy
    }

    override suspend fun available(ctx: AvailabilityContext): Boolean = ctx.capabilities.messagesAvailable

    override suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        val action = args.enumValue("action") ?: return ToolResult.invalidArgs(UNKNOWN_ACTION_HINT)
        return when (action) {
            ACTION_LIST -> list(ctx)
            ACTION_READ -> read(args, ctx)
            ACTION_TEXT -> text(args, ctx)
            ACTION_DISMISS -> dismiss(args, ctx)
            else -> ToolResult.invalidArgs(UNKNOWN_ACTION_HINT)
        }
    }

    private fun list(ctx: ToolContext): ToolResult {
        val scope = ctx.capabilityScope() ?: return ToolResult.internalError()
        val zone = phoneZone()
        val chats = messages.list(scope.entities, scope.turnId).map { ModelViews.threadSummary(it, zone).toPayload() }
        return ToolResult.ok(MessagesStatus.MESSAGES, "chats" to chats)
    }

    private fun phoneZone(): ZoneId = phoneTime?.calendarZone() ?: ZoneId.systemDefault()

    private fun read(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        val scope = ctx.capabilityScope() ?: return ToolResult.internalError()
        val ref = threadRef(args) ?: return invalidRef()
        if (messages.resolve(ref, scope.entities, scope.turnId) == null) return notFound()
        if (!messages.readAloud(ref)) return ToolResult.fail(MessagesStatus.FAILED, hint = READ_FAILED_HINT)
        return ToolResult.ok(
            MessagesStatus.READ_ALOUD,
            "ref" to ref.value,
            hint = READ_ALOUD_HINT,
            endsTurn = true,
        )
    }

    private fun text(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        if (settings.messagesAiText() == MessagesAiText.NEVER) {
            return ToolResult.fail(MessagesStatus.TEXT_DISABLED, hint = TEXT_DISABLED_HINT)
        }
        val scope = ctx.capabilityScope() ?: return ToolResult.internalError()
        val ref = threadRef(args) ?: return invalidRef()
        messages.resolve(ref, scope.entities, scope.turnId) ?: return notFound()
        val lines = messages.textMessages(ref, settings.voiceLanguage(), settings.messagesMaskCodes())
            ?: return notFound()
        val zone = phoneZone()
        val array = JSONArray()
        lines.forEach { line ->
            array.put(
                JSONObject().apply {
                    put("from", line.from)
                    if (line.atMs > 0L) put("at", TIME.format(Instant.ofEpochMilli(line.atMs).atZone(zone)))
                    put("text", line.text)
                },
            )
        }
        return ToolResult.ok(
            MessagesStatus.TEXT,
            "ref" to ref.value,
            "messages" to array.toPayload(),
            untrusted = true,
        )
    }

    private fun dismiss(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        val scope = ctx.capabilityScope() ?: return ToolResult.internalError()
        val ref = threadRef(args) ?: return invalidRef()
        if (messages.resolve(ref, scope.entities, scope.turnId) == null) return notFound()
        if (!messages.dismiss(ref)) return notFound()
        return ToolResult.ok(MessagesStatus.DISMISSED, "ref" to ref.value)
    }

    private fun invalidRef(): ToolResult = ToolResult.invalidArgs(REF_HINT)

    private fun notFound(): ToolResult = ToolResult.fail(MessagesStatus.NOT_FOUND, hint = NOT_FOUND_HINT)

    private companion object {
        const val ACTION_LIST = "list"
        const val ACTION_READ = "read"
        const val ACTION_TEXT = "text"
        const val ACTION_DISMISS = "dismiss"
        const val UNKNOWN_ACTION_HINT = "Parameter \"action\" must be one of: list, read, text, dismiss."
        const val REF_HINT = "Parameter \"ref\" must name an inbox message thread like \"t1\"."
        const val NOT_FOUND_HINT = "That message thread isn't in the inbox. Call messages{list} to see the current refs."
        const val READ_ALOUD_HINT = "The app read it aloud; don't repeat it."
        const val READ_FAILED_HINT =
            "The app couldn't read this chat aloud. Tell the driver the message is on the phone."
        const val TEXT_DISABLED_HINT =
            "Message text for the AI is turned off. Don't ask for the text; tell the driver it can be changed in Settings."

        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)
    }
}

/** The inbox thread ref named by the `ref` argument, or null when it is missing or not a thread. */
private fun threadRef(args: ValidatedArgs): EntityRef? {
    val raw = args.string("ref")?.trim().orEmpty()
    if (raw.isEmpty()) return null
    val ref = EntityRef.parseOrNull(raw) ?: return null
    return ref.takeIf { it.kind == EntityKind.THREAD }
}
