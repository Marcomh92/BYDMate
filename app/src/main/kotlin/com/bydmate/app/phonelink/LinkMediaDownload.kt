package com.bydmate.app.phonelink

import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.phonelink.protocol.Limits
import com.bydmate.app.phonelink.protocol.MediaKind
import com.bydmate.app.phonelink.protocol.MessagesCodecs
import com.bydmate.app.phonelink.protocol.MessagesMediaRequest
import com.bydmate.app.phonelink.protocol.MessagesMediaResponse
import com.bydmate.app.phonelink.protocol.Operation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex

/** Fetches media part by part over `messages.media` (LP.9) and checks that the parts fit together. */
internal class LinkMediaDownload(private val backend: LinkBackendRouter) {

    private val requestLock = Mutex()

    /** Unconfined, so a launched request starts at once and always releases [requestLock]. */
    private val requestScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    /** The complete media [mediaId], or why it can't be had. */
    suspend fun fetch(mediaId: String): PhoneMediaResult {
        val version = backend.capabilityVersion(ContractNames.CAP_MESSAGES)
        if (version != null && version < ContractNames.MESSAGES_MEDIA_VERSION) return PhoneMediaResult.Unsupported

        val first = when (val reply = requestPart(mediaId, 0)) {
            is LinkResult.Err -> return failureOf(reply.failure)
            is LinkResult.Ok -> reply.value
        }
        if (first.totalBytes > maxBytesOf(first.kind)) return PhoneMediaResult.TooLarge
        if (first.totalBytes < 1) return PhoneMediaResult.Unreadable

        val bytes = ByteArray(first.totalBytes.toInt())
        var received = 0
        var part = first
        while (true) {
            if (!continues(part, first, mediaId, received)) return PhoneMediaResult.Unreadable
            part.data.copyInto(bytes, received)
            received += part.data.size
            if (received == bytes.size) break
            part = when (val reply = requestPart(mediaId, received.toLong())) {
                is LinkResult.Err -> return failureOf(reply.failure)
                is LinkResult.Ok -> reply.value
            }
        }
        return PhoneMediaResult.Content(bytes, first.mime, first.kind.toPhone(), first.durationMs)
    }

    /** Whether [part] is the next piece, at [received], of the media that [first] started. */
    private fun continues(
        part: MessagesMediaResponse,
        first: MessagesMediaResponse,
        mediaId: String,
        received: Int,
    ): Boolean {
        val sameMedia = part.mediaId == mediaId && part.totalBytes == first.totalBytes &&
            part.kind == first.kind && part.mime == first.mime
        val fits = part.data.size in 1..Limits.MEDIA_PART_MAX_BYTES && received + part.data.size <= first.totalBytes
        return sameMedia && part.offset == received.toLong() && fits
    }

    /**
     * One `messages.media` request. LP.9 allows one outstanding request, so the lock is held until
     * the phone answered, also when the caller is cancelled before that.
     */
    private suspend fun requestPart(mediaId: String, offset: Long): LinkResult<MessagesMediaResponse> {
        requestLock.lock()
        val reply = requestScope.async {
            try {
                backend.encodeExecute(
                    capability = ContractNames.CAP_MESSAGES,
                    op = Operation.MESSAGES_MEDIA,
                    write = false,
                    encode = { MessagesCodecs.encodeMediaRequest(MessagesMediaRequest(mediaId, offset)) },
                    decode = { MessagesCodecs.decodeMediaResponse(it) },
                )
            } finally {
                requestLock.unlock()
            }
        }
        return reply.await()
    }

    private fun maxBytesOf(kind: MediaKind): Int = when (kind) {
        MediaKind.IMAGE -> Limits.MEDIA_IMAGE_MAX_BYTES
        // The contract names no limit for other kinds; the largest one bounds the memory.
        MediaKind.AUDIO, MediaKind.OTHER -> Limits.MEDIA_AUDIO_MAX_BYTES
    }

    private fun failureOf(failure: LinkFailure): PhoneMediaResult = when {
        failure.status == LinkStatus.NOT_FOUND -> PhoneMediaResult.NotFound
        ContractNames.PERM_VOICE_NOTES in failure.missingPermissions -> PhoneMediaResult.VoiceNotesPermissionMissing
        failure.detailReason == ContractNames.REASON_MEDIA_PENDING -> PhoneMediaResult.Pending(failure.retryAfterMs)
        failure.detailReason == ContractNames.REASON_MEDIA_TOO_LARGE -> PhoneMediaResult.TooLarge
        failure.detailReason == ContractNames.REASON_MEDIA_UNREADABLE -> PhoneMediaResult.Unreadable
        else -> PhoneMediaResult.LinkProblem(failure)
    }
}
