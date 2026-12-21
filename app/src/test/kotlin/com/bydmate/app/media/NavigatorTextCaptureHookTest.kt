package com.bydmate.app.media

import android.app.Notification
import android.content.Context
import android.os.Bundle
import android.widget.RemoteViews
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.navdata.NavPackages
import com.bydmate.app.navdata.NavigatorTextCapture
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * D4.4 hook: the notification capture runs only for Google Maps while the opt-in holder is
 * active, records sorted extras (text as-is, text arrays joined, the rest `(non-text)`), then
 * the inflated RemoteViews texts under the chosen view's source tag. Captured values never
 * reach the log. (Trace is not asserted here: `Trace.lines()` returns empty without an
 * installed `TraceJournal`, and the capture path emits no `Trace.event` — the log assertion
 * below is the observable leak check.)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class NavigatorTextCaptureHookTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        NavigatorTextCapture.resetForTest()
        ShadowLog.clear()
    }

    @After
    fun tearDown() {
        NavigatorTextCapture.resetForTest()
    }

    private fun notificationWithExtras(): Notification {
        val extras = Bundle().apply {
            putString("android.title", "Damrak 12, Amsterdam")
            putCharSequenceArray("nav.lines", arrayOf<CharSequence>("12 min", "5,4 km"))
            putInt("nav.count", 7)
        }
        return Notification.Builder(ctx, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .addExtras(extras)
            .build()
    }

    private fun textViews(): RemoteViews = RemoteViews(ctx.packageName, android.R.layout.simple_list_item_1).apply {
        setTextViewText(android.R.id.text1, "Aankomst 19:42")
    }

    @Test
    fun `capture off records nothing`() {
        NavigatorTextCaptureHook.capture(ctx, notificationWithExtras(), NavPackages.GOOGLE_MAPS_ORIGINAL) { null }
        assertTrue(NavigatorTextCapture.entries().isEmpty())
    }

    @Test
    fun `a non google package records nothing even while capture is active`() {
        NavigatorTextCapture.start()
        NavigatorTextCaptureHook.capture(ctx, notificationWithExtras(), "ru.yandex.yandexnavi") { null }
        assertTrue(NavigatorTextCapture.entries().isEmpty())
    }

    @Test
    fun `extras are recorded sorted with text arrays joined and other values marked`() {
        NavigatorTextCapture.start()
        NavigatorTextCaptureHook.capture(ctx, notificationWithExtras(), NavPackages.GOOGLE_MAPS_ORIGINAL) { null }

        val entry = NavigatorTextCapture.entries().single()
        assertEquals("notification_extras", entry.source)
        // The Builder adds its own extras (android.appInfo, android.reduced.images); the
        // hook records every extra sorted, so pin the seeded keys in their sorted order.
        assertEquals(
            listOf(
                "android.title" to "Damrak 12, Amsterdam",
                "nav.count" to "(non-text)",
                "nav.lines" to "12 min 5,4 km",
            ),
            entry.texts.filter { it.first.startsWith("nav.") || it.first == "android.title" },
        )
        assertEquals(entry.texts.map { it.first }.sorted(), entry.texts.map { it.first })
    }

    @Test
    fun `the big content view texts are recorded under the big content source`() {
        NavigatorTextCapture.start()
        val notification = Notification.Builder(ctx, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setCustomBigContentView(textViews())
            .build()

        NavigatorTextCaptureHook.capture(ctx, notification, NavPackages.GOOGLE_MAPS_ORIGINAL) { id ->
            if (id == android.R.id.text1) "title" else null
        }

        val entry = NavigatorTextCapture.entries().single { it.source == "notification_big_content_view" }
        assertEquals(listOf("title" to "Aankomst 19:42"), entry.texts)
    }

    @Test
    fun `the content view is used when there is no big content view`() {
        NavigatorTextCapture.start()
        val notification = Notification.Builder(ctx, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setCustomContentView(textViews())
            .build()

        NavigatorTextCaptureHook.capture(ctx, notification, NavPackages.GOOGLE_MAPS_ORIGINAL) { null }

        val entry = NavigatorTextCapture.entries().single { it.source == "notification_content_view" }
        assertEquals(android.R.id.text1.toString(), entry.texts.single().first)
        assertEquals("Aankomst 19:42", entry.texts.single().second)
    }

    @Test
    fun `texts in a nested view group are walked in tree order`() {
        NavigatorTextCapture.start()
        // two_line_list_item inflates under Robolectric as a LinearLayout with text1/text2
        // (simple_list_item_2 root TwoLineListItem does not inflate in Robolectric).
        val twoTexts = RemoteViews(ctx.packageName, android.R.layout.two_line_list_item).apply {
            setTextViewText(android.R.id.text1, "Damrak 12, Amsterdam")
            setTextViewText(android.R.id.text2, "Aankomst 19:42")
        }
        val notification = Notification.Builder(ctx, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setCustomBigContentView(twoTexts)
            .build()

        NavigatorTextCaptureHook.capture(ctx, notification, NavPackages.GOOGLE_MAPS_ORIGINAL) { id ->
            when (id) {
                android.R.id.text1 -> "title"
                android.R.id.text2 -> "eta"
                else -> null
            }
        }

        val entry = NavigatorTextCapture.entries().single { it.source == "notification_big_content_view" }
        assertEquals(
            listOf("title" to "Damrak 12, Amsterdam", "eta" to "Aankomst 19:42"),
            entry.texts,
        )
    }

    @Test
    fun `the heads up content view is the last remote views fallback`() {
        NavigatorTextCapture.start()
        val notification = Notification.Builder(ctx, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setCustomHeadsUpContentView(textViews())
            .build()

        NavigatorTextCaptureHook.capture(ctx, notification, NavPackages.GOOGLE_MAPS_ORIGINAL) { null }

        val entry = NavigatorTextCapture.entries().single { it.source == "notification_heads_up_content_view" }
        assertEquals("Aankomst 19:42", entry.texts.single().second)
    }

    @Test
    fun `captured values never reach the log`() {
        NavigatorTextCapture.start()
        NavigatorTextCaptureHook.capture(ctx, notificationWithExtras(), NavPackages.GOOGLE_MAPS_ORIGINAL) { null }
        val withView = Notification.Builder(ctx, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setCustomBigContentView(textViews())
            .build()
        NavigatorTextCaptureHook.capture(ctx, withView, NavPackages.GOOGLE_MAPS_ORIGINAL) { null }

        // The real leak check: no log line under ANY tag may carry a captured value.
        val messages = ShadowLog.getLogs().map { it.msg }
        assertTrue(
            "captured values leaked to the log: $messages",
            messages.none { it.contains("Damrak 12") || it.contains("Aankomst 19:42") },
        )
        assertTrue(ShadowLog.getLogsForTag("NavigatorTextCaptureHook").isEmpty())
        assertTrue(ShadowLog.getLogsForTag("NavigatorTextCapture").isEmpty())
    }
}
