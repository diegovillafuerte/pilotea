package mx.kompara.sync.ask

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import mx.kompara.sync.api.ApiClient
import mx.kompara.sync.config.PaywallConfigRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.IOException

/**
 * S-025 (g): every server answer maps to one state, and only a checked reply, filled in by the phone, is shown. On
 * runBlocking: under runTest's virtual time the call's own timeout would fire at once.
 */
class AskServiceTest {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    private val facts = listOf(AskFact("hoy.ganancia", "Hoy llevas", "$1,234"), AskFact("hoy.viajes", "Viajes de hoy", "5 viajes"))
    private val requests = mutableListOf<HttpRequestData>()
    private val bodies = mutableListOf<String>()
    /** The cached app config, which said Ask is on. */
    private val store = object : DataStore<Preferences> {
        override val data = MutableStateFlow(preferencesOf(booleanPreferencesKey("ask_enabled") to true))
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences) = transform(data.value).also { data.value = it }
    }
    /** `GET /v1/config/app`, asked only to confirm a 404 (TD-V4-91). */
    private var configReply: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData = { error("config not expected") }
    private val configRequests = mutableListOf<HttpRequestData>()
    private val config = PaywallConfigRepository(store, ApiClient(HttpClient(MockEngine { request ->
        configRequests += request
        configReply(this, request)
    }) { expectSuccess = false; install(ContentNegotiation) { json(json) } }, "http://test.local", { null }, { "device" }))
    private val askOn = """{"paywallEnabled":true,"askEnabled":true}"""
    private val askOff = """{"paywallEnabled":false,"askEnabled":false}"""
    private val notFound = reply(HttpStatusCode.NotFound, """{"error":"Not found"}""")

    private fun service(vararg replies: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData): AskService {
        var next = 0
        val engine = MockEngine { request ->
            requests += request
            bodies += String(request.body.toByteArray())
            replies[minOf(next++, replies.lastIndex)](this, request)
        }
        val http = HttpClient(engine) {
            expectSuccess = false
            install(ContentNegotiation) { json(json) }
            install(HttpTimeout)
        }
        // A signed-in driver: the bearer token must still not travel with a question.
        return AskService(ApiClient(http, "http://test.local", { "session-token" }, { "6f1c2a8e-0b7d-4c3e-9a51-2d8f4b6c7e90" }), config)
    }

    private fun reply(status: HttpStatusCode, body: String): suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData =
        { respond(body, status, headersOf(HttpHeaders.ContentType, "application/json")) }

    private suspend fun ask(service: AskService) = service.ask("¿Cómo me fue hoy?", facts, listOf("Aún no hay viajes de esta semana"))

    @Test fun `a checked answer comes back with the facts' values in place`() = runBlocking {
        val outcome = ask(service(reply(HttpStatusCode.OK, """{"kind":"answer","answer":"Hoy llevas {hoy.ganancia} en {hoy.viajes}."}""")))
        assertEquals(AskOutcome.Answered(AskKind.ANSWER, "Hoy llevas $1,234 en 5 viajes."), outcome)
        val request = requests.single()
        assertEquals("http://test.local/v1/ask", request.url.toString())
        assertEquals("6f1c2a8e-0b7d-4c3e-9a51-2d8f4b6c7e90", request.headers["X-Device-Id"])
        assertNull("no bearer with a question", request.headers[HttpHeaders.Authorization])
        // Exactly the question, the facts and what is missing; nothing else of the driver's.
        val sent = Json.parseToJsonElement(bodies.single()).jsonObject
        assertEquals(setOf("question", "facts", "missing"), sent.keys)
        assertEquals("""{"question":"¿Cómo me fue hoy?","facts":[{"id":"hoy.ganancia","label":"Hoy llevas","value":"$1,234"},""" +
            """{"id":"hoy.viajes","label":"Viajes de hoy","value":"5 viajes"}],"missing":["Aún no hay viajes de esta semana"]}""", bodies.single())
    }

    @Test fun `missing data is worded and out of scope is always the phone's own line`() = runBlocking {
        assertEquals(AskOutcome.Answered(AskKind.MISSING_DATA, "Aún no tengo viajes de esta semana."),
            ask(service(reply(HttpStatusCode.OK, """{"kind":"missing_data","answer":"Aún no tengo viajes de esta semana."}"""))))
        assertEquals(AskOutcome.Answered(AskKind.OUT_OF_SCOPE, AskAnswerCheck.OUT_OF_SCOPE_ANSWER),
            ask(service(reply(HttpStatusCode.OK, """{"kind":"out_of_scope","answer":"Claro, te cuento un chiste: 5 + 5."}"""))))
    }

    @Test fun `a reply that fails the phone's check is never shown`() = runBlocking {
        for (body in listOf(
            """{"kind":"answer","answer":"Hoy llevas 1234 pesos en {hoy.viajes}."}""", // a figure the app did not compute
            """{"kind":"answer","answer":"Hoy llevas {hoy.km}."}""", // a fact this request did not send
            """{"kind":"answer","answer":"Vas muy bien hoy."}""", // no fact at all
            """{"kind":"answer","answer":"Hoy llevas {hoy.ganancia}.","extra":"x"}""",
            """no es json""",
        )) assertEquals(body, AskOutcome.Rejected, ask(service(reply(HttpStatusCode.OK, body))))
    }

    @Test fun `each server error maps to its state`() = runBlocking {
        assertEquals(AskOutcome.DailyLimit, ask(service(reply(HttpStatusCode.TooManyRequests, """{"error":"daily_limit"}"""))))
        assertEquals(AskOutcome.Unavailable, ask(service(reply(HttpStatusCode.ServiceUnavailable, """{"error":"unavailable"}"""))))
        assertEquals(AskOutcome.Unavailable, ask(service(reply(HttpStatusCode.InternalServerError, "{}"))))
        assertEquals(AskOutcome.Rejected, ask(service(reply(HttpStatusCode.BadRequest, """{"error":"invalid_request"}"""))))
        assertEquals(AskOutcome.NoConnection, ask(service({ throw IOException("sin red") })))
    }

    /** TD-V4-91: no answer but a 404 on the question asks the config, and none of them hides Ask. */
    @Test fun `nothing but a 404 on the question asks the config or hides Ask`() = runBlocking {
        for (other in listOf<suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData>(reply(HttpStatusCode.ServiceUnavailable, """{"error":"unavailable"}"""), reply(HttpStatusCode.InternalServerError, "{}"),
                reply(HttpStatusCode.TooManyRequests, """{"error":"daily_limit"}"""), reply(HttpStatusCode.BadRequest, """{"error":"invalid_request"}"""),
                { throw IOException("sin red") })) {
            ask(service(other))
            assertEquals(true, config.askEnabled.first())
        }
        assertEquals(emptyList<HttpRequestData>(), configRequests)
    }

    /**
     * TD-V4-91, Codex: a 404 on the question is only a candidate (a proxy or an HTML page can answer 404 too). Ask is switched
     * off only when the config, fetched then past its TTL, says `askEnabled = false`, and that fetch is what is cached, as
     * any refresh caches it. Said on, or not fetched, it is an ordinary "unavailable": nothing hidden, the next question goes.
     */
    @Test fun `a 404 on the question switches Ask off only when the config fetched then says off`() = runBlocking {
        for ((label, configSays) in listOf<Pair<String, suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData>>(
                "config on" to reply(HttpStatusCode.OK, askOn),
                "config unreachable" to { throw IOException("sin red") },
                "config failing" to reply(HttpStatusCode.ServiceUnavailable, "{}"))) {
            configReply = configSays
            assertEquals(label, AskOutcome.Unavailable, ask(service(notFound)))
            assertEquals(label, true, config.askEnabled.first())
        }
        // An HTML 404 from a proxy is a candidate too, and the config decides it the same way.
        configReply = reply(HttpStatusCode.OK, askOn)
        assertEquals(AskOutcome.Unavailable, ask(service({ respond("<html>Not Found</html>", HttpStatusCode.NotFound,
            headersOf(HttpHeaders.ContentType, "text/html")) })))
        // Still usable: the next question goes out and is answered.
        assertEquals(AskOutcome.Answered(AskKind.ANSWER, "Llevas 5 viajes."),
            ask(service(reply(HttpStatusCode.OK, """{"kind":"answer","answer":"Llevas {hoy.viajes}."}"""))))
        // The server says off: switched off, and that fetch is what is cached, its paywall flag and time included.
        configReply = reply(HttpStatusCode.OK, askOff)
        assertEquals(AskOutcome.SwitchedOff, ask(service(notFound)))
        assertEquals(false, config.askEnabled.first()); assertEquals(false, config.paywallEnabled.first())
        assertEquals(PaywallConfigRepository.RefreshResult.FRESH_CACHE, config.refresh()) // the fetch restarted the TTL
        assertEquals(5, configRequests.size) // one fetch per 404, none for the answered question
    }

    /** TD-V4-91, Codex: only the final `POST /v1/ask` is a candidate; a 404 from registering the device is an ordinary failure. */
    @Test fun `a 404 from registering the device is an ordinary failure`() = runBlocking {
        configReply = reply(HttpStatusCode.OK, askOff)
        val service = service(reply(HttpStatusCode.Unauthorized, "Unregistered device"), notFound)
        assertEquals(AskOutcome.Unavailable, ask(service))
        assertEquals(listOf("/v1/ask", "/v1/devices/register"), requests.map { it.url.encodedPath })
        assertEquals(emptyList<HttpRequestData>(), configRequests); assertEquals(true, config.askEnabled.first())
        // Registered, the question sent again and answered 404: that one is a candidate.
        requests.clear()
        assertEquals(AskOutcome.SwitchedOff, ask(service(reply(HttpStatusCode.Unauthorized, "Unregistered device"),
            reply(HttpStatusCode.OK, """{"ok":true}"""), notFound)))
        assertEquals(listOf("/v1/ask", "/v1/devices/register", "/v1/ask"), requests.map { it.url.encodedPath })
        assertEquals(1, configRequests.size)
    }

    /**
     * TD-V4-91, Codex: a refresh already under way when a 404 is confirmed cannot turn Ask back on after it. The older fetch
     * answers "on" slowly: it waits up to a second for an "off" to be cached first, which happens only if the confirming fetch
     * could overtake it. Under the refresh lock the confirmation waits for the older fetch, and its "off" is cached last.
     */
    @Test fun `an older refresh still under way cannot turn Ask back on after a confirmed switch-off`() = runBlocking {
        val olderEntered = CompletableDeferred<Unit>()
        var calls = 0
        configReply = { request ->
            if (calls++ == 0) {
                olderEntered.complete(Unit)
                withTimeoutOrNull(1_000) { store.data.first { it[booleanPreferencesKey("ask_enabled")] == false } }
                reply(HttpStatusCode.OK, askOn)(this, request)
            } else reply(HttpStatusCode.OK, askOff)(this, request)
        }
        val older = async(Dispatchers.Default) { config.refresh() }
        olderEntered.await()
        val asked = async(Dispatchers.Default) { ask(service(notFound)) }
        assertEquals(PaywallConfigRepository.RefreshResult.FETCHED, older.await())
        assertEquals(AskOutcome.SwitchedOff, asked.await())
        assertEquals(false, config.askEnabled.first())
        assertEquals(2, configRequests.size)
    }

    @Test fun `an unknown device is registered and the question sent once more`() = runBlocking {
        val service = service(reply(HttpStatusCode.Unauthorized, "Unregistered device"), reply(HttpStatusCode.OK, """{"ok":true}"""),
            reply(HttpStatusCode.OK, """{"kind":"answer","answer":"Llevas {hoy.viajes}."}"""))
        assertEquals(AskOutcome.Answered(AskKind.ANSWER, "Llevas 5 viajes."), ask(service))
        assertEquals(listOf("/v1/ask", "/v1/devices/register", "/v1/ask"), requests.map { it.url.encodedPath })
        assertEquals("""{"deviceId":"6f1c2a8e-0b7d-4c3e-9a51-2d8f4b6c7e90"}""", bodies[1])
    }

    @Test fun `a device still refused after registering is unavailable, and asked only twice`() = runBlocking {
        val service = service(reply(HttpStatusCode.Unauthorized, "Unregistered device"), reply(HttpStatusCode.OK, """{"ok":true}"""),
            reply(HttpStatusCode.Unauthorized, "Unregistered device"))
        assertEquals(AskOutcome.Unavailable, ask(service))
        assertEquals(listOf("/v1/ask", "/v1/devices/register", "/v1/ask"), requests.map { it.url.encodedPath })
    }
}
