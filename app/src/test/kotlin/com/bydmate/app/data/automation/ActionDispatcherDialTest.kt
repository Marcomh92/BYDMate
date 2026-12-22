package com.bydmate.app.data.automation

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import com.bydmate.app.data.local.entity.ActionDef
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Pins the automation `call` action dial target (BUG-038 item 7): the phone goes through
 * `dialString` before `telUri`, so spaces and separators are dropped instead of `%20`-encoded,
 * while a service code keeps its `#` encoded and a number `dialString` cannot dial falls back
 * to the raw phone exactly as before.
 */
// Robolectric for a real Intent: the android.jar stub hands back null from addFlags.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ActionDispatcherDialTest {

    private val context = mockk<Context>(relaxed = true) {
        every { getSystemService(Context.NOTIFICATION_SERVICE) } returns
            mockk<NotificationManager>(relaxed = true)
    }
    private val dispatcher = testDispatcher(context = context)

    private fun callAction(phone: String, autoDial: Boolean = false): ActionDef {
        val autoDialJson = if (autoDial) ""","autoDial":true""" else ""
        return ActionDef(
            command = "call",
            displayName = "c",
            kind = "call",
            payload = """{"phone":"$phone"$autoDialJson}""",
        )
    }

    @Test fun `dial action with a spaced number dials the cleaned tel URI without encoded spaces`() =
        runTest {
            val captured = slot<Intent>()
            every { context.startActivity(capture(captured)) } returns Unit

            val result = dispatcher.dispatch(callAction("+375 29 123-45-67"), null)

            assertTrue(result.success)
            val intent = captured.captured
            assertEquals(Intent.ACTION_DIAL, intent.action)
            assertEquals("tel:+375291234567", intent.data.toString())
            assertFalse(intent.data.toString(), intent.data.toString().contains("%20"))
            assertNull(intent.data?.fragment)
            assertTrue(
                "NEW_TASK flag set: ${intent.flags}",
                intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0,
            )
            assertNull(intent.component)
            assertNull(intent.`package`)
        }

    @Test fun `dial action with a service code keeps the hash encoded in the tel URI`() = runTest {
        val captured = slot<Intent>()
        every { context.startActivity(capture(captured)) } returns Unit

        val result = dispatcher.dispatch(callAction("*123#"), null)

        assertTrue(result.success)
        val intent = captured.captured
        assertEquals(Intent.ACTION_DIAL, intent.action)
        assertEquals("tel:*123%23", intent.data.toString())
        assertEquals("*123%23", intent.data?.encodedSchemeSpecificPart)
        assertNull(intent.data?.fragment)
    }

    @Test fun `dial action with no dialable digit falls back to the raw phone in the tel URI`() =
        runTest {
            val captured = slot<Intent>()
            every { context.startActivity(capture(captured)) } returns Unit

            // "abc def" holds no digit, so dialString returns null and the raw phone
            // goes to telUri unchanged (its space is encoded, as before the fix).
            val result = dispatcher.dispatch(callAction("abc def"), null)

            assertTrue(result.success)
            val intent = captured.captured
            assertEquals(Intent.ACTION_DIAL, intent.action)
            assertEquals("tel:abc%20def", intent.data.toString())
        }

    @Test fun `dial action with autoDial still presses the bluetooth dial key after dialing`() =
        runTest {
            val captured = slot<Intent>()
            val broadcast = slot<Intent>()
            every { context.startActivity(capture(captured)) } returns Unit
            every { context.sendBroadcast(capture(broadcast)) } returns Unit

            val result = dispatcher.dispatch(callAction("+375 29 123-45-67", autoDial = true), null)

            assertTrue(result.success)
            assertEquals("tel:+375291234567", captured.captured.data.toString())
            val press = broadcast.captured
            assertEquals("com.byd.btcall.action.DIAL_HANGUP", press.action)
            assertEquals("com.byd.bluetoothcall", press.`package`)
            assertEquals(313, press.getIntExtra("keycode", -1))
        }
}
