package mx.kompara.sync.ask

import kotlinx.serialization.Serializable

/**
 * One figure the phone computed, as Pregúntale a Kompara sends it (S-025): a stable dotted [id], a [label] saying what it
 * is, and the [value] exactly as the app displays it. An answer can show only these values: each figure comes back as a
 * `{id}` placeholder the phone fills in.
 */
@Serializable
data class AskFact(val id: String, val label: String, val value: String) {
    /** The server's bounds (backend/src/routes/ask.ts): a fact outside them would turn the whole request into a 400. */
    val sendable: Boolean get() = ID.matches(id) && label.length in 1..MAX_LABEL && value.length in 1..MAX_VALUE

    companion object {
        val ID = Regex("^[a-z][a-z0-9_.]{0,63}$")
        const val MAX_LABEL = 160
        const val MAX_VALUE = 60
        const val MAX_FACTS = 150
        const val MAX_MISSING = 20
        const val MAX_QUESTION = 300
    }
}

/** POST /v1/ask's body. Nothing else of the driver's goes in it. */
@Serializable
internal data class AskRequestBody(val question: String, val facts: List<AskFact>, val missing: List<String>)

/**
 * TD-V4-91: the question itself (the final `POST /v1/ask`, after any registration) answered 404. Only a candidate for
 * "switched off"; a 404 from registering the device stays an ordinary [mx.kompara.sync.api.ApiException].
 */
internal class AskNotFoundException : Exception("POST /v1/ask answered 404")

/** The three kinds of reply the server words (`ASK_KINDS`). */
enum class AskKind(val wire: String) { ANSWER("answer"), MISSING_DATA("missing_data"), OUT_OF_SCOPE("out_of_scope") }

/** What one question came to, for the screen. Nothing here is stored. */
sealed interface AskOutcome {
    /** A reply that passed [AskAnswerCheck]: [text] has every placeholder replaced by its fact's value. */
    data class Answered(val kind: AskKind, val text: String) : AskOutcome
    /** The reply failed the phone's check, could not be read, or the server refused the request (400). */
    data object Rejected : AskOutcome
    /** 429 `daily_limit`: this phone's questions for today are used up. */
    data object DailyLimit : AskOutcome
    /** 503, 401 after registering, or any other server error. */
    data object Unavailable : AskOutcome
    /**
     * TD-V4-91: the question got a 404 and the app config, fetched then, says Ask is off (the server does not mount the
     * route). Its entry is hidden. A 404 the config does not confirm is [Unavailable].
     */
    data object SwitchedOff : AskOutcome
    /** The request never got an answer: no network, or a timeout. */
    data object NoConnection : AskOutcome
}

/** The one call Pregúntale a Kompara makes; a seam so the screen's tests need no network. */
fun interface AskClient {
    suspend fun ask(question: String, facts: List<AskFact>, missing: List<String>): AskOutcome
}
