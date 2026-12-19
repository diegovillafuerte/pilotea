package mx.kompara.data.db.entity

/**
 * Lifecycle and payment confirmation are independent axes. [END_UNOBSERVED] (A-04): taken, but another
 * offer was taken, or its shift ended, before this trip's end was seen. It keeps its economics and no end
 * time, and is no longer open: no later observation lands on it.
 */
enum class TripLifecycle { ACCEPTED_ESTIMATE, IN_PROGRESS, FINISHED, UNKNOWN, CANCELLED, END_UNOBSERVED }

val TripEntity.hasItemConfirmation: Boolean get() = !confirmationEvidenceId.isNullOrBlank() &&
    confirmationSource == "ITEMIZED_PAYMENT" && confirmedAt != null

val TripEntity.isIncomeEligible: Boolean get() = lifecycle in setOf(
    TripLifecycle.ACCEPTED_ESTIMATE.name, TripLifecycle.IN_PROGRESS.name, TripLifecycle.FINISHED.name,
    TripLifecycle.END_UNOBSERVED.name,
) && (offerId != null || hasItemConfirmation)
