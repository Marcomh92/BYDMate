package com.bydmate.app.agent.cards

import com.bydmate.app.agent.SessionSurfaceLease
import com.bydmate.app.agent.call.CallOutcome
import com.bydmate.app.agent.call.CallStarter
import com.bydmate.app.agent.call.CallStarterResolver
import com.bydmate.app.agent.call.ContactCallDispatcher
import com.bydmate.app.agent.call.PlaceCallDispatcher
import com.bydmate.app.agent.choice.ChoiceClock
import com.bydmate.app.agent.place.PlaceCandidateStore
import io.mockk.every
import io.mockk.mockk

/** Counting dial starter for arbiter/gate tests: proves publish/queue paths never dial. */
class TestCountingCallStarter(var outcome: CallOutcome = CallOutcome.Started) : CallStarter {
    val calls = mutableListOf<String>()

    override suspend fun start(normalizedNumber: String): CallOutcome {
        calls += normalizedNumber
        return outcome
    }
}

/** The real dispatchers an arbiter needs, sharing one lease and one counting starter. */
class TestCardDispatchers(
    val placeCalls: PlaceCallDispatcher,
    val contactCalls: ContactCallDispatcher,
    val starter: TestCountingCallStarter,
)

/**
 * Builds real [PlaceCallDispatcher]/[ContactCallDispatcher] instances whose refs start empty
 * (non-call cards never consult them) and whose `nowMs` seam is pinned to [nowMs].
 */
fun testCardDispatchers(
    lease: SessionSurfaceLease,
    nowMs: () -> Long = { 0L },
    starter: TestCountingCallStarter = TestCountingCallStarter(),
): TestCardDispatchers {
    val resolver = mockk<CallStarterResolver>()
    every { resolver.resolve() } returns starter
    val placeCalls = PlaceCallDispatcher(resolver, PlaceCandidateStore()).also {
        it.nowMs = nowMs
        it.injectSurfaceLease(lease)
    }
    val contactCalls = ContactCallDispatcher(resolver).also {
        it.nowMs = nowMs
        it.injectSurfaceLease(lease)
    }
    return TestCardDispatchers(placeCalls, contactCalls, starter)
}

/**
 * Builds a real [CardSurfaceArbiter] over [lease] (a fresh fixed-clock lease when omitted) with
 * real dispatchers, so broker queue/lease/ref behavior is exercised, not stubbed away.
 */
fun testCardSurfaceArbiter(
    lease: SessionSurfaceLease = SessionSurfaceLease(ChoiceClock { 0L }),
    dispatchers: TestCardDispatchers = testCardDispatchers(lease),
): CardSurfaceArbiter = CardSurfaceArbiter(lease, dispatchers.placeCalls, dispatchers.contactCalls)

/** Builds a real [CardEmissionGate] delegating to a real broker arbiter. */
fun testCardEmissionGate(
    arbiter: CardSurfaceArbiter = testCardSurfaceArbiter(),
): CardEmissionGate = CardEmissionGate(arbiter)
