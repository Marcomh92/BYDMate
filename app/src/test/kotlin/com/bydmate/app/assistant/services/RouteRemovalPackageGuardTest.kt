package com.bydmate.app.assistant.services

import android.app.Notification
import android.os.Process
import android.service.notification.StatusBarNotification
import com.bydmate.app.media.MediaSessionListenerService
import com.bydmate.app.media.NaviNotificationLane
import com.bydmate.app.media.NaviRouteHolder
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.navdata.NavPackages
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * N5 (round-4 guard): the notification-removal stamp that can end a route keys on
 * (package, id), for Yandex and Google alike. Notification ids are only unique per
 * package, so a same-id removal from the sibling app (Yandex Maps vs Navigator,
 * microG Google vs stock Google) must not stamp the family's removal, while the
 * removal of the very notification that fed the hub still does.
 *
 * The harness mirrors MediaSessionListenerServiceTest's lane recording executor:
 * posts are drained through the lane so the rich/extras paths run exactly as in
 * production. Non-ASCII notification text is written with unicode escapes to keep
 * this file free of raw script (the assistant no-Cyrillic guard scans it).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class RouteRemovalPackageGuardTest {

    private class RecordingExecutor : NaviNotificationLane.LaneExecutor {
        val executed = mutableListOf<Runnable>()
        val scheduled = mutableListOf<Runnable>()

        override fun execute(task: Runnable) {
            executed.add(task)
        }

        override fun schedule(delayMs: Long, task: Runnable) {
            scheduled.add(task)
        }

        override fun shutdownNow() {
            // A recording fake has nothing to stop; dropping the queued recordings is
            // the whole shutdown. The class-level @After still resets hub and holder.
            executed.clear()
            scheduled.clear()
        }
    }

    private lateinit var service: MediaSessionListenerService
    private lateinit var exec: RecordingExecutor

    @Before
    fun setUp() {
        NavGuidanceHub.reset()
        exec = RecordingExecutor()
        service = MediaSessionListenerService()
        service.lane = NaviNotificationLane(exec)
    }

    @After
    fun tearDown() {
        // Do not leak hub facts, the removal stamp, or the latest Yandex rich update
        // into whichever test class runs next (the repo resets hub state in finally).
        NavGuidanceHub.reset()
        (NavPackages.YANDEX_NAVI + NavPackages.YANDEX_MAPS).forEach { NaviRouteHolder.clear(it) }
    }

    private fun sbn(pkg: String, notification: Notification, id: Int) = StatusBarNotification(
        pkg, pkg, id, null, 0, 0, 0, notification, Process.myUserHandle(), System.currentTimeMillis(),
    )

    private fun drainLane() {
        exec.executed.forEach { it.run() }
        exec.executed.clear()
    }

    /** A Yandex guidance post (extras fallback shape, as in the listener's own tests). */
    private fun yandexGuidancePost(pkg: String, id: Int) {
        val notification = Notification()
        notification.extras.putString(Notification.EXTRA_TITLE, "500 \u043C")
        notification.extras.putString(
            Notification.EXTRA_TEXT,
            "\u041F\u043E\u0432\u0435\u0440\u043D\u0438\u0442\u0435 \u043D\u0430\u043F\u0440\u0430\u0432\u043E",
        )
        notification.flags = notification.flags or Notification.FLAG_ONGOING_EVENT
        service.onNotificationPosted(sbn(pkg, notification, id))
        drainLane()
    }

    private fun googleNavigationNotification(): Notification =
        Notification.Builder(RuntimeEnvironment.getApplication(), "nav")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .setSubText("12 \u043C\u0438\u043D \u00B7 5,4 \u043A\u043C \u00B7 \u041F\u0440\u0438\u0431\u044B\u0442\u0438\u0435 19:42")
            .build()

    @Test
    fun `yandex removal with the same id from another package does not stamp the removal`() {
        yandexGuidancePost("ru.yandex.yandexnavi", id = 9)
        assertEquals(
            "control: the post fed the hub and no removal is stamped yet",
            0L,
            NavGuidanceHub.notificationRemovedAtMs(NavGuidanceHub.GuidanceFamily.YANDEX),
        )

        // Same id, sibling package (Yandex Maps): not the notification that fed the hub.
        service.onNotificationRemoved(sbn("ru.yandex.yandexmaps", Notification(), id = 9))
        drainLane()
        assertEquals(
            "a colliding id from another package must not stamp",
            0L,
            NavGuidanceHub.notificationRemovedAtMs(NavGuidanceHub.GuidanceFamily.YANDEX),
        )

        // Right package, wrong id: still not the feeding notification.
        service.onNotificationRemoved(sbn("ru.yandex.yandexnavi", Notification(), id = 10))
        drainLane()
        assertEquals(
            0L,
            NavGuidanceHub.notificationRemovedAtMs(NavGuidanceHub.GuidanceFamily.YANDEX),
        )

        // The exact (package, id) that fed the hub: the stamp lands.
        service.onNotificationRemoved(sbn("ru.yandex.yandexnavi", Notification(), id = 9))
        drainLane()
        assertTrue(
            "removing the feeding notification stamps the Yandex removal",
            NavGuidanceHub.notificationRemovedAtMs(NavGuidanceHub.GuidanceFamily.YANDEX) > 0L,
        )
    }

    @Test
    fun `google removal with the same id from another package does not stamp the removal`() {
        service.onNotificationPosted(
            sbn(NavPackages.GOOGLE_MAPS_ORIGINAL, googleNavigationNotification(), id = 7),
        )
        drainLane()
        assertTrue(
            "control: the post fed Google route facts into the hub",
            NavGuidanceHub.snapshot().routeFacts.hasData,
        )
        assertEquals(
            0L,
            NavGuidanceHub.notificationRemovedAtMs(NavGuidanceHub.GuidanceFamily.GOOGLE),
        )

        // Same id from the microG build: a different package, so no stamp, and the
        // facts those notifications supplied stay untouched.
        service.onNotificationRemoved(
            sbn(NavPackages.GOOGLE_MAPS_MICROG, googleNavigationNotification(), id = 7),
        )
        drainLane()
        assertEquals(
            "a colliding id from another package must not stamp",
            0L,
            NavGuidanceHub.notificationRemovedAtMs(NavGuidanceHub.GuidanceFamily.GOOGLE),
        )
        assertTrue(
            "the feeding notification's facts survive the foreign removal",
            NavGuidanceHub.snapshot().routeFacts.hasData,
        )

        // The exact (package, id) that fed the hub: stamp lands, facts are cleared.
        service.onNotificationRemoved(
            sbn(NavPackages.GOOGLE_MAPS_ORIGINAL, googleNavigationNotification(), id = 7),
        )
        drainLane()
        assertTrue(
            "removing the feeding notification stamps the Google removal",
            NavGuidanceHub.notificationRemovedAtMs(NavGuidanceHub.GuidanceFamily.GOOGLE) > 0L,
        )
    }
}
