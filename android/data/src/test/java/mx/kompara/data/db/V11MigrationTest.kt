package mx.kompara.data.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import mx.kompara.data.accounting.*
import mx.kompara.data.settings.CarCostRepository
import mx.kompara.data.settings.FixedExpenseRepository
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.math.BigDecimal
import java.time.LocalDate

/** Runs the real 10 → 11 migration (S-026) on a v10 database with a weekly car amount (the instrumented twin cannot run here). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V11MigrationTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val at = 1_790_000_000_000L
    private val day = LocalDate.parse("2026-12-14")

    @Test fun `a driver with a weekly amount has the same bill after the update, and new expenses add to it`() = runTest {
        val name = "expenses-v10"; context.deleteDatabase(name)
        context.openOrCreateDatabase(name, 0, null).use { sqlite ->
            val schema = JSONObject(File(System.getProperty("kompara.schemas"), "mx.kompara.data.db.KomparaDatabase/10.json").readText()).getJSONObject("database")
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val e = entities.getJSONObject(i)
                sqlite.execSQL(e.getString("createSql").replace("\${TABLE_NAME}", e.getString("tableName")))
                val indices = e.optJSONArray("indices") ?: org.json.JSONArray()
                for (j in 0 until indices.length()) sqlite.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", e.getString("tableName")))
            }
            sqlite.execSQL("INSERT INTO car_cost_versions (id,effectiveFrom,weeklyMxn,recordedAt) VALUES (1,'2026-09-28','1500.13',$at)")
            sqlite.execSQL("INSERT INTO car_cost_versions (id,effectiveFrom,weeklyMxn,recordedAt) VALUES (2,'2026-11-02',NULL,${at + 1})")
            sqlite.execSQL("INSERT INTO car_cost_versions (id,effectiveFrom,weeklyMxn,recordedAt) VALUES (3,'2026-11-16','1800',${at + 2})")
            sqlite.version = 10
        }
        val dates = listOf("2026-09-27", "2026-09-28", "2026-11-02", "2026-11-16", "2026-12-14").map(LocalDate::parse)
        // The bill before the update: what the v10 app charged, the weekly amount in force.
        val before = mapOf(LocalDate.parse("2026-09-28") to BigDecimal("1500.13"), LocalDate.parse("2026-11-16") to BigDecimal(1800),
            LocalDate.parse("2026-12-14") to BigDecimal(1800))
        fun open() = Room.databaseBuilder(context, KomparaDatabase::class.java, name).addMigrations(*KomparaMigrations.ALL).build()
        var db = open()
        try {
            val car = CarCostRepository(db.carCostDao())
            val expenses = FixedExpenseRepository(db.fixedExpenseDao())
            assertEquals(listOf("1500.13", null, "1800"), db.carCostDao().versions().map { it.weeklyMxn })
            assertTrue(expenses.get().isEmpty())
            val migrated = CostSchedule(emptyList(), car.get(), expenses.get())
            for (date in dates) assertEquals("$date", before[date], migrated.billAt(date).takeIf { it.configured }?.total)
            assertEquals(BillHolds.CAR, migrated.billAt(day).holds)

            // A phone entry with no provider and no plan saves and adds up; reopening keeps it.
            expenses.save(ExpenseVersion(0, ExpenseCategory.PHONE, day, BigDecimal(299), PaymentFrequency.MONTH, at))
            db.close(); db = open()
            val reopened = FixedExpenseRepository(db.fixedExpenseDao())
            val phone = reopened.get().single()
            assertNull(phone.provider); assertNull(phone.plan); assertNull(phone.dataGb); assertFalse(phone.unlimitedData)
            val schedule = CostSchedule(emptyList(), CarCostRepository(db.carCostDao()).get(), reopened.get())
            assertEquals(0, BigDecimal(1869).compareTo(schedule.billAt(day).total))
            assertEquals(BillHolds.CAR_AND_PHONE, schedule.billAt(day).holds)
            assertEquals(BigDecimal(1800), schedule.billAt(day.minusDays(1)).total) // past days keep their bill
        } finally { db.close(); context.deleteDatabase(name) }
    }

    @Test fun `entries are dated and append-only, keep their plan, and erase treats them as the car amount`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(context, KomparaDatabase::class.java).build()
        try {
            val car = CarCostRepository(db.carCostDao())
            val repo = FixedExpenseRepository(db.fixedExpenseDao())
            car.save(BigDecimal(1500), day.minusDays(30), at)
            repo.save(ExpenseVersion(0, ExpenseCategory.INSURANCE, day, BigDecimal(9600), PaymentFrequency.YEAR, at, "Qualitas",
                ExpensePlan.COMPREHENSIVE, AppCoverage.UNKNOWN))
            repo.save(ExpenseVersion(0, ExpenseCategory.PHONE, day, BigDecimal("349.90"), PaymentFrequency.MONTH, at, "Telcel",
                ExpensePlan.MONTHLY, dataGb = BigDecimal("1.5")))
            repo.save(ExpenseVersion(0, ExpenseCategory.PHONE, day.plusDays(1), BigDecimal(200), PaymentFrequency.MONTH, at + 1,
                plan = ExpensePlan.PREPAID, unlimitedData = true))
            repo.remove(ExpenseCategory.INSURANCE, day.plusDays(2), at + 2)
            val rows = repo.get()
            assertEquals(4, rows.size)
            assertEquals(ExpenseVersion(rows[0].id, ExpenseCategory.INSURANCE, day, BigDecimal(9600), PaymentFrequency.YEAR, at, "Qualitas",
                ExpensePlan.COMPREHENSIVE, AppCoverage.UNKNOWN), rows[0])
            assertEquals(BigDecimal("1.5"), rows[1].dataGb); assertEquals(BigDecimal("349.90"), rows[1].amount)
            assertTrue(rows[2].unlimitedData); assertNull(rows[2].dataGb)
            assertNull(rows[3].amount); assertNull(rows[3].frequency); assertEquals(day.plusDays(2), rows[3].effectiveFrom)
            assertEquals(rows, repo.versions.first())

            // "Borrar datos del teléfono" (LocalDataDao.eraseHistory) keeps costs: the car amount and the entries alike.
            db.localDataDao().eraseHistory()
            assertEquals(1, car.get().size)
            assertEquals(rows, repo.get())
        } finally { db.close() }
    }

    @Test fun `a removal also stops a row dated later`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(context, KomparaDatabase::class.java).build()
        try {
            val repo = FixedExpenseRepository(db.fixedExpenseDao())
            repo.save(ExpenseVersion(0, ExpenseCategory.RENT, day.plusDays(5), BigDecimal(700), PaymentFrequency.WEEK, at))
            repo.save(ExpenseVersion(0, ExpenseCategory.PHONE, day.plusDays(5), BigDecimal(70), PaymentFrequency.WEEK, at))
            repo.remove(ExpenseCategory.RENT, day, at + 1)
            val schedule = CostSchedule(emptyList(), expenses = repo.get())
            assertNull(schedule.expenseAt(ExpenseCategory.RENT, day.plusDays(9))!!.amount)
            assertEquals(BigDecimal(70), schedule.billAt(day.plusDays(9)).total)
        } finally { db.close() }
    }
}
