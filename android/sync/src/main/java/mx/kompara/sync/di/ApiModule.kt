package mx.kompara.sync.di

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import mx.kompara.sync.BuildConfig
import mx.kompara.sync.api.ApiClient
import mx.kompara.sync.api.DeviceIdProvider
import mx.kompara.sync.api.SessionInvalidator
import mx.kompara.sync.api.TokenProvider
import mx.kompara.sync.auth.AuthSecrets
import mx.kompara.sync.auth.KeystoreSecretCipher
import mx.kompara.sync.verification.VerificationDataStore
import mx.kompara.sync.verification.VerificationStatusRepository
import javax.inject.Qualifier
import javax.inject.Singleton

/** Qualifier for the auth-scoped preferences DataStore (separate from settings). */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class AuthDataStore

/** Qualifier for the backend base URL string (BuildConfig.API_BASE_URL). */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class ApiBaseUrl

/** Qualifier for the debug-only offline login bypass flag (BuildConfig.DEBUG). */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class DevAuthBypass

/**
 * DI wiring for the `:sync` HTTP + auth layer.
 *
 * Provides the Ktor [HttpClient] (OkHttp engine + JSON), the base URL, a lenient
 * [Json], the auth [DataStore], [AuthSecrets] and the [TokenProvider]. The token
 * provider reads the persisted token through [AuthSecrets] (rather than from
 * AuthRepository) to keep the dependency graph acyclic — ApiClient depends on
 * the provider, and AuthRepository depends on ApiClient.
 */
@Module
@InstallIn(SingletonComponent::class)
object ApiModule {

    private const val AUTH_FILE = "kompara_auth"

    @Provides
    @Singleton
    fun provideJson(): Json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    @Provides
    @Singleton
    @AuthDataStore
    fun provideAuthDataStore(
        @ApplicationContext context: Context,
    ): DataStore<Preferences> =
        PreferenceDataStoreFactory.create(
            produceFile = { java.io.File(context.filesDir, "datastore/$AUTH_FILE.preferences_pb") },
        )

    @Provides
    @Singleton
    @ApiBaseUrl
    fun provideBaseUrl(): String = BuildConfig.API_BASE_URL

    /**
     * Enables the offline login bypass in [mx.kompara.sync.auth.AuthRepository] for debug builds
     * only (TD-022). Release builds get `false`, so the fixed dev code has no effect in production.
     */
    @Provides
    @Singleton
    @DevAuthBypass
    fun provideDevAuthBypass(): Boolean = BuildConfig.DEBUG

    /**
     * The one reader and writer of the session token and the device id, sealed with an Android Keystore key
     * (TD-009). Shared by [mx.kompara.sync.auth.AuthRepository] and the two providers below.
     */
    @Provides
    @Singleton
    fun provideAuthSecrets(
        @AuthDataStore dataStore: DataStore<Preferences>,
        @VerificationDataStore verificationDataStore: DataStore<Preferences>,
    ): AuthSecrets = AuthSecrets(
        dataStore,
        KeystoreSecretCipher(),
        log = { message -> android.util.Log.w("KomparaAuth", message) },
        // A token the Keystore can never open again ends the session as a 401 does, so the cached
        // verification goes with it (PR-E).
        onSessionLost = { VerificationStatusRepository.clearVerification(verificationDataStore) },
    )

    @Provides
    @Singleton
    fun provideTokenProvider(secrets: AuthSecrets): TokenProvider = TokenProvider { secrets.token() }

    /**
     * Clears the persisted token + cached driver when a bearer call 401s (expired/revoked session,
     * B-069). Writes the SAME DataStore keys as [AuthSecrets] directly (not via the repository) to keep
     * the graph acyclic — ApiClient depends on this, and AuthRepository depends on ApiClient. Dropping
     * both keys flips [mx.kompara.sync.auth.SessionState] to Anonymous, so the root gate routes to the
     * signup flow. The device id is intentionally retained.
     */
    @Provides
    @Singleton
    fun provideSessionInvalidator(
        @AuthDataStore dataStore: DataStore<Preferences>,
        @VerificationDataStore verificationDataStore: DataStore<Preferences>,
    ): SessionInvalidator = SessionInvalidator {
        dataStore.edit { prefs ->
            prefs.remove(AuthSecrets.TOKEN)
            prefs.remove(AuthSecrets.DRIVER_JSON)
        }
        // PR-E: also drop cached import/data verification, so account A's verified=true can't leak into
        // account B after a 401-driven re-auth on the same device. Cleared DIRECTLY (not via the repo)
        // to keep the graph acyclic — ApiClient depends on this invalidator and the repo depends on
        // ApiClient. The shared helper bumps the same generation the repo's refresh checks, so an
        // in-flight fetch racing this clear is discarded too.
        VerificationStatusRepository.clearVerification(verificationDataStore)
    }

    /**
     * Supplies the stable anonymous device id through the SAME [AuthSecrets] as
     * [mx.kompara.sync.auth.AuthRepository] (not via AuthRepository, to keep the graph
     * acyclic — ApiClient depends on this provider, and AuthRepository depends on
     * ApiClient). Creates + persists the id if it hasn't been created yet (as
     * AuthRepository's first run does, without registering it), so a device-authed
     * call works even before the first AuthRepository.deviceId().
     */
    @Provides
    @Singleton
    fun provideDeviceIdProvider(secrets: AuthSecrets): DeviceIdProvider = DeviceIdProvider {
        secrets.deviceId().value
    }

    @Provides
    @Singleton
    fun provideHttpClient(json: Json): HttpClient = HttpClient(OkHttp) {
        expectSuccess = false
        install(ContentNegotiation) { json(json) }
    }

    @Provides
    @Singleton
    fun provideApiClient(
        http: HttpClient,
        @ApiBaseUrl baseUrl: String,
        tokenProvider: TokenProvider,
        deviceIdProvider: DeviceIdProvider,
        sessionInvalidator: SessionInvalidator,
    ): ApiClient = ApiClient(http, baseUrl, tokenProvider, deviceIdProvider, sessionInvalidator)
}
