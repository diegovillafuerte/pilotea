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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mx.kompara.sync.api.ApiClient
import mx.kompara.sync.api.ApiException
import mx.kompara.sync.api.SessionInvalidator
import mx.kompara.sync.di.ApiModule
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
import java.io.IOException
import java.security.InvalidKeyException
import java.security.KeyStoreException
import java.security.ProviderException
import java.util.Collections
import java.util.UUID
import kotlin.io.path.createTempDirectory

/**
 * TD-009: the session token and the device id at rest, read and written through [AuthSecrets] with a software
 * [FakeSecretCipher] (no Android Keystore on the JVM). The Keystore cipher itself runs on the emulator in
 * `KeystoreSecretCipherTest` (androidTest).
 *
 * The upgrade cases seed the store with the exact keys and plaintext values 0.3.1 wrote.
 */
class AuthSecretsTest {

    private lateinit var tempDir: File
    private lateinit var authFile: File
    private lateinit var dataStore: DataStore<Preferences>
    private lateinit var verificationStore: DataStore<Preferences>
    private val cipher = FakeSecretCipher()
    private val logs: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val recorded: MutableList<HttpRequestData> = Collections.synchronizedList(mutableListOf())
    private var sessionsLost = 0
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    @Before
    fun setUp() {
        tempDir = createTempDirectory(prefix = "kompara-secrets-test").toFile()
        authFile = File(tempDir, "kompara_auth.preferences_pb")
        dataStore = PreferenceDataStoreFactory.create(produceFile = { authFile })
        verificationStore = PreferenceDataStoreFactory.create(produceFile = { File(tempDir, "verification.preferences_pb") })
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    /** A fresh [AuthSecrets] over the same store: what a new process sees (nothing opened in memory yet). */
    private fun secrets() = AuthSecrets(dataStore, cipher, log = { logs += it }, onSessionLost = { sessionsLost++ })

    /** The repository wired as Hilt wires it: its bearer and device-id providers read through the same [secrets]. */
    private fun repo(
        secrets: AuthSecrets = secrets(),
        invalidator: SessionInvalidator = SessionInvalidator {},
    ): AuthRepository {
        val engine = MockEngine { req ->
            recorded += req
            when {
                req.url.encodedPath.endsWith("/v1/auth/otp/verify") ->
                    respondJson("""{"token":"$TOKEN","driver":{"id":"d-1","phone":"+521","tier":"free"}}""")
                req.url.encodedPath.endsWith("/v1/me") && req.method == HttpMethod.Get ->
                    respondJson("""{"error":"Invalid or expired session"}""", HttpStatusCode.Unauthorized)
                else -> respondJson("""{"ok":true}""")
            }
        }
        val http = HttpClient(engine) {
            expectSuccess = false
            install(ContentNegotiation) { json(json) }
        }
        val api = ApiClient(
            http,
            "http://test.local",
            ApiModule.provideTokenProvider(secrets),
            ApiModule.provideDeviceIdProvider(secrets),
            invalidator,
        )
        return AuthRepository(dataStore, api, json, devBypassEnabled = false, secrets = secrets)
    }

    private fun MockRequestHandleScope.respondJson(
        body: String,
        status: HttpStatusCode = HttpStatusCode.OK,
    ): HttpResponseData = respond(ByteReadChannel(body), status, headersOf(HttpHeaders.ContentType, "application/json"))

    private suspend fun raw(name: String): String? = dataStore.data.first()[stringPreferencesKey(name)]

    /** What 0.3.1 left on disk: the same three keys, in plaintext. */
    private suspend fun seedPlaintext(token: String = TOKEN) = dataStore.edit { prefs ->
        prefs[stringPreferencesKey("anonymous_device_id")] = DEVICE_ID
        prefs[stringPreferencesKey("session_token")] = token
        prefs[stringPreferencesKey("driver_profile_json")] = DRIVER
    }

    private fun fileText() = String(authFile.readBytes(), Charsets.ISO_8859_1)

    private fun registrations() = recorded.filter { it.url.encodedPath.endsWith("/v1/devices/register") }

    @Test
    fun `a new session is stored sealed and reads back unchanged`() = runTest {
        val repo = repo()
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
    fun `once sealed the stored file holds neither the token nor the device id`() = runTest {
        seedPlaintext()
        // The check means something: 0.3.1's file has both in the clear.
        assertTrue(fileText().contains(TOKEN))
        assertTrue(fileText().contains(DEVICE_ID))

        val secrets = secrets()
        assertEquals(TOKEN, secrets.token())
        assertEquals(DEVICE_ID, secrets.deviceId().value)

        val text = fileText()
        assertFalse(text.contains(TOKEN))
        assertFalse(text.contains(DEVICE_ID))
        assertTrue(text.contains("ks1:"))
    }

    @Test
    fun `an upgrade from the plaintext store keeps the session and the device id`() = runTest {
        seedPlaintext()
        val repo = repo()

        // Readable before anything re-seals it: the driver is signed in from the first frame.
        assertTrue(repo.sessionState.first() is SessionState.Authenticated)
        assertEquals(TOKEN, repo.currentToken())
        assertEquals(DEVICE_ID, repo.deviceId())
        assertTrue(raw("session_token")!!.startsWith("ks1:"))
        assertTrue(raw("anonymous_device_id")!!.startsWith("ks1:"))
        assertEquals(DRIVER, raw("driver_profile_json"))
        // The same install, not a new one: nothing is registered.
        assertTrue(registrations().isEmpty())

        // The next process opens the sealed values to the same ones.
        val next = repo(secrets())
        assertEquals(TOKEN, next.currentToken())
        assertEquals(DEVICE_ID, next.deviceId())
        assertEquals("d-1", (next.sessionState.first() as SessionState.Authenticated).driver.id)
        assertTrue(registrations().isEmpty())
    }

    @Test
    fun `reads accept both the plaintext and the sealed form`() = runTest {
        seedPlaintext()
        val secrets = secrets()
        assertEquals(TOKEN, secrets.tokenIn(dataStore.data.first()))

        secrets.token()
        val sealed = dataStore.data.first()
        assertTrue(sealed[AuthSecrets.TOKEN]!!.startsWith("ks1:"))
        assertEquals(TOKEN, secrets().tokenIn(sealed))
    }

    @Test
    fun `a token the key can never open signs the driver out without an exception`() = runTest {
        repo().verifyOtp("+521", "123456")
        cipher.loseKey() // a Keystore reset; the next process has nothing opened in memory
        val repo = repo(secrets())

        assertEquals(SessionState.Anonymous, repo.sessionState.first())
        assertNull(repo.currentToken())
        assertNull(raw("session_token"))
        assertNull(raw("driver_profile_json"))
        assertEquals(1, sessionsLost)
        assertTrue(logs.any { it.contains("signed out") })

        // Signing in again works, sealed with the new key.
        repo.verifyOtp("+521", "123456")
        assertEquals(TOKEN, repo.currentToken())
        assertTrue(raw("session_token")!!.startsWith("ks1:"))
        assertTrue(repo.sessionState.first() is SessionState.Authenticated)
    }

    @Test
    fun `a sealed token that is not Base64 counts as lost`() = runTest {
        dataStore.edit { prefs ->
            prefs[stringPreferencesKey("session_token")] = "ks1:not base64!"
            prefs[stringPreferencesKey("driver_profile_json")] = DRIVER
        }
        val secrets = secrets()

        assertNull(secrets.tokenIn(dataStore.data.first()))
        assertNull(secrets.token())
        assertNull(raw("session_token"))
        assertNull(raw("driver_profile_json"))
    }

    @Test
    fun `a device id the key can never open is replaced by one new id, registered once`() = runTest {
        val old = repo().deviceId()
        assertEquals(1, registrations().size)
        cipher.loseKey()
        val repo = repo(secrets())

        val replaced = repo.deviceId()
        assertNotEquals(old, replaced)
        UUID.fromString(replaced)
        assertEquals(replaced, repo.deviceId())
        assertEquals(replaced, repo(secrets()).deviceId())
        // The server learns about the new install exactly once.
        assertEquals(2, registrations().size)
        assertTrue((registrations().last().body as io.ktor.http.content.TextContent).text.contains(replaced))
        assertTrue(raw("anonymous_device_id")!!.startsWith("ks1:"))
        assertTrue(logs.any { it.contains("a new one replaces it") })
    }

    @Test
    fun `a device id the Keystore cannot open now is kept and the read fails as IO`() = runTest {
        val original = secrets().deviceId().value
        val stored = raw("anonymous_device_id")
        cipher.openFailure = IllegalStateException("Keystore busy")
        val secrets = secrets()

        try {
            secrets.deviceId()
            fail("expected IOException")
        } catch (expected: IOException) {
        }
        try {
            ApiModule.provideDeviceIdProvider(secrets).deviceId()
            fail("expected IOException")
        } catch (expected: IOException) {
        }
        assertEquals(stored, raw("anonymous_device_id"))

        cipher.openFailure = null
        val again = secrets.deviceId()
        assertEquals(original, again.value)
        assertFalse(again.created)
    }

    @Test
    fun `a token the Keystore cannot open now reads as signed out and nothing is removed`() = runTest {
        repo().verifyOtp("+521", "123456")
        cipher.openFailure = ProviderException("Keystore operation failed")
        val repo = repo(secrets())

        assertEquals(SessionState.Anonymous, repo.sessionState.first())
        assertNull(repo.currentToken())
        assertNotNull(raw("session_token"))
        assertNotNull(raw("driver_profile_json"))
        assertEquals(0, sessionsLost)

        cipher.openFailure = null
        assertEquals(TOKEN, repo.currentToken())
        assertTrue(repo.sessionState.first() is SessionState.Authenticated)
    }

    @Test
    fun `a cipher that cannot seal keeps the session in plaintext, and a later read or write seals it`() = runTest {
        cipher.sealFailure = KeyStoreException("AndroidKeyStore not found")
        val repo = repo()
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
        assertTrue(raw("anonymous_device_id")!!.startsWith("ks1:"))
        assertEquals(TOKEN, repo.currentToken())
    }

    @Test
    fun `without a Keystore the production cipher keeps the plaintext behaviour`() = runTest {
        // The JVM has no AndroidKeyStore provider, as Robolectric has none: every seal fails, nothing breaks.
        val secrets = AuthSecrets(dataStore)
        secrets.writeSession(TOKEN, DRIVER)

        assertEquals(TOKEN, raw("session_token"))
        assertEquals(TOKEN, secrets.token())
        assertTrue(secrets.deviceId().created)
        UUID.fromString(raw("anonymous_device_id"))
    }

    @Test
    fun `no cipher error escapes the session flow or the token provider`() = runTest {
        repo().verifyOtp("+521", "123456")
        val failures = listOf(
            RuntimeException("x"),
            IllegalStateException("Keystore not initialized"),
            InvalidKeyException("Keystore operation failed"),
            SecretLostException("gone"),
        )
        for (failure in failures) {
            cipher.openFailure = failure
            val secrets = secrets()
            assertEquals(SessionState.Anonymous, repo(secrets).sessionState.first())
            assertNull(ApiModule.provideTokenProvider(secrets).currentToken())
        }
    }

    @Test
    fun `logout clears the sealed session and keeps the device id`() = runTest {
        val repo = repo()
        val deviceId = repo.deviceId()
        repo.verifyOtp("+521", "123456")
        val storedDevice = raw("anonymous_device_id")

        repo.logout()

        assertEquals(SessionState.Anonymous, repo.sessionState.first())
        assertNull(repo.currentToken())
        assertNull(raw("session_token"))
        assertNull(raw("driver_profile_json"))
        assertEquals(storedDevice, raw("anonymous_device_id"))
        assertEquals(deviceId, repo.deviceId())
        val logoutReq = recorded.last { it.url.encodedPath.endsWith("/v1/auth/logout") }
        assertEquals("Bearer $TOKEN", logoutReq.headers[HttpHeaders.Authorization])
    }

    @Test
    fun `account deletion clears the sealed session and keeps the device id`() = runTest {
        val repo = repo()
        val deviceId = repo.deviceId()
        repo.verifyOtp("+521", "123456")
        val storedDevice = raw("anonymous_device_id")

        repo.deleteAccount()

        assertEquals(SessionState.Anonymous, repo.sessionState.first())
        assertNull(raw("session_token"))
        assertNull(raw("driver_profile_json"))
        assertEquals(storedDevice, raw("anonymous_device_id"))
        assertEquals(deviceId, repo.deviceId())
        val deleteReq = recorded.last { it.method == HttpMethod.Delete }
        assertEquals("Bearer $TOKEN", deleteReq.headers[HttpHeaders.Authorization])
    }

    @Test
    fun `a 401 clears a sealed session through the invalidator`() = runTest {
        val repo = repo(invalidator = ApiModule.provideSessionInvalidator(dataStore, verificationStore))
        repo.verifyOtp("+521", "123456")

        try {
            repo.refreshProfile()
            fail("expected ApiException")
        } catch (e: ApiException) {
            assertEquals(401, e.status)
        }
        assertEquals(SessionState.Anonymous, repo.sessionState.first())
        assertNull(raw("session_token"))
        assertNotNull(raw("anonymous_device_id"))
    }

    @Test
    fun `a re-seal never overwrites a session written after the read`() = runTest {
        seedPlaintext(token = "old-token")
        cipher.beforeSeal = {
            runBlocking { dataStore.edit { it[stringPreferencesKey("session_token")] = "new-token" } }
        }
        val secrets = secrets()

        assertEquals("old-token", secrets.token())
        assertEquals("new-token", raw("session_token"))
        assertEquals("new-token", secrets.token())
        assertTrue(raw("session_token")!!.startsWith("ks1:"))
    }

    @Test
    fun `concurrent first reads agree on one device id`() = runBlocking {
        val ids = List(8) { async(Dispatchers.Default) { secrets().deviceId() } }.awaitAll()

        assertEquals(1, ids.map { it.value }.toSet().size)
        assertEquals(1, ids.count { it.created })
        assertEquals(ids.first().value, secrets().deviceId().value)
    }

    private companion object {
        const val TOKEN = "9c1f4e2a7b3d5f60a8e2c4b6d8f0a1c3e5b7d9f1a3c5e7b9d1f3a5c7e9b1d3f5"
        const val DEVICE_ID = "2b6c3c8e-5d0f-4c1e-9a77-0e3d6f5b9a10"
        const val DRIVER = """{"id":"d-1","phone":"+521","tier":"free"}"""
    }
}
