package mx.kompara.sync.ask

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Parity by construction (S-025): the server's own validator cases, word list, alphabet and out-of-scope line
 * (backend/src/ask/validator-cases.json, which the backend's tests also run) go through the phone's check. A rule that
 * changes on one side fails here until the other side changes too.
 */
class AskAnswerCheckTest {
    private val file = File("../../backend/src/ask/validator-cases.json")
    private val shared = Json.parseToJsonElement(file.readText()).jsonObject

    @Test fun `the word list, the alphabet and the out-of-scope line are the server's`() {
        assertEquals(shared.getValue("numberWords").jsonArray.map { it.jsonPrimitive.content }, AskAnswerCheck.NUMBER_WORDS)
        assertEquals(shared.getValue("alphabet").jsonPrimitive.content, AskAnswerCheck.ANSWER_ALPHABET)
        assertEquals(shared.getValue("outOfScopeAnswer").jsonPrimitive.content, AskAnswerCheck.OUT_OF_SCOPE_ANSWER)
    }

    @Test fun `every server case gets the server's verdict on the phone`() {
        val cases = shared.getValue("cases") as JsonArray
        assertTrue("validator-cases.json has no cases", cases.size >= 81)
        val failures = cases.map { it.jsonObject }.mapNotNull { case ->
            val name = case.getValue("name").jsonPrimitive.content
            // The reply exactly as the model would give it: the case's own JSON values, a non-string answer included.
            val reply = JsonObject(mapOf("kind" to case.getValue("kind"), "answer" to case.getValue("answer")))
            val ids = case.getValue("factIds").jsonArray.map { it.jsonPrimitive.content }.toSet()
            val expect = case.getValue("expect").jsonPrimitive.content
            val result = AskAnswerCheck.check(reply, ids)
            val got = when (result) {
                is AskAnswerCheck.Result.Passed -> "ok"
                is AskAnswerCheck.Result.Failed -> result.reason.wire
            }
            when {
                got != expect -> "$name: expected $expect, got $got"
                result is AskAnswerCheck.Result.Passed -> {
                    val returns = (case["returns"] ?: case.getValue("answer")).jsonPrimitive.content
                    "$name: returned «${result.answer}», expected «$returns»".takeIf { result.answer != returns }
                }
                else -> null
            }
        }
        assertEquals(emptyList<String>(), failures)
    }

    @Test fun `a reply must be exactly kind and answer`() {
        val ids = setOf("hoy.viajes")
        fun check(vararg entries: Pair<String, String>) = AskAnswerCheck.check(JsonObject(entries.associate { it.first to JsonPrimitive(it.second) }), ids)
        assertEquals(AskAnswerCheck.Result.Passed(AskKind.ANSWER, "Llevas {hoy.viajes}."), check("kind" to "answer", "answer" to "Llevas {hoy.viajes}."))
        val shape = AskAnswerCheck.Result.Failed(AskAnswerCheck.Rejection.SHAPE)
        assertEquals(shape, check("kind" to "answer", "answer" to "Llevas {hoy.viajes}.", "extra" to "x"))
        assertEquals(shape, check("kind" to "answer"))
        assertEquals(shape, check("answer" to "Llevas {hoy.viajes}."))
        assertEquals(shape, AskAnswerCheck.check(JsonArray(emptyList()), ids))
    }

    @Test fun `substitution shows exactly the facts' values`() {
        val facts = listOf(AskFact("hoy.ganancia", "Hoy llevas", "$1,234"), AskFact("hoy.viajes", "Viajes de hoy", "5 viajes"),
            AskFact("hoy.horas", "Horas", "2 h 15 min"))
        val template = "Hoy llevas {hoy.ganancia} en {hoy.viajes} y {hoy.horas}."
        val checked = AskAnswerCheck.check(JsonObject(mapOf("kind" to JsonPrimitive("answer"), "answer" to JsonPrimitive(template))),
            facts.map { it.id }.toSet()) as AskAnswerCheck.Result.Passed
        // "$1" is a value, not a regex group reference.
        assertEquals("Hoy llevas $1,234 en 5 viajes y 2 h 15 min.", AskAnswerCheck.substitute(checked.answer, facts))
        // The same fact twice shows the same value twice; nothing else of the text changes.
        assertEquals("$1,234 o $1,234", AskAnswerCheck.substitute("{hoy.ganancia} o {hoy.ganancia}", facts))
    }
}
