package com.bydmate.app.media

import android.app.Notification
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextView
import com.bydmate.app.navdata.NavPackages
import com.bydmate.app.navdata.NavigatorTextCapture

/**
 * Opt-in D4.4 capture hook for Google Maps notifications: records the notification extras and
 * the inflated RemoteViews text into [NavigatorTextCapture] while capture is active. Captured
 * values go only into that in-memory ring; nothing here logs, traces or sends them.
 */
internal object NavigatorTextCaptureHook {
    private const val TIMEOUT_MS = 3000L
    private const val SOURCE_EXTRAS = "notification_extras"
    private const val SOURCE_BIG_CONTENT = "notification_big_content_view"
    private const val SOURCE_CONTENT = "notification_content_view"
    private const val SOURCE_HEADS_UP = "notification_heads_up_content_view"
    private const val NON_TEXT = "(non-text)"

    /**
     * Captures [notification] for a Google Maps [pkg]; a no-op for other packages or while
     * [NavigatorTextCapture.isActive] is false. The RemoteViews apply runs on the main looper
     * and the caller waits at most [TIMEOUT_MS] for it (immediately when already on the main
     * looper), so the notification lane thread is the intended caller.
     */
    fun capture(ctx: Context, notification: Notification, pkg: String, resolveName: (Int) -> String?) {
        if (!NavPackages.isGoogle(pkg) || !NavigatorTextCapture.isActive()) return
        recordExtras(notification)
        val (source, rv) = remoteViews(notification) ?: return
        recordRemoteViews(ctx, source, rv, resolveName)
    }

    /** Records every extra, keys sorted: text values as-is, text arrays space-joined, the rest as a marker. */
    private fun recordExtras(notification: Notification) {
        val extras = notification.extras ?: return
        val texts = extras.keySet().sorted().map { key -> key to extraText(extras.get(key)) }
        NavigatorTextCapture.record(SOURCE_EXTRAS, texts)
    }

    private fun extraText(value: Any?): String = when {
        value is CharSequence -> value.toString()
        value is Array<*> && value.all { it is CharSequence } -> value.joinToString(" ") { it.toString() }
        else -> NON_TEXT
    }

    /** The first present notification view, tagged with the source name of the chosen view. */
    private fun remoteViews(notification: Notification): Pair<String, RemoteViews>? {
        notificationView(notification, "bigContentView")?.let { return SOURCE_BIG_CONTENT to it }
        notificationView(notification, "contentView")?.let { return SOURCE_CONTENT to it }
        notificationView(notification, "headsUpContentView")?.let { return SOURCE_HEADS_UP to it }
        return null
    }

    // The three Notification view fields are deprecated public fields on API 31+; read them
    // reflectively like NaviNotificationParser does so the hook needs no deprecation suppress.
    private fun notificationView(notification: Notification, fieldName: String): RemoteViews? = runCatching {
        val field = Notification::class.java.getDeclaredField(fieldName)
        field.isAccessible = true
        field.get(notification) as? RemoteViews
    }.getOrNull()

    /** Inflates [rv] on the main looper and records the collected texts, waiting at most [TIMEOUT_MS]. */
    private fun recordRemoteViews(
        ctx: Context,
        source: String,
        rv: RemoteViews,
        resolveName: (Int) -> String?,
    ) {
        val lock = Object()
        val texts = mutableListOf<Pair<String, String>>()
        var done = false
        val render = Runnable {
            runCatching {
                val view = rv.apply(ctx, FrameLayout(ctx))
                walk(view, lock, texts, resolveName)
            }
            synchronized(lock) {
                done = true
                lock.notifyAll()
            }
        }
        val mainLooper = Looper.getMainLooper()
        if (mainLooper == null || Looper.myLooper() == mainLooper) {
            render.run()
        } else {
            Handler(mainLooper).post(render)
            val deadline = SystemClock.uptimeMillis() + TIMEOUT_MS
            synchronized(lock) {
                var remaining = deadline - SystemClock.uptimeMillis()
                while (!done && remaining > 0L) {
                    try {
                        lock.wait(remaining)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return@synchronized
                    }
                    remaining = deadline - SystemClock.uptimeMillis()
                }
            }
        }
        val snapshot = synchronized(lock) { texts.toList() }
        NavigatorTextCapture.record(source, snapshot)
    }

    /** Collects non-empty trimmed [TextView] texts as resolved view name (or id) to text. */
    private fun walk(
        view: View,
        lock: Object,
        texts: MutableList<Pair<String, String>>,
        resolveName: (Int) -> String?,
    ) {
        if (view is TextView) {
            val text = view.text?.toString()?.trim().orEmpty()
            if (text.isNotEmpty()) {
                val name = runCatching { resolveName(view.id) }.getOrNull() ?: view.id.toString()
                synchronized(lock) { texts.add(name to text) }
            }
        }
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) walk(view.getChildAt(index), lock, texts, resolveName)
        }
    }
}
