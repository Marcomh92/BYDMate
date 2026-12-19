package com.bydmate.app.assistant.capabilities.media

import com.bydmate.app.assistant.ports.MediaOutcome
import com.bydmate.app.assistant.ports.MediaPort
import com.bydmate.app.assistant.ports.MediaRequest
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolAutomation
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolPolicy
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.assistant.tools.ToolRisk
import com.bydmate.app.assistant.tools.ToolSchema
import com.bydmate.app.assistant.tools.ValidatedArgs
import javax.inject.Inject

/** Wire statuses of `media` (Section 4.7, Appendix A). */
enum class MediaStatus {
    DONE,
    UNSUPPORTED,
    FAILED,
}

/**
 * `media`: transport keys, volume, now playing and the Yandex Music / YouTube apps
 * (Section 4.7, Appendix A; INV-313/314 unchanged).
 *
 * Transport keys, volume and music requests go through [MediaPort] to the dispatcher's gated
 * paths; `now_playing` and the other actions share the same `done` status. A `detail` is present
 * only when the service has something to report (e.g. what is playing).
 */
class MediaTool @Inject constructor(
    private val media: MediaPort,
) : Tool {
    override val name: String = "media"

    override val description: String =
        "Media: play, pause, next, previous, volume (level 0-100, up or down), now_playing, " +
            "play_music (query: song, artist, album, playlist or station), youtube (query)."

    override val schema: ToolSchema = ToolSchema {
        enumString(
            "action",
            listOf("play", "pause", "next", "previous", "volume", "now_playing", "play_music", "youtube"),
        )
        string("query", maxLength = 100)
        string("level", maxLength = 8)
        required("action")
    }

    override val policy: ToolPolicy = ToolPolicy(
        risk = ToolRisk.ACT,
        automation = ToolAutomation.ALLOWED,
    )

    override suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        val action = args.enumValue("action")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ToolResult.invalidArgs("action is required.")
        val query = args.string("query")?.trim()?.takeIf { it.isNotEmpty() }
        val level = args.string("level")?.trim()?.takeIf { it.isNotEmpty() }
        if (action == ACTION_VOLUME && level == null) {
            return ToolResult.invalidArgs("level is required for action volume: a number 0-100, up or down.")
        }
        if (action == ACTION_YOUTUBE && query == null) {
            return ToolResult.invalidArgs("query is required for action youtube.")
        }
        val request = MediaRequest(action = action, query = query, level = level)
        return when (val outcome = media.perform(request)) {
            is MediaOutcome.Done -> ToolResult.ok(MediaStatus.DONE, "detail" to outcome.detail)
            is MediaOutcome.Failure -> failure(outcome.reason)
        }
    }

    private fun failure(reason: PortFailure): ToolResult = when (reason) {
        PortFailure.UNSUPPORTED -> ToolResult.fail(
            MediaStatus.UNSUPPORTED,
            hint = "Tell the driver this media function is not supported.",
        )
        PortFailure.UNAVAILABLE -> ToolResult.fail(
            MediaStatus.FAILED,
            hint = "The media app is not available on this car. Tell the driver.",
        )
        else -> ToolResult.fail(
            MediaStatus.FAILED,
            hint = "The media command did not run. Do not claim it worked; tell the driver.",
        )
    }

    private companion object {
        const val ACTION_VOLUME = "volume"
        const val ACTION_YOUTUBE = "youtube"
    }
}
