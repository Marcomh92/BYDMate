package com.bydmate.app.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bydmate.app.diagnostics.AudioMonitor
import com.bydmate.app.media.ChannelVolume
import com.bydmate.app.media.ChannelVolumes
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Named

/**
 * One channel as the dialog shows it. [notTaken] is the level the last press asked for when the
 * car did not end up there; it lasts until the channel changes or is pressed again.
 */
data class ChannelEntry(val channel: ChannelVolume, val notTaken: Int? = null)

/** Reads the car's channel levels for [ChannelVolumesRow] and writes them on a button press. */
@HiltViewModel
class ChannelVolumesViewModel @Inject constructor(
    private val volumes: ChannelVolumes,
    @Named("io") private val ioDispatcher: CoroutineDispatcher,
) : ViewModel() {

    private val _entries = MutableStateFlow<List<ChannelEntry>>(emptyList())
    val entries: StateFlow<List<ChannelEntry>> = _entries.asStateFlow()

    // Fair lock: presses run in the order made, and a refresh cannot overwrite a newer reading.
    private val audioAccess = Mutex()

    /** Refreshes [entries] every second until cancelled; run it only while the dialog is visible. */
    suspend fun watch() {
        while (true) {
            withAudio { refresh() }
            delay(REFRESH_MS)
        }
    }

    /**
     * Moves [stream] by [delta] steps within its range. Does nothing for the mute stream or when
     * the range leaves no room in that direction.
     */
    fun step(stream: Int, delta: Int) {
        if (stream == MUTE_STREAM) return
        viewModelScope.launch { withAudio { press(stream, delta) } }
    }

    private suspend fun withAudio(block: () -> Unit) {
        audioAccess.withLock { withContext(ioDispatcher) { block() } }
    }

    private fun refresh() {
        val shown = _entries.value.associateBy { it.channel.stream }
        _entries.value = (0..LAST_STREAM).mapNotNull { stream ->
            val channel = volumes.read(stream) ?: return@mapNotNull null
            val notTaken = shown[stream]?.takeIf { it.channel == channel }?.notTaken
            ChannelEntry(channel, notTaken)
        }
    }

    // The step starts from a fresh reading, so quick presses add up instead of repeating one level.
    private fun press(stream: Int, delta: Int) {
        val before = volumes.read(stream) ?: return
        val requested = (before.level + delta).coerceIn(before.min, before.max)
        // A muted channel reads below its minimum: "minus" must not raise it to that minimum.
        val isStep = (requested - before.level) * delta > 0
        if (isStep) volumes.write(stream, requested)
        val after = volumes.read(stream) ?: before
        AudioMonitor.event("channel_volume", "press") {
            listOf("stream" to stream, "from" to before.level, "requested" to requested, "result" to after.level)
        }
        val notTaken = requested.takeIf { isStep && after.level != requested }
        _entries.update { entries ->
            entries.map { if (it.channel.stream == stream) ChannelEntry(after, notTaken) else it }
        }
    }

    companion object {
        /** The car's mute stream: shown, never written. */
        const val MUTE_STREAM = 16

        // The highest BYD custom stream seen in public logs is 17.
        private const val LAST_STREAM = 20
        private const val REFRESH_MS = 1_000L
    }
}
