package mx.kompara.ui.stats

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.first
import mx.kompara.data.accounting.*
import mx.kompara.data.db.KomparaDatabase
import mx.kompara.data.db.entity.*
import mx.kompara.data.settings.CarCostRepository
import mx.kompara.data.settings.CostProfileRepository
import mx.kompara.metrics.PeriodMoneyRepository
import mx.kompara.metrics.rollup.RollupRecomputer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PeriodMoneyRepositoryTest {
    @Test fun `reactive day snapshot pairs live offers trips and money and midnight rebinds bounds`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), KomparaDatabase::class.java).build()
        try {
            val day = LocalDate.parse("2026-10-19")
            val zone = ZoneId.of("America/Mexico_City")
            val start = day.atStartOfDay(zone).toInstant().toEpochMilli()
            val now = day.atTime(14, 40).atZone(zone).toInstant()
            val running = CostProfileRepository(db.costProfileDao())
            val car = CarCostRepository(db.carCostDao())
            running.saveRunningCosts(RunningCostInputs.TYPICAL, start, start)
            car.save(BigDecimal("1500"), day, start)
            val repository = PeriodMoneyRepository(db, running, car)
            val flow = repository.observeToday(now, zone)
            val empty = flow.first()
            assertEquals(0, empty.today.money.trips)
            assertEquals(1, empty.today.money.carCharges.size)
            assertFalse(empty.hasHistory)
            val awaiting = async(start = CoroutineStart.UNDISPATCHED) { flow.first { it.today.money.trips == 1 } }
            val offer = db.offerDao().insert(OfferEntity(seenAt = now.toEpochMilli() - 60_000,
                platform = "UBER", fareMxn = 148.0, distanceKm = 12.0, durationMin = 24.0, sessionId = "live"))
            val trip = db.tripDao().accept(TripEntity(offerId = offer, startedAt = now.toEpochMilli() - 59_000,
                platform = "UBER", grossMxn = 148.0, distanceKm = 12.0, durationMin = 24.0))
            val accepted = awaiting.await()
            assertEquals("ACCEPTED", accepted.today.offers.single().outcome)
            assertEquals(1, accepted.today.money.inProgress)
            assertEquals("−$100", mx.kompara.ui.format.Formatters.formatMxnWhole(accepted.today.money.periodResult!!))
            assertEquals(now, accepted.today.money.window.asOf)
            val suppression = async(start = CoroutineStart.UNDISPATCHED) { flow.first { it.today.presentations.isNotEmpty() } }
            db.offerPresentationDao().record(OfferPresentationEntity("live", "SUPPRESSED", now.toEpochMilli(), "NO_ROOM"))
            assertEquals("SUPPRESSED", suppression.await().today.presentations.single().outcome)
            val cancelled = async(start = CoroutineStart.UNDISPATCHED) { flow.first { it.today.trips.singleOrNull()?.lifecycle == "CANCELLED" } }
            db.tripDao().cancel(trip, now.toEpochMilli())
            assertEquals(0, cancelled.await().today.money.trips)
            val nextMorning = repository.observeToday(day.plusDays(1).atTime(8, 0).atZone(zone).toInstant(), zone).first()
            assertEquals(day.plusDays(1), nextMorning.today.money.window.start)
            assertTrue(nextMorning.today.offers.isEmpty())
            assertEquals(day, nextMorning.yesterday.money.window.start)
            assertEquals(offer, nextMorning.yesterday.offers.single().id)
            assertTrue(nextMorning.hasHistory)
        } finally { db.close() }
    }

    @Test fun `database snapshot includes accepted in progress once and one calendar car charge`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), KomparaDatabase::class.java).build()
        try {
            val day = LocalDate.parse("2026-10-19")
            val zone = ZoneId.of("America/Mexico_City")
            val start = day.atTime(0, 0).atZone(zone).toInstant().toEpochMilli()
            val now = day.atTime(14, 40).atZone(zone).toInstant()
            val running = CostProfileRepository(db.costProfileDao())
            val car = CarCostRepository(db.carCostDao())
            running.saveRunningCosts(RunningCostInputs.TYPICAL, start, start)
            car.save(BigDecimal("1500"), day, start)
            // B-10: still live at 14:40 (last event a minute before), so it counts from midnight to as of.
            db.shiftDao().insert(ShiftEntity(startedAt = start, lastEventAt = now.toEpochMilli() - 60_000))
            val offer = db.offerDao().insert(OfferEntity(seenAt = start - 1_000, platform = "UBER", fareMxn = 148.0,
                distanceKm = 12.0, durationMin = 24.0, outcome = "ACCEPTED"))
            val trip = db.tripDao().insert(TripEntity(offerId = offer, startedAt = start, platform = "UBER",
                grossMxn = 148.0, distanceKm = 12.0, durationMin = 24.0))
            val repo = PeriodMoneyRepository(db, running, car)
            val today = repo.snapshot(PeriodWindow(day, day, now, zone))
            val week = repo.snapshot(PeriodWindow(day, day.plusDays(6), now, zone))
            assertEquals(today.periodResult, week.periodResult)
            assertEquals(1, today.inProgress)
            assertEquals(1, week.carCharges.size)
            assertEquals(14.666666666666667, today.hoursOnline.toDouble(), 1e-12)
            db.tripDao().update(db.tripDao().findById(trip)!!.copy(endedAt = start + 1_440_000))
            val finished = repo.snapshot(today.window)
            assertEquals(today.periodResult, finished.periodResult)
            assertEquals(0, finished.inProgress)
        } finally { db.close() }
    }

    // B-10: Ganancias opened at 20:00 after a shift from 10:00 whose last event was at 14:00: four hours.
    @Test fun `an open shift the driver stopped counts until its last event`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), KomparaDatabase::class.java).build()
        try {
            val day = LocalDate.parse("2026-10-19")
            val zone = ZoneId.of("America/Mexico_City")
            fun at(h: Int) = day.atTime(h, 0).atZone(zone).toInstant()
            db.shiftDao().insert(ShiftEntity(startedAt = at(10).toEpochMilli(), lastEventAt = at(14).toEpochMilli()))
            val repo = PeriodMoneyRepository(db, CostProfileRepository(db.costProfileDao()), CarCostRepository(db.carCostDao()))
            assertEquals(4.0, repo.snapshot(PeriodWindow(day, day, at(20), zone)).hoursOnline.toDouble(), 1e-12)
            assertEquals(4.0, repo.weekSnapshot(PeriodWindow(day, day.plusDays(6), at(20), zone)).money.hoursOnline.toDouble(), 1e-12)
        } finally { db.close() }
    }

    // B-08: an offer seen October 31 at 23:59:50 and taken November 1 at 00:00:02. Its money stays on the day
    // the trip started; October's row still shows the trip's status and its cancel control.
    @Test fun `an offer taken just after midnight keeps its status and cancel control`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), KomparaDatabase::class.java).build()
        try {
            val day = LocalDate.parse("2026-10-31")
            val zone = ZoneId.of("America/Mexico_City")
            val midnight = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val repo = PeriodMoneyRepository(db, CostProfileRepository(db.costProfileDao()), CarCostRepository(db.carCostDao()))
            val offer = db.offerDao().insert(OfferEntity(seenAt = midnight - 10_000, platform = "UBER", fareMxn = 148.0,
                distanceKm = 12.0, durationMin = 24.0, sessionId = "late"))
            val trip = db.tripDao().accept(TripEntity(offerId = offer, startedAt = midnight + 2_000, platform = "UBER",
                grossMxn = 148.0, distanceKm = 12.0, durationMin = 24.0))
            val asOf = java.time.Instant.ofEpochMilli(midnight + 60_000)
            val october = DayPresentation(repo.daySnapshot(PeriodWindow(day, day, asOf, zone)), mx.kompara.data.settings.Settings.DEFAULT)
            assertEquals("En curso", october.rows.single().outcomeLabel)
            assertFalse(october.dim(october.rows.single()))
            assertEquals(trip, october.offer(offer)!!.cancellableTripId)
            assertEquals(0, october.money.trips)
            // Review: October's money leaves it out, so its page says where it counts, never "No tomaste ofertas".
            assertEquals("Tu viaje cuenta para el día siguiente", october.quietLine)
            assertTrue(october.detail(october.rows.single()).endsWith(" · En curso · cuenta para el día siguiente"))
            assertTrue(october.offer(offer)!!.title.endsWith(" · en curso · cuenta para el día siguiente"))
            val november = repo.daySnapshot(PeriodWindow(day.plusDays(1), day.plusDays(1), asOf, zone))
            assertEquals(1, november.money.trips)
            assertTrue(november.offers.isEmpty())
        } finally { db.close() }
    }

    /**
     * M2: DiDi's `$41.58` card read with `Aceptar $1.58` starts its session without payment; taken before a clean frame,
     * its trip has no fare. It counts as a trip, never as money, and Hoy, Semana and Comparar say so or leave it out.
     */
    @Test fun `an accepted trip whose fare was never read counts as a trip and never as money`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), KomparaDatabase::class.java).build()
        try {
            val day = LocalDate.parse("2026-10-19")
            val zone = ZoneId.of("America/Mexico_City")
            fun at(h: Int) = day.atTime(h, 0).atZone(zone).toInstant().toEpochMilli()
            val now = java.time.Instant.ofEpochMilli(at(15))
            val running = CostProfileRepository(db.costProfileDao())
            running.saveRunningCosts(RunningCostInputs.TYPICAL, at(0), at(0))
            val repo = PeriodMoneyRepository(db, running, CarCostRepository(db.carCostDao()))
            val unread = db.offerDao().insert(OfferEntity(seenAt = at(14), platform = "DIDI", fareMxn = null, distanceKm = 3.3,
                durationMin = 22.0, pickupKm = 1.2, tripKm = 2.1, pickupMin = 8.0, tripMin = 14.0, sessionId = "bid", paymentBasis = "UNCONFIRMED"))
            db.tripDao().accept(TripEntity(offerId = unread, startedAt = at(14) + 5_000, platform = "DIDI", grossMxn = null,
                distanceKm = null, durationMin = null))
            val settings = mx.kompara.data.settings.Settings.DEFAULT
            val week = PeriodWindow(day, day.plusDays(6), now, zone)
            val alone = repo.daySnapshot(PeriodWindow(day, day, now, zone))
            assertEquals("No fare is invented", 0, alone.money.trips); assertEquals(0, alone.money.payment!!.signum())
            val hoy = DayPresentation(alone, settings)
            assertEquals("En curso", hoy.rows.single().outcomeLabel)
            assertNull("No $0 for a trip whose fare is missing", hoy.amount)
            assertEquals("1 viaje\nFalta la tarifa de 1 viaje", hoy.quietLine)
            assertFalse(hoy.calculable)
            val semana = WeekPresentation(repo.weekSnapshot(week))
            assertNull(semana.amount)
            assertEquals("1 viaje\nFalta la tarifa de 1 viaje", semana.quietLine)
            // With a trip whose fare was read, the money is that trip's alone and the line says one fare is missing.
            val paid = db.offerDao().insert(OfferEntity(seenAt = at(10), platform = "UBER", fareMxn = 148.0, distanceKm = 12.0,
                durationMin = 24.0, sessionId = "paid"))
            db.tripDao().accept(TripEntity(offerId = paid, startedAt = at(10) + 5_000, platform = "UBER", grossMxn = 148.0,
                distanceKm = 12.0, durationMin = 24.0, endedAt = at(11)))
            val both = DayPresentation(repo.daySnapshot(PeriodWindow(day, day, now, zone)), settings)
            assertEquals(1, both.money.trips)
            assertEquals("$114", both.amount)
            assertEquals("2 viajes\nFalta la tarifa de 1 viaje\nYa restamos gasolina y desgaste", both.quietLine)
            assertTrue(both.calculation.notes.contains("Falta la tarifa de 1 viaje"))
            val both7 = WeekPresentation(repo.weekSnapshot(week))
            assertEquals("$114", both7.amount)
            assertEquals("2 viajes · ya restamos gasolina y desgaste\nFalta la tarifa de 1 viaje", both7.quietLine)
            // Comparar · Tú compares only trips with a fare: the next day's window holds one, at its own rate.
            val slices = repo.observeSlices(day.plusDays(1).atTime(9, 0).atZone(zone).toInstant(), zone).first()
            assertEquals(1, slices.trips)
            assertEquals(113.9 / 12, slices.all.rate(mx.kompara.data.settings.PreferredMetric.IPK, mx.kompara.data.settings.RateBasis.NET)!!
                .toDouble(), 1e-9)
            // The next morning, Hoy's line about yesterday says the same.
            val morning = day.plusDays(1).atTime(9, 0).atZone(zone).toInstant()
            val reader = mx.kompara.data.service.ReaderReadiness(mx.kompara.data.service.ReaderPhase.WORKING, true, true, true, false,
                emptyMap(), null, day.plusDays(1), 0, disclosureAccepted = true)
            assertEquals("Ayer, lunes 19 oct, ganaste $114. Falta la tarifa de 1 viaje.",
                GananciasStats.of(repo.observeToday(morning, zone).first(), reader, settings).yesterday!!.text)
        } finally { db.close() }
    }

    // M2: B-08's late trip without a read fare: the earlier day says where it counts and that its fare is missing.
    @Test fun `a trip taken after midnight without a read fare says so on both days`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), KomparaDatabase::class.java).build()
        try {
            val day = LocalDate.parse("2026-10-31")
            val zone = ZoneId.of("America/Mexico_City")
            val midnight = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val repo = PeriodMoneyRepository(db, CostProfileRepository(db.costProfileDao()), CarCostRepository(db.carCostDao()))
            val offer = db.offerDao().insert(OfferEntity(seenAt = midnight - 10_000, platform = "DIDI", fareMxn = null,
                distanceKm = 3.3, durationMin = 22.0, sessionId = "late", paymentBasis = "UNCONFIRMED"))
            db.tripDao().accept(TripEntity(offerId = offer, startedAt = midnight + 2_000, platform = "DIDI", grossMxn = null,
                distanceKm = null, durationMin = null))
            val asOf = java.time.Instant.ofEpochMilli(midnight + 60_000)
            val settings = mx.kompara.data.settings.Settings.DEFAULT
            val october = DayPresentation(repo.daySnapshot(PeriodWindow(day, day, asOf, zone)), settings)
            assertEquals("Tu viaje cuenta para el día siguiente\nFalta su tarifa", october.quietLine)
            val november = DayPresentation(repo.daySnapshot(PeriodWindow(day.plusDays(1), day.plusDays(1), asOf, zone)), settings)
            assertEquals("1 viaje\nFalta la tarifa de 1 viaje", november.quietLine)
            assertNull(november.amount)
        } finally { db.close() }
    }

    @Test fun `recompute clears empty captured buckets preserves imports and leaves older dates alone`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), KomparaDatabase::class.java).build()
        try {
            val day = LocalDate.parse("2026-10-19")
            val zone = ZoneId.of("America/Mexico_City")
            val now = day.atTime(14, 40).atZone(zone).toInstant()
            val running = CostProfileRepository(db.costProfileDao())
            val seed = DailyAggregateEntity("UBER", day.toString(), "CAPTURED", 99.0, 100.0, 1, 1.0, 1.0,
                99.0, 99.0, 99.0, 1.0, null, 0)
            db.aggregateDao().upsertDaily(listOf(seed, seed.copy(source = "IMPORTED"), seed.copy(day = day.minusWeeks(1).toString())))
            val recomputer = RollupRecomputer(db, db.offerDao(), db.tripDao(), db.shiftDao(), db.aggregateDao(), running, Clock.fixed(now, zone))
            recomputer.recomputeFrom(day)
            assertTrue(db.aggregateDao().capturedDay(day.toString()).isEmpty())
            assertEquals(99.0, db.aggregateDao().capturedDay(day.minusWeeks(1).toString()).single().netEarningsMxn, 0.0)
            db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM daily_aggregates WHERE source = 'IMPORTED'").use {
                it.moveToFirst(); assertEquals(1, it.getInt(0))
            }
            recomputer.recomputeFrom(day)
            assertTrue(db.aggregateDao().capturedDay(day.toString()).isEmpty())
        } finally { db.close() }
    }
}
