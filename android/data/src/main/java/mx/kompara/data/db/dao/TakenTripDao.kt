package mx.kompara.data.db.dao

import androidx.room.Dao
import androidx.room.Query
import mx.kompara.data.db.entity.OfferEntity
import mx.kompara.data.db.entity.TripEntity

/**
 * S-025: the ledger read a page at a time, newest first, for Pregúntale a Kompara's "has the driver ever taken a trip"
 * (`PeriodMoneyRepository.hasTakenTrip`). Its own DAO, so the reader's DAOs and their test fakes stay as they are.
 */
@Dao
interface TakenTripDao {
    /** Trips started by [until], newest first, [limit] at a time from [offset]. */
    @Query("SELECT * FROM trips WHERE startedAt <= :until ORDER BY startedAt DESC, id DESC LIMIT :limit OFFSET :offset")
    suspend fun newestStartedBy(until: Long, limit: Int, offset: Int): List<TripEntity>

    @Query("SELECT * FROM offers WHERE id IN (:ids)")
    suspend fun offersByIds(ids: List<Long>): List<OfferEntity>
}
