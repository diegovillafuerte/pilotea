package mx.kompara.ui.ask

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import mx.kompara.data.accounting.RunningCostInputs
import mx.kompara.data.db.KomparaDatabase
import mx.kompara.data.db.entity.OfferEntity
import mx.kompara.data.db.entity.TripEntity
import mx.kompara.data.settings.CarCostRepository
import mx.kompara.data.settings.CostProfileRepository
import mx.kompara.data.settings.MonthlyIncentiveRepository
import mx.kompara.data.settings.SettingsRepository
import mx.kompara.metrics.PeriodMoneyRepository
import mx.kompara.metrics.imss.ImssMonthRepository
import mx.kompara.ui.stats.AppClock
import mx.kompara.ui.stats.ImssViewModel
import mx.kompara.ui.stats.imssInstant
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Pregúntale a Kompara's facts on a real ledger (S-025): no taken trip means no request; a fare never read is said as
 * Ganancias says it, never as $0; IMSS is read at the IMSS screen's own instant.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AskSourcesTest {
    private class Memory : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences) = transform(data.value).also { data.value = it }
    }
    private val zone = ZoneId.of("America/Mexico_City")
    private lateinit var db: KomparaDatabase
    private lateinit var money: PeriodMoneyRepository
    private lateinit var imss: ImssMonthRepository
    private var now = at("2026-10-19T15:00")
    private var nextId = 1L

    private fun at(local: String) = LocalDateTime.parse(local).atZone(zone).toInstant().toEpochMilli()

    @Before fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), KomparaDatabase::class.java).build()
        val running = CostProfileRepository(db.costProfileDao())
        running.saveRunningCosts(RunningCostInputs.TYPICAL, at("2026-10-01T00:00"), at("2026-10-01T00:00"))
        money = PeriodMoneyRepository(db, running, CarCostRepository(db.carCostDao()))
        imss = ImssMonthRepository(db, money)
    }
    @After fun tearDown() = db.close()

    private fun source() = RepositoryAskFacts(money, imss, SettingsRepository(Memory()), AppClock { now }, zone)

    /** A trip taken from an offer whose fare was read. */
    private suspend fun taken(app: String, local: String, fare: Double, km: Double, ended: Boolean = true) {
        val id = nextId++
        db.offerDao().insert(OfferEntity(id = id, seenAt = at(local) - 60_000, platform = app, fareMxn = fare, distanceKm = km,
            durationMin = 20.0, sessionId = "s$id", outcome = "ACCEPTED"))
        db.tripDao().insert(TripEntity(id = id, offerId = id, startedAt = at(local), endedAt = if (ended) at(local) + 600_000 else null,
            platform = app, grossMxn = fare, distanceKm = km, durationMin = 20.0))
    }

    @Test fun `offers seen but never taken are no history and nothing is built`() = runBlocking {
        for ((i, outcome) in listOf("NOT_TAKEN", "UNKNOWN", "PENDING").withIndex()) {
            db.offerDao().insert(OfferEntity(seenAt = at("2026-10-19T1$i:00"), platform = "UBER", fareMxn = 120.0, distanceKm = 10.0,
                durationMin = 20.0, sessionId = "d$i", outcome = outcome))
        }
        assertEquals(AskFactSheet.NO_HISTORY, source().sheet())
    }

    /**
     * M2's fixture from GananciasScreenTest: Monday's only trip, a DiDi acceptance whose fare was never read. Ganancias says
     * "1 viaje" and "Falta la tarifa de 1 viaje"; the week's bar says the missing fare to TalkBack, never "$0". Ask does too.
     */
    @Test fun `a trip whose fare was never read counts as history and is said as Ganancias says it, never as $0`() = runBlocking {
        val offer = db.offerDao().insert(OfferEntity(seenAt = at("2026-10-19T14:00"), platform = "DIDI", fareMxn = null,
            distanceKm = 3.3, durationMin = 22.0, pickupKm = 1.2, tripKm = 2.1, pickupMin = 8.0, tripMin = 14.0,
            sessionId = "bid", paymentBasis = "UNCONFIRMED"))
        db.tripDao().accept(TripEntity(offerId = offer, startedAt = at("2026-10-19T14:00") + 5_000, platform = "DIDI",
            grossMxn = null, distanceKm = null, durationMin = null))
        val sheet = source().sheet()
        assertTrue(sheet.hasHistory)
        val values = sheet.facts.associate { it.id to it.value }
        assertNull(values["semana.dia.lunes"]); assertNull(values["hoy.ganancia"]); assertNull(values["semana.ganancia"])
        assertEquals("1 viaje", values["hoy.viajes"]); assertEquals("1 viaje", values["hoy.sin_tarifa"])
        assertEquals("1 viaje", values["semana.viajes"]); assertEquals("1 viaje", values["semana.sin_tarifa"])
        assertTrue(sheet.missing.toString(), "Esta semana, el lunes 19 oct: Falta la tarifa de 1 viaje" in sheet.missing)
        assertTrue(sheet.missing.toString(), "Hoy: 1 viaje. Falta la tarifa de 1 viaje" in sheet.missing)
        assertTrue("$0 is never said: ${sheet.facts}", sheet.facts.none { it.value == "$0" })
    }

    /** The IMSS screen reads its month at the start of the minute; Ganancias at the clock's own instant. */
    @Test fun `IMSS is read at the IMSS screen's instant, Hoy at Ganancias'`() = runBlocking {
        taken("DIDI", "2026-10-19T10:00", 100.0, 10.0)
        taken("DIDI", "2026-10-19T15:00:10", 50.0, 5.0, ended = false)
        now = at("2026-10-19T15:00:30")
        val values = source().sheet().facts.associate { it.id to it.value }
        assertEquals(java.time.Instant.ofEpochMilli(at("2026-10-19T15:00")), imssInstant(java.time.Instant.ofEpochMilli(now)))
        // The IMSS screen itself, on the same clock and ledger: Ask says what it shows.
        kotlinx.coroutines.Dispatchers.setMain(kotlinx.coroutines.Dispatchers.Unconfined)
        val owner = androidx.lifecycle.ViewModelStore()
        try {
            val screen = androidx.lifecycle.ViewModelProvider(owner, object : androidx.lifecycle.ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST") override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T =
                    ImssViewModel(androidx.lifecycle.SavedStateHandle(), imss, MonthlyIncentiveRepository(db.monthlyIncentiveDao()),
                        AppClock { now }, zone) as T
            })[ImssViewModel::class.java]
            val shown = kotlinx.coroutines.withTimeout(10_000) { screen.uiState.first { it.view != null } }.view!!
            assertEquals(shown.blocks.single().amount, values["imss.didi.lleva"]); assertEquals("$100", values["imss.didi.lleva"])
            assertEquals(shown.title, values["imss.mes"]); assertEquals(shown.need, values["imss.monto"])
        } finally { owner.clear(); kotlinx.coroutines.Dispatchers.resetMain() }
        // Hoy already has the trip begun twenty seconds ago, as Ganancias does at this instant.
        assertEquals("2 viajes", values["hoy.viajes"])
    }

    /** Comparar counts the 28 days before today, so within one day the instant it is read at changes nothing. */
    @Test fun `Comparar's figures depend on the day only`() = runBlocking {
        taken("UBER", "2026-10-18T23:58", 120.0, 12.0) // under way at 00:05, ended at 00:08
        val early = money.observeSlices(java.time.Instant.ofEpochMilli(at("2026-10-19T00:05")), zone).first()
        val late = money.observeSlices(java.time.Instant.ofEpochMilli(at("2026-10-19T15:00")), zone).first()
        assertEquals(early, late); assertEquals(1, late.trips)
    }
}
