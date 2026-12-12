package com.bydmate.app.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bydmate.app.split.LauncherAppEntry
import com.bydmate.app.split.SplitAppCatalog
import com.bydmate.app.split.SplitPreferences
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * State of the split window-switcher list editor.
 *
 * [selectedPkgs] is the ordered selection persisted in [SplitPreferences]; an empty list means
 * "no filter — the picker shows every app" (the same convention the picker applies).
 */
data class SplitSwitcherUiState(
    val isLoading: Boolean = true,
    val loadFailed: Boolean = false,
    val selectedPkgs: List<String> = emptyList(),
    val apps: List<LauncherAppEntry> = emptyList(),
)

/**
 * Backs [SettingsSplitSwitcherScreen]: loads the installed launcher apps once and persists every
 * selection/reorder change immediately, so leaving the screen cannot lose an edit.
 */
@HiltViewModel
class SplitSwitcherAppsViewModel @Inject constructor(
    private val splitPrefs: SplitPreferences,
    private val appCatalog: SplitAppCatalog,
) : ViewModel() {

    private val _state = MutableStateFlow(
        SplitSwitcherUiState(selectedPkgs = splitPrefs.getSwitcherApps()),
    )
    val state: StateFlow<SplitSwitcherUiState> = _state.asStateFlow()

    init {
        loadApps()
    }

    /** Retries the launcher-app load after a failure; ignored while a load is already running. */
    fun retry() {
        if (_state.value.isLoading) return
        _state.value = _state.value.copy(isLoading = true, loadFailed = false)
        loadApps()
    }

    private fun loadApps() {
        viewModelScope.launch {
            val result = runCatching { appCatalog.loadLauncherApps() }
            _state.value = _state.value.copy(
                isLoading = false,
                loadFailed = result.isFailure,
                apps = result.getOrDefault(emptyList()),
            )
        }
    }

    /** Adds [pkg] at the end of the selection, or removes it when it is already selected. */
    fun toggle(pkg: String) {
        val current = _state.value.selectedPkgs
        persist(if (pkg in current) current - pkg else current + pkg)
    }

    /** Moves [pkg] one place towards the front of the picker grid. */
    fun moveUp(pkg: String) {
        shiftToward(pkg, step = -1)
    }

    /** Moves [pkg] one place towards the back of the picker grid. */
    fun moveDown(pkg: String) {
        shiftToward(pkg, step = 1)
    }

    /**
     * Swaps [pkg] with its nearest installed neighbour in [step] direction.
     *
     * Uninstalled packages stay in the selection but are skipped, because the picker and this
     * screen only render installed apps: stepping over a stale entry is what makes the visible
     * order change by exactly one row. Without the skip, a stale entry interleaved between two
     * live apps would absorb the move and the visible order would stay put.
     */
    private fun shiftToward(pkg: String, step: Int) {
        val current = _state.value.selectedPkgs
        val index = current.indexOf(pkg)
        if (index < 0) return
        val installed = _state.value.apps.mapTo(HashSet()) { it.pkg }
        if (pkg !in installed) return
        var neighbour = index + step
        while (neighbour in current.indices && current[neighbour] !in installed) {
            neighbour += step
        }
        if (neighbour !in current.indices) return
        persist(current.toMutableList().apply { add(neighbour, removeAt(index)) })
    }

    /** Clears the selection: the picker falls back to showing every app. */
    fun showAll() {
        persist(emptyList())
    }

    private fun persist(selected: List<String>) {
        splitPrefs.setSwitcherApps(selected)
        _state.value = _state.value.copy(selectedPkgs = selected)
    }
}
