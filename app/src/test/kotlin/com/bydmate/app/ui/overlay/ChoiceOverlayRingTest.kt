package com.bydmate.app.ui.overlay

import com.bydmate.app.agent.choice.ChoiceClock
import com.bydmate.app.agent.choice.ChoiceOption
import com.bydmate.app.agent.choice.ChoiceOutcome
import com.bydmate.app.agent.choice.ChoicePresenter
import com.bydmate.app.agent.choice.ChoiceSelectionBridge
import com.bydmate.app.agent.choice.ChoiceSession
import com.bydmate.app.agent.choice.ChoiceSessionManager
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * U5 choice overlay upgrade: the ✕ close control is the shared [CountdownCloseButton], keyed by
 * the session id with [ChoiceSessionManager.TTL_MS], and the tap closes through the unchanged
 * cancel path. There is no compose-test dependency on the classpath, so the composable argument
 * wiring is pinned by a source scan (the same guard style as `ThemeColorGuardTest`), while the
 * TTL/keying/cancel contract it depends on is pinned behaviorally against [ChoiceSessionManager].
 *
 * Adversary notes: a changed TTL silently desyncs the ring from the session death; a non-unique
 * ring key restarts (or never restarts) the countdown on replacement; a stale ring timer must not
 * hide the replacement list; a double-tapped ✕ must not corrupt state; cancel must win over a
 * racing voice pick.
 */
class ChoiceOverlayRingTest {

    private var nowMs = 0L
    private lateinit var presenter: FakeChoicePresenter
    private lateinit var bridge: ChoiceSelectionBridge
    private lateinit var manager: ChoiceSessionManager

    @Before
    fun setUp() {
        nowMs = 0L
        presenter = FakeChoicePresenter()
        val clock = ChoiceClock { nowMs }
        bridge = ChoiceSelectionBridge(clock)
        manager = ChoiceSessionManager(presenter, clock, bridge)
    }

    @Test fun `choice ttl is sixty seconds`() {
        assertEquals(
            "the ring countdown and the session death must share one duration",
            60_000L,
            ChoiceSessionManager.TTL_MS,
        )
    }

    @Test fun `bridge ttl mirrors the session ttl`() {
        assertEquals(ChoiceSessionManager.TTL_MS, ChoiceSelectionBridge.TTL_MS)
    }

    @Test fun `replacement session gets a new id so the ring key restarts`() {
        val first = manager.present("poi", null, options("A"))
        val second = manager.present("poi", null, options("B"))

        assertTrue(
            "a replaced list must carry a new ring key, or the countdown never restarts",
            first.session.id != second.session.id,
        )
    }

    @Test fun `repeated current reads keep the session id so the ring does not restart spuriously`() {
        val presented = manager.present("poi", null, options("A"))

        assertEquals(presented.session.id, manager.current()?.id)
        assertEquals(presented.session.id, manager.current()?.id)
    }

    @Test fun `stale expiry for a replaced session hides nothing new`() {
        val first = manager.present("poi", null, options("A"))
        val second = manager.present("poi", null, options("B"))
        assertEquals(listOf(first.session.id), presenter.hidden)

        manager.onExpired(first.session.id)

        assertEquals(
            "a stale ring timer firing for the replaced list must not hide its replacement",
            listOf(first.session.id),
            presenter.hidden,
        )
        assertEquals(second.session, manager.current())
    }

    @Test fun `cancel hides the list once`() {
        val presented = manager.present("poi", null, options("A", "B"))

        assertTrue(manager.cancel())

        assertEquals(listOf(presented.session.id), presenter.hidden)
        assertNull(manager.current())
    }

    @Test fun `double cancel is a safe no-op`() {
        val presented = manager.present("poi", null, options("A"))

        assertTrue(manager.cancel())
        assertFalse("a second close tap must report that nothing was live", manager.cancel())

        assertEquals(listOf(presented.session.id), presenter.hidden)
    }

    @Test fun `cancel wins over a racing voice pick`() {
        manager.present("poi", null, options("A", "B"))

        assertTrue(manager.cancel())

        assertTrue(manager.resolveIndex(1) is ChoiceOutcome.Expired)
    }

    @Test fun `live pick still resolves after present`() {
        manager.present("poi", null, options("A", "B"))

        val outcome = manager.resolveIndex(2)

        assertTrue(outcome is ChoiceOutcome.Selected)
        assertEquals("B", (outcome as ChoiceOutcome.Selected).selection.label)
    }

    @Test fun `close control is the shared countdown ring`() {
        val source = choiceOverlaySource()

        assertTrue(
            "ChoiceOverlayContent must render CountdownCloseButton, not a bare close control",
            source.contains("CountdownCloseButton("),
        )
    }

    @Test fun `ring is keyed by the session id`() {
        val source = choiceOverlaySource()

        assertTrue(
            "the ring key must be the session id so a replacement restarts the countdown",
            RING_KEY_REGEX.containsMatchIn(source),
        )
    }

    @Test fun `ring uses the sixty-second choice ttl and the cancel tap`() {
        val source = choiceOverlaySource()

        assertTrue(
            "the ring countdown must be ChoiceSessionManager.TTL_MS",
            RING_TTL_REGEX.containsMatchIn(source),
        )
        assertTrue(
            "the ring tap must run the unchanged onCancel path",
            RING_CANCEL_REGEX.containsMatchIn(source),
        )
    }

    @Test fun `exactly one countdown ring in the choice card`() {
        val source = choiceOverlaySource()
        val rings = "CountdownCloseButton\\(".toRegex().findAll(source).count()

        assertEquals("a second ring (or a second close control) breaks the single-TTL design", 1, rings)
    }

    private fun options(vararg labels: String): List<ChoiceOption> =
        labels.mapIndexed { index, label -> ChoiceOption(id = "o${index + 1}", label = label) }

    private fun choiceOverlaySource(): String {
        val file = choiceOverlayFile()
        check(file.isFile) { "ChoiceOverlayContent.kt not found at ${file.path}" }
        return file.readText()
    }

    private fun choiceOverlayFile(): File {
        val root = listOf(
            File("src/main/kotlin/com/bydmate/app"),
            File("app/src/main/kotlin/com/bydmate/app"),
        ).firstOrNull { it.isDirectory }
            ?: error("Could not locate app source root from user.dir=${System.getProperty("user.dir")}")
        return root.resolve("ui/overlay/ChoiceOverlayContent.kt")
    }

    private class FakeChoicePresenter : ChoicePresenter {
        val shown = mutableListOf<ChoiceSession>()
        val hidden = mutableListOf<String>()

        override fun isAvailable(): Boolean = true

        override fun show(session: ChoiceSession): Boolean {
            shown += session
            return true
        }

        override fun hide(choiceId: String) {
            hidden += choiceId
        }
    }

    private companion object {
        val RING_KEY_REGEX = Regex("""ringKey\s*=\s*current\.id""")
        val RING_TTL_REGEX = Regex("""ttlMs\s*=\s*ChoiceSessionManager\.TTL_MS""")
        val RING_CANCEL_REGEX = Regex("""onClick\s*=\s*onCancel""")
    }
}

// Logic Verified: 60 s TTL pin (+ bridge mirror); ring-key restart on replace / stability on
// re-read; stale-expiry hide safety; cancel-once / double-cancel / cancel-vs-pick race; live pick
// intact; composable ring wiring pinned by source scan (shared button, session-id key, TTL_MS,
// onCancel, exactly one ring).
// Bugs Documented: none (no production defect found while writing these tests).
// Fakes Updated: none (local FakeChoicePresenter + fake ChoiceClock; no shared doubles touched).
// Review Status: not yet reviewed.
