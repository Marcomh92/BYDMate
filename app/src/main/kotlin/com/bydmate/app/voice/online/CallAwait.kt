package com.bydmate.app.voice.online

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Runs [request] through [Call.enqueue] and reads the body while the cancellation handler is still
 * registered, so cancelling the coroutine aborts both the header wait and slow body reads.
 * Returns the response body; a non-2xx status is reported to [describeFailure] for the message.
 */
internal suspend fun OkHttpClient.awaitCall(
    request: Request,
    describeFailure: (Response) -> String,
): String = suspendCancellableCoroutine { cont ->
    val call = newCall(request)
    cont.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (cont.isActive) cont.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            val outcome = runCatching {
                response.use { resp ->
                    if (!resp.isSuccessful) throw IOException(describeFailure(resp))
                    resp.body?.string().orEmpty()
                }
            }
            if (!cont.isActive) return
            outcome.fold(
                onSuccess = { cont.resume(it) },
                onFailure = { cont.resumeWithException(it) },
            )
        }
    })
}
