package com.bydmate.app.voice.online

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okhttp3.Call
import java.io.IOException

/**
 * Runs a blocking OkHttp call so that coroutine cancellation (barge-in, stop, supersession)
 * cancels the HTTP call and unblocks the read.
 *
 * A blocked socket read never observes coroutine cancellation by itself, so a sibling watcher
 * cancels [call] when this coroutine is cancelled. The watcher starts UNDISPATCHED on the
 * caller's thread: its `try` is entered before [block] starts blocking, and its cancellation
 * `finally` resumes on [Dispatchers.IO] so it can run even when the caller's dispatcher is
 * blocked inside [block] (e.g. a single-threaded test dispatcher).
 *
 * An [IOException] caused by our own cancel is rethrown as the real `CancellationException`
 * after `ensureActive()`, so callers never mistake a barge-in for a provider failure.
 */
internal suspend fun <T> callWithCancelWatcher(call: Call, block: suspend () -> T): T = coroutineScope {
    val watcher = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            call.cancel()
        }
    }
    try {
        block()
    } catch (e: IOException) {
        currentCoroutineContext().ensureActive()
        throw e
    } finally {
        watcher.cancel()
    }
}
