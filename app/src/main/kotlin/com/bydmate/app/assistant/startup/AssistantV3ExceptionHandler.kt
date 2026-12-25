package com.bydmate.app.assistant.startup

import android.content.Context
import android.util.Log
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.util.CrashLog
import kotlinx.coroutines.CoroutineExceptionHandler

private const val TAG = "AssistantV3Scope"

/**
 * The exception handler of an assistant v3 coroutine scope: a failing collector is recorded in
 * [CrashLog] and the trace instead of killing the process (and with it trip recording).
 *
 * Only the exception class and stack are recorded, never its message, which may quote phone
 * content. [scopeName] identifies the scope in the records.
 */
fun assistantV3ExceptionHandler(context: Context, scopeName: String): CoroutineExceptionHandler =
    CoroutineExceptionHandler { _, error ->
        val errorName = error.javaClass.simpleName
        val contentFree = RuntimeException("$scopeName: ${error.javaClass.name}")
        contentFree.stackTrace = error.stackTrace
        Log.w(TAG, "$scopeName coroutine failed: $errorName")
        runCatching { CrashLog.record(context, contentFree) }
            .onFailure { Log.w(TAG, "$scopeName crash-log write failed: ${it.javaClass.simpleName}") }
        Trace.event(TraceArea.APP, "v3-coroutine-failed", "scope" to scopeName, "error" to errorName)
    }
