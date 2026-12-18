package mx.kompara.sync.api

import kotlinx.serialization.Serializable

/**
 * Wire DTO for the app-config endpoint (B-050). Field names match the backend's response shape exactly
 * (GET /v1/config/app): the paywall kill switch and whether Pregúntale a Kompara is on (S-025).
 */
@Serializable
data class AppConfigResponse(
    /** true = premium gating active (normal); false = everything unlocked (launch promo). */
    val paywallEnabled: Boolean,
    /** S-025: the server answers `POST /v1/ask` (`ENABLE_ASK=true`). Absent from an older server: off. */
    val askEnabled: Boolean = false,
)
