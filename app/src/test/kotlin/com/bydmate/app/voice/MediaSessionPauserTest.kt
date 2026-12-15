package com.bydmate.app.voice

import android.content.Context
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import com.bydmate.app.split.MEDIACENTER_PKG
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U3: [MediaSessionPauser] — pause the playing session, resume only the exact remembered token.
 *
 * Adversary angles: an unreadable token, an idle stock mediacenter session, a vanished session,
 * a pause that never settles to PAUSED, and a superseding pause racing a pending resume retry
 * must all degrade to "not paused" (the coordinator then ducks) instead of resuming the
 * wrong player or wedging media paused.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MediaSessionPauserTest {

    private class Rig(val directTransport: Boolean = false) {
        var controllers: List<MediaController> = emptyList()
        val pauseCalls = mutableListOf<String>()
        val resumeCalls = mutableListOf<String>()
        var pauseResult = true
        var resumeResult = true
        val pauser = MediaSessionPauser(mockk<Context>(relaxed = true)).also { p ->
            p.activeControllers = { controllers }
            if (!directTransport) {
                p.sendPause = { c -> pauseCalls += c.packageName; pauseResult }
                p.sendResume = { c -> resumeCalls += c.packageName; resumeResult }
            }
            p.retryDelayMs = 0L
            p.maxResumeAttempts = 2
        }
    }

    /**
     * Returns a null token for an android.jar method whose signature is annotated non-null.
     * The cast erases to Object at runtime, so the stub really returns null (the production
     * code under test treats a null token and an unreadable token identically).
     */
    @Suppress("UNCHECKED_CAST")
    private fun <T> nullToken(): T = null as T

    private fun session(
        pkg: String,
        state: Int?,
        token: MediaSession.Token? = mockk(),
        tokenThrows: Boolean = false,
    ): MediaController = mockk<MediaController>().also { c ->
        every { c.packageName } returns pkg
        if (state == null) {
            every { c.playbackState } returns null
        } else {
            every { c.playbackState } returns mockk<PlaybackState>().also { every { it.state } returns state }
        }
        if (tokenThrows) {
            every { c.sessionToken } throws SecurityException("no token")
        } else {
            val readable = token
            if (readable == null) {
                every { c.sessionToken } returns nullToken()
            } else {
                every { c.sessionToken } returns readable
            }
        }
    }

    @Test fun `pause with no sessions returns false`() {
        val rig = Rig()

        assertFalse(rig.pauser.pause())

        assertTrue(rig.pauseCalls.isEmpty())
    }

    @Test fun `pause pauses the playing session and resume plays it back while paused`() {
        val rig = Rig()
        var playing = true
        val music = mockk<MediaController>().also { c ->
            every { c.packageName } returns "com.music"
            every { c.playbackState } returns mockk<PlaybackState>().also {
                every { it.state } answers { if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED }
            }
            every { c.sessionToken } returns mockk()
        }
        rig.controllers = listOf(music)

        assertTrue(rig.pauser.pause())
        assertEquals(listOf("com.music"), rig.pauseCalls)

        playing = false
        rig.pauser.resume()
        assertEquals(listOf("com.music"), rig.resumeCalls)
    }

    @Test fun `pause skips the idle stock mediacenter session but takes it while playing`() {
        val rig = Rig()
        val idleStock = session(MEDIACENTER_PKG, null)
        val music = session("com.music", PlaybackState.STATE_PLAYING)
        rig.controllers = listOf(idleStock, music)

        assertTrue(rig.pauser.pause())
        assertEquals(listOf("com.music"), rig.pauseCalls)

        // The stock session playing (not idle) is a real player: pause it.
        val rig2 = Rig()
        val playingStock = session(MEDIACENTER_PKG, PlaybackState.STATE_PLAYING)
        rig2.controllers = listOf(playingStock)
        assertTrue(rig2.pauser.pause())
        assertEquals(listOf(MEDIACENTER_PKG), rig2.pauseCalls)

        // Stopped or stateless stock sessions are idle too: skip them in favor of real music.
        val rig3 = Rig()
        rig3.controllers = listOf(
            session(MEDIACENTER_PKG, PlaybackState.STATE_STOPPED),
            session(MEDIACENTER_PKG, PlaybackState.STATE_NONE),
            session("com.music", PlaybackState.STATE_PLAYING),
        )
        assertTrue(rig3.pauser.pause())
        assertEquals(listOf("com.music"), rig3.pauseCalls)
    }

    @Test fun `pause refuses a playing session with an unreadable or null token`() {
        val rig = Rig()
        rig.controllers = listOf(session("com.music", PlaybackState.STATE_PLAYING, tokenThrows = true))
        assertFalse(rig.pauser.pause())

        val rig2 = Rig()
        rig2.controllers = listOf(session("com.music", PlaybackState.STATE_PLAYING, token = null))
        assertFalse(rig2.pauser.pause())

        assertTrue(rig.pauseCalls.isEmpty())
        assertTrue(rig2.pauseCalls.isEmpty())
    }

    @Test fun `pause reports false when the transport pause fails`() {
        val rig = Rig()
        rig.pauseResult = false
        rig.controllers = listOf(session("com.music", PlaybackState.STATE_PLAYING))

        assertFalse(rig.pauser.pause())
    }

    @Test fun `pause reports false when the transport call itself throws`() {
        val rig = Rig(directTransport = true)
        val controls = mockk<MediaController.TransportControls>()
        every { controls.pause() } throws SecurityException("transport denied")
        val music = mockk<MediaController>().also { c ->
            every { c.packageName } returns "com.music"
            every { c.playbackState } returns mockk<PlaybackState>().also {
                every { it.state } returns PlaybackState.STATE_PLAYING
            }
            every { c.sessionToken } returns mockk<MediaSession.Token>()
            every { c.transportControls } returns controls
        }
        rig.controllers = listOf(music)

        // Production's runCatching fail-soft: false, nothing remembered, resume stays silent.
        assertFalse(rig.pauser.pause())
        rig.pauser.resume()
        verify(exactly = 0) { controls.play() }
    }

    @Test fun `pause reports false when the session list itself is unreadable`() {
        val rig = Rig()
        rig.pauser.activeControllers = { throw SecurityException("no permission") }

        assertFalse(rig.pauser.pause())
    }

    @Test fun `pause reports false when nothing is playing and nothing was remembered`() {
        val rig = Rig()
        rig.controllers = listOf(session("com.music", PlaybackState.STATE_PAUSED))

        assertFalse(rig.pauser.pause())
        assertTrue(rig.pauseCalls.isEmpty())
    }

    @Test fun `resume with nothing remembered is a no-op`() {
        val rig = Rig()
        rig.pauser.activeControllers = { throw AssertionError("must not query sessions") }

        rig.pauser.resume()

        assertTrue(rig.resumeCalls.isEmpty())
    }

    @Test fun `resume does nothing once the session vanished and clears the memory`() {
        val rig = Rig()
        var playing = true
        val music = mockk<MediaController>().also { c ->
            every { c.packageName } returns "com.music"
            every { c.playbackState } returns mockk<PlaybackState>().also {
                every { it.state } answers { if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED }
            }
            every { c.sessionToken } returns mockk()
        }
        rig.controllers = listOf(music)
        assertTrue(rig.pauser.pause())

        // Same package, different token: not the session we paused.
        rig.controllers = listOf(session("com.music", PlaybackState.STATE_PAUSED, token = mockk()))
        rig.pauser.resume()
        assertTrue(rig.resumeCalls.isEmpty())

        // Memory cleared: a second resume never touches the transport either.
        rig.controllers = listOf(music)
        rig.pauser.resume()
        assertTrue(rig.resumeCalls.isEmpty())
    }

    @Test fun `resume while still playing retries briefly then gives up`() {
        val rig = Rig()
        rig.controllers = listOf(session("com.music", PlaybackState.STATE_PLAYING))
        assertTrue(rig.pauser.pause())

        rig.pauser.resume() // still PLAYING: bounded retry, then forget the target

        assertTrue(rig.resumeCalls.isEmpty())
        // Forgotten: a later resume (now paused) must not resurrect the stale memory.
        rig.controllers = listOf(session("com.music", PlaybackState.STATE_PAUSED, token = mockk()))
        rig.pauser.resume()
        assertTrue(rig.resumeCalls.isEmpty())
    }

    @Test fun `resume gives up when play keeps failing`() {
        val rig = Rig()
        rig.resumeResult = false
        var playing = true
        val token: MediaSession.Token = mockk()
        val music = mockk<MediaController>().also { c ->
            every { c.packageName } returns "com.music"
            every { c.playbackState } returns mockk<PlaybackState>().also {
                every { it.state } answers { if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED }
            }
            every { c.sessionToken } returns token
        }
        rig.controllers = listOf(music)
        assertTrue(rig.pauser.pause())

        playing = false
        rig.pauser.resume() // PAUSED but play() fails: retry once, then forget the target
        assertEquals(2, rig.resumeCalls.size)

        val callsAfterGiveUp = rig.resumeCalls.size
        rig.pauser.resume()
        assertEquals(callsAfterGiveUp, rig.resumeCalls.size)
    }

    @Test fun `pause on an already-paused remembered session succeeds without re-pausing`() {
        val rig = Rig()
        var playing = true
        val token: MediaSession.Token = mockk()
        val music = mockk<MediaController>().also { c ->
            every { c.packageName } returns "com.music"
            every { c.playbackState } returns mockk<PlaybackState>().also {
                every { it.state } answers { if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED }
            }
            every { c.sessionToken } returns token
        }
        rig.controllers = listOf(music)
        assertTrue(rig.pauser.pause())
        assertEquals(1, rig.pauseCalls.size)

        playing = false
        assertTrue(rig.pauser.pause())
        assertEquals(1, rig.pauseCalls.size)

        // ...and the remembered pause still resumes.
        rig.pauser.resume()
        assertEquals(listOf("com.music"), rig.resumeCalls)
    }

    @Test fun `resume gives up after one failed play and forgets the target`() {
        // Direct transport: the real sendResume drives the strict TransportControls mock, so a
        // throwing play() proves the fail-soft path instead of the Rig's recording lambda.
        val rig = Rig(directTransport = true)
        rig.pauser.retryDelayMs = 0L
        rig.pauser.maxResumeAttempts = 1
        val controls = mockk<MediaController.TransportControls>()
        every { controls.pause() } just Runs
        every { controls.play() } throws SecurityException("play denied")
        var playing = true
        val token: MediaSession.Token = mockk()
        val music = mockk<MediaController>().also { c ->
            every { c.packageName } returns "com.music"
            every { c.playbackState } returns mockk<PlaybackState>().also {
                every { it.state } answers { if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED }
            }
            every { c.sessionToken } returns token
            every { c.transportControls } returns controls
        }
        rig.controllers = listOf(music)
        assertTrue(rig.pauser.pause())

        // Production's runCatching fail-soft: exactly one play attempt, then the stale target
        // is forgotten instead of retried forever.
        playing = false
        rig.pauser.resume()
        verify(exactly = 1) { controls.play() }

        rig.pauser.resume()
        verify(exactly = 1) { controls.play() }
    }

    @Test fun `resume forgets a matching session that reports stopped`() {
        val rig = Rig()
        val token: MediaSession.Token = mockk()
        var playing = true
        val music = mockk<MediaController>().also { c ->
            every { c.packageName } returns "com.music"
            every { c.playbackState } returns mockk<PlaybackState>().also {
                every { it.state } answers { if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_STOPPED }
            }
            every { c.sessionToken } returns token
        }
        rig.controllers = listOf(music)
        assertTrue(rig.pauser.pause())

        // STOPPED is settled like PAUSED-but-gone: no play() into a dead player, memory cleared.
        playing = false
        rig.pauser.resume()
        assertTrue(rig.resumeCalls.isEmpty())

        rig.pauser.resume()
        assertTrue(rig.resumeCalls.isEmpty())
    }

    @Test fun `a superseding pause cancels the pending resume retry`() = runTest {
        val rig = Rig()
        rig.pauser.retryDelayMs = 1_000L
        rig.pauser.maxResumeAttempts = 5
        // Injectable seam: the retry lands on the test scheduler, so virtual time — not a
        // wall-clock sleep — proves the stale retry never fires.
        rig.pauser.scope = backgroundScope
        var playing = true
        val token: MediaSession.Token = mockk()
        val music = mockk<MediaController>().also { c ->
            every { c.packageName } returns "com.music"
            every { c.playbackState } returns mockk<PlaybackState>().also {
                every { it.state } answers { if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED }
            }
            every { c.sessionToken } returns token
        }
        rig.controllers = listOf(music)
        assertTrue(rig.pauser.pause())
        assertEquals(1, rig.pauseCalls.size)

        rig.pauser.resume() // still PLAYING: first attempt runs now, the retry parks on delay
        runCurrent()
        assertTrue(rig.resumeCalls.isEmpty())
        assertTrue(rig.pauser.pause()) // supersedes the pending retry at entry
        assertEquals(2, rig.pauseCalls.size)
        advanceTimeBy(60_000L)
        runCurrent()
        assertTrue("stale retry must not resume", rig.resumeCalls.isEmpty())

        playing = false
        rig.pauser.resume()
        assertEquals(listOf("com.music"), rig.resumeCalls)
    }
}
