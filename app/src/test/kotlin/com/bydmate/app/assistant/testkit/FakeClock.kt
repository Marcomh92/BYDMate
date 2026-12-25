package com.bydmate.app.assistant.testkit

import com.bydmate.app.assistant.ports.PhoneTimeSource
import com.bydmate.app.assistant.tools.ToolClock
import com.bydmate.app.phonelink.LinkClockSync
import java.time.ZoneId
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicLong

/**
 * Deterministic virtual clock for assistant v2 tests (P1-T0 kit).
 *
 * One instance backs one time base. Core/stage/trace code consumes clocks as `() -> Long`
 * lambdas (see `TurnRunner`'s monotonic `clock` and `wallClock`, `TurnTrace`, `PresentationLog`,
 * `SensitiveActionGate`), while the tool framework consumes a [ToolClock]. This class satisfies
 * both shapes:
 *
 * - Tools: pass the instance directly where a [ToolClock] is expected.
 * - `() -> Long` parameters: pass a method reference, e.g. `TurnRunner(..., clock = fake::nowMs)`.
 *
 * Use two instances when a test needs both time bases at once: one starting at `0` for monotonic
 * durations and deadlines, one starting at an epoch millisecond value for wall-clock timestamps.
 * Advance both together when the scenario moves simulated time forward.
 *
 * The clock never moves on its own: tests advance it explicitly, so ordering and elapsed-time
 * assertions are exact and repeatable. Thread-safe: production callbacks may arrive on the main
 * thread while a test coroutine advances time.
 *
 * @property startMs Initial value; `0` for a monotonic base, an epoch value for a wall base.
 */
class FakeClock(startMs: Long = 0L) : ToolClock {

    private val current = AtomicLong(startMs)

    /** The start value this clock was created (or last [reset]) with. */
    var startMs: Long = startMs
        private set

    /** Current virtual time in milliseconds. */
    override fun nowMs(): Long = current.get()

    /** Alias of [nowMs] for call sites that read more naturally with `now()`. */
    fun now(): Long = nowMs()

    /**
     * Moves time forward by [deltaMs] (must be >= 0).
     *
     * Backward movement is deliberately not offered here: production monotonic clocks never go
     * backwards, and a test that needs a backward jump (an NTP-style scenario) should say so
     * explicitly through [setNowMs].
     */
    fun advance(deltaMs: Long): FakeClock {
        require(deltaMs >= 0L) { "advance delta must not be negative: $deltaMs (use setNowMs for a backward jump)" }
        current.addAndGet(deltaMs)
        return this
    }

    /** Moves time forward by [deltaMs]; `+=` shorthand for [advance]. */
    operator fun plusAssign(deltaMs: Long) {
        advance(deltaMs)
    }

    /** Moves time forward to [targetMs]; [targetMs] must not be before the current value. */
    fun advanceTo(targetMs: Long): FakeClock {
        val currentValue = current.get()
        require(targetMs >= currentValue) {
            "advanceTo target $targetMs is before current time $currentValue (use setNowMs for a backward jump)"
        }
        current.set(targetMs)
        return this
    }

    /**
     * Sets the absolute time, freely forwards or backwards.
     *
     * Reserved for scenarios that model a wall clock stepping backwards; monotonic-clock tests
     * should use [advance]/[advanceTo] so a backwards jump cannot slip in unnoticed.
     */
    fun setNowMs(valueMs: Long): FakeClock {
        current.set(valueMs)
        return this
    }

    /** Resets the clock to [startMs] (default: the creation start) and returns it. */
    fun reset(startMs: Long = this.startMs): FakeClock {
        this.startMs = startMs
        current.set(startMs)
        return this
    }

    override fun toString(): String = "FakeClock(nowMs=${current.get()})"

    companion object {
        /** A monotonic base starting at `0`; only differences between readings are meaningful. */
        fun monotonic(startMs: Long = 0L): FakeClock = FakeClock(startMs)

        /** A wall-clock base starting at [epochMs]; readings are epoch milliseconds. */
        fun wall(epochMs: Long = DEFAULT_WALL_EPOCH_MS): FakeClock = FakeClock(epochMs)

        /** Fixed epoch default for wall clocks: 2024-01-01T00:00:00Z in milliseconds. */
        const val DEFAULT_WALL_EPOCH_MS: Long = 1_704_067_200_000L
    }
}

/**
 * Deterministic [PhoneTimeSource] for tests (D-4): the phone-aligned now and the calendar zone
 * come from the supplied suppliers, so advancing the backing wall [FakeClock] (or re-syncing a
 * [LinkClockSync]) moves the reported phone time exactly like production. The elapsed base
 * defaults to the phone-now supplier; pass a separate monotonic [FakeClock] when a scenario
 * needs elapsed durations independent of wall jumps.
 */
class FakePhoneTimeSource(
    private val phoneNow: () -> Long,
    private val zone: () -> ZoneId,
    private val elapsed: () -> Long = phoneNow,
) : PhoneTimeSource {

    override fun phoneNowMs(): Long = phoneNow()

    override fun elapsedRealtimeMs(): Long = elapsed()

    override fun calendarZone(): ZoneId = zone()

    companion object {
        /** A source whose phone now is [wall]'s reading and whose zone is fixed at [zone]. */
        fun of(wall: FakeClock, zone: ZoneId, elapsedClock: FakeClock? = null): FakePhoneTimeSource =
            FakePhoneTimeSource(
                phoneNow = { wall.nowMs() },
                zone = { zone },
                elapsed = { (elapsedClock ?: wall).nowMs() },
            )

        /** A source whose phone now is [wall]'s reading and whose zone is fixed at [zone]. */
        fun of(wall: FakeClock, zone: TimeZone, elapsedClock: FakeClock? = null): FakePhoneTimeSource =
            of(wall, ZoneId.of(zone.id), elapsedClock)

        /** A source over raw suppliers, for harnesses whose wall time is a mutable `var`. */
        fun of(phoneNow: () -> Long, zone: ZoneId): FakePhoneTimeSource =
            FakePhoneTimeSource(phoneNow = phoneNow, zone = { zone }, elapsed = phoneNow)

        /**
         * Mirrors the production `PhoneLinkModule` wiring over a [LinkClockSync]: phone now is
         * the synced offset applied to the local wall clock, and the zone is the phone's last
         * reported zone (system default before any sync).
         */
        fun overLinkClockSync(
            clockSync: LinkClockSync,
            elapsed: () -> Long = { clockSync.localNowMs() },
        ): FakePhoneTimeSource = FakePhoneTimeSource(
            phoneNow = { clockSync.phoneNowMs() },
            zone = {
                clockSync.phoneTz()
                    ?.let { tz -> runCatching { ZoneId.of(tz) }.getOrNull() }
                    ?: ZoneId.systemDefault()
            },
            elapsed = elapsed,
        )
    }
}
