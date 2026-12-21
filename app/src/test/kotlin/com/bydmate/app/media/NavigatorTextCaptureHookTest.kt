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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * D4.4 hook: the notification capture runs only for Google Maps while the opt-in holder is
 * active, records extras in priority order (destination/ETA/arrival keys, then the standard
 * android text keys, then other vendor keys, then remaining `android.*` metadata; text as-is,
 * text arrays joined, the rest `(non-text)`), then the inflated RemoteViews texts under the
 * chosen view's source tag. Captured values never reach the log. (Trace is not asserted here:
 * `Trace.lines()` returns empty without an installed `TraceJournal`, and the capture path
 * emits no `Trace.event` — the log assertion below is the observable leak check.)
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
    fun `extras are recorded in priority order with text arrays joined and other values marked`() {
        NavigatorTextCapture.start()
        NavigatorTextCaptureHook.capture(ctx, notificationWithExtras(), NavPackages.GOOGLE_MAPS_ORIGINAL) { null }

        val entry = NavigatorTextCapture.entries().single()
        assertEquals("notification_extras", entry.source)
        // The Builder adds its own extras (android.appInfo, android.reduced.images); the
        // hook records every extra in priority order, so pin the seeded keys in theirs:
        // android.title is a rank-1 standard text key, the nav.* keys rank-2 vendor keys.
        assertEquals(
            listOf(
                "android.title" to "Damrak 12, Amsterdam",
                "nav.count" to "(non-text)",
                "nav.lines" to "12 min 5,4 km",
            ),
            entry.texts.filter { it.first.startsWith("nav.") || it.first == "android.title" },
        )
        // Rank 3 (remaining android.* metadata) sorts after the rank-2 vendor keys even
        // though it would precede them in plain alphabetical order.
        val keys = entry.texts.map { it.first }
        val androidMetadata = keys.filter { it.startsWith("android.") && it != "android.title" }
        assertTrue("builder android metadata extras are present: $keys", androidMetadata.isNotEmpty())
        assertTrue(
            "vendor keys precede android metadata keys: $keys",
            keys.indexOf("nav.lines") < androidMetadata.minOf { keys.indexOf(it) },
        )
        assertTrue(
            "standard text key precedes vendor keys: $keys",
            keys.indexOf("android.title") < keys.indexOf("nav.count"),
        )
    }

    /** Notification seeding every extras-priority rank far beyond the 24-text entry cap. */
    private fun priorityExtrasNotification(): Notification {
        val extras = Bundle().apply {
            // Rank 0: destination/arrival substrings (case-insensitive) and standalone
            // eta words — bare, snake_case, camelCase and uppercase spellings.
            putString("destination", "Damrak 12, Amsterdam")
            putString("DESTINATION_NAME", "Damrak 12, Amsterdam")
            putString("arrival_time", "19:42")
            putString("ArrivalTime", "19:42")
            putString("eta", "12 min")
            putString("ETA", "12 min")
            putString("etaText", "eta camel")
            putString("nav_eta_ms", "720000")
            // Rank 1: the standard android text keys, in their real mixed-case spellings.
            putString("android.title", "Damrak 12, Amsterdam")
            putString("android.text", "12 min")
            putString("android.subtext", "5,4 km")
            putString("android.bigText", "big text body")
            putString("android.summaryText", "summary body")
            // Rank 2: other vendor keys. `metadata` and `beta` contain the letters
            // "eta" but no standalone eta word, so they must not be promoted to rank 0.
            // `navKey`/`navkey` differ only in case: the original-key tie-break puts
            // the uppercase-K spelling first after the lowercased tie.
            putString("vendor.note", "vendor note")
            putString("metadata", "metadata value")
            putString("beta", "beta value")
            putCharSequenceArray("nav.lines", arrayOf<CharSequence>("12 min", "5,4 km"))
            putInt("nav.count", 7)
            putString("navKey", "upper")
            putString("navkey", "lower")
            // Rank 3: android metadata filling far beyond the 24-text entry cap.
            for (index in 0 until 30) {
                putString("android.meta_$index", "meta-$index")
            }
        }
        return Notification.Builder(ctx, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .addExtras(extras)
            .build()
    }

    /** Asserts a capped priority-extras entry: rank 0/1/2 survivors in order, rank-3 tail. */
    private fun assertPriorityCapTexts(texts: List<Pair<String, String>>) {
        assertEquals(NavigatorTextCapture.MAX_TEXTS_PER_ENTRY, texts.size)

        // Within each rank the tie-break is the lowercased key, then the original key
        // (`ETA` before `eta`; `navKey` before `navkey`).
        val seededInPriorityOrder = listOf(
            "arrival_time", "ArrivalTime", "destination", "DESTINATION_NAME",
            "ETA", "eta", "etaText", "nav_eta_ms",
            "android.bigText", "android.subtext", "android.summaryText", "android.text", "android.title",
            "beta", "metadata", "nav.count", "nav.lines", "navKey", "navkey", "vendor.note",
        )
        val keys = texts.map { it.first }
        assertEquals(
            "rank 0, 1 and 2 keys survive the cap in priority order",
            seededInPriorityOrder,
            keys.filter { it in seededInPriorityOrder },
        )
        assertTrue(
            "metadata and beta were not promoted as eta keys: $keys",
            keys.indexOf("android.title") < keys.indexOf("metadata") &&
                keys.indexOf("android.title") < keys.indexOf("beta"),
        )
        val metaSurvivors = keys.filter { it.startsWith("android.meta_") }
        assertTrue("some metadata keys fill the remaining slots: $keys", metaSurvivors.isNotEmpty())
        assertTrue(
            "metadata keys rank after every vendor key: $keys",
            keys.indexOf("vendor.note") < keys.indexOf(metaSurvivors.first()),
        )

        // Values keep their mapping through the reordering.
        assertTrue(texts.contains("destination" to "Damrak 12, Amsterdam"))
        assertTrue(texts.contains("DESTINATION_NAME" to "Damrak 12, Amsterdam"))
        assertTrue(texts.contains("arrival_time" to "19:42"))
        assertTrue(texts.contains("ArrivalTime" to "19:42"))
        assertTrue(texts.contains("eta" to "12 min"))
        assertTrue(texts.contains("ETA" to "12 min"))
        assertTrue(texts.contains("etaText" to "eta camel"))
        assertTrue(texts.contains("nav_eta_ms" to "720000"))
        assertTrue(texts.contains("android.text" to "12 min"))
        assertTrue(texts.contains("android.bigText" to "big text body"))
        assertTrue(texts.contains("android.summaryText" to "summary body"))
        assertTrue(texts.contains("navKey" to "upper"))
        assertTrue(texts.contains("navkey" to "lower"))
        assertTrue(texts.contains("metadata" to "metadata value"))
        assertTrue(texts.contains("nav.lines" to "12 min 5,4 km"))
        assertTrue(texts.contains("nav.count" to "(non-text)"))
    }

    @Test
    fun `extras priority keeps destination eta standard and vendor keys within the entry cap`() {
        NavigatorTextCapture.start()
        NavigatorTextCaptureHook.capture(ctx, priorityExtrasNotification(), NavPackages.GOOGLE_MAPS_ORIGINAL) { null }

        val entry = NavigatorTextCapture.entries().single()
        assertEquals("notification_extras", entry.source)
        assertPriorityCapTexts(entry.texts)
    }

    @Test
    fun `repeated identical notification capture dedups the extras and view entries`() {
        NavigatorTextCapture.start()
        val extras = Bundle().apply {
            putString("android.title", "Damrak 12, Amsterdam")
        }
        val notification = Notification.Builder(ctx, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .addExtras(extras)
            .setCustomBigContentView(textViews())
            .build()

        NavigatorTextCaptureHook.capture(ctx, notification, NavPackages.GOOGLE_MAPS_ORIGINAL) { null }
        NavigatorTextCaptureHook.capture(ctx, notification, NavPackages.GOOGLE_MAPS_ORIGINAL) { null }

        // The second capture cleans to the same extras and view texts under the same
        // sources, so both entries are suppressed as duplicates.
        assertEquals(
            listOf("notification_extras", "notification_big_content_view"),
            NavigatorTextCapture.entries().map { it.source },
        )
    }

    @Test
    fun `extras inserted in different orders capture as one order-independent deduped entry`() {
        NavigatorTextCapture.start()
        val pairs = listOf(
            "android.title" to "Damrak 12, Amsterdam",
            "android.text" to "12 min",
            "destination" to "Damrak 12, Amsterdam",
        )
        fun notificationWithExtrasIn(order: List<Pair<String, String>>): Notification {
            val extras = Bundle()
            order.forEach { (key, value) -> extras.putString(key, value) }
            return Notification.Builder(ctx, "test")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .addExtras(extras)
                .build()
        }

        NavigatorTextCaptureHook.capture(
            ctx, notificationWithExtrasIn(pairs), NavPackages.GOOGLE_MAPS_ORIGINAL,
        ) { null }
        NavigatorTextCaptureHook.capture(
            ctx, notificationWithExtrasIn(pairs.reversed()), NavPackages.GOOGLE_MAPS_ORIGINAL,
        ) { null }

        // Priority sorting before record makes the cleaned snapshot identical despite the
        // reversed Bundle insertion order, so the second capture dedups away.
        val entries = NavigatorTextCapture.entries()
        assertEquals(1, entries.size)
        assertEquals("notification_extras", entries.single().source)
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
    fun `countdown variant notifications keep the first extras snapshot after the ring floods`() {
        NavigatorTextCapture.start()
        // Each capture differs only in the countdown digits, so no snapshot dedups away;
        // the 250 captures overflow the ring and evict 890 sec..841 sec (indices 10..59).
        repeat(250) { index ->
            val extras = Bundle().apply {
                putString("android.title", "Damrak 12, Amsterdam")
                putString("android.text", "${900 - index} sec")
            }
            val notification = Notification.Builder(ctx, "test")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .addExtras(extras)
                .build()
            NavigatorTextCaptureHook.capture(ctx, notification, NavPackages.GOOGLE_MAPS_ORIGINAL) { null }
        }

        val entries = NavigatorTextCapture.entries()
        assertEquals(NavigatorTextCapture.CAPACITY, entries.size)
        assertEquals("notification_extras", entries.first().source)
        assertTrue(
            "the route-start extras snapshot survives the flood verbatim",
            entries.first().texts.contains("android.text" to "900 sec"),
        )
        assertTrue(
            "the tenth pinned snapshot survives verbatim",
            entries[9].texts.contains("android.text" to "891 sec"),
        )
        assertTrue(
            "the first retained unpinned snapshot follows the pinned ten in order",
            entries[10].texts.contains("android.text" to "840 sec"),
        )
        assertFalse(
            "the first unpinned snapshot evicted",
            entries.any { it.texts.contains("android.text" to "890 sec") },
        )
        assertTrue(
            "the newest countdown snapshot is kept",
            entries.last().texts.contains("android.text" to "651 sec"),
        )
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
