package mx.kompara.metrics

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mx.kompara.data.accounting.PeriodWindow
import mx.kompara.data.accounting.RunningCostInputs
import mx.kompara.data.db.KomparaDatabase
import mx.kompara.data.db.entity.OfferEntity
import mx.kompara.data.db.entity.TripEntity
import mx.kompara.data.settings.CarCostRepository
import mx.kompara.data.settings.CostProfileRepository
import mx.kompara.data.settings.MonthlyIncentiveRepository
import mx.kompara.data.settings.PlatformThreshold
import mx.kompara.data.settings.PreferredMetric
import mx.kompara.data.settings.RateBasis
import mx.kompara.data.settings.SettingsRepository
import mx.kompara.metrics.imss.ImssMonthRepository
import mx.kompara.metrics.imss.ImssState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId

/** The v4 data seams on a real Room database: frozen basis, IMSS month, the driver's slices and the car bill. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V4RepositoriesTest {
    @get:Rule val folder = TemporaryFolder()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val zone = ZoneId.of("America/Mexico_City")
    private val asOf = LocalDateTime.of(2026, 10, 19, 14, 40).atZone(zone).toInstant()
    private lateinit var db: KomparaDatabase
    private lateinit var scope: CoroutineScope
    private lateinit var settings: SettingsRepository
    private lateinit var costs: CostProfileRepository
    private lateinit var periods: PeriodMoneyRepository
    private var nextId = 1L

    @Before fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(context, KomparaDatabase::class.java).build()
        scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        settings = SettingsRepository(PreferenceDataStoreFactory.create(scope = scope) { folder.root.resolve("s.preferences_pb") })
        costs = CostProfileRepository(db.costProfileDao())
        costs.saveRunningCosts(RunningCostInputs.TYPICAL, effectiveFrom = 0, recordedAt = 0) // 24.50 ÷ 12 + 0.80 per km
        periods = PeriodMoneyRepository(db, costs, CarCostRepository(db.carCostDao()))
    }

    @After fun tearDown() { db.close(); scope.cancel() }

    private fun at(local: String) = LocalDateTime.parse(local).atZone(zone).toInstant().toEpochMilli()

    private suspend fun taken(app: String, local: String, fare: Double, km: Double, minutes: Double = 20.0, accepted: Boolean = true) {
        val id = nextId++
        db.offerDao().insert(OfferEntity(id = id, seenAt = at(local) - 60_000, platform = app, fareMxn = fare, distanceKm = km,
            durationMin = minutes, sessionId = "s$id", outcome = if (accepted) "ACCEPTED" else "NOT_TAKEN"))
        db.tripDao().insert(TripEntity(id = id, offerId = id, startedAt = at(local), endedAt = at(local) + 600_000, platform = app,
            grossMxn = fare, distanceKm = km, durationMin = minutes))
    }

    /** S-025: Pregúntale a Kompara's history is a taken trip, one whose fare was never read included; declined offers are none. */
    @Test fun `a ledger of declined offers has no taken trip, an accepted one with no fare read has`() = runBlocking {
        db.offerDao().insert(OfferEntity(seenAt = at("2026-10-19T09:00"), platform = "UBER", fareMxn = 120.0, distanceKm = 10.0,
            durationMin = 20.0, sessionId = "declined", outcome = "NOT_TAKEN"))
        assertFalse(periods.hasTakenTrip(asOf))
        val offer = db.offerDao().insert(OfferEntity(seenAt = at("2026-10-19T14:00"), platform = "DIDI", fareMxn = null, distanceKm = 3.3,
            durationMin = 22.0, sessionId = "bid", paymentBasis = "UNCONFIRMED"))
        db.tripDao().accept(TripEntity(offerId = offer, startedAt = at("2026-10-19T14:00") + 5_000, platform = "DIDI",
            grossMxn = null, distanceKm = null, durationMin = null))
        assertTrue(periods.hasTakenTrip(asOf))
        // Not yet at an instant before it started.
        assertFalse(periods.hasTakenTrip(java.time.Instant.ofEpochMilli(at("2026-10-19T13:59"))))
    }

    /**
     * S-025, Codex: hasTakenTrip reads the ledger newest first in batches instead of all of it, and answers as
     * takenTrips over the whole ledger does, at every instant, the only taken trip lying behind several batches included.
     */
    @Test fun `hasTakenTrip gives the whole ledger's answer, past several batches too`() = runBlocking {
        suspend fun reference(until: Long) = mx.kompara.data.rollup.takenTrips(db.tripDao().startedBetween(Long.MIN_VALUE, Long.MAX_VALUE),
            db.offerDao().observeAll().first(), until).isNotEmpty()
        val instants = listOf("2026-10-19T04:00", "2026-10-19T05:30", "2026-10-19T06:30", "2026-10-19T14:40").map(::at)
        suspend fun same(ledger: String) = instants.forEach {
            assertEquals("$ledger at $it", reference(it), periods.hasTakenTrip(java.time.Instant.ofEpochMilli(it)))
        }
        same("empty")
        db.offerDao().insert(OfferEntity(seenAt = at("2026-10-19T08:00"), platform = "UBER", fareMxn = 120.0, distanceKm = 10.0,
            durationMin = 20.0, sessionId = "declined", outcome = "NOT_TAKEN"))
        same("a declined offer")
        // 120 trips, none taken, all newer than what follows: an offer not taken, a legacy row, a cancelled trip.
        repeat(120) { i ->
            val seen = at("2026-10-19T09:00") + i * 60_000L
            val accepted = i % 3 != 0
            val offer = db.offerDao().insert(OfferEntity(seenAt = seen, platform = "DIDI", fareMxn = 90.0, distanceKm = 8.0, durationMin = 15.0,
                sessionId = "n$i", outcome = if (accepted) "ACCEPTED" else "NOT_TAKEN"))
            db.tripDao().insert(TripEntity(offerId = offer, startedAt = seen + 5_000, platform = "DIDI", grossMxn = 90.0, distanceKm = 8.0,
                durationMin = 15.0, lifecycle = if (i % 3 == 1) "CANCELLED" else "FINISHED",
                inputProvenance = if (i % 3 == 2) "LEGACY_UNSPECIFIED" else "CAPTURED"))
        }
        same("no taken trip among many")
        nextId = 10_000 // clear of the rows above
        taken("UBER", "2026-10-19T06:00", 150.0, 12.0)
        same("one taken trip behind three batches")
        db.tripDao().insert(TripEntity(startedAt = at("2026-10-19T05:00"), platform = "UBER", grossMxn = 80.0, distanceKm = 6.0,
            durationMin = 12.0, confirmationEvidenceId = "statement-1", confirmationSource = "ITEMIZED_PAYMENT", confirmedAt = at("2026-10-19T05:10")))
        same("an itemized trip with no offer")
        assertTrue(periods.hasTakenTrip(java.time.Instant.ofEpochMilli(at("2026-10-19T05:30"))))
        assertFalse(periods.hasTakenTrip(java.time.Instant.ofEpochMilli(at("2026-10-19T04:00"))))
    }

    /** The batch query: started by the instant, newest first, a page at a time. */
    @Test fun `trips started by an instant come newest first a page at a time`() = runBlocking {
        listOf("10:00", "11:00", "12:00", "13:00").forEach { taken("UBER", "2026-10-19T$it", 100.0, 10.0) }
        val dao = db.takenTripDao()
        assertEquals(listOf(at("2026-10-19T12:00"), at("2026-10-19T11:00")),
            dao.newestStartedBy(at("2026-10-19T12:30"), 2, 0).map { it.startedAt })
        assertEquals(listOf(at("2026-10-19T10:00")), dao.newestStartedBy(at("2026-10-19T12:30"), 2, 2).map { it.startedAt })
        assertEquals(setOf(1L, 3L), dao.offersByIds(listOf(1L, 3L, 99L)).map { it.id }.toSet())
    }

    @Test fun `OfferRecorder freezes the basis it judged in`() = runBlocking {
        val recorder = OfferRecorder(db.offerDao(), costs, settings, NetProfitEngine())
        settings.saveLimits(PlatformThreshold(11.0, 280.0, 9.0, 230.0), PreferredMetric.IPK, RateBasis.GROSS)
        val seen = at("2026-10-19T14:32")
        // $90.05 for 22.9 km, read in two frames: the second fills the time and is re-judged with the frozen basis
        val first = recorder.record("bid", seen, TripOffer("DIDI", 90.05, 2.9, null, 20.0, 36.0), "OCR", false)
        assertEquals(RateBasis.GROSS.name, first.evaluation!!.rateBasis)
        assertEquals("RED", first.verdict) // 90.05 / 22.9 = 3.93 < 9
        settings.saveLimits(PlatformThreshold(8.0, 200.0, 6.0, 150.0), PreferredMetric.IPK, RateBasis.NET)
        val enriched = recorder.record("bid", seen, TripOffer("DIDI", 90.05, 2.9, 4.0, 20.0, 36.0), "OCR", false, seen + 1_000)
        assertEquals(RateBasis.GROSS.name, enriched.evaluation!!.rateBasis); assertEquals("11.0", enriched.evaluation!!.goal)
        assertEquals(RateBasis.GROSS, enriched.recordedMetrics().verdict.rateBasis)
        assertEquals(CounterOffers(207, 252), enriched.counterOffers()) // 9 × 22.9 = 206.1 → 207; 11 × 22.9 = 251.9 → 252
        // a new offer takes today's NET setting: $96 for 10.4 km is 6.39 neto per km, so only the goal's 113
        val next = recorder.record("next", seen + 60_000, TripOffer("DIDI", 96.0, 0.4, 2.0, 10.0, 20.0), "OCR", false)
        assertEquals(RateBasis.NET.name, next.evaluation!!.rateBasis); assertEquals("YELLOW", next.verdict)
        assertEquals(CounterOffers(null, 113), next.counterOffers())
    }

    /**
     * B-02: with the typical cost, 341/120 per km, $217 for 40 km in 62 min leaves exactly 103⅓, $100 an hour. Exactly on a
     * $100 minimum is yellow, and Pon Tu Precio's minimum is that $217. The rounded cost (2.841…667) used to rate it
     * 99.99…/h: red, and $218.
     */
    @Test fun `an offer exactly on the minimum is judged at it, not under it by the cost's rounding`() = runBlocking {
        val recorder = OfferRecorder(db.offerDao(), costs, settings, NetProfitEngine())
        settings.saveLimits(PlatformThreshold(8.0, 200.0, 6.0, 100.0), PreferredMetric.IPH, RateBasis.NET)
        val row = recorder.record("exact", at("2026-10-19T14:32"), TripOffer("DIDI", 217.0, 0.0, 0.0, 40.0, 62.0), "OCR", false)
        assertEquals("YELLOW", row.verdict)
        assertEquals(CounterOffers(null, 321), recorder.counterOffers(row)) // goal: 200 × 62 ÷ 60 + 113.67 = 320.33 → 321
        val below = recorder.record("below", at("2026-10-19T14:40"), TripOffer("DIDI", 216.0, 0.0, 0.0, 40.0, 62.0), "OCR", false)
        assertEquals("RED", below.verdict)
        assertEquals(CounterOffers(217, 321), recorder.counterOffers(below))
    }

    /**
     * A-05 with Pon Tu Precio: once the ledger refused a frame's write, the chip still asks for its counter-offers, which
     * read the cost versions (in a write transaction that inserts only into an empty table). A full disk refuses row
     * writes, here every insert or update of an offer or a cost version; the counter-offers still come, the same.
     */
    @Test fun `a bid judged on a full disk still gets its counter-offers`() = runBlocking {
        val recorder = OfferRecorder(db.offerDao(), costs, settings, NetProfitEngine())
        settings.saveLimits(PlatformThreshold(8.0, 200.0, 6.0, 100.0), PreferredMetric.IPH, RateBasis.NET)
        suspend fun chip(session: String, observed: Long, offer: TripOffer) = try {
            recorder.record(session, at("2026-10-19T14:32"), offer, "OCR", false, observed)
        } catch (unsaved: UnsavedJudgement) { unsaved.row }.let { it to recorder.counterOffers(it) }
        val bid = TripOffer("DIDI", 216.0, 0.0, 0.0, 40.0, 62.0)
        val (saved, counters) = chip("bid", at("2026-10-19T14:32"), bid)
        assertEquals(CounterOffers(217, 321), counters)
        val sql = db.openHelper.writableDatabase
        for (table in listOf("offers", "running_cost_versions")) for (write in listOf("INSERT", "UPDATE"))
            sql.execSQL("CREATE TRIGGER full_${table}_$write BEFORE $write ON $table BEGIN SELECT RAISE(ABORT, 'database or disk is full'); END")
        val (held, heldCounters) = chip("bid", at("2026-10-19T14:33"), bid)
        assertEquals("The row's next frame could not be saved", saved.lastSeenAt, db.offerDao().forSession("bid")!!.lastSeenAt)
        assertEquals(saved.id, held.id); assertEquals(counters, heldCounters)
        val (fresh, freshCounters) = chip("next", at("2026-10-19T14:34"), bid)
        assertEquals("Saved nowhere", 0L, fresh.id); assertEquals(counters, freshCounters)
    }

    /**
     * Codex final review, finding 1: a frame of an offer read before "Borrar datos del teléfono", still on its way to the
     * ledger, reaches the recorder after the erase. It used to book the erased offer again with its old session and
     * first-seen time. It is judged for the chip and booked nowhere; the next offer is booked.
     */
    @Test fun `an offer read before the erase is judged but never booked after it`() = runBlocking {
        val history = mx.kompara.data.service.HistoryErasures()
        val recorder = OfferRecorder(db.offerDao(), costs, settings, NetProfitEngine(), history)
        val offer = TripOffer("DIDI", 216.0, 0.0, 0.0, 40.0, 62.0)
        val read = history.count()
        recorder.record("erased", at("2026-10-19T14:32"), offer, "OCR", false, erasures = read)
        history.erase { db.localDataDao().eraseHistory() }
        val unsaved = try {
            recorder.record("erased", at("2026-10-19T14:32"), offer, "OCR", false, at("2026-10-19T14:33"), erasures = read)
            null
        } catch (refused: UnsavedJudgement) { refused }
        assertEquals(mx.kompara.data.service.ErasedSince::class.java, unsaved?.cause?.javaClass)
        assertEquals("Judged for the chip, saved nowhere", 0L, unsaved?.row?.id)
        assertEquals(null, db.offerDao().forSession("erased"))
        recorder.record("next", at("2026-10-19T14:40"), offer, "OCR", false, erasures = history.count())
        assertEquals(listOf("next"), db.offerDao().forSession("next")?.let { listOf(it.sessionId) })
    }

    @Test fun `the IMSS month counts the month's taken trips by app plus the typed incentives`() = runBlocking {
        taken("UBER", "2026-10-02T09:00", 12_000.0, 900.0)
        taken("UBER", "2026-10-19T08:00", 487.0, 30.0) // today, before now
        taken("DIDI", "2026-10-05T18:00", 7_942.0, 600.0)
        taken("UBER", "2026-09-30T23:00", 5_000.0, 300.0) // September: out
        taken("UBER", "2026-10-19T20:00", 900.0, 30.0) // after now: out
        taken("DIDI", "2026-10-06T10:00", 300.0, 20.0, accepted = false) // not taken: out
        MonthlyIncentiveRepository(db.monthlyIncentiveDao()).set("UBER", YearMonth.of(2026, 10), 1_800, 0)
        val month = ImssMonthRepository(db, periods).observe(YearMonth.of(2026, 10), asOf, zone).first()
        assertEquals(BigDecimal("21938"), month.need)
        val (uber, didi) = month.apps
        assertEquals("UBER", uber.platform); assertEquals(0, BigDecimal(12_487).compareTo(uber.trips))
        assertEquals(0, BigDecimal(14_287).compareTo(uber.counted)); assertEquals(ImssState.WILL_REACH, uber.state)
        assertEquals("DIDI", didi.platform); assertEquals(0, BigDecimal(7_942).compareTo(didi.counted)); assertEquals(ImssState.WILL_FALL_SHORT, didi.state)
        assertEquals(true, month.combinedReaches)
    }

    @Test fun `an app with trips in the month before has an IMSS block this month`() = runBlocking {
        taken("UBER", "2026-10-02T09:00", 1_000.0, 50.0)
        taken("DIDI", "2026-09-12T09:00", 800.0, 40.0) // September only
        taken("INDRIVE", "2026-08-20T09:00", 500.0, 20.0) // two months back: no block
        val month = ImssMonthRepository(db, periods).observe(YearMonth.of(2026, 10), asOf, zone).first()
        assertEquals(listOf("UBER", "DIDI"), month.apps.map { it.platform })
        assertEquals(0, BigDecimal.ZERO.compareTo(month.apps[1].counted)); assertEquals(ImssState.NO_PACE_YET, month.apps[1].state)
    }

    @Test fun `the slices read the 28 days before today`() = runBlocking {
        taken("UBER", "2026-10-02T09:00", 100.0, 10.0)
        taken("UBER", "2026-10-03T19:00", 300.0, 20.0)
        taken("UBER", "2026-10-19T08:00", 900.0, 10.0) // today: out
        taken("DIDI", "2026-09-20T09:00", 100.0, 10.0) // 29 days ago: out
        val slices = periods.observeSlices(asOf, zone).first()
        assertEquals(LocalDate.of(2026, 9, 21), slices.from); assertEquals(LocalDate.of(2026, 10, 18), slices.to)
        assertEquals(2, slices.trips); assertEquals(setOf("UBER"), slices.byApp.keys)
        // gross 400 / 30 km
        assertEquals(BigDecimal("13.33"), slices.byApp.getValue("UBER").rate(PreferredMetric.IPK, RateBasis.GROSS)!!.setScale(2, RoundingMode.HALF_UP))
    }

    /**
     * S-026: fixed expenses add to the week's bill and to nothing else. The same offer gets the same verdict, rate and
     * counter-offers with every expense saved; the days and the week keep their figures; only the bill changes.
     */
    @Test fun `fixed expenses change no verdict, rate or figure, only the week's bill`() = runBlocking {
        val recorder = OfferRecorder(db.offerDao(), costs, settings, NetProfitEngine())
        settings.saveLimits(PlatformThreshold(8.0, 200.0, 6.0, 150.0), PreferredMetric.IPK, RateBasis.NET)
        taken("UBER", "2026-10-12T09:00", 1_000.0, 10.0)
        taken("DIDI", "2026-10-13T09:00", 600.0, 10.0)
        val window = PeriodWindow(LocalDate.of(2026, 10, 12), LocalDate.of(2026, 10, 18), asOf, zone)
        // Under the mínimo, so Pon Tu Precio has fares to suggest: $50 for 12 km nets 50 − 12 × 34.1/12 = $15.90, $1.33 a km.
        val offer = TripOffer("DIDI", 50.0, 2.0, 4.0, 10.0, 20.0)
        val before = recorder.record("a", at("2026-10-19T14:32"), offer, "OCR", false)
        assertEquals("RED", before.verdict)
        // $6 a km needs 72 + 34.10 = $106.10 → $107; $8 a km, 96 + 34.10 = $130.10 → $131.
        assertEquals(CounterOffers(107, 131), recorder.counterOffers(before))
        val weekBefore = periods.weekSnapshot(window)
        val dayBefore = periods.daySnapshot(PeriodWindow(LocalDate.of(2026, 10, 12), LocalDate.of(2026, 10, 12), asOf, zone))
        CarCostRepository(db.carCostDao()).save(BigDecimal(1500), LocalDate.of(2026, 9, 28), 0)
        val expenses = mx.kompara.data.settings.FixedExpenseRepository(db.fixedExpenseDao())
        for (category in mx.kompara.data.accounting.ExpenseCategory.entries) expenses.save(mx.kompara.data.accounting.ExpenseVersion(0, category,
            LocalDate.of(2026, 10, 1), BigDecimal(1200), mx.kompara.data.accounting.PaymentFrequency.MONTH, 0))
        val after = recorder.record("b", at("2026-10-19T14:33"), offer, "OCR", false)
        assertEquals(before.verdict, after.verdict)
        assertEquals(before.evaluation!!.copy(evaluatedAt = 0), after.evaluation!!.copy(evaluatedAt = 0))
        assertEquals(CounterOffers(107, 131), recorder.counterOffers(after))
        val weekAfter = periods.weekSnapshot(window)
        val dayAfter = periods.daySnapshot(PeriodWindow(LocalDate.of(2026, 10, 12), LocalDate.of(2026, 10, 12), asOf, zone))
        assertEquals(weekBefore.money.contributions, weekAfter.money.contributions)
        assertEquals(weekBefore.money.byApp, weekAfter.money.byApp)
        assertEquals(weekBefore.days.map { it?.tripContribution }, weekAfter.days.map { it?.tripContribution })
        assertEquals(dayBefore.money.contributions, dayAfter.money.contributions)
        assertEquals(weekBefore.car.days, weekAfter.car.days)
        // 1,500 + 3 × 1,200 × 12 ÷ 52 = 2,330.77
        assertEquals(null, weekBefore.car.bill)
        assertEquals(BigDecimal("2330.77"), weekAfter.car.bill!!.setScale(2, RoundingMode.HALF_UP))
        assertEquals(mx.kompara.data.accounting.BillHolds.CAR_AND_PHONE, weekAfter.car.holds)
    }

    /**
     * TD-V4-80, Codex's case: $8,000 a year of insurance and $200 a month of phone are $200 a week, and one $234.10 trip of
     * 12 km at typical costs leaves 234.10 − 12 × 34.10/12 = $200. Both are $200 to the centavo: covered, nothing missing.
     * The trip's contribution itself is not changed (it stays a residue under $200, from the rounded cost per km).
     */
    @Test fun `a week whose trips earn exactly its bill is covered`() = runBlocking {
        val expenses = mx.kompara.data.settings.FixedExpenseRepository(db.fixedExpenseDao())
        expenses.save(mx.kompara.data.accounting.ExpenseVersion(0, mx.kompara.data.accounting.ExpenseCategory.INSURANCE,
            LocalDate.of(2026, 10, 1), BigDecimal(8000), mx.kompara.data.accounting.PaymentFrequency.YEAR, 0))
        expenses.save(mx.kompara.data.accounting.ExpenseVersion(0, mx.kompara.data.accounting.ExpenseCategory.PHONE,
            LocalDate.of(2026, 10, 1), BigDecimal(200), mx.kompara.data.accounting.PaymentFrequency.MONTH, 0))
        taken("UBER", "2026-10-12T09:00", 234.10, 12.0)
        val week = periods.weekSnapshot(PeriodWindow(LocalDate.of(2026, 10, 12), LocalDate.of(2026, 10, 18), asOf, zone))
        assertEquals(0, BigDecimal(200).compareTo(week.car.bill))
        assertTrue("the contribution is untouched", week.car.earned < BigDecimal(200))
        assertEquals(BigDecimal("200.00"), week.car.earned.setScale(2, RoundingMode.HALF_UP))
        assertEquals(DayOfWeek.MONDAY, week.car.coveredOn)
        assertEquals(null, week.car.missing); assertEquals(0, BigDecimal.ZERO.compareTo(week.car.yours))
    }

    @Test fun `the week carries its car bill`() = runBlocking {
        CarCostRepository(db.carCostDao()).save(BigDecimal(1500), LocalDate.of(2026, 9, 28), 0)
        taken("UBER", "2026-10-12T09:00", 1_000.0, 10.0) // Monday: 1,000 − 28.42 = 971.58
        taken("UBER", "2026-10-13T09:00", 600.0, 10.0) // Tuesday: 571.58 → 1,543.17 ≥ 1,500
        val week = periods.weekSnapshot(PeriodWindow(LocalDate.of(2026, 10, 12), LocalDate.of(2026, 10, 18), asOf, zone))
        assertEquals(0, BigDecimal(1500).compareTo(week.car.bill)); assertEquals(DayOfWeek.TUESDAY, week.car.coveredOn)
        assertEquals(BigDecimal("43.17"), week.car.yours!!.setScale(2, RoundingMode.HALF_UP))
        assertEquals(0, week.money.tripContribution!!.compareTo(week.car.earned)) // the bill never changes the week's figure
    }
}
