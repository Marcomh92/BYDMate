package com.bydmate.app.data.automation

import com.bydmate.app.split.SplitPair
import com.bydmate.app.split.SplitSessionState
import com.bydmate.app.split.SplitSide
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** C-4: the restore is owed from leaving split; it is dropped or taken over, never applied late. */
@OptIn(ExperimentalCoroutinesApi::class)
class SplitRestorerTest {

    private val pair = SplitPair("com.example.narrow", "com.example.wide", SplitSide.LEFT)
    private val other = SplitPair("com.example.other", "com.example.wide", SplitSide.LEFT)

    private class Car(val test: TestScope) {
        val splitState = MutableStateFlow<SplitSessionState>(SplitSessionState.Idle)
        var front: String? = null
        val starts = mutableListOf<SplitPair>()
        val restorer = SplitRestorer(test.backgroundScope, splitState) { front }

        suspend fun claim(standing: SplitPair?, waitMs: Long = 10_000L): SplitRestorer.Claim =
            restorer.claim({ standing }, waitMs)

        /** A restore of [duty] whose settle and split start take the given virtual time. */
        suspend fun restore(duty: SplitRestorer.Duty, settleMs: Long = 1_000L, startMs: Long = 0L) =
            duty.restore(
                settle = { delay(settleMs) },
                start = {
                    starts += duty.pair
                    delay(startMs)
                    null
                },
                log = {},
            )
    }

    private fun SplitRestorer.Claim.duty() = (this as SplitRestorer.Claim.Free).duty!!

    /** Leaves split, schedules the restore, lets [driver] act during the settle, and finishes it. */
    private suspend fun Car.startsAfter(sent: Boolean, driver: Car.() -> Unit): List<SplitPair> {
        val duty = claim(pair).duty()
        duty.onSplitLeft()
        if (sent) duty.onSent()
        val restoring = restore(duty)
        driver()
        test.testScheduler.runCurrent()
        assertNull(restoring.await())
        return starts
    }

    @Test
    fun `an untouched screen gets the pair back`() = runTest {
        assertEquals(listOf(pair), Car(this).startsAfter(sent = true) {})
    }

    @Test
    fun `split screen used by the driver meanwhile drops the restore, also when closed again`() = runTest {
        val starts = Car(this).startsAfter(sent = true) {
            splitState.value = SplitSessionState.Active(other, narrowTaskId = 1, wideTaskId = 2)
            test.testScheduler.runCurrent()
            splitState.value = SplitSessionState.Idle
        }

        assertTrue("$starts", starts.isEmpty())
    }

    @Test
    fun `another app brought to the front after the route was sent drops the restore`() = runTest {
        val starts = Car(this).startsAfter(sent = true) { front = "com.example.video" }

        assertTrue("$starts", starts.isEmpty())
    }

    @Test
    fun `the navigation app in front keeps the restore`() = runTest {
        val starts = Car(this).startsAfter(sent = true) { front = "com.google.android.apps.maps" }

        assertEquals(listOf(pair), starts)
    }

    @Test
    fun `a newer launch takes over a restore that has not started so only its own runs`() = runTest {
        val car = Car(this)
        val first = car.claim(pair).duty()
        first.onSplitLeft()
        car.restore(first, settleMs = 5_000L)

        val second = car.claim(standing = null).duty()

        assertEquals("the owed pair is inherited", pair, second.pair)
        advanceTimeBy(20_000L)
        runCurrent()
        assertTrue("the old restore must not land on the new route", car.starts.isEmpty())
    }

    @Test
    fun `a newer launch waits for a split start under way`() = runTest {
        val car = Car(this)
        val first = car.claim(pair).duty()
        car.restore(first, settleMs = 0L, startMs = 4_000L)

        val second = car.claim(standing = pair)

        assertTrue("$second", second is SplitRestorer.Claim.Free)
        assertEquals(4_000L, testScheduler.currentTime)
    }

    @Test
    fun `a split start that hangs is given up and no longer blocks a launch`() = runTest {
        val car = Car(this)
        val first = car.claim(pair).duty()
        val restoring = car.restore(first, settleMs = 0L, startMs = 3_600_000L)

        assertEquals(SplitRestorer.Claim.Busy, car.claim(standing = null, waitMs = 1_000L))
        val reason = async { restoring.await() }
        advanceTimeBy(60_000L)
        runCurrent()

        assertTrue("a given-up start is a failure", reason.await() != null)
        assertTrue(car.claim(standing = pair, waitMs = 0L) is SplitRestorer.Claim.Free)
    }
}
