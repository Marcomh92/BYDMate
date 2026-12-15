package com.bydmate.app.testutil

/**
 * Shared polling helpers for tests whose production collaborator cannot inject a test scope
 * (real `Dispatchers.Default` collectors, real-thread transports). Matches the pre-existing
 * `VoiceControllerSessionTest` polling style; timeouts stay generous so slow CI runners do
 * not flake.
 */
fun awaitTrue(timeoutMs: Long = 10_000L, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (condition()) return
        Thread.sleep(20)
    }
    if (!condition()) throw AssertionError("condition not met within ${timeoutMs}ms")
}

fun awaitVerify(timeoutMs: Long = 10_000L, block: () -> Unit) {
    val deadline = System.currentTimeMillis() + timeoutMs
    var lastError: Throwable? = null
    while (System.currentTimeMillis() < deadline) {
        try {
            block()
            return
        } catch (t: Throwable) {
            lastError = t
            Thread.sleep(20)
        }
    }
    block()
    lastError?.let { throw it }
}
