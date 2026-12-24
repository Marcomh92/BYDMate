package com.bydmate.app.data.reminders

import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.EntityStore
import java.util.Collections
import java.util.WeakHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Maps stored reminder rows to the conversation-scoped entity refs (`r1`, `r2`, ...) the model
 * and the reminder cards use (Section 4.10 item 3).
 *
 * A ref is allocated in one conversation's [EntityStore] and reused for the same row in that
 * store, so listing a reminder twice or firing it again keeps its ref; a new conversation (idle
 * expiry or a settings change) starts with fresh refs. The mapping is keyed weakly by the store,
 * so ended conversations are collected with their refs.
 */
@Singleton
class ReminderRefs @Inject constructor() {
    private class StoreRefs {
        val byRow = HashMap<Long, EntityRef>()
        val byRef = HashMap<EntityRef, Long>()
    }

    private val stores: MutableMap<EntityStore, StoreRefs> =
        Collections.synchronizedMap(WeakHashMap())

    /**
     * Returns the ref of [rowId] in [entities], allocating one and storing the entity built by
     * [build] there when the row has none yet. The stored entity is refreshed on every call so a
     * changed text or trigger is reflected in later cards and list rows.
     */
    @Synchronized
    fun refFor(
        entities: EntityStore,
        rowId: Long,
        build: (EntityRef) -> Entity.Reminder,
    ): EntityRef {
        val store = stores.getOrPut(entities) { StoreRefs() }
        val existing = store.byRow[rowId]
        if (existing != null) {
            entities.put(build(existing))
            return existing
        }
        val ref = entities.allocate(EntityKind.REMINDER)
        entities.put(build(ref))
        store.byRow[rowId] = ref
        store.byRef[ref] = rowId
        return ref
    }

    /** The stored row id of [ref] in [entities], or null when this conversation never mapped it. */
    @Synchronized
    fun rowIdFor(entities: EntityStore, ref: EntityRef): Long? =
        stores[entities]?.byRef?.get(ref)

    /** The ref already allocated for [rowId] in [entities], or null when there is none yet. */
    @Synchronized
    fun existingRef(entities: EntityStore, rowId: Long): EntityRef? =
        stores[entities]?.byRow?.get(rowId)

    /** Drops the mapping of [rowId] in [entities] after the row was removed. */
    @Synchronized
    fun forget(entities: EntityStore, rowId: Long) {
        val store = stores[entities] ?: return
        val ref = store.byRow.remove(rowId) ?: return
        store.byRef.remove(ref)
    }
}
