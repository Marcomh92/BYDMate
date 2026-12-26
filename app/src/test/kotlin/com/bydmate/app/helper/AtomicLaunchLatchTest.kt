package com.bydmate.app.helper

import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The atomic launch path latches off after two task-less starts in a row. The latch is
 * process-wide state with no production reset, so it is read and cleared by reflection around
 * every test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class AtomicLaunchLatchTest {

    private fun field(name: String) =
        Class.forName("com.bydmate.app.helper.AtmTasksKt").getDeclaredField(name)
            .apply { isAccessible = true }

    private fun latched() = field("atmStartActivityUnavailable").getBoolean(null)

    @Before
    @After
    fun resetLatch() {
        field("atmStartActivityUnavailable").setBoolean(null, false)
        (field("atomicLaunchMisses").get(null) as AtomicInteger).set(0)
    }

    @Test
    fun `the second miss in a row latches the path off, the first does not`() {
        noteAtomicLaunchMissed()
        assertFalse(latched())
        noteAtomicLaunchMissed()
        assertTrue(latched())
    }

    @Test
    fun `a placed task resets the miss count`() {
        noteAtomicLaunchMissed()
        noteAtomicLaunchPlaced()
        noteAtomicLaunchMissed()
        assertFalse(latched())
    }
}
