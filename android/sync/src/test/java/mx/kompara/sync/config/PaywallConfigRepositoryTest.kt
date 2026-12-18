package mx.kompara.sync.config

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mx.kompara.sync.api.ApiClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger

/**
 * [PaywallConfigRepository] tests (B-050): the fail-safe default (gating ON) when empty/offline, a first
 * fetch caching the flag, the launch-promo flip (paywallEnabled=false), TTL gating, last-known on
 * failure, and `force`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PaywallConfigRepositoryTest {

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    private lateinit var tempFile: File

    @Before fun setUp() {
        tempFile = File.createTempFile("paywall_config_test", ".preferences_pb").also { it.delete() }
    }

    @After fun tearDown() {
        tempFile.delete()
    }

    private fun dataStore(): DataStore<Preferences> =
        PreferenceDataStoreFactory.create(produceFile = { tempFile })

    private fun fixedClock(epochMillis: Long): Clock =
        Clock.fixed(Instant.ofEpochMilli(epochMillis), ZoneOffset.UTC)

    private fun api(
        requestCount: IntArray,
        handler: () -> Pair<String, HttpStatusCode>,
    ): ApiClient {
        val engine = MockEngine {
            requestCount[0]++
            val (body, status) = handler()
            if (status == HttpStatusCode.OK) {
                respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
            } else {
                respondError(status)
            }
        }
        val http = HttpClient(engine) {
            expectSuccess = false
            install(ContentNegotiation) { json(json) }
        }
        return ApiClient(http, "http://test.local", { null }, { "device-uuid" })
    }

    @Test
    fun `defaults to gating ON when the cache is empty (offline, never fetched)`() = runTest {
        val repo = PaywallConfigRepository(
            dataStore = dataStore(),
            api = api(intArrayOf(0)) { error("not called") },
            clock = fixedClock(0L),
        )
        assertTrue(repo.paywallEnabled.first())
        assertTrue(repo.current())
    }

    @Test
    fun `first fetch caches the flag and exposes it`() = runTest {
        val reqs = intArrayOf(0)
        val repo = PaywallConfigRepository(
            dataStore = dataStore(),
            api = api(reqs) { """{"paywallEnabled":false}""" to HttpStatusCode.OK },
            clock = fixedClock(10_000L),
        )

        assertEquals(PaywallConfigRepository.RefreshResult.FETCHED, repo.refresh())
        assertEquals(1, reqs[0])
        assertFalse(repo.paywallEnabled.first()) // launch promo: everything unlocked
    }

    @Test
    fun `a fetch failure keeps the safe default (never auto-unlocks)`() = runTest {
        val repo = PaywallConfigRepository(
            dataStore = dataStore(),
            api = api(intArrayOf(0)) { "" to HttpStatusCode.InternalServerError },
            clock = fixedClock(0L),
        )
        assertEquals(PaywallConfigRepository.RefreshResult.FAILED, repo.refresh())
        assertTrue(repo.paywallEnabled.first()) // still gating ON
    }

    @Test
    fun `a fetch failure retains a previously cached flag`() = runTest {
        val ds = dataStore()
        // First, cache paywallEnabled=false successfully.
        val ok = PaywallConfigRepository(
            dataStore = ds,
            api = api(intArrayOf(0)) { """{"paywallEnabled":false}""" to HttpStatusCode.OK },
            clock = fixedClock(0L),
        )
        ok.refresh()
        assertFalse(ok.paywallEnabled.first())

        // A later forced refresh that fails must keep the cached false, not revert to the default true.
        val fails = PaywallConfigRepository(
            dataStore = ds,
            api = api(intArrayOf(0)) { "" to HttpStatusCode.ServiceUnavailable },
            clock = fixedClock(100_000_000L),
        )
        assertEquals(PaywallConfigRepository.RefreshResult.FAILED, fails.refresh(force = true))
        assertFalse(fails.paywallEnabled.first())
    }

    @Test
    fun `refresh is a no-op within the TTL`() = runTest {
        val ds = dataStore()
        val reqs = intArrayOf(0)
        val repo = PaywallConfigRepository(
            dataStore = ds,
            api = api(reqs) { """{"paywallEnabled":true}""" to HttpStatusCode.OK },
            clock = fixedClock(1_000L),
        )
        assertEquals(PaywallConfigRepository.RefreshResult.FETCHED, repo.refresh())

        // Same clock → within TTL → no second network call.
        val again = PaywallConfigRepository(
            dataStore = ds,
            api = api(reqs) { """{"paywallEnabled":false}""" to HttpStatusCode.OK },
            clock = fixedClock(1_000L + PaywallConfigRepository.TTL_MS - 1),
        )
        assertEquals(PaywallConfigRepository.RefreshResult.FRESH_CACHE, again.refresh())
        assertEquals(1, reqs[0]) // still only the first fetch
    }

    @Test
    fun `force ignores the TTL and re-fetches`() = runTest {
        val ds = dataStore()
        val reqs = intArrayOf(0)
        PaywallConfigRepository(
            dataStore = ds,
            api = api(reqs) { """{"paywallEnabled":true}""" to HttpStatusCode.OK },
            clock = fixedClock(1_000L),
        ).refresh()

        val forced = PaywallConfigRepository(
            dataStore = ds,
            api = api(reqs) { """{"paywallEnabled":false}""" to HttpStatusCode.OK },
            clock = fixedClock(1_500L), // within TTL
        )
        assertEquals(PaywallConfigRepository.RefreshResult.FETCHED, forced.refresh(force = true))
        assertEquals(2, reqs[0])
        assertFalse(forced.paywallEnabled.first())
    }

    /**
     * TD-V4-91: the app start and the app coming to the foreground both refresh; when they meet, the second waits for the
     * first and finds the cache fresh, so a cold start still makes one request.
     */
    @Test
    fun `a refresh while one is under way waits for it and makes no second request`() = runBlocking {
        val reqs = AtomicInteger(0)
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val repo = PaywallConfigRepository(Memory(), gatedApi(reqs, entered, gate) { _ -> HttpStatusCode.OK }, fixedClock(1_000L))
        val first = async(Dispatchers.Default) { repo.refresh() }
        entered.await() // the first fetch is on the wire
        // Started undispatched, the second takes its TTL decision now, while the first is still on the wire: without the
        // lock it would find no fetch time and make its own request.
        val second = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) { repo.refresh() }
        gate.complete(Unit)
        assertEquals(PaywallConfigRepository.RefreshResult.FETCHED, first.await())
        assertEquals(PaywallConfigRepository.RefreshResult.FRESH_CACHE, second.await())
        assertEquals(1, reqs.get())
        assertFalse(repo.paywallEnabled.first()); assertTrue(repo.askEnabled.first())
    }

    /** A fetch that fails leaves nothing cached, so the refresh waiting behind it makes its own at once (TD-V4-103). */
    @Test
    fun `when the fetch under way fails, the refresh waiting behind it makes its own`() = runBlocking {
        val reqs = AtomicInteger(0)
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val repo = PaywallConfigRepository(Memory(), gatedApi(reqs, entered, gate) { n ->
            if (n == 1) HttpStatusCode.InternalServerError else HttpStatusCode.OK
        }, fixedClock(1_000L))
        val first = async(Dispatchers.Default) { repo.refresh() }
        entered.await()
        val second = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) { repo.refresh() }
        assertTrue("the first fetch's failure is the safe default", repo.paywallEnabled.first())
        gate.complete(Unit)
        assertEquals(PaywallConfigRepository.RefreshResult.FAILED, first.await())
        assertEquals(PaywallConfigRepository.RefreshResult.FETCHED, second.await())
        assertEquals(2, reqs.get())
        assertFalse(repo.paywallEnabled.first())
    }

    /**
     * TD-V4-91, Codex: a 404 on `POST /v1/ask` is confirmed by fetching the config at once, past the TTL and under the same
     * lock as [PaywallConfigRepository.refresh]. That fetch is cached exactly as any successful refresh: the paywall flag
     * as the server says it, Ask's flag, and the fetch time, so the TTL restarts from it. A failed one writes nothing.
     */
    @Test
    fun `a 404's confirmation is a forced fetch, cached and timed as any refresh`() = runTest {
        val reqs = intArrayOf(0)
        var body = """{"paywallEnabled":false,"askEnabled":true}"""
        var status = HttpStatusCode.OK
        var now = 1_000L
        val repo = PaywallConfigRepository(dataStore(), api(reqs) { body to status }, clockAt { now })
        repo.refresh()
        // An hour later, within the TTL, the server has Ask off (and the paywall on).
        now += HOUR; body = """{"paywallEnabled":true,"askEnabled":false}"""
        assertTrue(repo.confirmAskOff())
        assertEquals(2, reqs[0])
        assertFalse(repo.askEnabled.first()); assertTrue(repo.paywallEnabled.first())
        // The TTL restarts at that fetch: nothing is fetched at the first fetch's expiry, and at the new one Ask comes back on.
        now = 1_000L + PaywallConfigRepository.TTL_MS
        assertEquals(PaywallConfigRepository.RefreshResult.FRESH_CACHE, repo.refresh())
        now = 1_000L + HOUR + PaywallConfigRepository.TTL_MS; body = """{"paywallEnabled":true,"askEnabled":true}"""
        assertEquals(PaywallConfigRepository.RefreshResult.FETCHED, repo.refresh())
        assertTrue(repo.askEnabled.first())
        // Not confirmed: the server says on, or the fetch fails. A failure writes nothing, the fetch time included.
        assertFalse(repo.confirmAskOff())
        status = HttpStatusCode.ServiceUnavailable
        assertFalse(repo.confirmAskOff())
        assertTrue(repo.askEnabled.first()); assertTrue(repo.paywallEnabled.first())
        assertEquals(PaywallConfigRepository.RefreshResult.FRESH_CACHE, repo.refresh())
        assertEquals(5, reqs[0]) // two refreshes that fetched and three confirmations; the fresh refreshes asked nothing
    }

    private class Memory : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences) = transform(data.value).also { data.value = it }
    }

    private fun clockAt(now: () -> Long): Clock = object : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId?): Clock = this
        override fun instant(): Instant = Instant.ofEpochMilli(now())
    }

    /** Counts each request as it arrives; the first one signals [entered] and waits for [gate]. [status] gets the request's number. */
    private fun gatedApi(reqs: AtomicInteger, entered: CompletableDeferred<Unit>, gate: CompletableDeferred<Unit>,
        status: (Int) -> HttpStatusCode): ApiClient {
        val engine = MockEngine {
            val n = reqs.incrementAndGet()
            if (n == 1) { entered.complete(Unit); gate.await() }
            val code = status(n)
            if (code == HttpStatusCode.OK) respond("""{"paywallEnabled":false,"askEnabled":true}""", code,
                headersOf(HttpHeaders.ContentType, "application/json"))
            else respondError(code)
        }
        return ApiClient(HttpClient(engine) { expectSuccess = false; install(ContentNegotiation) { json(json) } },
            "http://test.local", { null }, { "device-uuid" })
    }

    private companion object { const val HOUR = 3_600_000L }

    /** S-025 (e): Pregúntale a Kompara shows only after the server said it is on; an older server that does not say is off. */
    @Test
    fun `askEnabled is off until the server says it is on`() = runTest {
        val ds = dataStore()
        val repo = PaywallConfigRepository(ds, api(intArrayOf(0)) { """{"paywallEnabled":true}""" to HttpStatusCode.OK }, fixedClock(0L))
        assertFalse(repo.askEnabled.first()) // never read
        repo.refresh()
        assertFalse(repo.askEnabled.first()) // the field absent
        val on = PaywallConfigRepository(ds, api(intArrayOf(0)) { """{"paywallEnabled":true,"askEnabled":true}""" to HttpStatusCode.OK }, fixedClock(0L))
        on.refresh(force = true)
        assertTrue(on.askEnabled.first())
        // A failed fetch keeps the last answer; the next one that says off hides it again.
        PaywallConfigRepository(ds, api(intArrayOf(0)) { "" to HttpStatusCode.ServiceUnavailable }, fixedClock(0L)).refresh(force = true)
        assertTrue(on.askEnabled.first())
        PaywallConfigRepository(ds, api(intArrayOf(0)) { """{"paywallEnabled":true,"askEnabled":false}""" to HttpStatusCode.OK }, fixedClock(0L)).refresh(force = true)
        assertFalse(on.askEnabled.first())
    }
}
