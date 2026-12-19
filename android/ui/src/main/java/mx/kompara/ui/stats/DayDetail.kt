package mx.kompara.ui.stats

import mx.kompara.data.db.entity.OfferEntity
import mx.kompara.data.db.entity.OfferOutcome
import mx.kompara.data.db.entity.TripEntity
import mx.kompara.metrics.VerdictLevel
import mx.kompara.data.db.entity.TripLifecycle
import mx.kompara.data.db.entity.OfferEvaluation
import mx.kompara.data.db.entity.hasItemConfirmation
import mx.kompara.data.settings.PlatformThreshold
import mx.kompara.data.settings.PreferredMetric
import mx.kompara.data.settings.RateBasis

/** One captured offer in the day's list, with its persisted verdict (null if never evaluated). */
data class OfferRowModel(
    val offerId: Long,
    val seenAt: Long,
    val platform: String,
    val fareMxn: Double?,
    val outcome: OfferOutcome,
    val verdict: VerdictLevel?,
    val lifecycle: TripLifecycle? = null,
    val itemConfirmed: Boolean = false,
    val evaluation: OfferEvaluation? = null,
) {
    val inProgress: Boolean get() = lifecycle == TripLifecycle.ACCEPTED_ESTIMATE || lifecycle == TripLifecycle.IN_PROGRESS
    /** Taken and no longer under way: finished, or its end went unseen before the next acceptance. */
    val taken: Boolean get() = (lifecycle == TripLifecycle.FINISHED || lifecycle == TripLifecycle.END_UNOBSERVED) &&
        outcome == OfferOutcome.ACCEPTED
    val outcomeLabel: String get() = when {
        lifecycle == TripLifecycle.CANCELLED || outcome == OfferOutcome.CANCELLED -> "Se canceló"
        inProgress -> "En curso"
        evaluation?.unavailableReason == "FARE" -> "Sin lectura"
        taken -> "La tomaste"
        outcome in setOf(OfferOutcome.NOT_TAKEN, OfferOutcome.DECLINED, OfferOutcome.EXPIRED) -> "Se fue sin tomar"
        else -> "Sin confirmar"
    }
    val contributionLabel: String? get() = when {
        evaluation?.contribution == null -> null
        inProgress -> "Te deja"
        taken -> "Te dejó"
        outcome in setOf(OfferOutcome.NOT_TAKEN, OfferOutcome.DECLINED, OfferOutcome.EXPIRED) -> "Te habría dejado"
        else -> null
    }

    /**
     * “A esa hora” when a limit the sentence names (green: the goal; yellow: both; red: the minimum),
     * the unit or the basis it was judged in is not the driver's current one.
     */
    fun historicalLimitSuffix(current: PlatformThreshold, unit: PreferredMetric, basis: RateBasis): String? {
        val snapshot = evaluation ?: return null
        val km = snapshot.unit == PreferredMetric.IPK.name
        if (verdict == null || verdict == VerdictLevel.UNKNOWN) return null
        fun same(saved: String, now: Double) = saved.toBigDecimal().compareTo(now.toBigDecimal()) == 0
        val goal = same(snapshot.goal, if (km) current.minPerKmMxn else current.minPerHourMxn)
        val minimum = same(snapshot.minimum, if (km) current.redPerKmMxn else current.redPerHourMxn)
        val named = when (verdict) { VerdictLevel.GREEN -> goal; VerdictLevel.RED -> minimum; else -> goal && minimum }
        return if (named && snapshot.unit == unit.name && RateBasis.fromName(snapshot.rateBasis) == basis) "" else " a esa hora"
    }
}

/**
 * Folds the day's offers, each with its trip when it has one, into the rows [DayPresentation] lists,
 * newest first. The caller supplies the rows already scoped to the day window.
 */
object DayDetailBuilder {

    fun rows(trips: List<TripEntity>, offers: List<OfferEntity>): List<OfferRowModel> = offers.map { offer ->
        val trip = trips.firstOrNull { it.offerId == offer.id }
        offer.toRow().copy(lifecycle = trip?.let { runCatching { TripLifecycle.valueOf(it.lifecycle) }.getOrNull() },
            itemConfirmed = trip?.hasItemConfirmation == true)
    }.sortedByDescending { it.seenAt }

    private fun OfferEntity.toRow(): OfferRowModel = OfferRowModel(
        offerId = id,
        seenAt = seenAt,
        platform = platform,
        fareMxn = fareMxn.takeUnless { inputProvenance == "LEGACY_UNSPECIFIED" || paymentBasis != "DRIVER_PAYMENT" },
        evaluation = evaluation,
        outcome = runCatching { OfferOutcome.valueOf(outcome) }.getOrDefault(OfferOutcome.PENDING),
        verdict = verdict?.let { name -> runCatching { VerdictLevel.valueOf(name) }.getOrNull() },
    )
}
