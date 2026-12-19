package com.bydmate.app.assistant.services

import android.content.Context
import android.media.MediaMetadata
import android.media.session.PlaybackState
import android.util.Log
import com.bydmate.app.assistant.ports.MediaOutcome
import com.bydmate.app.assistant.ports.MediaPort
import com.bydmate.app.assistant.ports.MediaRequest
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.DispatchResult
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.media.MediaSessionListenerService
import com.bydmate.app.voice.VoiceGate
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/**
 * [MediaPort] over the head unit's media transport, volume and the Yandex Music / YouTube apps
 * (Section 4.7; INV-313/314 unchanged).
 *
 * Transport keys, volume and music/youtube requests go through [ActionDispatcher] exactly like the
 * v1 `media_control`, `media_volume`, `play_music` and `youtube` tools did, so the dispatcher's
 * safety gates apply. `now_playing` reads the active media session of the phone's media controls.
 * Every dispatcher failure collapses to [PortFailure.FAILED] except `not_supported`
 * ([PortFailure.UNSUPPORTED]); raw dispatcher reasons are localized UI text and never leave here.
 */
@Singleton
class MediaService @Inject constructor(
    private val actionDispatcher: ActionDispatcher,
    private val gate: VoiceGate,
    @ApplicationContext private val context: Context,
) : MediaPort {

    override suspend fun perform(request: MediaRequest): MediaOutcome =
        when (val action = request.action.trim().lowercase()) {
            ACTION_PLAY, ACTION_PAUSE, ACTION_NEXT, ACTION_PREVIOUS -> mediaKey(action)
            ACTION_VOLUME -> volume(request.level)
            ACTION_NOW_PLAYING -> nowPlaying()
            ACTION_PLAY_MUSIC -> playMusic(request.query)
            ACTION_YOUTUBE -> youtube(request.query)
            else -> MediaOutcome.Failure(PortFailure.UNSUPPORTED)
        }

    private suspend fun mediaKey(key: String): MediaOutcome {
        val result = actionDispatcher.dispatch(
            ActionDef(command = "media_key", displayName = "media_key", kind = "media_key", payload = key),
            data = gate.vehicleSnapshot(),
        )
        return outcomeOf(result)
    }

    /**
     * Maps the model-facing `level` to a `media_volume` payload: `up` and `down` step by one notch
     * like the offline voice commands, and `mute`, `unmute`, a level `0..100` or a signed step
     * `+N`/`-N` are forwarded unchanged for the dispatcher to parse and clamp.
     */
    private suspend fun volume(rawLevel: String?): MediaOutcome {
        val operation = when (val level = rawLevel?.trim()?.lowercase().orEmpty()) {
            "" -> return MediaOutcome.Failure(PortFailure.FAILED)
            "up" -> VOLUME_STEP_UP
            "down" -> VOLUME_STEP_DOWN
            else -> level
        }
        val result = actionDispatcher.dispatch(
            ActionDef(command = "media_volume", displayName = "media_volume", kind = "media_volume", payload = operation),
            data = gate.vehicleSnapshot(),
        )
        return outcomeOf(result)
    }

    /** Reads the active media session: a playing session first, then a paused or buffering one. */
    @Suppress("TooGenericExceptionCaught") // a failing media controller must become a typed outcome, not crash the call
    private fun nowPlaying(): MediaOutcome {
        val info = try {
            activeTrack()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "now_playing failed: ${error.javaClass.simpleName}")
            null
        }
        return MediaOutcome.Done(info?.let(::describe) ?: NOTHING_PLAYING)
    }

    private fun activeTrack(): NowPlaying? {
        val controllers = MediaSessionListenerService.activeControllers(context)
        val target = controllers.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: controllers.firstOrNull {
                val state = it.playbackState?.state
                state == PlaybackState.STATE_PAUSED || state == PlaybackState.STATE_BUFFERING
            }
            ?: return null
        val metadata = target.metadata
        return NowPlaying(
            playing = target.playbackState?.state == PlaybackState.STATE_PLAYING,
            title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)?.trim()?.takeIf { it.isNotEmpty() },
            artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)?.trim()?.takeIf { it.isNotEmpty() },
            packageName = target.packageName?.takeIf { it.isNotBlank() },
        )
    }

    private fun describe(info: NowPlaying): String {
        val state = if (info.playing) "playing" else "paused"
        val track = listOfNotNull(info.title, info.artist).joinToString(" - ").ifEmpty { "unknown track" }
        return "$state: $track" + (info.packageName?.let { " ($it)" } ?: "")
    }

    /** Yandex Music: no query starts the personal mix; a query plays it. */
    private suspend fun playMusic(rawQuery: String?): MediaOutcome {
        val query = rawQuery?.trim().orEmpty()
        val payload = if (query.isEmpty()) {
            JSONObject().put("mode", "mybeat")
        } else {
            JSONObject().put("mode", "play").put("query", query)
        }
        val result = actionDispatcher.dispatch(
            ActionDef(command = "", displayName = "Yandex Music", kind = "yandex_music", payload = payload.toString()),
            data = null,
        )
        return when {
            result.success -> MediaOutcome.Done("playing: ${query.ifEmpty { "my wave" }}")
            else -> outcomeOf(result)
        }
    }

    private suspend fun youtube(rawQuery: String?): MediaOutcome {
        val query = rawQuery?.trim().orEmpty()
        if (query.isEmpty()) return MediaOutcome.Failure(PortFailure.FAILED)
        val payload = JSONObject().put("mode", "play").put("query", query)
        val result = actionDispatcher.dispatch(
            ActionDef(command = "", displayName = "YouTube", kind = "youtube", payload = payload.toString()),
            data = null,
        )
        return when {
            result.success -> MediaOutcome.Done("playing: $query")
            else -> outcomeOf(result)
        }
    }

    private fun outcomeOf(result: DispatchResult): MediaOutcome =
        if (result.success) MediaOutcome.Done() else MediaOutcome.Failure(failureOf(result.errorCode))

    private fun failureOf(errorCode: String?): PortFailure =
        if (errorCode == ERROR_NOT_SUPPORTED) PortFailure.UNSUPPORTED else PortFailure.FAILED

    private data class NowPlaying(
        val playing: Boolean,
        val title: String?,
        val artist: String?,
        val packageName: String?,
    )

    private companion object {
        const val TAG = "MediaService"
        const val ACTION_PLAY = "play"
        const val ACTION_PAUSE = "pause"
        const val ACTION_NEXT = "next"
        const val ACTION_PREVIOUS = "previous"
        const val ACTION_VOLUME = "volume"
        const val ACTION_NOW_PLAYING = "now_playing"
        const val ACTION_PLAY_MUSIC = "play_music"
        const val ACTION_YOUTUBE = "youtube"
        const val VOLUME_STEP_UP = "+1"
        const val VOLUME_STEP_DOWN = "-1"
        const val NOTHING_PLAYING = "nothing playing"
        const val ERROR_NOT_SUPPORTED = "not_supported"
    }
}
