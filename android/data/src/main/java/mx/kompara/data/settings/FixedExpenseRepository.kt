package mx.kompara.data.settings

import kotlinx.coroutines.flow.map
import mx.kompara.data.accounting.ExpenseCategory
import mx.kompara.data.accounting.ExpenseVersion
import mx.kompara.data.db.dao.FixedExpenseDao
import mx.kompara.data.db.entity.FixedExpenseVersionEntity
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton

/**
 * S-026: the driver's fixed expenses. A save appends a row dated [from] (the sheets pass today); removal appends a
 * dated stop; nothing is rewritten, so past weeks keep their bill. Never uploaded.
 */
@Singleton
class FixedExpenseRepository @Inject constructor(private val dao: FixedExpenseDao) {
    val versions = dao.observeVersions().map { rows -> rows.map { it.toDomain() } }
    suspend fun get(): List<ExpenseVersion> = dao.versions().map { it.toDomain() }
    suspend fun save(entry: ExpenseVersion): Long {
        require(entry.amount != null) { "A removal is remove()" }
        return dao.insert(FixedExpenseVersionEntity.from(entry.copy(id = 0)))
    }
    suspend fun remove(category: ExpenseCategory, from: LocalDate, recordedAt: Long): Long =
        dao.stop(category.name, from.toString(), recordedAt)
}
