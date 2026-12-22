package com.bydmate.app.ui.debug

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bydmate.app.assistant.core.SessionTranscript
import com.bydmate.app.assistant.core.SessionTranscriptExport
import com.bydmate.app.assistant.core.SessionTranscriptStore
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Named

/** Export state of one transcript chain, shown by [SessionTranscriptsScreen]. */
sealed interface SessionTranscriptExportState {
    /** No export was requested on this screen yet. */
    data object Idle : SessionTranscriptExportState

    /** [SessionTranscriptStore.export] is writing the chain [chainId] off the main thread. */
    data class Exporting(val chainId: String) : SessionTranscriptExportState

    /** The chain [chainId] was written to the Downloads file [path] with [bytes] UTF-8 bytes. */
    data class Exported(val chainId: String, val path: String, val bytes: Int) : SessionTranscriptExportState

    /** Exporting the chain [chainId] failed with [reason], a message safe to display. */
    data class Failed(val chainId: String, val reason: String) : SessionTranscriptExportState
}

/**
 * State of [SessionTranscriptsScreen] over [SessionTranscriptStore]: the newest
 * [SessionTranscriptStore.MAX] transcript chains (newest first; the store loads them itself)
 * and the one running or latest JSON export. Blocking file IO runs on the injected `io`
 * dispatcher, never on the main thread.
 */
@HiltViewModel
class SessionTranscriptsViewModel @Inject constructor(
    private val store: SessionTranscriptStore,
    @Named("io") private val io: CoroutineDispatcher,
) : ViewModel() {
    /** Stored chains, newest first; mirrors [SessionTranscriptStore.chains]. */
    val chains: StateFlow<List<SessionTranscript>> = store.chains

    private val _exportState = MutableStateFlow<SessionTranscriptExportState>(SessionTranscriptExportState.Idle)

    /** Progress or result of the export triggered through [export], until [dismissExportResult]. */
    val exportState: StateFlow<SessionTranscriptExportState> = _exportState.asStateFlow()

    /**
     * Exports the chain [chainId] as JSON to the public Downloads directory off the main thread.
     *
     * Ignored while an export is still running. A failure is published in [exportState] instead
     * of thrown, so the screen can state the reason.
     */
    fun export(chainId: String) {
        if (!beginExport(SessionTranscriptExportState.Exporting(chainId))) return
        viewModelScope.launch {
            val result = withContext(io) { store.export(chainId) }
            _exportState.value = when (result) {
                is SessionTranscriptExport.Exported ->
                    SessionTranscriptExportState.Exported(chainId, result.path, result.bytes)
                is SessionTranscriptExport.Failed ->
                    SessionTranscriptExportState.Failed(chainId, result.reason)
            }
        }
    }

    /**
     * Atomically publishes [exporting] unless an export is already running, so concurrent
     * [export] calls on any dispatcher start only one write. Returns whether it won the slot.
     */
    private fun beginExport(exporting: SessionTranscriptExportState.Exporting): Boolean {
        while (true) {
            val current = _exportState.value
            if (current is SessionTranscriptExportState.Exporting) return false
            if (_exportState.compareAndSet(current, exporting)) return true
        }
    }

    /** Clears the export result banner; a no-op while an export is still running. */
    fun dismissExportResult() {
        _exportState.update { current ->
            if (current is SessionTranscriptExportState.Exporting) current else SessionTranscriptExportState.Idle
        }
    }
}
