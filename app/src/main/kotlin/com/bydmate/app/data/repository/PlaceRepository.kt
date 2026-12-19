package com.bydmate.app.data.repository

import com.bydmate.app.data.local.dao.PlaceDao
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.local.entity.RuleEntity
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PlaceRepository @Inject constructor(
    private val placeDao: PlaceDao,
    private val ruleDao: RuleDao
) {
    fun getAll(): Flow<List<PlaceEntity>> = placeDao.getAll()
    suspend fun getAllSnapshot(): List<PlaceEntity> = placeDao.getAllSnapshot()
    suspend fun getById(id: Long): PlaceEntity? = placeDao.getById(id)
    suspend fun insert(place: PlaceEntity): Long = placeDao.insert(place)
    suspend fun update(place: PlaceEntity) = placeDao.update(place)
    suspend fun delete(place: PlaceEntity) = placeDao.delete(place)

    /**
     * Inserts [place] when its id is 0 or no row with that id exists, otherwise updates the
     * existing row in place so the id stays valid (automations reference it); returns the
     * stored row's id. When the row is deleted between the check and the update, the place is
     * re-inserted with the same id instead of returning a dead one.
     */
    suspend fun upsertById(place: PlaceEntity): Long {
        if (place.id != 0L && placeDao.getById(place.id) != null) {
            placeDao.update(place)
            if (placeDao.getById(place.id) != null) return place.id
        }
        return placeDao.insert(place)
    }

    /** Emits on every change of the rules table: place usage counts follow it. */
    fun ruleChanges(): Flow<List<RuleEntity>> = ruleDao.getAll()

    /** Returns how many automation rules reference this place (via place_enter/place_exit triggers). */
    suspend fun countRulesUsingPlace(placeId: Long): Int = ruleDao.countRulesUsingPlace(placeId)
}
