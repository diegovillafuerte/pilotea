package mx.kompara.sync.auth

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.serialization.json.Json
import mx.kompara.sync.api.ApiClient
import mx.kompara.sync.api.ApiException
import mx.kompara.sync.api.SessionInvalidator
import mx.kompara.sync.di.ApiModule
import mx.kompara.sync.verification.VerificationSignals
import mx.kompara.sync.verification.VerificationStatusRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.security.InvalidKeyException
import java.security.KeyStoreException
import java.security.ProviderException
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.AEADBadTagException
import kotlin.io.path.createTempDirectory

/**
 * TD-009: the session token at rest, read and written through [AuthSecrets] with a software [FakeSecretCipher] (no
 * Android Keystore on the JVM). The Keystore cipher itself runs on the emulator in `KeystoreSecretCipherTest`.
 *
 * Two rules: only the token is sealed (the device id stays exactly as 0.3.1 keeps it), and a cipher failure never
 * destroys anything. The upgrade cases seed the store with the exact keys and plaintext values 0.3.1 wrote.
 */
class AuthSecretsTest {

    private lateinit var tempDir: File
    private lateinit var authFile: File
    private lateinit var store: CountingStore
    private lateinit var verificationStore: DataStore<Preferences>
    private val cipher = FakeSecretCipher()
    private val logs: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val recorded: MutableList<HttpRequestData> = Collections.synchronizedList(mutableListOf())
    private val watchers = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** The driver the backend signs in next. */
    @Volatile private var driverId = "d-1"

    /** When set, the logout request runs it and then fails, as with no network. */
    @Volatile private var onLogout: (() -> Unit)? = null
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    /** The real file store, counting writes so a test can show a recovery needed none. */
    private class CountingStore(private val inner: DataStore<Preferences>) : DataStore<Preferences> {
        val updates = AtomicInteger()
        override val data: Flow<Preferences> = inner.data
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            inner.updateData(transform).also { updates.incrementAndGet() }
    }

    /** One continuous collector of a session flow, as a screen holds it. */
    private inner class Watcher(flow: Flow<SessionState>) {
        val seen: MutableList<SessionState> = Collections.synchronizedList(mutableListOf())
        private val latest = MutableStateFlow<SessionState?>(null)
        init {
            watchers.launch { flow.collect { seen += it; latest.value = it } }
        }
        suspend fun await(predicate: (SessionState) -> Boolean): SessionState =
            withTimeout(5_000) { latest.filterNotNull().first(predicate) }
    }

    private class Wiring(val repo: AuthRepository, val api: ApiClient, val secrets: AuthSecrets)

    @Before
    fun setUp() {
        tempDir = createTempDirectory(prefix = "kompara-secrets-test").toFile()
        authFile = File(tempDir, "kompara_auth.preferences_pb")
        store = CountingStore(PreferenceDataStoreFactory.create(produceFile = { authFile }))
        verificationStore = PreferenceDataStoreFactory.create(produceFile = { File(tempDir, "verification.preferences_pb") })
    }

    @After
    fun tearDown() {
        watchers.cancel()
        tempDir.deleteRecursively()
    }

    /** A fresh [AuthSecrets] over the same store: what a new process sees (nothing opened in memory yet). */
    private fun secrets(io: CoroutineDispatcher = Dispatchers.IO) = AuthSecrets(store, io, cipher, log = { logs += it })

    /** The repository and client wired as Hilt wires them: the bearer provider reads through the same [secrets]. */
    private fun wire(
        secrets: AuthSecrets = secrets(),
        invalidator: SessionInvalidator = SessionInvalidator {},
        verification: VerificationSignals = VerificationSignals.NONE,
    ): Wiring {
        val engine = MockEngine { req ->
            recorded += req
            val path = req.url.encodedPath
            when {
                path.endsWith("/v1/auth/otp/verify") ->
                    respondJson("""{"token":"$TOKEN","driver":{"id":"$driverId","phone":"+521","tier":"free"}}""")
                path.endsWith("/v1/auth/logout") && onLogout != null -> {
                    onLogout?.invoke()
                    respondJson("""{"error":"offline"}""", HttpStatusCode.ServiceUnavailable)
                }
                path.endsWith("/v1/me") && req.method == HttpMethod.Get ->
                    respondJson("""{"error":"Invalid or expired session"}""", HttpStatusCode.Unauthorized)
                path.endsWith("/v1/parser-configs/bundle") ->
                    respondJson("""{"error":"unavailable"}""", HttpStatusCode.ServiceUnavailable)
                else -> respondJson("""{"ok":true}""")
            }
        }
        val http = HttpClient(engine) {
            expectSuccess = false
            install(ContentNegotiation) { json(json) }
        }
        val api = ApiClient(http, "http://test.local", ApiModule.provideTokenProvider(secrets), { "unused" }, invalidator)
        val repo = AuthRepository(store, api, json, devBypassEnabled = false, verification = verification, secrets = secrets)
        return Wiring(repo, api, secrets)
    }

    private fun MockRequestHandleScope.respondJson(
        body: String,
        status: HttpStatusCode = HttpStatusCode.OK,
    ): HttpResponseData = respond(ByteReadChannel(body), status, headersOf(HttpHeaders.ContentType, "application/json"))

    private suspend fun raw(name: String): String? = store.data.first()[stringPreferencesKey(name)]

    /** What 0.3.1 left on disk: the same three keys, in plaintext. */
    private suspend fun seedPlaintext(token: String = TOKEN) = store.edit { prefs ->
        prefs[stringPreferencesKey("anonymous_device_id")] = DEVICE_ID
        prefs[stringPreferencesKey("session_token")] = token
        prefs[stringPreferencesKey("driver_profile_json")] = DRIVER
    }

    /** An anonymous 0.3.1 install: only the device id. */
    private suspend fun seedDeviceId() = store.edit { it[stringPreferencesKey("anonymous_device_id")] = DEVICE_ID }

    private fun fileText() = String(authFile.readBytes(), Charsets.ISO_8859_1)

    private fun registrations() = recorded.filter { it.url.encodedPath.endsWith("/v1/devices/register") }

    @Test
    fun `a new session is stored sealed and reads back unchanged`() = runBlocking {
        val repo = wire().repo
        repo.verifyOtp("+521", "123456")

        val stored = raw("session_token")!!
        assertTrue(stored.startsWith("ks1:"))
        assertEquals(TOKEN, repo.currentToken())
        assertEquals("d-1", (repo.sessionState.first() as SessionState.Authenticated).driver.id)
        // A fresh IV per write: the same token sealed again is stored differently.
        repo.verifyOtp("+521", "123456")
        assertNotEquals(stored, raw("session_token"))
        assertEquals(TOKEN, repo.currentToken())
    }

    @Test
    fun `an upgrade keeps the driver signed in, the start-up read seals the token, the device id is untouched`() = runBlocking {
        seedPlaintext()
        val wiring = wire()
        val watcher = Watcher(wiring.repo.sessionState)
        watcher.await { it is SessionState.Authenticated }

        // What start-up does even when /v1/me is skipped: the parser-config refresh attaches the bearer.
        runCatching { wiring.api.getParserConfigBundle() }

        val bundle = recorded.single { it.url.encodedPath.endsWith("/v1/parser-configs/bundle") }
        assertEquals("Bearer $TOKEN", bundle.headers[HttpHeaders.Authorization])
        assertTrue(raw("session_token")!!.startsWith("ks1:"))
        assertEquals(DRIVER, raw("driver_profile_json"))
        // The collector reads the sealed token after that write and stays signed in throughout.
        withTimeout(5_000) { while (watcher.seen.size < 2) delay(10) }
        assertTrue(watcher.seen.all { it is SessionState.Authenticated })
        // The device id is what 0.3.1 wrote, read and kept the same way: plaintext, not registered again.
        assertEquals(DEVICE_ID, wiring.repo.deviceId())
        assertEquals(DEVICE_ID, raw("anonymous_device_id"))
        assertTrue(registrations().isEmpty())
        // The next process opens the sealed token to the same one.
        assertEquals(TOKEN, wire(secrets()).repo.currentToken())
    }

    @Test
    fun `once sealed the stored file holds no token, and the device id stays as 0_3_1 wrote it`() = runBlocking {
        seedPlaintext()
        assertTrue(fileText().contains(TOKEN)) // the check means something: 0.3.1's file has it in the clear

        val wiring = wire()
        runCatching { wiring.api.getParserConfigBundle() }
        wiring.repo.deviceId()

        val text = fileText()
        assertFalse(text.contains(TOKEN))
        assertTrue(text.contains("ks1:"))
        assertTrue(text.contains(DEVICE_ID))
    }

    @Test
    fun `a missing-alias read then a healthy one keeps the driver signed in with the same token, nothing deleted`() = runBlocking {
        seedDeviceId()
        wire().repo.verifyOtp("+521", "123456")
        val token = raw("session_token")
        val driver = raw("driver_profile_json")
        val seals = cipher.seals.get()

        // A new process whose first bearer read meets a restarting Keystore (Android 11 and older answer
        // "no such alias" for a key that exists).
        cipher.missingAliasOnce = true
        val wiring = wire(secrets())
        assertNull(wiring.repo.currentToken())
        assertEquals(token, raw("session_token"))
        assertEquals(driver, raw("driver_profile_json"))
        assertEquals(seals, cipher.seals.get()) // nothing was sealed over the alias
        assertEquals(DEVICE_ID, wiring.repo.deviceId())

        // The next read finds the key: same token, still signed in, still the same install.
        assertEquals(TOKEN, wiring.repo.currentToken())
        Watcher(wiring.repo.sessionState).await { it is SessionState.Authenticated }
        assertEquals(token, raw("session_token"))
        assertEquals(DEVICE_ID, raw("anonymous_device_id"))
        assertTrue(registrations().isEmpty())
    }

    @Test
    fun `a collector that could not read the token recovers when any reader opens it, with no store change`() = runBlocking {
        wire().repo.verifyOtp("+521", "123456")
        cipher.openFailure = ProviderException("Keystore operation failed")
        val wiring = wire(secrets())

        // Ajustes collects the session and, the token being unreadable, offers "Entrar con WhatsApp".
        val watcher = Watcher(wiring.repo.sessionState)
        watcher.await { it == SessionState.Anonymous }
        val updates = store.updates.get()

        // A bearer request then opens it.
        cipher.openFailure = null
        assertEquals(TOKEN, ApiModule.provideTokenProvider(wiring.secrets).currentToken())

        watcher.await { it is SessionState.Authenticated }
        assertEquals(updates, store.updates.get())
    }

    @Test
    fun `a key that stays broken still lets the driver sign in again, and the device id reads throughout`() = runBlocking {
        seedDeviceId()
        wire().repo.verifyOtp("+521", "123456")
        cipher.loseKey() // what was sealed never opens again
        cipher.sealFailure = KeyStoreException("Keystore operation failed") // and nothing can be sealed
        val wiring = wire(secrets())

        assertEquals(DEVICE_ID, wiring.repo.deviceId())
        assertEquals(SessionState.Anonymous, wiring.repo.sessionState.first())
        assertNull(wiring.repo.currentToken())

        wiring.repo.verifyOtp("+521", "123456")
        assertEquals(TOKEN, raw("session_token")) // kept as before TD-009
        assertTrue(wiring.repo.sessionState.first() is SessionState.Authenticated)
        assertEquals(TOKEN, wiring.repo.currentToken())

        // The Keystore works again (a new key): the next read seals the token with it.
        cipher.sealFailure = null
        assertEquals(TOKEN, wiring.repo.currentToken())
        assertTrue(raw("session_token")!!.startsWith("ks1:"))
        assertEquals(TOKEN, wire(secrets()).repo.currentToken())
        assertEquals(DEVICE_ID, wiring.repo.deviceId())
        assertEquals(DEVICE_ID, raw("anonymous_device_id"))
        assertTrue(registrations().isEmpty())
    }

    @Test
    fun `no cipher error leaves the session flow or the token provider, and nothing is deleted`() = runBlocking {
        wire().repo.verifyOtp("+521", "123456")
        val token = raw("session_token")
        val failures = listOf(
            RuntimeException("x"),
            IllegalStateException("Keystore not initialized"),
            InvalidKeyException("Keystore operation failed"),
            KeyStoreException("No key under the alias"),
            AEADBadTagException(),
            ProviderException("Keystore operation failed"),
        )
        for (failure in failures) {
            cipher.openFailure = failure
            val secrets = secrets()
            assertEquals(SessionState.Anonymous, wire(secrets).repo.sessionState.first())
            assertNull(ApiModule.provideTokenProvider(secrets).currentToken())
            assertEquals(token, raw("session_token"))
            assertNotNull(raw("driver_profile_json"))
        }
        cipher.openFailure = null

        // A sealed value that is not even Base64 is not readable either, and stays.
        store.edit { it[stringPreferencesKey("session_token")] = "ks1:not base64!" }
        assertNull(secrets().token())
        assertEquals("ks1:not base64!", raw("session_token"))
    }

    @Test
    fun `cipher work runs on the injected dispatcher, never on the caller's thread`() = runBlocking {
        val io = Executors.newSingleThreadExecutor { Thread(it, "kompara-test-io") }.asCoroutineDispatcher()
        val main = Executors.newSingleThreadExecutor { Thread(it, "kompara-test-main") }.asCoroutineDispatcher()
        try {
            seedPlaintext()
            val upgraded = wire(secrets(io))
            withContext(main) {
                upgraded.repo.sessionState.first() // plaintext: no cipher
                upgraded.repo.currentToken() // seals it in place
            }
            val next = wire(secrets(io))
            withContext(main) {
                next.repo.sessionState.first() // opens the sealed token
                next.repo.verifyOtp("+521", "123456") // seals a new session
            }
            assertTrue(cipher.threads.size >= 3)
            assertEquals(setOf("kompara-test-io"), cipher.threads.toSet())
        } finally {
            io.close()
            main.close()
        }
    }

    @Test
    fun `concurrent cold reads share one decryption, even when a waiter is cancelled`() = runBlocking {
        wire().repo.verifyOtp("+521", "123456")
        val opensBefore = cipher.opens.get()
        val gate = CountDownLatch(1)
        cipher.openGate = gate
        val secrets = secrets() // a new process: nothing opened yet

        val cancelled = async(Dispatchers.Default) { secrets.token() }
        assertTrue(cipher.openStarted.await(5, TimeUnit.SECONDS))
        val reads = List(5) { async(Dispatchers.Default) { secrets.token() } }
        delay(300) // the other readers arrive while the first decryption is held
        cancelled.cancel() // one waiter gives up (its screen closed)
        delay(100)
        val late = async(Dispatchers.Default) { secrets.token() } // a third reader after that
        delay(300)
        gate.countDown()

        assertEquals(List(5) { TOKEN }, reads.awaitAll())
        assertEquals(TOKEN, late.await())
        assertEquals(1, cipher.opens.get() - opensBefore)
    }

    @Test
    fun `a second start-up re-seal never reaches the cipher once the first has sealed`() = runBlocking {
        seedPlaintext()
        val secrets = secrets()
        val firstHeld = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val firstCommitted = CountDownLatch(1)
        cipher.sealHooks += { firstHeld.countDown(); releaseFirst.await(5, TimeUnit.SECONDS) }
        cipher.sealHooks += { firstCommitted.await(5, TimeUnit.SECONDS) } // reached only by an unserialized re-seal

        // Two start-up requests read the same 0.3.1 plaintext token.
        val first = async(Dispatchers.Default) { secrets.token() }
        assertTrue(firstHeld.await(5, TimeUnit.SECONDS)) // the first is sealing with key A
        cipher.regenerateOnSeal = true // the Keystore restarts: a later seal would generate key B over A
        val second = async(Dispatchers.Default) { secrets.token() }
        delay(300) // the second has read the plaintext too
        releaseFirst.countDown()
        // Fresh reads: a collector started just as the write lands can miss it.
        withTimeout(5_000) { while (raw("session_token")?.startsWith("ks1:") != true) delay(10) }
        firstCommitted.countDown()

        assertEquals(TOKEN, first.await())
        assertEquals(TOKEN, second.await())
        assertEquals(1, cipher.sealCalls.get())
        assertEquals(TOKEN, secrets().token()) // the next process still opens the migrated token
    }

    @Test
    fun `logout during a Keystore outage forgets the session even if the token is readable again by then`() = runBlocking {
        wire().repo.verifyOtp("+521", "123456")
        cipher.openFailure = ProviderException("Keystore operation failed") // an outage at logout's read
        val repo = wire(secrets()).repo
        onLogout = { cipher.openFailure = null } // the server call fails; meanwhile the Keystore comes back

        repo.logout()

        assertNull(raw("session_token"))
        assertNull(raw("driver_profile_json"))
        assertEquals(SessionState.Anonymous, repo.sessionState.first())
        assertNotNull(raw("anonymous_device_id"))
    }

    @Test
    fun `another driver signing in over an unreadable session resets the cached verification first`() = runBlocking {
        val verification = RecordingVerification()
        wire(verification = verification).repo.verifyOtp("+521", "123456") // driver d-1
        verification.events.clear()

        // d-1's token cannot be read: that alone resets nothing.
        cipher.openFailure = ProviderException("Keystore operation failed")
        val repo = wire(secrets(), verification = verification).repo
        assertEquals(SessionState.Anonymous, repo.sessionState.first())
        assertNull(repo.currentToken())
        assertTrue(verification.events.isEmpty())

        // The same driver signs in again: the cached verification stays and is refreshed.
        repo.verifyOtp("+521", "123456")
        assertEquals(listOf("sync"), verification.events.toList())

        // Another driver signs in over it, with no logout or 401: reset before the refresh.
        verification.events.clear()
        driverId = "d-2"
        repo.verifyOtp("+521", "123456")
        assertEquals(listOf("reset", "sync"), verification.events.toList())
    }

    /** Records the verification side effects of the auth lifecycle (PR-E). */
    private class RecordingVerification : VerificationSignals {
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
        override suspend fun sessionGeneration() = 0
        override suspend fun markVerified(generation: Int) = Unit
        override suspend fun reset() { events += "reset" }
        override suspend fun syncFromServer() { events += "sync" }
    }

    @Test
    fun `a cipher that cannot seal keeps the session in plaintext, and a later read or write seals it`() = runBlocking {
        cipher.sealFailure = KeyStoreException("AndroidKeyStore not found")
        val repo = wire().repo
        repo.verifyOtp("+521", "123456")

        assertEquals(TOKEN, raw("session_token"))
        assertTrue(repo.sessionState.first() is SessionState.Authenticated)
        assertEquals(TOKEN, repo.currentToken()) // its re-seal fails too: kept, still readable
        assertEquals(TOKEN, raw("session_token"))
        assertTrue(logs.any { it.contains("without encryption") })

        cipher.sealFailure = null
        assertEquals(TOKEN, repo.currentToken())
        assertTrue(raw("session_token")!!.startsWith("ks1:"))
        repo.verifyOtp("+521", "123456")
        assertTrue(raw("session_token")!!.startsWith("ks1:"))
        assertEquals(TOKEN, repo.currentToken())
    }

    @Test
    fun `without a Keystore the production cipher keeps the plaintext behaviour`() = runBlocking {
        // The JVM has no AndroidKeyStore provider, as Robolectric has none: every seal fails, nothing breaks.
        val secrets = AuthSecrets(store, Dispatchers.IO)
        secrets.writeSession(TOKEN, DRIVER)

        assertEquals(TOKEN, raw("session_token"))
        assertEquals(TOKEN, secrets.token())
    }

    @Test
    fun `a re-seal never overwrites a session written after the read`() = runBlocking {
        seedPlaintext(token = "old-token")
        cipher.sealHooks += {
            runBlocking { store.edit { it[stringPreferencesKey("session_token")] = "new-token" } }
        }
        val secrets = secrets()

        assertEquals("old-token", secrets.token())
        assertEquals("new-token", raw("session_token"))
        assertEquals("new-token", secrets.token())
        assertTrue(raw("session_token")!!.startsWith("ks1:"))
    }

    @Test
    fun `logout clears the sealed session and keeps the device id as it was`() = runBlocking {
        val repo = wire().repo
        val deviceId = repo.deviceId()
        repo.verifyOtp("+521", "123456")

        repo.logout()

        assertEquals(SessionState.Anonymous, repo.sessionState.first())
        assertNull(repo.currentToken())
        assertNull(raw("session_token"))
        assertNull(raw("driver_profile_json"))
        assertEquals(deviceId, raw("anonymous_device_id"))
        UUID.fromString(raw("anonymous_device_id"))
        assertEquals(deviceId, repo.deviceId())
        val logoutReq = recorded.last { it.url.encodedPath.endsWith("/v1/auth/logout") }
        assertEquals("Bearer $TOKEN", logoutReq.headers[HttpHeaders.Authorization])
    }

    @Test
    fun `account deletion clears the sealed session and keeps the device id as it was`() = runBlocking {
        val repo = wire().repo
        val deviceId = repo.deviceId()
        repo.verifyOtp("+521", "123456")

        repo.deleteAccount()

        assertEquals(SessionState.Anonymous, repo.sessionState.first())
        assertNull(raw("session_token"))
        assertNull(raw("driver_profile_json"))
        assertEquals(deviceId, raw("anonymous_device_id"))
        assertEquals(deviceId, repo.deviceId())
        val deleteReq = recorded.last { it.method == HttpMethod.Delete }
        assertEquals("Bearer $TOKEN", deleteReq.headers[HttpHeaders.Authorization])
    }

    @Test
    fun `a 401 for the stored token clears it and the cached verification`() = runBlocking {
        verificationStore.edit { it[VerificationStatusRepository.KEY_VERIFIED] = true }
        val secrets = secrets()
        val repo = wire(secrets, ApiModule.provideSessionInvalidator(secrets, verificationStore)).repo
        repo.verifyOtp("+521", "123456")

        try {
            repo.refreshProfile()
            fail("expected ApiException")
        } catch (e: ApiException) {
            assertEquals(401, e.status)
        }
        assertEquals(SessionState.Anonymous, repo.sessionState.first())
        assertNull(raw("session_token"))
        assertNull(verificationStore.data.first()[VerificationStatusRepository.KEY_VERIFIED])
        assertNotNull(raw("anonymous_device_id"))
    }

    @Test
    fun `a 401 for token A leaves session B, written meanwhile, and its verification`() = runBlocking {
        val secrets = secrets()
        val invalidator = ApiModule.provideSessionInvalidator(secrets, verificationStore)
        secrets.writeSession("token-A", DRIVER)
        secrets.writeSession("token-B", DRIVER) // B signs in while A's request is in flight
        verificationStore.edit { it[VerificationStatusRepository.KEY_VERIFIED] = true }

        invalidator.onSessionExpired("token-A")

        assertEquals("token-B", secrets.token())
        assertEquals(DRIVER, raw("driver_profile_json"))
        assertEquals(true, verificationStore.data.first()[VerificationStatusRepository.KEY_VERIFIED])

        invalidator.onSessionExpired("token-B")

        assertNull(raw("session_token"))
        assertNull(raw("driver_profile_json"))
        assertNull(verificationStore.data.first()[VerificationStatusRepository.KEY_VERIFIED])
    }

    @Test
    fun `a 401 clears a token 0_3_1 stored in plaintext when it is the rejected one`() = runBlocking {
        seedPlaintext()
        ApiModule.provideSessionInvalidator(secrets(), verificationStore).onSessionExpired(TOKEN)

        assertNull(raw("session_token"))
        assertNull(raw("driver_profile_json"))
        assertEquals(DEVICE_ID, raw("anonymous_device_id"))
    }

    private companion object {
        const val TOKEN = "9c1f4e2a7b3d5f60a8e2c4b6d8f0a1c3e5b7d9f1a3c5e7b9d1f3a5c7e9b1d3f5"
        const val DEVICE_ID = "2b6c3c8e-5d0f-4c1e-9a77-0e3d6f5b9a10"
        const val DRIVER = """{"id":"d-1","phone":"+521","tier":"free"}"""
    }
}
