package com.bydmate.app.assistant.fakes

import com.bydmate.app.data.local.dao.PlaceDao
import com.bydmate.app.data.local.entity.PlaceEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * In-memory [PlaceDao] for service-level tests (memory slots, weather place naming).
 * Ids are assigned monotonically like Room's autoGenerate; [failNextWrite] simulates a
 * repository failure so the typed-failure paths can be exercised.
 */
class FakePlaceDao : PlaceDao {

    private val rows = LinkedHashMap<Long, PlaceEntity>()
    private val flow = MutableStateFlow<List<PlaceEntity>>(emptyList())
    private var nextId = 1L

    /** When true, the next mutating call throws once, then clears itself. */
    var failNextWrite = false

    /** When true, every read throws (simulates an unreadable store). */
    var failReads = false

    private fun publish() {
        flow.value = rows.values.sortedBy { it.name }
    }

    private fun failIfArmed() {
        if (failNextWrite) {
            failNextWrite = false
            error("fake place store write failure")
        }
    }

    override suspend fun insert(place: PlaceEntity): Long {
        failIfArmed()
        val id = if (place.id == 0L) nextId++ else place.id
        if (id >= nextId) nextId = id + 1
        rows[id] = place.copy(id = id)
        publish()
        return id
    }

    override suspend fun update(place: PlaceEntity) {
        failIfArmed()
        if (place.id in rows) {
            rows[place.id] = place
            publish()
        }
    }

    override suspend fun delete(place: PlaceEntity) {
        failIfArmed()
        rows.remove(place.id)
        publish()
    }

    override fun getAll(): Flow<List<PlaceEntity>> = flow

    override suspend fun getAllSnapshot(): List<PlaceEntity> {
        if (failReads) error("fake place store read failure")
        return rows.values.sortedBy { it.name }
    }

    override suspend fun getById(id: Long): PlaceEntity? {
        if (failReads) error("fake place store read failure")
        return rows[id]
    }

    /** Test helper: seeds a place and returns its stored row. */
    suspend fun seed(place: PlaceEntity): PlaceEntity {
        val id = insert(place)
        return rows.getValue(id)
    }
}
