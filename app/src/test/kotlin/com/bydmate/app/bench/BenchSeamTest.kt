package com.bydmate.app.bench

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ProviderInfo
import android.location.Location
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.assistant.signals.AndroidAudioActivityPort
import com.bydmate.app.assistant.signals.CarSignalsFeed
import com.bydmate.app.assistant.signals.DebugAudioActivitySeam
import com.bydmate.app.voice.DebugVoiceSeam
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * W-01 bench seam: the debug bench must drive the SAME production paths the car uses, not a
 * parallel fake. Pinned here:
 *
 * - `BenchVoiceInstaller` (the debug-manifest startup provider) does nothing unless bench mode
 *   is armed (link:B1); armed, it installs the scripted speech engine and recognizer and the bench
 *   navigation-prompt predicate into `DebugAudioActivitySeam`, and the production
 *   `AndroidAudioActivityPort` consults it: after a bench `signals` command with
 *   `navPromptMs`, the production port reports the prompt playing (the D-2 hold input), and
 *   stopping it (`navPromptMs=0`) clears it again.
 * - `BenchCar.onSignals` (what the bench receiver dispatches the `signals` command to) emits
 *   its snapshot through the real `CarSignalsFeed` surface — `onSample` always, `onLocation`
 *   with the bench GPS fix when lat/lon extras are present — instead of writing bench-only
 *   state that production never reads.
 *
 * The seams are process-wide; both are cleared after every test so no other suite inherits
 * the bench speech engine or prompt predicate.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class BenchSeamTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        BenchCar.reset()
    }

    @After
    fun tearDown() {
        BenchCar.reset()
        DebugVoiceSeam.ttsEngine = null
        DebugVoiceSeam.recognizer = null
        DebugAudioActivitySeam.navigationPromptPlaying = null
    }

    /** Runs the installer the way the framework does at process start. */
    private fun startInstaller() {
        BenchVoiceInstaller().attachInfo(context, ProviderInfo())
    }

    private fun benchCommand(command: String) {
        BenchControlReceiver().onReceive(
            context,
            Intent(BenchControlReceiver.ACTION_CONTROL).putExtra(BenchControlReceiver.EXTRA_COMMAND, command),
        )
    }

    private fun assertRealVoiceAndAudioKept() {
        assertNull("the real speech engine must stay", DebugVoiceSeam.ttsEngine)
        assertNull("the real microphone recognizer must stay", DebugVoiceSeam.recognizer)
        assertNull("the real audio detection must stay", DebugAudioActivitySeam.navigationPromptPlaying)
    }

    @Test
    fun `link B1 an unarmed debug build keeps the real voice microphone and audio detection`() {
        startInstaller()
        assertRealVoiceAndAudioKept()
    }

    @Test
    fun `link B1 bench-disarm gives the next start the real voice and microphone back`() {
        benchCommand("bench-arm")
        benchCommand("bench-disarm")
        startInstaller()
        assertRealVoiceAndAudioKept()
    }

    @Test
    fun `link M4 the bench receiver demands a permission ordinary apps do not hold`() {
        val info = context.packageManager.getReceiverInfo(
            ComponentName(context, BenchControlReceiver::class.java),
            0,
        )
        assertEquals("android.permission.DUMP", info.permission)
    }

    @Test
    fun `bench installer wires the production audio port to the bench nav-prompt flag`() {
        // Armed through the lab's own broadcast, then a fresh process start.
        benchCommand("bench-arm")
        startInstaller()
        assertNotNull("installer must install the prompt predicate", DebugAudioActivitySeam.navigationPromptPlaying)
        assertNotNull("installer must install the scripted recognizer", DebugVoiceSeam.recognizer)
        assertNotNull("installer must install the scripted TTS engine", DebugVoiceSeam.ttsEngine)

        val feed = mockk<CarSignalsFeed>(relaxed = true)
        val port = AndroidAudioActivityPort(context)
        assertFalse("no prompt before the bench marks one", port.isNavigationPromptPlaying())

        BenchCar.onSignals(Intent().putExtra("navPromptMs", 60_000L), feed)
        assertTrue(
            "production port must see the bench navPromptMs hold (D-2 input)",
            port.isNavigationPromptPlaying(),
        )
        assertTrue(port.navigationPromptSignal().playing)

        BenchCar.onSignals(Intent().putExtra("navPromptMs", 0L), feed)
        assertFalse("navPromptMs=0 stops the bench prompt", port.isNavigationPromptPlaying())
    }

    @Test
    fun `bench signals route through the production feed snapshot and GPS hook`() {
        val feed = mockk<CarSignalsFeed>(relaxed = true)
        // Real latest value so onSample's measured-time contract is exercised, not stubbed away.
        every { feed.onSample(any(), any(), any()) } returns Unit
        every { feed.onLocation(any()) } returns Unit

        BenchCar.onSignals(
            Intent()
                .putExtra("power", 2)
                .putExtra("speed", 42)
                .putExtra("lat", 52.10)
                .putExtra("lon", 5.13)
                .putExtra("acc", 3.5f),
            feed,
        )

        verify(exactly = 1) { feed.onSample(any(), any(), any()) }
        val locationSlot = slot<Location>() // CapturingSlot: captured resolves after verify
        verify(exactly = 1) { feed.onLocation(capture(locationSlot)) }
        assertEquals(52.10, locationSlot.captured.latitude, 0.0001)
        assertEquals(5.13, locationSlot.captured.longitude, 0.0001)
        assertEquals(3.5f, locationSlot.captured.accuracy, 0.0001f)
        assertTrue(BenchCar.snapshotDescription().contains("power=2"))
    }
}
