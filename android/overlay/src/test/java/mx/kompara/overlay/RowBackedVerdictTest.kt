package mx.kompara.overlay

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import mx.kompara.capture.OfferEvent
import mx.kompara.data.accounting.RunningCostInputs
import mx.kompara.data.accounting.RunningCostMode
import mx.kompara.data.settings.CostProfileRepository
import mx.kompara.data.settings.PlatformThreshold
import mx.kompara.data.settings.PreferredMetric
import mx.kompara.data.settings.RateBasis
import mx.kompara.data.settings.SettingsRepository
import mx.kompara.metrics.CounterOffers
import mx.kompara.metrics.NetProfitEngine
import mx.kompara.metrics.OfferRecorder
import mx.kompara.parsers.model.OfferCard
import mx.kompara.data.db.dao.OfferDao
import mx.kompara.data.db.entity.OfferEntity
import mx.kompara.ui.components.ReglaBand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.math.BigDecimal

/**
 * v4 (WP-B): the chip painted from the ledger row carries the row's frozen basis and, on a Pon Tu
 * Precio card, the counter-offers that reach the row's frozen limits. Kit figures: cost 24.50 ÷ 12 +
 * 0.80 per km; limits $8 / $6 neto, $11 / $9 bruto.
 */
class RowBackedVerdictTest {
    @get:Rule val folder = TemporaryFolder()
    private val kitCost = RunningCostInputs(RunningCostMode.GAS, BigDecimal("0.8"), BigDecimal("24.5"), BigDecimal("12"))

    private fun evaluate(card: OfferCard, threshold: PlatformThreshold, basis: RateBasis) = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val settings = SettingsRepository(PreferenceDataStoreFactory.create(scope = scope) {
                java.io.File(folder.root, "settings-${System.nanoTime()}.preferences_pb") })
            settings.saveLimits(threshold, PreferredMetric.IPK, basis)
            val recorder = OfferRecorder(BoundaryOfferDao(), CostProfileRepository(BoundaryCostProfileDao(kitCost)), settings, NetProfitEngine())
            RowBackedVerdict.evaluate(recorder, OfferEvent.Parsed(card.platform, 1_000, card))
        } finally { scope.cancel() }
    }

    private fun card(fare: Double, pickupKm: Double, pickupMin: Double, tripKm: Double, tripMin: Double, platform: String, variant: String? = null) =
        OfferCard(platform, variant, fare, pickupKm, pickupMin, tripKm, tripMin, paymentBasis = "DRIVER_PAYMENT",
            captureSource = "OCR", sessionId = "s-$fare-$variant")

    @Test fun `a Pon Tu Precio card carries the counter-offers of the row's frozen limits, any other card none`() {
        val neto = PlatformThreshold(8.0, 200.0, 6.0, 150.0)
        // S5: $90.05 for 22.9 km, 1.09 neto per km: from $203 the mínimo, from $249 the meta.
        val bid = evaluate(card(90.05, 2.0, 8.0, 20.9, 36.0, RealGeometryFixtures.DIDI, "bid"), neto, RateBasis.NET)
        assertEquals(CounterOffers(203, 249), bid.state.regla.counterOffers)
        assertEquals(203, bid.state.regla.trayMinimum)
        assertEquals("$1.09", bid.state.regla.rateText)
        assertNull(evaluate(card(90.05, 2.0, 8.0, 20.9, 36.0, RealGeometryFixtures.DIDI), neto, RateBasis.NET).state.regla.counterOffers)
        assertNull(evaluate(card(90.05, 2.0, 8.0, 20.9, 36.0, RealGeometryFixtures.DIDI, "surge"), neto, RateBasis.NET).state.regla.counterOffers)
    }

    /** A ledger whose disk fills on demand: every write is refused from then on, reads still work. */
    private class FillingOfferDao(private val rows: BoundaryOfferDao = BoundaryOfferDao()) : OfferDao by rows {
        var full = false
        // Room's SQLiteFullException needs the Android runtime; any refused write takes the same path.
        private fun refuse(): Nothing = throw java.io.IOException("database or disk is full")
        override suspend fun insert(offer: OfferEntity): Long = if (full) refuse() else rows.insert(offer)
        override suspend fun touch(id: Long, at: Long) = if (full) refuse() else rows.touch(id, at)
        override suspend fun enrichPending(expected: OfferEntity, enriched: OfferEntity): OfferEntity =
            if (full) refuse() else rows.enrichPending(expected, enriched)
    }

    // A-05: the disk fills while an offer is on screen. Its row can no longer be enriched or touched, and a new offer's
    // row is refused outright; the chip paints the judgement either way.
    @Test fun `a ledger that stops taking writes mid-offer still paints the judgement`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val settings = SettingsRepository(PreferenceDataStoreFactory.create(scope = scope) {
                java.io.File(folder.root, "settings-full.preferences_pb") })
            settings.saveLimits(PlatformThreshold(8.0, 200.0, 6.0, 150.0), PreferredMetric.IPK, RateBasis.NET)
            val offers = FillingOfferDao()
            val recorder = OfferRecorder(offers, CostProfileRepository(BoundaryCostProfileDao(kitCost)), settings, NetProfitEngine())
            val uber = RealGeometryFixtures.UBER
            // $148 for 12 km; the first frame has not read the pickup minutes yet.
            val first = RowBackedVerdict.evaluate(recorder, OfferEvent.Parsed(uber, 1_000,
                card(148.0, 2.0, 6.0, 10.0, 18.0, uber).copy(pickupEtaMin = null)))
            offers.full = true
            val filled = RowBackedVerdict.evaluate(recorder, OfferEvent.Parsed(uber, 2_000, card(148.0, 2.0, 6.0, 10.0, 18.0, uber)))
            assertEquals("The same offer's row", first.row.id, filled.row.id)
            assertEquals("Judged with the minutes this frame read", 6.0, filled.row.pickupMin!!, 0.0)
            assertEquals(first.state.regla.rateText, filled.state.regla.rateText)
            assertTrue(filled.state.regla.band is ReglaBand.Rated)
            val refused = RowBackedVerdict.evaluate(recorder, OfferEvent.Parsed(uber, 3_000, card(96.0, 0.4, 2.0, 10.0, 20.0, uber)))
            assertEquals("Saved nowhere", 0L, refused.row.id)
            assertTrue(refused.state.regla.band is ReglaBand.Rated)
        } finally { scope.cancel() }
    }

    @Test fun `a row judged in bruto paints the gross rate and the bruto counter-offers`() {
        val bruto = PlatformThreshold(11.0, 280.0, 9.0, 230.0)
        // S10: $148 for 12 km, 12.33 bruto per km, green against $11.
        val uber = evaluate(card(148.0, 2.0, 6.0, 10.0, 18.0, RealGeometryFixtures.UBER), bruto, RateBasis.GROSS)
        assertEquals(RateBasis.GROSS, uber.state.regla.basis)
        assertEquals("$12.33", uber.state.regla.rateText)
        assertEquals("GROSS", uber.row.evaluation!!.rateBasis)
        // The S5 bid in bruto: 3.93 per km; 9 × 22.9 = 206.1 → $207, 11 × 22.9 = 251.9 → $252.
        val bid = evaluate(card(90.05, 2.0, 8.0, 20.9, 36.0, RealGeometryFixtures.DIDI, "bid"), bruto, RateBasis.GROSS)
        assertEquals(CounterOffers(207, 252), bid.state.regla.counterOffers)
        assertEquals("bruto", bid.state.regla.basisWord)
    }
}
