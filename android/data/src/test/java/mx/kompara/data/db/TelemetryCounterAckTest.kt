package mx.kompara.data.db

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import mx.kompara.data.db.entity.TelemetryCounterEntity
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** B-13: an acknowledged upload takes away exactly what it sent; counts that arrived during it stay to be sent once. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TelemetryCounterAckTest {
    @Test fun `an acknowledged upload leaves only the counts that arrived during it`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), KomparaDatabase::class.java).build()
        try {
            val dao = db.telemetryCounterDao()
            suspend fun add(attempts: Long, successes: Long, failures: Long) = dao.increment("com.ubercab.driver", 500L, 7,
                TelemetryCounterEntity.TOTAL, "2026-12-17", attempts, successes, failures)
            add(100, 70, 30)
            val sent = dao.all()
            add(1, 1, 0) // one more attempt before the acknowledgement
            dao.deleteAcked(sent)
            val left = dao.all().single()
            assertEquals(listOf(1L, 1L, 0L), listOf(left.attempts, left.successes, left.failures))
            dao.deleteAcked(listOf(left))
            assertEquals("Nothing left once every count was acknowledged", emptyList<TelemetryCounterEntity>(), dao.all())
        } finally { db.close() }
    }
}
