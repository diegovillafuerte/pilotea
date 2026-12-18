package mx.kompara.sync.ask

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.text.Normalizer

/**
 * The phone's copy of the server's `validateAskAnswer` (backend/src/ask/ask.ts), rule for rule and in the same order. The
 * phone is the authority: a reply reaches the driver only when it passes here, whatever the server checked (the server's
 * check only saves a round trip). [NUMBER_WORDS], [ANSWER_ALPHABET], [OUT_OF_SCOPE_ANSWER] and every case of
 * backend/src/ask/validator-cases.json are asserted equal to the server's by AskAnswerCheckTest, so the two cannot drift.
 *
 * The invariant: outside its `{fact_id}` placeholders an answer is plain Spanish prose in [ANSWER_ALPHABET], so every
 * figure the driver sees is a value the phone computed.
 */
object AskAnswerCheck {
    const val MAX_ANSWER_CHARS = 500

    /** What the phone shows for a reply of kind `out_of_scope`, whatever text arrived (the server's `OUT_OF_SCOPE_ANSWER`). */
    const val OUT_OF_SCOPE_ANSWER =
        "Puedo contestarte sobre tus viajes, tus ganancias, tus horas y tus costos, como los registra Kompara."

    /** Every character an answer may use outside its placeholders (the server's `ANSWER_ALPHABET`). */
    const val ANSWER_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyzÁÉÍÓÚÜÑáéíóúüñ .,;:!?¿¡()\""

    /** Words an answer may not contain outside a placeholder (the server's `NUMBER_WORDS`); "un" and "una" are allowed. */
    val NUMBER_WORDS: List<String> = listOf(
        "cero", "uno",
        "dos", "tres", "cuatro", "cinco", "seis", "siete", "ocho", "nueve", "diez",
        "once", "doce", "trece", "catorce", "quince",
        "dieciséis", "diecisiete", "dieciocho", "diecinueve", "veinte",
        "veintiún", "veintiuno", "veintiuna", "veintidós", "veintitrés", "veinticuatro",
        "veinticinco", "veintiséis", "veintisiete", "veintiocho", "veintinueve",
        "treinta", "cuarenta", "cincuenta", "sesenta", "setenta", "ochenta", "noventa",
        "cien", "ciento", "cientos",
        "doscientos", "doscientas", "trescientos", "trescientas", "cuatrocientos", "cuatrocientas",
        "quinientos", "quinientas", "seiscientos", "seiscientas", "setecientos", "setecientas",
        "ochocientos", "ochocientas", "novecientos", "novecientas",
        "mil", "miles", "millón", "millones", "billón", "billones", "trillón", "trillones",
        "medio", "media", "mitad", "doble", "triple", "par", "docena", "docenas",
        "decena", "decenas", "centena", "centenas", "millar", "millares",
        "cuarto", "cuartos", "tercio", "tercios",
    )

    /** The server's rejection reasons, by their wire names. */
    enum class Rejection(val wire: String) {
        SHAPE("shape"), CHARSET("charset"), UNKNOWN_PLACEHOLDER("unknown_placeholder"),
        PLACEHOLDER_BOUNDARY("placeholder_boundary"), NUMBER_WORD("number_word"), UNGROUNDED("ungrounded"),
    }

    sealed interface Result {
        /** [answer] is the NFC text to show (still with its placeholders), or [OUT_OF_SCOPE_ANSWER]. */
        data class Passed(val kind: AskKind, val answer: String) : Result
        data class Failed(val reason: Rejection) : Result
    }

    private val ACCENTS = mapOf('á' to 'a', 'é' to 'e', 'í' to 'i', 'ó' to 'o', 'ú' to 'u', 'ü' to 'u', 'ñ' to 'n')
    /** Lower-case and strip the accents of a word already in [ANSWER_ALPHABET]. */
    private fun foldWord(word: String): String = word.lowercase().map { ACCENTS[it] ?: it }.joinToString("")

    private val FOLDED_NUMBER_WORDS = NUMBER_WORDS.map(::foldWord).toSet()
    /** Text between two placeholders that would read as a decimal point or comma. */
    private val DECIMAL_WORDS = setOf("punto", "coma")
    /** One-letter words that may stand alone between two placeholders: listing two values builds no figure. */
    private val CONJUNCTIONS = setOf("y", "o")
    private val ALPHABET = ANSWER_ALPHABET.codePoints().toArray().toSet()
    private val PLACEHOLDER = Regex("""\{([^{}]*)\}""")
    /** What may come right before a placeholder (besides the start of the text). */
    private val BEFORE_PLACEHOLDER = setOf(' ', '(', '¿', '¡', '"')
    /** What may come right after a placeholder (besides the end of the text). */
    private val AFTER_PLACEHOLDER = setOf(' ', '.', ',', ';', ':', '!', '?', ')', '"')
    private val WORD = Regex("[A-Za-zÁÉÍÓÚÜÑáéíóúüñ]+")
    private val KINDS = AskKind.entries.associateBy { it.wire }

    /**
     * Check a reply body before anything of it reaches the driver. In order, the first failure is the reason:
     * 1. `shape`: exactly `{ kind, answer }`, a known kind and a string answer. A reply of kind `out_of_scope` then passes
     *    with [OUT_OF_SCOPE_ANSWER] in place of its text. The other answers are normalised to NFC (what is checked and
     *    returned) and must be 1 to [MAX_ANSWER_CHARS] characters.
     * 2. `charset`: outside well-formed `{...}` placeholders, every character is in [ANSWER_ALPHABET].
     * 3. `unknown_placeholder`: every placeholder names a fact id of this request.
     * 4. `placeholder_boundary`: right before each placeholder, the start, a space or one of ( ¿ ¡ "; right after it, the
     *    end, a space or one of . , ; : ! ? ) "; between two placeholders at least one word of two or more letters or
     *    exactly "y" or "o" (any case), and not just "punto" or "coma".
     * 5. `number_word`: outside placeholders, no word of [NUMBER_WORDS].
     * 6. `ungrounded`: a reply of kind `answer` cites at least one fact by placeholder.
     */
    fun check(reply: JsonElement, factIds: Set<String>): Result {
        // zod's strictObject: exactly these two keys.
        val body = reply as? JsonObject ?: return Result.Failed(Rejection.SHAPE)
        if (body.keys != setOf("kind", "answer")) return Result.Failed(Rejection.SHAPE)
        val kind = (body["kind"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(KINDS::get)
            ?: return Result.Failed(Rejection.SHAPE)
        val raw = (body["answer"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return Result.Failed(Rejection.SHAPE)
        if (kind == AskKind.OUT_OF_SCOPE) return Result.Passed(kind, OUT_OF_SCOPE_ANSWER)
        val answer = Normalizer.normalize(raw, Normalizer.Form.NFC)
        if (answer.length !in 1..MAX_ANSWER_CHARS) return Result.Failed(Rejection.SHAPE)

        val outside = PLACEHOLDER.replace(answer, " ")
        if (outside.codePoints().anyMatch { it !in ALPHABET }) return Result.Failed(Rejection.CHARSET)

        val placeholders = PLACEHOLDER.findAll(answer).toList()
        if (placeholders.any { it.groupValues[1] !in factIds }) return Result.Failed(Rejection.UNKNOWN_PLACEHOLDER)

        placeholders.forEachIndexed { i, match ->
            val start = match.range.first
            val end = match.range.last + 1
            val before = answer.getOrNull(start - 1)
            val after = answer.getOrNull(end)
            if (before != null && before !in BEFORE_PLACEHOLDER) return Result.Failed(Rejection.PLACEHOLDER_BOUNDARY)
            if (after != null && after !in AFTER_PLACEHOLDER) return Result.Failed(Rejection.PLACEHOLDER_BOUNDARY)
            val next = placeholders.getOrNull(i + 1)
            if (next != null) {
                val words = WORD.findAll(answer.substring(end, next.range.first)).map { it.value }.toList()
                val joins = words.any { it.length >= 2 || it.lowercase() in CONJUNCTIONS }
                if (!joins || (words.size == 1 && foldWord(words.single()) in DECIMAL_WORDS)) {
                    return Result.Failed(Rejection.PLACEHOLDER_BOUNDARY)
                }
            }
        }

        if (WORD.findAll(outside).any { foldWord(it.value) in FOLDED_NUMBER_WORDS }) return Result.Failed(Rejection.NUMBER_WORD)
        if (kind == AskKind.ANSWER && placeholders.isEmpty()) return Result.Failed(Rejection.UNGROUNDED)
        return Result.Passed(kind, answer)
    }

    /** Each `{id}` of a checked [answer] replaced by its fact's value, exactly as the app displays it. */
    fun substitute(answer: String, facts: List<AskFact>): String {
        val values = facts.associate { it.id to it.value }
        return PLACEHOLDER.replace(answer) { values[it.groupValues[1]] ?: it.value }
    }
}
