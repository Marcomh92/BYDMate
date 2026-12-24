package com.bydmate.app.assistant.testkit

import com.bydmate.app.assistant.signals.AudioActivityPort
import com.bydmate.app.assistant.signals.CallState
import com.bydmate.app.assistant.signals.CallStatePort
import com.bydmate.app.assistant.signals.CarSignalEvent
import com.bydmate.app.assistant.signals.CarSignals
import com.bydmate.app.assistant.signals.CarSignalsPort
import com.bydmate.app.assistant.signals.IgnitionSource
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.phonelink.FakePhoneSource
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * In-memory [CarSignalsPort] for P8 suites: tests publish derived signals and edge events
 * explicitly, in virtual order, without the polling loop.
 */
class FakeCarSignals(initial: CarSignals = CarSignals()) : CarSignalsPort {

    private val state = MutableStateFlow(initial)
    private val eventFlow = MutableSharedFlow<CarSignalEvent>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    override val signals: StateFlow<CarSignals> = state.asStateFlow()
    override val events: SharedFlow<CarSignalEvent> = eventFlow.asSharedFlow()

    /** Every event published through [publish], in order (for assertions without a collector). */
    val published: MutableList<CarSignalEvent> = mutableListOf()

    fun setSignals(signals: CarSignals) {
        state.value = signals
    }

    fun update(transform: (CarSignals) -> CarSignals) {
        state.value = transform(state.value)
    }

    /** Publishes [event] to collectors and records it in [published]. */
    fun publish(event: CarSignalEvent) {
        synchronized(published) { published += event }
        eventFlow.tryEmit(event)
    }

    /** Convenience: a powered, drive-ready car at [atWallMs]. */
    fun powered(atWallMs: Long = 0L, driveReady: Boolean = true) {
        setSignals(CarSignals(atWallMs = atWallMs, driveReady = driveReady, powered = true))
    }

    fun reset(initial: CarSignals = CarSignals()) {
        state.value = initial
        synchronized(published) { published.clear() }
    }
}

/** Mutable [AudioActivityPort]: tests flip guidance, prompt and call-mode facts directly. */
class FakeAudioActivity(
    var guidancePlaying: Boolean = false,
    var promptPlaying: Boolean? = null,
    var callAudioMode: Boolean = false,
    var mode: Int? = null,
) : AudioActivityPort {

    override fun isNavigationGuidancePlaying(): Boolean = guidancePlaying

    override fun isNavigationPromptPlaying(): Boolean = promptPlaying ?: guidancePlaying

    override fun isCallAudioMode(): Boolean = callAudioMode

    override fun audioMode(): Int? = mode
}

/** Mutable [CallStatePort] for hold-rule and strip tests. */
class FakeCallState(initial: CallState = CallState()) : CallStatePort {

    private val mutableState = MutableStateFlow(initial)

    override val state: StateFlow<CallState> = mutableState.asStateFlow()

    fun setCallState(value: CallState) {
        mutableState.value = value
    }

    fun ringing() = setCallState(CallState(ringing = true))

    fun active() = setCallState(CallState(active = true))

    fun idle() = setCallState(CallState())
}

/**
 * Thin test-side adapter over the debug `FakePhoneSource` (main source set): P8 suites inject
 * link content (messages, calls, calendar events) through the same debug fake the car uses,
 * never a second hand-written phone.
 */
class FakePhoneAdapter(private val source: FakePhoneSource) {

    fun injectMessage(
        title: String,
        text: String,
        senderName: String? = null,
        app: String = "org.telegram.messenger",
    ) {
        source.injectMessage(title = title, text = text, senderName = senderName, app = app)
    }

    fun injectMissedCall(number: String? = null, name: String? = null) {
        source.injectMissedCall(number = number, name = name)
    }

    fun clearInjected() = source.clearInjected()
}

/**
 * Factory for a real [IgnitionSource] driven by test-controlled seams (no Android clock, no
 * prefs): the EV provider is the trip rule, the DM-i provider is supplied by the test, and the
 * last-on/last-off/boot facts are mutable vars the test sets before each cold-start case.
 */
class FakeIgnitionSource(
    driveReadyProvider: (DiParsData) -> Boolean = { it.powerState == 2 },
    var lastOffMs: Long? = null,
    var lastOnSeedMs: Long? = null,
    var quickBootOff: Boolean = false,
    var lastBootMs: Long = 0L,
) {
    val storedLastOff = mutableListOf<Long>()
    val storedLastOn = mutableListOf<Long>()

    val source: IgnitionSource = IgnitionSource(
        driveReadyProvider = driveReadyProvider,
        lastOffAt = { lastOffMs },
        storeLastOff = {
            storedLastOff += it
            lastOffMs = it
        },
        quickBootOffNow = { quickBootOff },
        lastBootAt = { lastBootMs },
        nowWall = { 0L },
        lastOnAt = { lastOnSeedMs },
        storeLastOn = { storedLastOn += it },
    )

    init {
        lastOnSeedMs?.let(source::seedLastOnWall)
    }

    /** EV trip-semantics provider: `powerState == 2` only (1 is powered, not drive-ready). */
    companion object {
        val evProvider: (DiParsData) -> Boolean = { it.powerState == 2 }
    }
}

/** Builds a [DiParsData] snapshot with only the fields a signals test reads. */
@Suppress("LongParameterList")
fun fakeDiPars(
    powerState: Int? = null,
    speed: Int? = null,
    gear: Int? = null,
    soc: Int? = null,
    mileage: Double? = null,
    seatbeltFL: Int? = null,
    engineRpm: Int? = null,
): DiParsData = diParsData(
    powerState = powerState,
    speed = speed,
    gear = gear,
    soc = soc,
    mileage = mileage,
    seatbeltFL = seatbeltFL,
).copy(engineRpm = engineRpm)
