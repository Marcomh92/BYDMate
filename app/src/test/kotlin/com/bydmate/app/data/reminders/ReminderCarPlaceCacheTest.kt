package com.bydmate.app.data.reminders

import com.bydmate.app.data.local.dao.ReminderDao
import com.bydmate.app.data.local.entity.ReminderEntity
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The car and place snapshot of [ReminderRepository]: reused until a write reaches the table. */
class ReminderCarPlaceCacheTest {

    private class CountingDao(val fake: FakeReminderDao = FakeReminderDao()) : ReminderDao by fake {
        var loads = 0
        var failUpdates = false

        override suspend fun activeCarAndPlace(): List<ReminderEntity> {
            loads++
            return fake.activeCarAndPlace()
        }

        override suspend fun update(row: ReminderEntity) {
            fake.update(row)
            // Committed, then the call fails: what a cancelled Room call can look like.
            if (failUpdates) error("cancelled after commit")
        }
    }

    private val dao = CountingDao()
    private val repository = ReminderRepository(dao)

    @Test fun `repeated reads load the table once, locked reads included`() = runTest {
        dao.fake.seed(reminderRow(text = "one"))

        repository.activeCarAndPlaceIndexed()
        repository.read { it.activeCarAndPlace() }
        repository.locked { it.byId(1) }
        val rows = repository.activeCarAndPlaceIndexed()

        assertEquals(listOf("one"), rows.map { it.text })
        assertEquals(1, dao.loads)
    }

    @Test fun `every write through a locked block is visible to the next read`() = runTest {
        fun texts(rows: List<ReminderEntity>) = rows.map { it.text }
        repository.activeCarAndPlaceIndexed()

        val id = repository.locked { it.insert(reminderRow(text = "new")) }
        assertEquals(listOf("new"), texts(repository.activeCarAndPlaceIndexed()))

        repository.locked { it.update(dao.fake.stored(id)!!.copy(text = "edited")) }
        assertEquals(listOf("edited"), texts(repository.activeCarAndPlaceIndexed()))

        repository.locked { it.delete(dao.fake.stored(id)!!) }
        assertEquals(emptyList<String>(), texts(repository.activeCarAndPlaceIndexed()))

        val second = repository.locked { it.insert(reminderRow(text = "second")) }
        repository.activeCarAndPlaceIndexed()
        repository.locked { it.deleteById(second) }
        assertEquals(emptyList<String>(), texts(repository.activeCarAndPlaceIndexed()))
    }

    @Test fun `a write that throws after committing still drops the snapshot`() = runTest {
        val row = dao.fake.seed(reminderRow(text = "old"))
        repository.activeCarAndPlaceIndexed()
        dao.failUpdates = true

        val result = runCatching { repository.locked { it.update(row.copy(text = "committed")) } }

        assertTrue(result.isFailure)
        assertEquals(listOf("committed"), repository.activeCarAndPlaceIndexed().map { it.text })
    }
}
