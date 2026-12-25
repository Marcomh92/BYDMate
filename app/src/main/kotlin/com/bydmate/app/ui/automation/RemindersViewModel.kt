package com.bydmate.app.ui.automation

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.invalidationTrackerFlow
import com.bydmate.app.R
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.memory.MemoryStore
import com.bydmate.app.assistant.ports.AddressCandidate
import com.bydmate.app.assistant.ports.AddressLookupOutcome
import com.bydmate.app.assistant.ports.PLACE_SLOT_HOME
import com.bydmate.app.assistant.ports.PLACE_SLOT_WORK
import com.bydmate.app.assistant.ports.PlaceSlot
import com.bydmate.app.assistant.ports.ReminderCancelResult
import com.bydmate.app.assistant.ports.ReminderFailure
import com.bydmate.app.assistant.ports.SavedPlacesOutcome
import com.bydmate.app.assistant.ports.SavedPlacesPort
import com.bydmate.app.assistant.services.ReminderService
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.ReminderEntity
import com.bydmate.app.data.reminders.ReminderCalendarGateway
import com.bydmate.app.data.reminders.ReminderKind
import com.bydmate.app.data.reminders.ReminderRepeat
import com.bydmate.app.data.reminders.ReminderRepository
import com.bydmate.app.data.reminders.ReminderState
import com.bydmate.app.data.reminders.kindEnum
import com.bydmate.app.data.reminders.stateEnum
import com.bydmate.app.phonelink.LinkCalendarSource
import com.bydmate.app.phonelink.LinkState
import com.bydmate.app.util.appLocalizedContext
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.DayOfWeek
import java.time.ZoneId
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** One home, work or saved place the edit dialog can apply to a place reminder. */
data class ReminderPlaceChoice(
    val label: String,
    val lat: Double,
    val lon: Double,
    val placeId: Long? = null,
)

/** Places the edit dialog offers: the Home and Work slots plus the saved places. */
data class ReminderPlaceChoices(
    val home: ReminderPlaceChoice? = null,
    val work: ReminderPlaceChoice? = null,
    val saved: List<ReminderPlaceChoice> = emptyList(),
)

/** Everything the Reminders tab draws; owned by [RemindersViewModel] (PAT-001). */
data class RemindersUiState(
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val phoneConnected: Boolean = false,
    val zoneId: String = ZoneId.systemDefault().id,
    val upcomingTime: List<ReminderEntity> = emptyList(),
    val waitingToAnnounce: List<ReminderEntity> = emptyList(),
    val carAndPlace: List<ReminderEntity> = emptyList(),
    val done: List<ReminderEntity> = emptyList(),
    val placeChoices: ReminderPlaceChoices = ReminderPlaceChoices(),
    val placeQuery: String = "",
    val placeSearching: Boolean = false,
    val placeError: String? = null,
    val editing: ReminderEditDraft? = null,
    val editError: String? = null,
    val saving: Boolean = false,
    val deleting: ReminderEntity? = null,
    val deleteBusy: Boolean = false,
    val message: String? = null,
    val phoneCalendarOn: Boolean = true,
)

/**
 * State of the Reminders tab on the Automations screen (Section 4.5.9): the sections from the
 * reminder store (including reminders waiting to be announced), the edit dialog with its
 * validation, delete confirmation and the phone calendar refresh.
 *
 * The tab calls [refresh] when it opens; a link that connects or a change to the `reminders`
 * table while the tab is visible reloads the rows without a phone refresh. All work runs in
 * [viewModelScope] and the suspended repository, service and link calls, so the view model stays
 * testable without a framework.
 */
@HiltViewModel
@Suppress("TooManyFunctions") // one state transition per reminder action
class RemindersViewModel @Inject @Suppress("LongParameterList") constructor(
    private val repository: ReminderRepository,
    private val service: ReminderService,
    private val gateway: ReminderCalendarGateway,
    calendars: LinkCalendarSource,
    private val settings: AssistantSettings,
    private val memory: MemoryStore,
    private val savedPlaces: SavedPlacesPort,
    private val database: AppDatabase,
    @ApplicationContext private val context: Context,
) : ViewModel() {
    private val phoneSync = ReminderPhoneSync(gateway, calendars, settings, repository, ReminderReplaceKeys(context))
    private val _uiState = MutableStateFlow(RemindersUiState(phoneConnected = gateway.isConnected()))
    val uiState: StateFlow<RemindersUiState> = _uiState.asStateFlow()

    /**
     * The phone-aligned clock the engine stamps and evaluates reminders with; tests replace it to
     * pin «done within 7 days» and the stored timestamps.
     */
    internal var clock: () -> Long = { gateway.nowMs() }

    /** Zone seam, so tests do not need the phone's time zone from the link. */
    internal var currentZone: () -> ZoneId = { gateway.phoneZone() }

    private var lastLinkConnected: Boolean = gateway.isConnected()
    private var reloadJob: Job? = null
    private var reloadQueued = false
    private var syncQueued = false

    init {
        viewModelScope.launch {
            gateway.linkState.collect { link ->
                val connected = link is LinkState.Connected
                val wasConnected = lastLinkConnected
                lastLinkConnected = connected
                _uiState.update { it.copy(phoneConnected = connected) }
                if (connected && !wasConnected) startReload(syncPhone = true)
            }
        }
        viewModelScope.launch { observeRemindersTable() }
    }

    /** Reloads the sections whenever the engine or the phone sync writes the `reminders` table. */
    @Suppress("TooGenericExceptionCaught") // observer boundary: a failed flow is logged; cancellation is rethrown
    private suspend fun observeRemindersTable() {
        try {
            database.invalidationTrackerFlow("reminders").collect { startReload(syncPhone = false) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.w(TAG, "observing the reminders table failed", e)
        }
    }

    /** Reloads the sections, refreshing the time index from the phone first when reachable. */
    fun refresh() = startReload(syncPhone = true)

    /** Hides the bottom note; the tab calls it when the note has been shown long enough. */
    fun dismissMessage() {
        _uiState.update { it.copy(message = null) }
    }

    // --- Edit ---

    /** Opens the edit dialog for [row] and loads the places the dialog offers. */
    fun openEdit(row: ReminderEntity) {
        val family = if (row.kindEnum() == ReminderKind.TIME) ReminderEditFamily.TIME else ReminderEditFamily.CAR_PLACE
        _uiState.update {
            it.copy(
                editing = ReminderEditDraft.from(row, family, currentZone()),
                editError = null,
                placeError = null,
                placeQuery = "",
                placeSearching = false,
            )
        }
        loadPlaceChoices()
    }

    /** Closes the edit dialog unless a save is running. */
    fun cancelEdit() {
        if (_uiState.value.saving) return
        _uiState.update {
            it.copy(editing = null, editError = null, placeError = null, placeQuery = "", placeSearching = false)
        }
    }

    /** Applies [transform] to the open draft and clears the messages of the previous attempt. */
    fun updateEdit(transform: (ReminderEditDraft) -> ReminderEditDraft) {
        if (_uiState.value.saving) return
        _uiState.update { state ->
            val draft = state.editing ?: return@update state
            state.copy(editing = transform(draft), editError = null, placeError = null)
        }
    }

    /** Switches a car or place reminder to another trigger kind. */
    fun selectKind(kind: ReminderKind) {
        if (kind == ReminderKind.TIME) return
        updateEdit { it.copy(kind = kind) }
    }

    /** Sets the repeat, keeping only the values the draft's family supports. */
    fun selectRepeat(repeat: ReminderRepeat) {
        updateEdit { draft ->
            val allowed = when (draft.family) {
                ReminderEditFamily.TIME -> repeat == ReminderRepeat.ONCE || repeat.isTimeRepeat
                ReminderEditFamily.CAR_PLACE -> repeat == ReminderRepeat.ONCE || repeat == ReminderRepeat.EVERY_TIME
            }
            if (!allowed) return@updateEdit draft
            val keepDays = draft.family == ReminderEditFamily.CAR_PLACE || repeat == ReminderRepeat.WEEKLY
            draft.copy(repeat = repeat, daysMask = if (keepDays) draft.daysMask else 0)
        }
    }

    /** Toggles [day] in the draft's weekday selection. */
    fun toggleWeekday(day: DayOfWeek) {
        updateEdit { it.toggleWeekday(day) }
    }

    /** Applies a chosen home, work or saved place to the draft. */
    fun selectPlace(choice: ReminderPlaceChoice) {
        updateEdit { it.copy(label = choice.label, lat = choice.lat, lon = choice.lon, placeId = choice.placeId) }
    }

    /** Types into the address search field of the edit dialog. */
    fun setPlaceQuery(query: String) {
        _uiState.update { it.copy(placeQuery = query.take(REMINDER_MAX_PLACE_QUERY_CHARS), placeError = null) }
    }

    /** Looks the typed address up through the existing geocode port. */
    fun searchPlace() {
        val query = _uiState.value.placeQuery.trim()
        if (query.isEmpty() || _uiState.value.placeSearching) return
        viewModelScope.launch {
            _uiState.update { it.copy(placeSearching = true, placeError = null) }
            val outcome = savedPlaces.lookupAddress(query)
            _uiState.update { it.copy(placeSearching = false) }
            when (outcome) {
                is AddressLookupOutcome.Candidates -> chooseAddress(outcome.candidates, query)
                is AddressLookupOutcome.Failure ->
                    setPlaceError(R.string.assistant_v3_reminders_ui_error_place_lookup_failed)
            }
        }
    }

    /** Saves the open draft: validates it, then stores the row and, for time reminders, the phone event. */
    fun saveEdit() {
        val draft = _uiState.value.editing ?: return
        if (_uiState.value.saving) return
        viewModelScope.launch {
            _uiState.update { it.copy(saving = true, editError = null) }
            try {
                saveDraft(draft)
            } finally {
                _uiState.update { it.copy(saving = false) }
            }
        }
    }

    // --- Delete ---

    /** Asks for confirmation before deleting [row]. */
    fun requestDelete(row: ReminderEntity) {
        _uiState.update { it.copy(deleting = row) }
    }

    /** Closes the delete confirmation unless the delete is running. */
    fun cancelDelete() {
        if (_uiState.value.deleteBusy) return
        _uiState.update { it.copy(deleting = null) }
    }

    /**
     * Deletes the reminder: an active reminder goes through [ReminderService] (which also
     * removes its phone calendar event); a done reminder of the last 7 days is a local index
     * entry of an already-fired reminder, so it is deleted from the store without the phone.
     */
    fun confirmDelete() {
        val target = _uiState.value.deleting ?: return
        if (_uiState.value.deleteBusy) return
        viewModelScope.launch {
            _uiState.update { it.copy(deleteBusy = true) }
            try {
                val row = repository.byId(target.id)
                if (row == null) {
                    _uiState.update {
                        it.copy(deleting = null, message = text(R.string.assistant_v3_reminders_ui_error_not_found))
                    }
                } else if (row.stateEnum() == ReminderState.DONE) {
                    deleteDoneRow(row)
                } else {
                    handleDeleteResult(service.cancel(row))
                }
            } finally {
                _uiState.update { it.copy(deleteBusy = false) }
            }
        }
    }

    private suspend fun deleteDoneRow(row: ReminderEntity) {
        repository.locked { table -> table.deleteById(row.id) }
        _uiState.update { state ->
            state.copy(
                deleting = null,
                editing = if (state.editing?.rowId == row.id) null else state.editing,
                message = text(R.string.assistant_v3_reminders_ui_deleted),
            )
        }
        startReload(syncPhone = false)
    }

    // --- Reloading ---

    private fun startReload(syncPhone: Boolean) {
        if (reloadJob?.isActive == true) {
            reloadQueued = true
            if (syncPhone) syncQueued = true
            return
        }
        reloadJob = viewModelScope.launch { runReload(syncPhone) }
    }

    private suspend fun runReload(syncPhone: Boolean) {
        var sync = syncPhone
        while (true) {
            reloadQueued = false
            _uiState.update { it.copy(refreshing = true) }
            if (sync) safeSyncFromPhone()
            loadRowsSafely()
            _uiState.update { it.copy(refreshing = false, loading = false) }
            if (!reloadQueued && !syncQueued) break
            sync = syncQueued
            syncQueued = false
        }
    }

    @Suppress("TooGenericExceptionCaught") // a failing phone refresh must never crash the tab
    private suspend fun safeSyncFromPhone() {
        try {
            phoneSync.refreshTimeReminders()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.w(TAG, "time reminder refresh from the phone failed", e)
        }
    }

    @Suppress("TooGenericExceptionCaught") // a failed read is shown as a note, never a crash
    private suspend fun loadRowsSafely() {
        try {
            loadRows()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.w(TAG, "loading reminders failed", e)
            _uiState.update {
                it.copy(loading = false, message = text(R.string.assistant_v3_reminders_ui_error_load_failed))
            }
        }
    }

    private suspend fun loadRows() {
        val rows = repository.all()
        val now = clock()
        val zone = currentZone()
        _uiState.update { state ->
            val editing = state.editing
            val editingGone = editing != null && rows.none { it.id == editing.rowId }
            state.copy(
                loading = false,
                phoneConnected = gateway.isConnected(),
                phoneCalendarOn = settings.linkUseCalendar(),
                zoneId = zone.id,
                upcomingTime = upcomingTimeRows(rows),
                waitingToAnnounce = waitingRows(rows),
                carAndPlace = carAndPlaceRows(rows),
                done = doneRows(rows, now),
                editing = if (editingGone) null else editing,
                editError = if (editingGone) null else state.editError,
            )
        }
    }

    // --- Saves ---

    private suspend fun saveDraft(draft: ReminderEditDraft) {
        val current = repository.byId(draft.rowId)
        if (current == null) {
            _uiState.update {
                it.copy(editing = null, message = text(R.string.assistant_v3_reminders_ui_error_not_found))
            }
            startReload(syncPhone = false)
            return
        }
        val zone = currentZone()
        val nowMs = clock()
        val dated = draft.onNextOccurrence(zone, nowMs)
        when (val check = validateReminderEdit(dated, zone, nowMs, current.atMs)) {
            is ReminderEditCheck.Invalid -> showEditError(check)
            is ReminderEditCheck.Ready -> persistEdit(current, check.plan)
        }
    }

    private suspend fun persistEdit(current: ReminderEntity, plan: ReminderEditPlan) {
        if (plan.family == ReminderEditFamily.TIME) {
            when (val sync = phoneSync.saveTimeEdit(current, plan, clock())) {
                is TimeEditSync.Synced -> finishSave(savedMessage(sync))
                is TimeEditSync.Failed -> onSyncFailed(sync.failure)
            }
            return
        }
        val row = plan.applyTo(current, clock())
        repository.locked { table -> table.update(row) }
        finishSave()
    }

    private fun savedMessage(sync: TimeEditSync.Synced): Int =
        if (sync.oldSeriesMayRemain) {
            R.string.assistant_v3_reminders_ui_saved_old_may_remain
        } else {
            R.string.assistant_v3_reminders_ui_saved
        }

    private fun finishSave(messageRes: Int = R.string.assistant_v3_reminders_ui_saved) {
        _uiState.update {
            it.copy(
                editing = null,
                editError = null,
                placeError = null,
                message = text(messageRes),
            )
        }
        startReload(syncPhone = false)
    }

    private fun onSyncFailed(failure: EditSyncFailure) {
        if (failure != EditSyncFailure.NOT_FOUND) {
            _uiState.update { it.copy(editError = text(failure.messageRes)) }
            return
        }
        // The phone no longer has the event: close the dialog and let the refresh remove the row.
        _uiState.update {
            it.copy(
                editing = null,
                editError = null,
                placeError = null,
                message = text(R.string.assistant_v3_reminders_ui_error_not_found),
            )
        }
        startReload(syncPhone = true)
    }

    private fun handleDeleteResult(result: ReminderCancelResult) {
        when (result) {
            is ReminderCancelResult.Cancelled -> {
                _uiState.update { state ->
                    val deletedId = state.deleting?.id
                    state.copy(
                        deleting = null,
                        editing = if (state.editing?.rowId == deletedId) null else state.editing,
                        message = text(R.string.assistant_v3_reminders_ui_deleted),
                    )
                }
                startReload(syncPhone = false)
            }
            is ReminderCancelResult.Failed ->
                _uiState.update { it.copy(deleting = null, message = text(deleteFailureMessage(result.failure))) }
        }
    }

    private fun showEditError(invalid: ReminderEditCheck.Invalid) {
        val lc = context.appLocalizedContext()
        val message = when (invalid.error) {
            ReminderEditError.TEXT_REQUIRED -> lc.getString(R.string.assistant_v3_reminders_ui_error_text_required)
            ReminderEditError.TEXT_TOO_LONG ->
                lc.getString(R.string.assistant_v3_reminders_ui_error_text_too_long, REMINDER_MAX_TEXT_CHARS)
            ReminderEditError.TIME_FORMAT -> lc.getString(R.string.assistant_v3_reminders_ui_error_time_format)
            ReminderEditError.TIME_PAST -> lc.getString(R.string.assistant_v3_reminders_ui_error_time_past)
            ReminderEditError.WEEKDAYS_START -> lc.getString(R.string.assistant_v3_reminders_ui_error_weekdays_start)
            ReminderEditError.PLACE_REQUIRED -> lc.getString(R.string.assistant_v3_reminders_ui_error_place_required)
            ReminderEditError.RADIUS_RANGE ->
                lc.getString(R.string.assistant_v3_reminders_ui_error_radius_range, invalid.min, invalid.max)
            ReminderEditError.VALUE_RANGE ->
                lc.getString(R.string.assistant_v3_reminders_ui_error_value_range, invalid.min, invalid.max)
        }
        _uiState.update { it.copy(editError = message) }
    }

    private fun deleteFailureMessage(failure: ReminderFailure): Int = when (failure) {
        ReminderFailure.PHONE_UNAVAILABLE -> R.string.assistant_v3_reminders_ui_error_delete_phone_unavailable
        ReminderFailure.PERMISSION_MISSING -> R.string.assistant_v3_reminders_ui_error_delete_permission_missing
        ReminderFailure.OUTCOME_UNKNOWN -> R.string.assistant_v3_reminders_ui_error_delete_outcome_unknown
        else -> R.string.assistant_v3_reminders_ui_error_delete_failed
    }

    // --- Places ---

    private fun loadPlaceChoices() {
        viewModelScope.launch {
            val home = memory.placeSlotResolved(PLACE_SLOT_HOME)?.toChoice()
            val work = memory.placeSlotResolved(PLACE_SLOT_WORK)?.toChoice()
            val slotIds = listOfNotNull(home?.placeId, work?.placeId)
            val saved = when (val listed = savedPlaces.listSavedPlaces()) {
                is SavedPlacesOutcome.Places -> listed.places
                    .filter { it.id !in slotIds }
                    .map { ReminderPlaceChoice(it.name, it.lat, it.lon, it.id) }
                is SavedPlacesOutcome.Failure -> {
                    Log.w(TAG, "saved places unavailable: ${listed.reason}")
                    emptyList()
                }
            }
            _uiState.update { it.copy(placeChoices = ReminderPlaceChoices(home = home, work = work, saved = saved)) }
        }
    }

    private fun chooseAddress(candidates: List<AddressCandidate>, query: String) {
        val located = candidates.filter { it.lat != null && it.lon != null }
        val chosen = located.singleOrNull()
        if (chosen == null) {
            val res = if (candidates.isEmpty()) {
                R.string.assistant_v3_reminders_ui_error_place_not_found
            } else {
                R.string.assistant_v3_reminders_ui_error_place_ambiguous
            }
            setPlaceError(res)
            return
        }
        val lat = chosen.lat ?: return
        val lon = chosen.lon ?: return
        val label = chosen.formatted.ifBlank { query }
        updateEdit { it.copy(label = label, lat = lat, lon = lon, placeId = null) }
        _uiState.update { it.copy(placeError = null, placeQuery = "") }
    }

    private fun setPlaceError(res: Int) {
        _uiState.update { it.copy(placeError = text(res)) }
    }

    private fun text(res: Int): String = context.appLocalizedContext().getString(res)

    private companion object {
        const val TAG = "RemindersViewModel"
    }
}

private fun PlaceSlot.toChoice(): ReminderPlaceChoice? {
    val slotLat = lat ?: return null
    val slotLon = lon ?: return null
    return ReminderPlaceChoice(label = label, lat = slotLat, lon = slotLon, placeId = placeId)
}
