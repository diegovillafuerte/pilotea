package mx.kompara.data.rollup

import mx.kompara.data.accounting.*
import mx.kompara.data.db.entity.*
import java.time.Instant
import java.time.ZoneId

/** Linked, readable estimates enter the ledger once; lifecycle never implies payment confirmation. */
fun capturedIncomeRecords(trips: List<TripEntity>, offers: List<OfferEntity>, computedAt: Long, zone: ZoneId): List<IncomeRecord> {
    val byId = offers.associateBy { it.id }
    return trips.once().mapNotNull { trip ->
        val offer = byId[trip.offerId]
        if (!trip.taken(offer, computedAt) || !trip.paymentRead || trip.distanceKm == null ||
            trip.distanceKm < 0 || !trip.distanceKm.isFinite()) return@mapNotNull null
        val date = Instant.ofEpochMilli(trip.startedAt).atZone(zone).toLocalDate()
        // A trip whose end went unseen before the next acceptance is taken, not under way (A-04).
        val inProgress = trip.lifecycle != TripLifecycle.END_UNOBSERVED.name && (trip.endedAt == null || trip.endedAt > computedAt)
        IncomeRecord("trip:${trip.id}", trip.platform, Coverage(date, date), MoneySource.CAPTURED_ESTIMATE,
            requireNotNull(trip.grossMxn).decimal(), trip.distanceKm.decimal(), 1, startedAt = trip.startedAt,
            minutes = trip.durationMin?.takeIf { it.isFinite() && it >= 0 }?.decimal(),
            lifecycle = if (trip.hasItemConfirmation) MoneyLifecycle.ITEM_CONFIRMED
                else if (inProgress) MoneyLifecycle.IN_PROGRESS else MoneyLifecycle.TAKEN_ESTIMATE,
            inProgress = if (inProgress) 1 else 0,
            costVersionId = offer?.evaluation?.costVersionId, costVersionLocked = offer?.evaluation != null,
            fieldSources = if (trip.hasItemConfirmation) mapOf(MoneyField.PAYMENT to requireNotNull(trip.confirmationEvidenceId))
                else MoneyField.entries.associateWith { "offer:${offer?.id}" })
    }
}

/**
 * M2: taken trips whose payment was never read (an offer accepted before its fare was). Each is a trip of its
 * day and never money: no fare is invented, and no average divides by it.
 */
fun unreadFareTrips(trips: List<TripEntity>, offers: List<OfferEntity>, computedAt: Long): List<TripEntity> {
    val byId = offers.associateBy { it.id }
    return trips.once().filter { it.taken(byId[it.offerId], computedAt) && !it.paymentRead }
}

/**
 * S-025: taken trips, a trip whose fare was never read included: the trips Ganancias counts ([capturedIncomeRecords] plus
 * [unreadFareTrips]). An offer seen, declined or left is not one.
 */
fun takenTrips(trips: List<TripEntity>, offers: List<OfferEntity>, computedAt: Long): List<TripEntity> {
    val byId = offers.associateBy { it.id }
    return trips.once().filter { it.taken(byId[it.offerId], computedAt) }
}

private fun List<TripEntity>.once() = distinct().distinctBy { it.offerId?.let { id -> "offer:$id" } ?: "trip:${it.id}" }

/** Started by [computedAt], linked to its accepted offer (or itemized), with captured inputs. */
private fun TripEntity.taken(offer: OfferEntity?, computedAt: Long) = startedAt <= computedAt && isIncomeEligible &&
    inputProvenance != "LEGACY_UNSPECIFIED" && (hasItemConfirmation || offer?.outcome == OfferOutcome.ACCEPTED.name)

private val TripEntity.paymentRead get() = paymentBasis == "DRIVER_PAYMENT" && grossMxn != null && grossMxn >= 0 && grossMxn.isFinite()
