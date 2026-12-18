package mx.kompara.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import mx.kompara.data.db.entity.FixedExpenseVersionEntity

/** Append-only, as [CarCostDao]: no update and no delete. */
@Dao
interface FixedExpenseDao {
    /** A dated removal of [category], which also stops any of its rows dated later. */
    @Transaction
    suspend fun stop(category: String, from: String, recordedAt: Long): Long {
        val futureDates = versions().filter { it.category == category && it.effectiveFrom > from }.map { it.effectiveFrom }.distinct()
        val id = insert(FixedExpenseVersionEntity(category = category, effectiveFrom = from, amountMxn = null, frequency = null, recordedAt = recordedAt))
        futureDates.forEach { insert(FixedExpenseVersionEntity(category = category, effectiveFrom = it, amountMxn = null, frequency = null, recordedAt = recordedAt)) }
        return id
    }
    @Insert suspend fun insert(version: FixedExpenseVersionEntity): Long
    @Query("SELECT * FROM fixed_expense_versions ORDER BY effectiveFrom, id")
    suspend fun versions(): List<FixedExpenseVersionEntity>
    @Query("SELECT * FROM fixed_expense_versions ORDER BY effectiveFrom, id")
    fun observeVersions(): Flow<List<FixedExpenseVersionEntity>>
}
