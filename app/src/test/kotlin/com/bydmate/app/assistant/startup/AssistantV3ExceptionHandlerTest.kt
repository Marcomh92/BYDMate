package com.bydmate.app.assistant.startup

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.util.CrashLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * L4: a failing v3 collector is recorded without its message (which may quote phone content), does
 * not reach the process's uncaught handler and leaves the scope usable.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class AssistantV3ExceptionHandlerTest {

    @Test
    fun `L4 a failing coroutine is logged without content and the scope keeps working`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.Unconfined + assistantV3ExceptionHandler(context, "l4-scope"),
        )
        var ranAfter = false
        val uncaught = mutableListOf<Throwable>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error -> uncaught += error }
        try {
            scope.launch { throw IllegalStateException("Anna wrote: l4-secret") }
            scope.launch { ranAfter = true }
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
            scope.cancel()
        }

        assertTrue(uncaught.isEmpty())
        assertTrue("a sibling still runs", ranAfter)
        val log = CrashLog.read(context).joinToString("\n")
        assertTrue(log, log.contains("l4-scope") && log.contains("IllegalStateException"))
        assertFalse(log, log.contains("l4-secret"))
    }
}
