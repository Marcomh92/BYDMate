package com.bydmate.app.ui.debug

import android.Manifest
import android.content.Context
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.assistant.signals.CallState
import com.bydmate.app.assistant.signals.CallStatePort
import com.bydmate.app.phonelink.LinkCallStateSource
import com.bydmate.app.phonelink.LinkClient
import com.bydmate.app.phonelink.LinkState
import com.bydmate.app.phonelink.PhoneCallState
import com.bydmate.app.phonelink.PhoneCallStateEvent
import com.bydmate.app.voice.TtsEngine
import com.bydmate.app.voice.VoiceAudioPrefs
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * W-25 runtime and threading contract (H2): constructing the spike runtime on the main
 * thread must touch no collaborator and run no probe — every collaborator and probe is
 * lazy and resolved/cached on first use from a background dispatcher by the view model.
 * The view-model pins below keep the heavy calls (probes, decode, export write, store
 * writes) behind `withContext(Dispatchers.Default/IO)` in source, following the
 * SessionTranscriptsWiringTest source-pin precedent for wiring that needs no harness.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class HeadUnitSpikeRuntimeTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(HeadUnitSpikeStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun `constructing the runtime touches no entry-point collaborator`() {
        val entry = mockk<HeadUnitSpikeEntryPoint>()
        val runtime = HeadUnitSpikeRuntime(context, entry)

        assertSame(context.applicationContext, runtime.appContext)
        assertSame(entry, runtime.entryPoint)
        verify(exactly = 0) { entry.ttsEngine() }
        verify(exactly = 0) { entry.carSignalsFeed() }
        verify(exactly = 0) { entry.linkClient() }
    }

    @Test
    fun `collaborators resolve lazily once and are cached`() {
        val entry = mockk<HeadUnitSpikeEntryPoint>()
        val tts = mockk<TtsEngine>(relaxed = true)
        every { entry.ttsEngine() } returns tts
        val runtime = HeadUnitSpikeRuntime(context, entry)

        assertSame(tts, runtime.ttsEngine)
        assertSame(tts, runtime.ttsEngine)
        verify(exactly = 1) { entry.ttsEngine() }

        assertSame(runtime.store, runtime.store)
        assertSame(runtime.audioProbe, runtime.audioProbe)
        assertSame(runtime.callProbe, runtime.callProbe)
        assertSame(runtime.bluetoothProbe, runtime.bluetoothProbe)
    }

    @Test
    fun `voice prefs open under the production voice-audio prefs name`() {
        val runtime = HeadUnitSpikeRuntime(context, mockk<HeadUnitSpikeEntryPoint>())

        val prefs = runtime.voicePrefs
        assertSame(prefs, runtime.voicePrefs)
        prefs.edit().putString("pin", "value").commit()
        val reopened = context.getSharedPreferences(VoiceAudioPrefs.PREFS_NAME, Context.MODE_PRIVATE)
        assertEquals("value", reopened.getString("pin", null))
    }

    @Test
    fun `audio probe reads the shadow audio manager without throwing`() {
        val runtime = HeadUnitSpikeRuntime(context, mockk<HeadUnitSpikeEntryPoint>())

        val audioManager = runtime.audioManager
        assertSame(audioManager, context.getSystemService(Context.AUDIO_SERVICE))
        val state = runtime.audioProbe.read()
        assertTrue(state.describe(), state.describe().contains("mode="))
        val (configs, error) = runtime.audioProbe.readConfigs()
        assertTrue(
            "a failed config read reports the error with an empty list: $error",
            error == null || configs.isEmpty(),
        )
    }

    @Test
    fun `clock probe reads a sane wall clock and zone`() {
        val runtime = HeadUnitSpikeRuntime(context, mockk<HeadUnitSpikeEntryPoint>())

        val clock = runtime.clockProbe.read()
        assertTrue("now=${clock.nowMs}", clock.nowMs > 0)
        assertTrue(clock.timeZoneId.isNotBlank())
        assertTrue(clock.elapsedMs >= 0)
        assertEquals(clock.nowMs - clock.elapsedMs, clock.bootWallMs)
    }

    // --- Call probe over simulated port/link/telecom signals ---------------------------------------------

    private fun linkCallState(wire: PhoneCallState): LinkCallStateSource = mockk {
        every { state } returns MutableStateFlow(PhoneCallStateEvent(wire, tsMs = 0L))
    }

    private fun linkClient(connected: Boolean): LinkClient = mockk {
        every { state } returns MutableStateFlow(
            if (connected) {
                LinkState.Connected(phoneName = "phone", capabilities = mockk(relaxed = true))
            } else {
                LinkState.Disconnected
            },
        )
    }

    private fun port(state: CallState): CallStatePort = mockk {
        every { current() } returns state
    }

    @Test
    fun `call snapshot merges port link and audio-mode sources`() {
        val probe = HeadUnitSpikeCallProbe(context)
        val audio = SpikeAudioState(mode = AudioManager.MODE_IN_CALL)

        val snapshot = probe.snapshot(
            audio = audio,
            port = port(CallState(active = true, ringing = false)),
            linkCallState = linkCallState(PhoneCallState.OFFHOOK),
            linkClient = linkClient(connected = true),
        )

        assertTrue(snapshot.portActive)
        assertEquals("offhook", snapshot.linkState)
        assertTrue(snapshot.linkConnected)
        assertEquals("call", snapshot.condition)
        assertFalse("no READ_PHONE_STATE in this test unless granted", snapshot.telecomPermission)
        assertNull(snapshot.telecomInCall)
    }

    @Test
    fun `call snapshot survives every collaborator throwing`() {
        val probe = HeadUnitSpikeCallProbe(context)
        val throwingPort = mockk<CallStatePort> { every { current() } throws IllegalStateException("down") }
        val throwingLink = mockk<LinkCallStateSource> { every { state } throws IllegalStateException("down") }
        val throwingClient = mockk<LinkClient> { every { state } throws IllegalStateException("down") }

        val snapshot = probe.snapshot(
            audio = SpikeAudioState(mode = AudioManager.MODE_RINGTONE),
            port = throwingPort,
            linkCallState = throwingLink,
            linkClient = throwingClient,
        )

        assertFalse(snapshot.portActive)
        assertEquals("?", snapshot.linkState)
        assertFalse(snapshot.linkConnected)
        assertEquals("ringing", snapshot.condition)
    }

    @Test
    fun `telecom permission gates the raw isInCall reading`() {
        val probe = HeadUnitSpikeCallProbe(context)
        assertFalse(probe.hasTelecomPermission())
        assertNull(probe.telecomInCall())

        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.READ_PHONE_STATE)
        assertTrue(probe.hasTelecomPermission())
        // The shadow TelecomManager answers false by default; the point is that the
        // reading is now taken at all instead of reported unknown. Robolectric builds a
        // fresh application per test, so the grant cannot leak into other cases.
        assertEquals(false, probe.telecomInCall())
    }

    // --- H2 source pins: heavy work off the main thread ----------------------------------------------------

    private fun viewModelSource(): String {
        val candidates = listOf(
            File("src/main/kotlin/com/bydmate/app/ui/debug/HeadUnitSpikeViewModel.kt"),
            File("app/src/main/kotlin/com/bydmate/app/ui/debug/HeadUnitSpikeViewModel.kt"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("Could not locate HeadUnitSpikeViewModel.kt")
        return file.readText(Charsets.UTF_8)
    }

    private fun region(source: String, from: String, until: String): String {
        val start = source.indexOf(from)
        assertTrue("region start not found: $from", start >= 0)
        val end = source.indexOf(until, start + from.length)
        assertTrue("region end not found: $until", end > start)
        return source.substring(start, end)
    }

    @Test
    fun `polling and recording run on background dispatchers never blocking calls`() {
        val source = viewModelSource()

        val poll = region(source, "suspend fun pollWhileVisible()", "fun speakTestPhrase()")
        assertTrue(poll, poll.contains("withContext(Dispatchers.Default)"))

        val record = region(source, "private suspend fun record(", "private fun verdictsFrom")
        assertTrue(
            "store writes are committed off the main thread",
            record.contains("withContext(Dispatchers.Default) { runtime.store.addResult"),
        )

        assertFalse("the view model must not block a thread with runBlocking", source.contains("runBlocking"))
    }

    @Test
    fun `export keystore and wake arm keep their heavy work off the main thread`() {
        val source = viewModelSource()

        val export = region(source, "fun exportToFile()", "fun copyResults()")
        assertTrue("export text is built on Default", export.contains("withContext(Dispatchers.Default)"))
        assertTrue("the file write is on IO", export.contains("withContext(Dispatchers.IO)"))

        val keystore = region(source, "fun runKeystoreProbe()", "fun pullCallHistory()")
        assertTrue(
            "the keystore round trip runs on IO",
            keystore.contains("withContext(Dispatchers.IO) { HeadUnitSpikeKeystoreProbe.run() }"),
        )

        val arm = region(source, "fun armWakeWatch()", "fun disarmWakeWatch()")
        assertTrue(
            "arming (store write + loop start) runs on Default",
            arm.contains("withContext(Dispatchers.Default)"),
        )
    }
}
