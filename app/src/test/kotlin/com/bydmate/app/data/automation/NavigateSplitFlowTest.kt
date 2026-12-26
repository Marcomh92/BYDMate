package com.bydmate.app.data.automation

import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.split.SplitPair
import com.bydmate.app.split.SplitSide
import com.bydmate.app.util.AppStrings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Robolectric: the reasons come from the app strings, the Russian texts below are the real ones.
@OptIn(ExperimentalCoroutinesApi::class) // testScheduler.currentTime in the bounded-restore tests
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class NavigateSplitFlowTest {

    private val pair = SplitPair("ru.yandex.yandexnavi", "com.byd.music", SplitSide.LEFT)

    private fun lang(tag: String) = LocalePreferences(ApplicationProvider.getApplicationContext()).setLanguage(tag)

    init {
        lang("ru")
    }

    @After fun restoreLanguage() = lang("ru")

    /**
     * Fake car: the «Поехали» button appears [buttonAfterMs] of waiting after the intent and
     * disappears [goneAfterMs] after the click, both measured on the fake clock the flow drives
     * through [NavigateSplitFlow.Env.wait].
     */
    private class FakeEnv(
        val pair: SplitPair? = null,
        val buttonAfterMs: Long? = 0L,
        val goneAfterMs: Long? = 500L,
        val sendResult: DispatchResult = DispatchResult(true),
        /** A preview from an earlier command is on screen before the intent goes out. */
        val visibleBeforeSend: Boolean = false,
        /** How long that old preview stays after the intent; null = it never leaves. */
        val staleHoldMs: Long? = 0L,
    ) : NavigateSplitFlow.Env {
        /** The fake clock throws cancellation on this wait (1-based); null = never. */
        var cancelOnWait: Int? = null
        var waits = 0
        var a11y = true
        var clickWorks = true
        var restoreFailure: String? = null
        /** How long [restoreSplit] suspends before answering; 0 = immediate. */
        var restoreSuspendMs = 0L
        /** Cancellation lands while [exitSplit] is tearing the split down. */
        var exitThrowsCancellation = false
        /** Completed when [restoreSplit] is entered, so cancellation tests can race it. */
        val restoreEntered = CompletableDeferred<Unit>()

        var elapsed = 0L
        var sentAt = 0L
        var sent = 0
        var exits = 0
        var restores = 0
        var clicks = 0
        var clickedAt: Long? = null
        val log = mutableListOf<String>()

        override fun activeSplitPair(): SplitPair? = pair
        override suspend fun exitSplit(): Boolean {
            exits++
            if (exitThrowsCancellation) throw CancellationException("voice session stopped")
            return true
        }

        override suspend fun restoreSplit(pair: SplitPair): String? {
            restores++
            restoreEntered.complete(Unit)
            if (restoreSuspendMs > 0L) delay(restoreSuspendMs)
            return restoreFailure
        }

        override suspend fun sendIntent(): DispatchResult {
            if (sent == 0) sentAt = elapsed
            sent++
            return sendResult
        }

        override fun a11yConnected(): Boolean = a11y

        override fun goButtonVisible(): Boolean {
            if (sent == 0) return visibleBeforeSend
            val sinceSend = elapsed - sentAt
            if (visibleBeforeSend) {
                val hold = staleHoldMs ?: return true
                if (sinceSend < hold) return true
            }
            val appearsAt = buttonAfterMs ?: return false
            if (sinceSend < appearsAt) return false
            val clicked = clickedAt ?: return true
            val gone = goneAfterMs ?: return true
            return elapsed < clicked + gone
        }

        override fun clickGo(): Boolean {
            clicks++
            if (clickWorks) clickedAt = elapsed
            return clickWorks
        }

        override suspend fun wait(ms: Long) {
            waits++
            // The cancelling wait still consumes its slice: cancellation lands at its end.
            if (waits == cancelOnWait) {
                elapsed += ms
                throw CancellationException("voice session stopped")
            }
            elapsed += ms
        }

        /** The fake clock is [elapsed] itself, so deadline tests set epoch deadlines from 0. */
        override fun nowMs(): Long = elapsed

        override fun log(line: String) {
            log += line
        }

        private val strings = AppStrings(ApplicationProvider.getApplicationContext())

        override fun text(id: Int, vararg args: Any): String = strings.get(id, *args)
    }

    @Test
    fun `split active and go true - exit, send, wait, click, restore`() = runTest {
        val env = FakeEnv(pair = pair, buttonAfterMs = 1_000L)

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = true)

        assertTrue(result.success)
        assertEquals("маршрут построен, сплит восстановлен", result.reason)
        assertEquals(1, env.exits)
        assertEquals(1, env.sent)
        assertEquals(1, env.clicks)
        assertEquals(1, env.restores)
        assertTrue(env.log.any { it.startsWith("navigate split: pair=") && it.endsWith("exit=ok") })
        assertTrue(env.log.any { it == "auto-go: go=true button seen after 1000ms" })
        assertTrue(env.log.any { it.startsWith("auto-go: click=ok gone_after=") })
        assertTrue(env.log.contains("navigate split: restore=ok"))
    }

    @Test
    fun `split active and the button never shows - the pair still comes back`() = runTest {
        val env = FakeEnv(pair = pair, buttonAfterMs = null)

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = true)

        assertFalse(result.success)
        assertEquals("кнопка Поехали не найдена за 20 с, сплит восстановлен", result.reason)
        assertEquals(1, env.restores)
        assertEquals(0, env.clicks)
        assertTrue(env.log.contains("auto-go: button not found in 20000ms"))
    }

    @Test
    fun `no split and go false - nothing but the intent`() = runTest {
        val env = FakeEnv(pair = null)

        val result = NavigateSplitFlow(env).run(go = false, autoGoSupported = true)

        assertTrue(result.success)
        assertEquals(1, env.sent)
        assertEquals(0, env.exits)
        assertEquals(0, env.restores)
        assertEquals(0, env.clicks)
    }

    @Test
    fun `2gis with go true - the intent goes out, nothing is pressed`() = runTest {
        val env = FakeEnv(pair = null)

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = false)

        assertTrue(result.success)
        assertEquals(1, env.sent)
        assertEquals(0, env.clicks)
        assertTrue(env.log.contains("auto-go: 2gis не поддерживается"))
    }

    @Test
    fun `no split and go true - waits for the route screen and presses it`() = runTest {
        val env = FakeEnv(pair = null, buttonAfterMs = 1_500L)

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = true)

        assertTrue(result.success)
        assertEquals(1, env.clicks)
        assertEquals(0, env.restores)
    }

    @Test
    fun `accessibility service off - honest verdict, no silent 20 second wait`() = runTest {
        val env = FakeEnv(pair = null).apply { a11y = false }

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = true)

        assertFalse(result.success)
        assertEquals(
            "не удалось проверить маршрут: служба специальных возможностей выключена",
            result.reason,
        )
        assertEquals(0, env.clicks)
    }

    @Test
    fun `a click that leaves the button on screen is not guidance`() = runTest {
        val env = FakeEnv(pair = null, goneAfterMs = null)

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = true)

        assertFalse(result.success)
        assertEquals("нажал Поехали, но ведение не началось", result.reason)
        assertTrue(env.log.any { it == "auto-go: click=ok gone_after=-" })
    }

    @Test
    fun `a click that does not land - honest verdict`() = runTest {
        val env = FakeEnv(pair = null).apply { clickWorks = false }

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = true)

        assertFalse(result.success)
        assertEquals("не получилось нажать Поехали", result.reason)
    }

    @Test
    fun `a failed intent restores the split and reports the intent failure`() = runTest {
        val env = FakeEnv(pair = pair, sendResult = DispatchResult(false, "Навигатор не установлен"))

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = true)

        assertFalse(result.success)
        assertEquals("Навигатор не установлен", result.reason)
        assertEquals(1, env.restores)
        assertEquals(0, env.clicks)
    }

    @Test
    fun `a split that does not come back is named in the verdict`() = runTest {
        val env = FakeEnv(pair = pair).apply { restoreFailure = "не удалось запустить окна" }

        val result = NavigateSplitFlow(env).run(go = false, autoGoSupported = true)

        assertFalse(result.success)
        assertEquals("сплит не восстановлен: не удалось запустить окна", result.reason)
    }

    @Test
    fun `cancelled while waiting for the route - the pair still comes back`() = runTest {
        val env = FakeEnv(pair = pair, buttonAfterMs = 5_000L).apply { cancelOnWait = 4 }

        val thrown = runCatching { NavigateSplitFlow(env).run(go = true, autoGoSupported = true) }
            .exceptionOrNull()

        assertTrue(thrown is CancellationException)
        assertEquals(1, env.restores)
        assertEquals(0, env.clicks)
        assertTrue(env.log.contains("navigate split: cancelled, restoring the pair"))
    }

    @Test
    fun `an old preview on screen - the click waits for it to give way to the new route`() = runTest {
        val env = FakeEnv(pair = null, visibleBeforeSend = true, staleHoldMs = 1_000L, buttonAfterMs = 2_000L)

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = true)

        assertTrue(result.success)
        assertEquals(1, env.clicks)
        assertTrue(env.clickedAt!! >= 2_000L)
        assertTrue(env.log.contains("auto-go: preview already on screen before the intent"))
        assertTrue(env.log.contains("auto-go: stale preview gone after 1000ms"))
    }

    @Test
    fun `an old preview that never leaves is not pressed`() = runTest {
        val env = FakeEnv(pair = pair, visibleBeforeSend = true, staleHoldMs = null)

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = true)

        assertFalse(result.success)
        assertEquals(
            "на экране уже был маршрут, новый не отличить: нажмите Поехали сами, сплит восстановлен",
            result.reason,
        )
        assertEquals(0, env.clicks)
        assertEquals(1, env.restores)
        assertTrue(env.log.contains("auto-go: stale preview still on screen after 5000ms"))
    }

    // Google Maps replaces a preview in place: with staleSettle the old button never leaving is
    // not a failure, the press waits for the replacement or for the settle time.
    @Test
    fun `stale settle presses once the preview is replaced or has settled`() = runTest {
        listOf(1_000L to 1_000L, Long.MAX_VALUE to 3_500L).forEach { (replacedAt, expectedPress) ->
            val env = FakeEnv(visibleBeforeSend = true, staleHoldMs = null)
            val cfg = NavigateSplitFlow.Config(
                staleSettle = NavigateSplitFlow.StaleSettle(3_500L) { env.elapsed >= replacedAt },
            )

            NavigateSplitFlow(env, cfg).run(go = true, autoGoSupported = true)

            assertEquals(1, env.clicks)
            assertEquals(expectedPress, env.clickedAt)
        }
    }

    @Test
    fun `stale settle cut short by the deadline does not press the old preview`() = runTest {
        val env = FakeEnv(visibleBeforeSend = true, staleHoldMs = null)
        val cfg = NavigateSplitFlow.Config(
            deadlineMs = 2_000L,
            staleSettle = NavigateSplitFlow.StaleSettle(3_500L) { false },
        )

        val result = NavigateSplitFlow(env, cfg).run(go = true, autoGoSupported = true)

        assertFalse(result.success)
        assertEquals(0, env.clicks)
    }

    @Test
    fun `an unchanged preview is not pressed after the settle when it is not accepted`() = runTest {
        val env = FakeEnv(visibleBeforeSend = true, staleHoldMs = null)
        val cfg = NavigateSplitFlow.Config(
            staleSettle = NavigateSplitFlow.StaleSettle(3_500L, acceptsUnchanged = false) { false },
        )

        val result = NavigateSplitFlow(env, cfg).run(go = true, autoGoSupported = true)

        assertFalse(result.success)
        assertEquals(0, env.clicks)
        assertEquals(3_500L, env.elapsed)
    }

    @Test
    fun `a held button is not pressed until the hold is released`() = runTest {
        val env = FakeEnv()
        val cfg = NavigateSplitFlow.Config(isButtonHeld = { env.elapsed < 2_000L })

        val result = NavigateSplitFlow(env, cfg).run(go = true, autoGoSupported = true)

        assertTrue(result.success)
        assertEquals(2_000L, env.clickedAt)
    }

    @Test
    fun `a route failure and a split that does not come back are both named`() = runTest {
        val env = FakeEnv(pair = pair, buttonAfterMs = null).apply { restoreFailure = "не удалось запустить окна" }

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = true)

        assertEquals("кнопка Поехали не найдена за 20 с; сплит не восстановлен: не удалось запустить окна", result.reason)
    }

    @Test
    fun `every reason follows the app language`() = runTest {
        lang("en")
        suspend fun reason(env: FakeEnv, cfg: NavigateSplitFlow.Config = NavigateSplitFlow.Config()) =
            NavigateSplitFlow(env, cfg).run(go = true, autoGoSupported = true).reason!!

        val reasons = listOf(
            reason(FakeEnv(pair = pair, buttonAfterMs = 1_000L)),
            reason(FakeEnv(pair = pair, buttonAfterMs = null)),
            reason(FakeEnv(pair = pair, buttonAfterMs = null).apply { restoreFailure = "Failed to launch split screen" }),
            reason(FakeEnv(pair = null).apply { a11y = false }),
            reason(FakeEnv(pair = null).apply { clickWorks = false }),
            reason(FakeEnv(pair = null, goneAfterMs = null)),
            reason(FakeEnv(pair = pair, visibleBeforeSend = true, staleHoldMs = null)),
            // Bounded-restore timeout: 750 ms settle + 1000 ms restore delay leave 3250 ms
            // of the 5000 ms deadline (goneAfterMs = 0 keeps the press readback waitless).
            reason(
                FakeEnv(pair = pair, goneAfterMs = 0L).apply { restoreSuspendMs = 60_000L },
                NavigateSplitFlow.Config(deadlineMs = 5_000L),
            ),
        )

        assertEquals("route built, split screen restored", reasons[0])
        assertEquals("Go button not found in 20 s, split screen restored", reasons[1])
        assertEquals("split screen not restored: did not finish within 3250 ms", reasons[7])
        reasons.forEach { assertFalse(it, it.any { c -> c in 'Ѐ'..'ӿ' }) }
    }

    // U3: the NavigationOutcome of the sent intent survives every verdict copy the flow
    // builds — success, route-screen failure, split-restore failure and the no-pair copy —
    // so the caller's commit gate still sees the provider/destination it launched.
    private val nav = NavigationOutcome(
        providerId = "yandex",
        mode = NavigationMode.ROUTE,
        destination = "Depot",
        destinationLat = 55.75,
        destinationLon = 37.61,
        waypoints = listOf("Home"),
    )

    @Test
    fun `split active - the sent navigation survives the success verdict`() = runTest {
        val env = FakeEnv(pair = pair, sendResult = DispatchResult(true, navigation = nav))

        val result = NavigateSplitFlow(env).run(go = false, autoGoSupported = true)

        assertTrue(result.success)
        assertEquals(nav, result.navigation)
    }

    @Test
    fun `split active - the navigation survives a route-screen failure verdict`() = runTest {
        val env = FakeEnv(pair = pair, buttonAfterMs = null, sendResult = DispatchResult(true, navigation = nav))

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = true)

        assertFalse(result.success)
        assertEquals(nav, result.navigation)
    }

    @Test
    fun `split active - the navigation survives a split-restore failure verdict`() = runTest {
        val env = FakeEnv(pair = pair, sendResult = DispatchResult(true, navigation = nav))
            .apply { restoreFailure = "не удалось запустить окна" }

        val result = NavigateSplitFlow(env).run(go = false, autoGoSupported = true)

        assertFalse(result.success)
        assertEquals(nav, result.navigation)
    }

    @Test
    fun `no split - the navigation survives the route-failure copy`() = runTest {
        val env = FakeEnv(pair = null, sendResult = DispatchResult(true, navigation = nav))
            .apply { a11y = false }

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = true)

        assertFalse(result.success)
        assertEquals(nav, result.navigation)
    }

    // The native flow is bounded by the tool deadline: with no split pair there is no reserve,
    // so the button wait takes the whole remaining budget and stops at the deadline.
    @Test
    fun `deadline clamps the button wait when no split pair is active`() = runTest {
        val env = FakeEnv(pair = null, buttonAfterMs = null)
        val cfg = NavigateSplitFlow.Config(deadlineMs = 5_000L)

        val result = NavigateSplitFlow(env, cfg).run(go = true, autoGoSupported = true)

        assertFalse(result.success)
        assertEquals("кнопка Поехали не найдена за 5 с", result.reason)
        assertTrue(env.log.contains("auto-go: button not found in 5000ms"))
        assertEquals(5_000L, env.elapsed)
    }

    // With a split pair the restore reserve is kept free: route waits stop 3 s before the
    // deadline so the restore delay and the restore itself still run before it.
    @Test
    fun `split pair reserve keeps restore time free before the deadline`() = runTest {
        val env = FakeEnv(pair = pair, buttonAfterMs = null)
        val cfg = NavigateSplitFlow.Config(deadlineMs = 5_000L)

        val result = NavigateSplitFlow(env, cfg).run(go = true, autoGoSupported = true)

        assertFalse(result.success)
        assertEquals("кнопка Поехали не найдена за 2 с, сплит восстановлен", result.reason)
        // 1250 ms: the 750 ms post-exit settle already spent part of the 2000 ms action budget.
        assertTrue(env.log.contains("auto-go: button not found in 1250ms"))
        assertEquals(1, env.restores)
        assertTrue(
            "restore finished inside the tool deadline, elapsed=${env.elapsed}",
            env.elapsed in 2_001L..5_000L,
        )
    }

    // The stale-preview wait is clamped by the same remaining budget, not its full 5 s.
    @Test
    fun `deadline clamps the stale preview clear`() = runTest {
        val env = FakeEnv(pair = null, visibleBeforeSend = true, staleHoldMs = null)
        val cfg = NavigateSplitFlow.Config(deadlineMs = 2_000L)

        val result = NavigateSplitFlow(env, cfg).run(go = true, autoGoSupported = true)

        assertFalse(result.success)
        assertEquals(0, env.clicks)
        assertEquals(2_000L, env.elapsed)
        assertTrue(env.log.contains("auto-go: stale preview still on screen after 2000ms"))
    }

    // An exhausted budget breaks the wait loop immediately and still classifies as the
    // button timeout, formatted as at least 1 s rather than 0 s.
    @Test
    fun `exact zero budget formats the button timeout as one second`() = runTest {
        val env = FakeEnv(pair = null, buttonAfterMs = null)
        val cfg = NavigateSplitFlow.Config(deadlineMs = env.nowMs())

        val result = NavigateSplitFlow(env, cfg).run(go = true, autoGoSupported = true)

        assertFalse(result.success)
        assertEquals("кнопка Поехали не найдена за 1 с", result.reason)
        assertEquals(0L, env.elapsed)
        assertTrue(env.log.contains("auto-go: button not found in 0ms"))
    }

    // The press timestamp anchors the caller's confirmation window: it is the fake clock at
    // the successful click, reported exactly once.
    @Test
    fun `onGoPressed reports the press timestamp on a successful click`() = runTest {
        val env = FakeEnv(pair = null, buttonAfterMs = 1_000L)
        val pressedAt = mutableListOf<Long>()
        val cfg = NavigateSplitFlow.Config(onGoPressed = { pressedAt += it })

        val result = NavigateSplitFlow(env, cfg).run(go = true, autoGoSupported = true)

        assertTrue(result.success)
        assertEquals(listOf(env.clickedAt), pressedAt)
    }

    @Test
    fun `onGoPressed is not reported when the click does not land`() = runTest {
        val env = FakeEnv(pair = null).apply { clickWorks = false }
        val pressedAt = mutableListOf<Long>()
        val cfg = NavigateSplitFlow.Config(onGoPressed = { pressedAt += it })

        val result = NavigateSplitFlow(env, cfg).run(go = true, autoGoSupported = true)

        assertFalse(result.success)
        assertTrue("no press happened, nothing to anchor: $pressedAt", pressedAt.isEmpty())
    }

    @Test
    fun `failed intent with a split that does not come back keeps the sent navigation`() = runTest {
        val env = FakeEnv(
            pair = pair,
            sendResult = DispatchResult(false, "Навигатор не установлен", navigation = nav),
        ).apply { restoreFailure = "не удалось запустить окна" }

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = true)

        assertFalse(result.success)
        assertEquals(nav, result.navigation)
    }

    // Bounded restore: with a deadline set, a restore hanging past the
    // remaining time is cut off at the deadline as one localized timeout failure.
    // Timeline: 750 ms settle + 1000 ms restore delay leave 3250 ms of the 5000 ms deadline.
    @Test
    fun `deadline bounds a restore that hangs past the remaining time`() = runTest {
        val env = FakeEnv(pair = pair).apply { restoreSuspendMs = 60_000L }
        val cfg = NavigateSplitFlow.Config(deadlineMs = 5_000L)

        val result = NavigateSplitFlow(env, cfg).run(go = false, autoGoSupported = true)

        assertFalse(result.success)
        assertEquals("сплит не восстановлен: не уложилось в 3250 мс", result.reason)
        assertEquals(1, env.restores)
        assertTrue(env.log.contains("navigate split: restore=timeout after 3250ms"))
        assertEquals("the timeout fires at the remaining budget, not after the hanging restore", 3_250L, testScheduler.currentTime)
    }

    // The fake clock already sits past the deadline when the restore is reached
    // (remaining = 1000 - 2000 = -1000): the restore is still started and awaited for a
    // 1 ms kick; the hanging await is cancelled at the kick and reported as the timeout.
    @Test
    fun `exhausted deadline still starts the restore and times out after the kick`() = runTest {
        val env = FakeEnv(pair = pair).apply {
            elapsed = 2_000L
            restoreSuspendMs = 60_000L
        }
        val cfg = NavigateSplitFlow.Config(deadlineMs = 1_000L)

        val result = NavigateSplitFlow(env, cfg).run(go = false, autoGoSupported = true)

        assertFalse(result.success)
        assertEquals("сплит не восстановлен: не уложилось в 1 мс", result.reason)
        assertEquals("the restore is entered once even with no budget left", 1, env.restores)
        assertTrue(env.log.contains("navigate split: restore=timeout after 1ms"))
        assertEquals("the kick expires after 1 ms, not after the hanging restore", 1L, testScheduler.currentTime)
    }

    // A restore answering synchronously inside the exhausted-budget kick reports its own
    // success instead of the timeout.
    @Test
    fun `synchronous restore success on an exhausted budget reports its result`() = runTest {
        val env = FakeEnv(pair = pair).apply { elapsed = 2_000L }
        val cfg = NavigateSplitFlow.Config(deadlineMs = 1_000L)

        val result = NavigateSplitFlow(env, cfg).run(go = false, autoGoSupported = true)

        assertTrue(result.success)
        assertEquals("маршрут построен, сплит восстановлен", result.reason)
        assertEquals(1, env.restores)
        assertTrue(env.log.contains("navigate split: restore=ok"))
        assertFalse(env.log.any { it.contains("restore=timeout") })
        assertEquals("a synchronous answer needs no virtual time", 0L, testScheduler.currentTime)
    }

    @Test
    fun `synchronous restore failure on an exhausted budget is still reported`() = runTest {
        val env = FakeEnv(pair = pair).apply {
            elapsed = 2_000L
            restoreFailure = "не удалось запустить окна"
        }
        val cfg = NavigateSplitFlow.Config(deadlineMs = 1_000L)

        val result = NavigateSplitFlow(env, cfg).run(go = false, autoGoSupported = true)

        assertFalse(result.success)
        assertEquals("сплит не восстановлен: не удалось запустить окна", result.reason)
        assertEquals(1, env.restores)
        assertTrue(env.log.contains("navigate split: restore=fail не удалось запустить окна"))
        assertFalse(env.log.any { it.contains("restore=timeout") })
        assertEquals("a synchronous answer needs no virtual time", 0L, testScheduler.currentTime)
    }

    @Test
    fun `restore finishing within the remaining time succeeds`() = runTest {
        val env = FakeEnv(pair = pair).apply { restoreSuspendMs = 500L }
        val cfg = NavigateSplitFlow.Config(deadlineMs = 5_000L)

        val result = NavigateSplitFlow(env, cfg).run(go = false, autoGoSupported = true)

        assertTrue(result.success)
        assertEquals("маршрут построен, сплит восстановлен", result.reason)
        assertEquals(1, env.restores)
        assertTrue(env.log.contains("navigate split: restore=ok"))
        assertEquals("the restore completes at its own delay, before the 3250 ms bound", 500L, testScheduler.currentTime)
    }

    @Test
    fun `no deadline still awaits a slow restore in full`() = runTest {
        val env = FakeEnv(pair = pair).apply { restoreSuspendMs = 9_000L }

        val result = NavigateSplitFlow(env).run(go = false, autoGoSupported = true)

        assertTrue(result.success)
        assertEquals("маршрут построен, сплит восстановлен", result.reason)
        assertEquals(1, env.restores)
        assertFalse(env.log.any { it.contains("restore=timeout") })
        assertEquals("the await takes the restore's full slow duration", 9_000L, testScheduler.currentTime)
    }

    @Test
    fun `no deadline does not wait for a hanging restore forever`() = runTest {
        val env = FakeEnv(pair = pair).apply { restoreSuspendMs = 60_000L }

        val result = NavigateSplitFlow(env).run(go = false, autoGoSupported = true)

        assertFalse(result.success)
        assertEquals("сплит не восстановлен: не уложилось в 10000 мс", result.reason)
        assertEquals(10_000L, testScheduler.currentTime)
    }

    // A route sent while DiLink still relaunches is lost: the deadline shortens neither wait.
    @Test
    fun `the settle and the retry delay are never shortened by the deadline`() = runTest {
        val env = FakeEnv(pair = pair, sendResult = DispatchResult(false, "x", errorCode = "failed"))
        val cfg = NavigateSplitFlow.Config(deadlineMs = 100L)

        NavigateSplitFlow(env, cfg).run(go = false, autoGoSupported = true)

        assertEquals("first send after the 750 ms settle", 750L, env.sentAt)
        assertEquals(2, env.sent)
        assertEquals("settle plus the 600 ms retry delay", 1_350L, env.elapsed)
    }

    // Parent cancellation while the bounded restore is suspended must surface as
    // CancellationException, never as a timeout failure verdict.
    @Test
    fun `parent cancellation during restore propagates instead of becoming a timeout`() = runTest {
        val env = FakeEnv(pair = pair).apply { restoreSuspendMs = 60_000L }
        val cfg = NavigateSplitFlow.Config(deadlineMs = 5_000L)
        val running = async { NavigateSplitFlow(env, cfg).run(go = false, autoGoSupported = true) }
        env.restoreEntered.await()

        running.cancel()
        val thrown = runCatching { running.await() }.exceptionOrNull()

        assertTrue(thrown is CancellationException)
        assertFalse("parent cancellation is not the restore timeout surfacing", thrown is TimeoutCancellationException)
        assertEquals(1, env.restores)
        assertFalse(env.log.any { it.contains("restore=timeout") })
    }

    // Cancellation landing at the deadline: the NonCancellable catch runs the same bounded
    // restore, which starts the hanging restore for a 1 ms kick, times it out and rethrows.
    // Timeline: 750 ms settle + 250 ms button poll consume the 1000 ms deadline, then cancel.
    @Test
    fun `cancelled with an exhausted budget still kicks the restore and does not hang`() = runTest {
        val env = FakeEnv(pair = pair, buttonAfterMs = 5_000L).apply {
            cancelOnWait = 2
            restoreSuspendMs = 60_000L
        }
        val cfg = NavigateSplitFlow.Config(deadlineMs = 1_000L, restoreReserveMs = 0L)

        val thrown = runCatching { NavigateSplitFlow(env, cfg).run(go = true, autoGoSupported = true) }
            .exceptionOrNull()

        assertTrue(thrown is CancellationException)
        assertFalse("the propagated cancellation is not the restore timeout", thrown is TimeoutCancellationException)
        assertEquals("the restore is entered once even on the cancellation path", 1, env.restores)
        assertEquals(0, env.clicks)
        assertTrue(env.log.contains("navigate split: cancelled, restoring the pair"))
        assertTrue(env.log.contains("navigate split: restore=timeout after 1ms"))
        assertEquals("the kick expires after 1 ms, so the catch path cannot hang", 1L, testScheduler.currentTime)
    }

    // Cancellation lands during the split exit with the clock already past the deadline:
    // the NonCancellable catch restore sees negative remaining and still starts the
    // best-effort kick instead of leaving the exited split down.
    @Test
    fun `cancelled during split exit past the deadline still kicks the restore`() = runTest {
        val env = FakeEnv(pair = pair).apply {
            elapsed = 2_000L
            exitThrowsCancellation = true
            restoreSuspendMs = 60_000L
        }
        val cfg = NavigateSplitFlow.Config(deadlineMs = 1_000L)

        val thrown = runCatching { NavigateSplitFlow(env, cfg).run(go = true, autoGoSupported = true) }
            .exceptionOrNull()

        assertTrue(thrown is CancellationException)
        assertFalse("the propagated cancellation is not the restore timeout", thrown is TimeoutCancellationException)
        assertEquals(1, env.exits)
        assertEquals(0, env.sent)
        assertEquals("the restore is entered once even with negative remaining", 1, env.restores)
        assertTrue(env.log.contains("navigate split: cancelled, restoring the pair"))
        assertTrue(env.log.contains("navigate split: restore=timeout after 1ms"))
        assertEquals("the kick expires after 1 ms, so the catch path cannot hang", 1L, testScheduler.currentTime)
    }
}
