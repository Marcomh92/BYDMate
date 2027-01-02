package com.bydmate.app.diagnostics

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Reads the car's audio state about once a second (call and audio mode four times a second) and
 * on every platform callback, records only what changed (plus the whole state once a minute,
 * with [lastingFields] added), and asks for system dumps at the moments that matter: call
 * changes, audio mode changes and reverse gear. Levels also go to [volumes].
 */
internal class AudioMonitorSampler(
    private val system: AudioMonitorSystem,
    private val emit: AudioMonitorEmit,
    private val dumps: AudioMonitorDumps,
    private val volumes: AudioMonitorVolumeWatch,
    private val lastingFields: () -> List<Pair<String, Any?>>,
) {
    private val last = LinkedHashMap<String, List<Pair<String, Any?>>>()
    private var ticks = 0

    /** Samples until cancelled; the platform callbacks are removed on the way out. */
    suspend fun run(): Unit = coroutineScope {
        // Work for this one coroutine, so callbacks and ticks never touch [last] at once.
        val work = Channel<CoroutineScope.() -> Unit>(QUEUED_WORK, BufferOverflow.DROP_OLDEST)
        val subscription = runCatching {
            system.observe { name, fields -> work.trySend { accept(name, fields) } }
        }.onFailure { emit(AREA, "no-callbacks", listOf("error" to it.javaClass.simpleName)) }
            .getOrNull()
        try {
            launch {
                var step = 0
                while (isActive) {
                    val isFullSample = step % STEPS_PER_SAMPLE == 0
                    work.trySend { if (isFullSample) sampleAll() else sample(system.sources.filter { it.isBrief }) }
                    step++
                    delay(SAMPLE_EVERY_MS / STEPS_PER_SAMPLE)
                }
            }
            for (task in work) task()
        } finally {
            runCatching { subscription?.close() }
        }
    }

    private fun CoroutineScope.sample(sources: List<AudioMonitorSource>) {
        for (source in sources) {
            val fields = runCatching { source.read() }
                .getOrElse { listOf("error" to it.javaClass.simpleName) }
            accept(source.name, fields)
        }
    }

    private fun CoroutineScope.sampleAll() {
        sample(system.sources)
        if (++ticks % TICKS_PER_STATE_LINE != 0) return
        val state = last.flatMap { (name, fields) -> fields.map { "$name.${it.first}" to it.second } }
        emit(AREA, "state", state + lastingFields())
    }

    private fun CoroutineScope.accept(name: String, fields: List<Pair<String, Any?>>) {
        val previous = last.put(name, fields)
        if (previous == fields) return
        emit(AREA, name, fields)
        volumes.observe(this, name, fields)
        // The first reading is no change: the monitor's start takes its own dump.
        if (previous == null) return
        onCallChange(previous, fields)
        onModeChange(previous, fields)
        onGearChange(previous, fields)
    }

    private fun CoroutineScope.onCallChange(
        previous: List<Pair<String, Any?>>,
        current: List<Pair<String, Any?>>,
    ) {
        if (previous.valueOf(AndroidAudioMonitorSystem.PHASE) == null) return
        when (current.valueOf(AndroidAudioMonitorSystem.PHASE)) {
            AndroidAudioMonitorSystem.PHASE_RINGING -> dumps.request("call_ringing")
            AndroidAudioMonitorSystem.PHASE_ACTIVE -> dumps.request("call_answered")
            AndroidAudioMonitorSystem.PHASE_IDLE -> dumpNowAndLater("call_end")
        }
    }

    private fun onModeChange(previous: List<Pair<String, Any?>>, current: List<Pair<String, Any?>>) {
        val before = previous.valueOf(AndroidAudioMonitorSystem.MODE) ?: return
        val after = current.valueOf(AndroidAudioMonitorSystem.MODE) ?: return
        // Two different modes: at least one of them is a call mode.
        dumps.request("audio_mode_${before}_to_$after")
    }

    private fun CoroutineScope.onGearChange(
        previous: List<Pair<String, Any?>>,
        current: List<Pair<String, Any?>>,
    ) {
        if (current.valueOf(AndroidAudioMonitorSystem.GEAR) != GEAR_REVERSE) return
        if (previous.valueOf(AndroidAudioMonitorSystem.GEAR) == GEAR_REVERSE) return
        dumpNowAndLater("gear_r")
    }

    private fun CoroutineScope.dumpNowAndLater(reason: String) {
        dumps.request(reason)
        launch {
            delay(SECOND_DUMP_AFTER_MS)
            dumps.request("${reason}_after")
        }
    }

    private fun List<Pair<String, Any?>>.valueOf(key: String): Any? = firstOrNull { it.first == key }?.second

    private companion object {
        const val AREA = "audio"
        const val QUEUED_WORK = 256
        const val SAMPLE_EVERY_MS = 1_000L
        const val STEPS_PER_SAMPLE = 4
        const val TICKS_PER_STATE_LINE = 60
        const val SECOND_DUMP_AFTER_MS = 5_000L
        // DiParsData.gear: 1=P, 2=R, 3=N, 4=D.
        const val GEAR_REVERSE = 2
    }
}
