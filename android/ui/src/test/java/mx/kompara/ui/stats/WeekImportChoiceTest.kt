package mx.kompara.ui.stats

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import mx.kompara.data.accounting.PeriodWindow
import mx.kompara.data.accounting.RunningCostInputs
import mx.kompara.data.accounting.RunningCostMode
import mx.kompara.data.db.KomparaDatabase
import mx.kompara.data.db.entity.OfferEntity
import mx.kompara.data.db.entity.TripEntity
import mx.kompara.data.imports.ImportSelectionEntity
import mx.kompara.data.imports.ImportStatementEntity
import mx.kompara.data.settings.CarCostRepository
import mx.kompara.data.settings.CostProfileRepository
import mx.kompara.metrics.PeriodMoneyRepository
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * B-07: statement import waits until after launch (plan §3), but a 0.2.x install may keep a saved statement and its
 * choice. Neither may change Semana: one $100 trip of 10 km at $2.84 per km keeps $72, as its day does.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WeekImportChoiceTest {
    private val zone = ZoneId.of("America/Mexico_City")

    @Test fun `a dormant statement and its choice never change Semana`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), KomparaDatabase::class.java).build()
        try {
            val start = LocalDate.parse("2026-10-12")
            val running = CostProfileRepository(db.costProfileDao())
            running.saveRunningCosts(RunningCostInputs(RunningCostMode.DIRECT, directPerKm = BigDecimal("2.84")), 0, 0)
            val money = PeriodMoneyRepository(db, running, CarCostRepository(db.carCostDao()))
            val at = start.plusDays(1).atTime(10, 0).atZone(zone).toInstant().toEpochMilli()
            val offer = db.offerDao().insert(OfferEntity(seenAt = at, platform = "UBER", fareMxn = 100.0, distanceKm = 10.0,
                durationMin = 20.0, outcome = "ACCEPTED"))
            db.tripDao().insert(TripEntity(offerId = offer, startedAt = at, endedAt = at + 1_200_000, platform = "UBER",
                grossMxn = 100.0, distanceKm = 10.0, durationMin = 20.0, lifecycle = "FINISHED"))
            val window = PeriodWindow(start, start.plusDays(6), Instant.parse("2026-10-20T18:00:00Z"), zone)
            fun Semana(week: WeekPresentation) = listOf(week.amount, week.quietLine, week.bars.map { it.value })
            val captured = Semana(WeekPresentation(money.weekSnapshot(window)))
            assertEquals("$72", captured[0])
            // A saved $200 statement for the week without kilometres, chosen for its payment and trips.
            db.importDao().putStatement(ImportStatementEntity("pdf", "UBER", start.toString(), start.plusDays(6).toString(),
                "200", 1, null, null, "PARSED_STATEMENT", "pdf", 1))
            db.importDao().putSelection(ImportSelectionEntity("UBER", start.toString(), "pdf", "PAYMENT,TRIPS"))
            assertEquals(captured, Semana(WeekPresentation(money.weekSnapshot(window))))
        } finally { db.close() }
    }
}
