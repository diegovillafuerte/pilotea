package mx.kompara.ui.stats

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import androidx.lifecycle.*
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.*
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.Json
import mx.kompara.billing.*
import mx.kompara.data.accounting.*
import mx.kompara.data.db.KomparaDatabase
import mx.kompara.data.db.entity.*
import mx.kompara.data.model.City
import mx.kompara.data.service.*
import mx.kompara.data.settings.*
import mx.kompara.sync.aggregate.*
import mx.kompara.sync.api.ApiClient
import mx.kompara.sync.auth.*
import mx.kompara.sync.privacy.UploadPrivacy
import mx.kompara.sync.telemetry.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.time.*

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PrivacyViewModelsTest {
    private class Memory : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences) = transform(data.value).also { data.value = it }
    }
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: KomparaDatabase
    private lateinit var settings: SettingsRepository
    private lateinit var auth: AuthRepository
    private lateinit var privacy: UploadPrivacy
    private val queue = TelemetryQueueGeneration()
    private lateinit var reader: ReaderReadinessRepository
    private lateinit var billing: EntitlementRepository
    private lateinit var eraser: LocalHistoryEraser
    private lateinit var http: HttpClient
    private val store = ViewModelStore()
    private val jobs = mutableListOf<Job>()
    private val vmJobs = mutableListOf<Job>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private var deleteFailure = false
    private var profileFailure = false
    private var deletes = 0
    private var patches = 0
    private var city = "cdmx"
    private var name = "Ana"

    @Before fun before() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder().setExecutor { it.run() }.setTaskExecutor { it.run() }.build())
        db = Room.inMemoryDatabaseBuilder(context, KomparaDatabase::class.java).build()
        settings = SettingsRepository(Memory())
        privacy = UploadPrivacy(settings, AggregateSyncScheduler(context), TelemetryScheduler(context), db.localDataDao(), queue)
        val json = Json { ignoreUnknownKeys = true }
        val authPrefs = Memory()
        http = HttpClient(MockEngine { request ->
            val path = request.url.encodedPath
            if (request.method == HttpMethod.Delete) {
                deletes++
                assertFalse(settings.isShareAggregatesEnabled())
                assertFalse(settings.isTelemetryEnabled())
                respond(if (deleteFailure) "{}" else "{\"ok\":true}", if (deleteFailure) HttpStatusCode.InternalServerError else HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, "application/json"))
            } else if (request.method == HttpMethod.Patch) {
                patches++
                respond("""{"driver":{"id":"d","phone":"+525512345678","name":"$name","city":"$city","tier":"free"}}""",
                    if (profileFailure) HttpStatusCode.InternalServerError else HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            } else respond("{\"ok\":true}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }) { install(ContentNegotiation) { json(json) } }
        auth = AuthRepository(authPrefs, ApiClient(http, "https://test.invalid", { authPrefs.data.value[stringPreferencesKey("session_token")] }, { "test" }),
            json, devBypassEnabled = true, uploads = privacy)
        reader = ReaderReadinessRepository(object : ReaderMemoryStore {
            override fun load() = ReaderMemory()
            override fun save(memory: ReaderMemory) {}
        }, java.time.Clock.fixed(Instant.parse("2026-10-19T20:40:00Z"), ZoneId.of("America/Mexico_City")))
        reader.observeEnvironment(true, false); reader.bound(); reader.disclosure(true)
        reader.supportedApps(setOf(ReaderReadinessReducer.UBER))
        billing = EntitlementRepository(FakeBillingClient(), SubscriptionBackend.NONE, object : EntitlementCache {
            override suspend fun read() = Entitlement.Free
            override suspend fun write(entitlement: Entitlement) {}
        }, BillingLogger.NOOP)
        eraser = LocalHistoryEraser(db.localDataDao(), settings, reader, privacy, delivery(), context)
    }
    @After fun after() = runBlocking {
        jobs.forEach { it.cancelAndJoin() }; store.clear(); vmJobs.forEach { it.join() }; scope.cancel()
        WorkManager.getInstance(context).cancelAllWork().result.get()
        androidx.work.testing.WorkManagerTestInitHelper.closeWorkDatabase()
        db.close(); http.close(); Dispatchers.resetMain(); DrivingActivity.unknown()
    }
    private fun <T> observe(vm: ViewModel, flow: StateFlow<T>) {
        store.put("vm${vmJobs.size}", vm); vmJobs += vm.viewModelScope.coroutineContext[Job]!!
        jobs += scope.launch { flow.collect() }
    }
    private suspend fun <T> StateFlow<T>.await(predicate: (T) -> Boolean): T = withTimeout(10000) { first(predicate) }
    private suspend fun seed(): Long {
        auth.verifyOtp("+525512345678", "000000")
        settings.setOnboardingCompleted(true)
        settings.saveLimits(PlatformThreshold.DEFAULT.copy(minPerKmMxn = 9.5, redPerKmMxn = 6.5), PreferredMetric.IPK)
        CostProfileRepository(db.costProfileDao()).saveRunningCosts(RunningCostInputs.TYPICAL, 1L, 1L)
        reader.readOffer(ReaderReadinessReducer.UBER, "session", Instant.parse("2026-10-19T20:40:00Z").toEpochMilli(), reader.captureToken())
        assertNotNull(reader.state.value.apps[ReaderReadinessReducer.UBER]?.lastReadAt)
        return db.offerDao().insert(OfferEntity(seenAt = 1, platform = "UBER", fareMxn = 100.0, distanceKm = 10.0, durationMin = 20.0))
    }
    @Test fun `delete reports real failure then success keeps local history costs limits and reader`() = runBlocking {
        val id = seed(); val before = settings.settings.first()
        settings.setShareAggregates(true)
        val vm = TusDatosViewModel(auth, settings, privacy, eraser, billing, SavedStateHandle()); observe(vm, vm.state)
        vm.state.await { it.loaded && it.signedIn }
        deleteFailure = true; vm.deleteAccount()
        val failed = vm.state.await { it.error != null }
        assertEquals("No pudimos eliminarla. Inténtalo otra vez.", failed.error); assertNull(failed.result)
        assertTrue(auth.sessionState.first() is SessionState.Authenticated); assertNotNull(db.offerDao().findById(id))
        deleteFailure = false; vm.deleteAccount(); vm.state.await { it.result == "Cuenta eliminada" }
        assertEquals(2, deletes); assertEquals(SessionState.Anonymous, auth.sessionState.first())
        assertNotNull(db.offerDao().findById(id)); assertEquals(before.threshold, settings.settings.first().threshold)
        assertFalse(reader.state.value.paused); assertFalse(settings.settings.first().shareAggregates)
        assertNotNull(reader.state.value.apps[ReaderReadinessReducer.UBER]?.lastReadAt)
        assertTrue(db.costProfileDao().observeVersions().first().isNotEmpty())
    }
    @Test fun `local erase removes history exports and queues while retaining account costs and limits`() = runBlocking {
        val id = seed(); val token = auth.currentToken(); val rule = settings.settings.first().threshold
        db.tripDao().insert(TripEntity(offerId = id, startedAt = 1, platform = "UBER", grossMxn = 100.0, distanceKm = 10.0, durationMin = 20.0))
        val export = File(context.cacheDir, "share_cards/test.png").apply { parentFile!!.mkdirs(); writeText("private") }
        val oldGeneration = reader.captureToken()
        eraser.erase()
        assertNull(db.offerDao().findById(id)); assertEquals(0, db.openHelper.readableDatabase.query("SELECT count(*) FROM trips").use { it.moveToFirst(); it.getInt(0) })
        assertEquals(token, auth.currentToken()); assertEquals(rule, settings.settings.first().threshold)
        // The erase leaves the reader as it was (no resume control in the launch set) but drops queued reads.
        assertFalse(export.exists()); assertFalse(reader.state.value.paused); assertFalse(reader.canRead(token = oldGeneration))
        assertNull(reader.state.value.apps[ReaderReadinessReducer.UBER]?.lastReadAt)
        assertTrue(db.costProfileDao().observeVersions().first().isNotEmpty()); assertEquals(0, deletes)
    }
    /**
     * S-026: "Borrar datos del teléfono" treats the fixed expenses exactly as the weekly car amount: both are costs, which
     * the erase dialog says are kept ("Tu cuenta, tus costos y tus límites se conservan").
     */
    @Test fun `local erase keeps the fixed expenses as it keeps the weekly car amount`() = runBlocking {
        seed()
        val day = java.time.LocalDate.parse("2026-12-14")
        CarCostRepository(db.carCostDao()).save(java.math.BigDecimal(1500), day, 1L)
        val expenses = mx.kompara.data.settings.FixedExpenseRepository(db.fixedExpenseDao())
        expenses.save(mx.kompara.data.accounting.ExpenseVersion(0, mx.kompara.data.accounting.ExpenseCategory.PHONE, day,
            java.math.BigDecimal(299), mx.kompara.data.accounting.PaymentFrequency.MONTH, 1L, "Telcel"))
        val car = db.carCostDao().versions(); val entries = expenses.get()
        eraser.erase()
        assertEquals(0, db.openHelper.readableDatabase.query("SELECT count(*) FROM offers").use { it.moveToFirst(); it.getInt(0) })
        assertEquals(car, db.carCostDao().versions())
        assertEquals(entries, expenses.get())
    }
    // TD-V4-33: the erase names what it keeps and what it removes; "Enviar conteos de lectura" stays as the driver left it.
    @Test fun `local erase keeps the driver's choice to send reading counts`() = runBlocking {
        val periodic = { WorkManager.getInstance(context).getWorkInfosForUniqueWork(TelemetryUploadWorker.PERIODIC_WORK_NAME).get().single().state }
        privacy.telemetry(true)
        eraser.erase()
        assertTrue(settings.isTelemetryEnabled()); assertEquals(WorkInfo.State.ENQUEUED, periodic())
        privacy.telemetry(false)
        eraser.erase()
        assertFalse(settings.isTelemetryEnabled()); assertEquals(WorkInfo.State.CANCELLED, periodic())
    }
    // A-11: a debug build's card recordings (OCR frames and node snapshots, with real addresses) are phone data too.
    @Test fun `local erase and account deletion end the uploads that already read the queue`() = runBlocking {
        settings.setTelemetryEnabled(true)
        val before = queue.current()
        eraser.erase()
        assertNotEquals(before, queue.current())
        assertTrue("The choice stays", settings.isTelemetryEnabled())
        val erased = queue.current()
        privacy.revoke(deleting = true)
        assertNotEquals(erased, queue.current())
    }
    @Test fun `local erase removes the debug card recordings`() = runBlocking {
        val external = requireNotNull(context.getExternalFilesDir(null))
        val recordings = listOf("ocr-fixtures/ocr_1.json", "fixtures/com_ubercab_driver_1_PARSED.json").map {
            File(external, it).apply { parentFile!!.mkdirs(); writeText("private") }
        }
        eraser.erase()
        assertTrue(recordings.none { it.exists() || it.parentFile!!.exists() })
    }
    private val zone = ZoneId.of("America/Mexico_City")
    private val manager get() = context.getSystemService(android.app.NotificationManager::class.java)
    private fun summaries() = manager.activeNotifications.filter { it.tag?.startsWith("kompara:") == true }
    private fun delivery(clock: AppClock = AppClock { LocalDate.parse("2026-10-19").atTime(21, 12).atZone(zone).toInstant().toEpochMilli() }) =
        mx.kompara.ui.notifications.SummaryDelivery(context, settings, mx.kompara.ui.notifications.NoticeChannels(context, settings),
            mx.kompara.ui.notifications.NoticePoster(context), mx.kompara.ui.notifications.SummarySafety(db.offerDao(), db.tripDao(), db.shiftDao(), clock),
            mx.kompara.metrics.PeriodMoneyRepository(db, CostProfileRepository(db.costProfileDao()), CarCostRepository(db.carCostDao())), clock, zone)
    /** A trip on Monday 12 Oct, so the summary of 12 – 18 oct has something to say on the 19th. */
    private suspend fun lastWeek() {
        mx.kompara.ui.notifications.allowNotices(context); DrivingActivity.foreground(null)
        settings.setOnboardingCompleted(true)
        val start = LocalDate.parse("2026-10-12").atTime(10, 0).atZone(zone).toInstant().toEpochMilli()
        val offer = db.offerDao().insert(OfferEntity(seenAt = start, platform = "UBER", fareMxn = 148.0, distanceKm = 12.0, durationMin = 24.0, outcome = "ACCEPTED"))
        db.tripDao().insert(TripEntity(offerId = offer, startedAt = start, endedAt = start + 1_440_000, platform = "UBER",
            grossMxn = 148.0, distanceKm = 12.0, durationMin = 24.0, lifecycle = "FINISHED"))
    }
    /** S3: "Tu semana está lista" left in the shade shows last week's trips and dates; the phone's data includes it. */
    @Test fun `local erase removes a weekly summary already posted`() = runBlocking {
        lastWeek()
        assertFalse(delivery().deliver(mx.kompara.ui.notifications.NoticeKind.WEEK))
        assertEquals(1, summaries().size)
        eraser.erase()
        assertTrue(summaries().isEmpty())
    }
    /**
     * S3: a Monday summary counted before the erase, still on its way to the shade, does not land after "Datos del teléfono
     * borrados". The clock read just before posting holds the delivery there while the driver erases.
     */
    @Test fun `a weekly summary counted before the erase is not posted after it`() = runBlocking {
        lastWeek()
        val monday = LocalDate.parse("2026-10-19").atTime(21, 12).atZone(zone).toInstant().toEpochMilli()
        val posting = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val delivery = delivery(AppClock { if (reads.incrementAndGet() == 2) { posting.countDown(); release.await() }; monday })
        val eraser = LocalHistoryEraser(db.localDataDao(), settings, reader, privacy, delivery, context)
        val delivering = async(Dispatchers.IO) { delivery.deliver(mx.kompara.ui.notifications.NoticeKind.WEEK) }
        assertTrue(posting.await(10, java.util.concurrent.TimeUnit.SECONDS))
        val erasing = async(Dispatchers.IO) { eraser.erase() }
        // Unserialized, the erase finishes here, before the summary is posted.
        withTimeoutOrNull(1_000) { erasing.await() }
        release.countDown()
        assertFalse(delivering.await()); erasing.await()
        assertTrue(summaries().isEmpty())
    }
    /**
     * Codex final review, finding 1: "Borrar datos del teléfono" asked for while a ledger write of what the reader saw is
     * under way waits for it, and then deletes it; a write of a reading from before the erase that comes after it is
     * refused. Unserialized, the erase finished first and the row landed after it.
     */
    @Test fun `the erase waits for a ledger write under way and deletes it`() = runBlocking {
        val history = HistoryErasures()
        val reader = ReaderReadinessRepository(object : ReaderMemoryStore {
            override fun load() = ReaderMemory()
            override fun save(memory: ReaderMemory) {}
        }, java.time.Clock.systemUTC(), history)
        val eraser = LocalHistoryEraser(db.localDataDao(), settings, reader, privacy, delivery(), context)
        val read = history.count()
        val inside = java.util.concurrent.CountDownLatch(1)
        val busy = java.util.concurrent.CountDownLatch(1)
        val writing = async(Dispatchers.IO) {
            history.write(read) {
                inside.countDown(); busy.await()
                db.offerDao().insert(OfferEntity(seenAt = 1, platform = "UBER", fareMxn = 100.0, distanceKm = 10.0, durationMin = 20.0))
            }
        }
        assertTrue(inside.await(10, java.util.concurrent.TimeUnit.SECONDS))
        val erasing = async(Dispatchers.IO) { eraser.erase() }
        assertNull("The erase waits for the write under way", withTimeoutOrNull(500) { erasing.await() })
        busy.countDown()
        writing.await(); erasing.await()
        assertEquals(0, db.openHelper.readableDatabase.query("SELECT count(*) FROM offers")
            .use { it.moveToFirst(); it.getInt(0) })
        assertTrue(runCatching { history.write(read) { fail("Written after the erase") } }.exceptionOrNull() is ErasedSince)
    }
    @Test fun `local history transaction rolls back all rows when any delete fails`() = runBlocking {
        val id = seed()
        db.tripDao().insert(TripEntity(offerId = id, startedAt = 1, platform = "UBER", grossMxn = 100.0, distanceKm = 10.0, durationMin = 20.0))
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER stop_erase BEFORE DELETE ON trips BEGIN SELECT RAISE(ABORT, 'disk failure'); END")
        assertTrue(runCatching { db.localDataDao().eraseHistory() }.isFailure)
        assertNotNull(db.offerDao().findById(id))
        assertEquals(1, db.openHelper.readableDatabase.query("SELECT count(*) FROM trips").use { it.moveToFirst(); it.getInt(0) })
    }

    @Test fun `unsupported certified contribution cannot be enabled but existing consent can be revoked`() = runBlocking {
        val vm = TusDatosViewModel(auth, settings, privacy, eraser, billing, SavedStateHandle()); observe(vm, vm.state)
        assertFalse(vm.state.await { it.loaded }.contributionAvailable)
        privacy.contribution(true)
        assertFalse(settings.isShareAggregatesEnabled())
        settings.setShareAggregates(true)
        vm.state.await { it.contribution }
        vm.contribution(false)
        vm.state.await { !it.contribution }
        assertFalse(settings.isShareAggregatesEnabled())
    }

    @Test fun `revocation cancels periodic and immediate aggregate work and deletion cancels telemetry too`() = runBlocking {
        val manager = WorkManager.getInstance(context)
        val names = listOf(AggregateSyncWorker.ONE_OFF_WORK_NAME, AggregateSyncWorker.PERIODIC_WORK_NAME,
            TelemetryUploadWorker.ONE_OFF_WORK_NAME, TelemetryUploadWorker.PERIODIC_WORK_NAME)
        names.forEach { name -> manager.enqueueUniqueWork(name, ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequest.Builder(AggregateSyncWorker::class.java).setInitialDelay(1, java.util.concurrent.TimeUnit.DAYS).build()).result.get() }
        privacy.contribution(true); privacy.contribution(false)
        names.take(2).forEach { assertEquals(WorkInfo.State.CANCELLED, manager.getWorkInfosForUniqueWork(it).get().single().state) }
        privacy.revoke(true)
        names.drop(2).forEach { assertEquals(WorkInfo.State.CANCELLED, manager.getWorkInfosForUniqueWork(it).get().single().state) }
        assertFalse(settings.isShareAggregatesEnabled()); assertFalse(settings.isTelemetryEnabled())
    }
    @Test fun `city confirms independently and failed request never changes limits or local city`() = runBlocking {
        seed(); val rule = settings.settings.first().threshold
        val saved = SavedStateHandle()
        val vm = AccountViewModel(auth, settings, saved); observe(vm, vm.state)
        vm.state.await { it.loaded }; vm.open("city"); vm.chooseCity(City.MONTERREY)
        vm.state.await { it.pendingCity == City.MONTERREY }
        assertEquals(City.CDMX, settings.currentCity()); assertEquals(0, patches)
        profileFailure = true; vm.confirmCity(); vm.state.await { it.error != null }
        assertEquals(City.CDMX, settings.currentCity()); assertEquals(rule, settings.settings.first().threshold)
        profileFailure = false; city = "monterrey"; vm.chooseCity(City.MONTERREY)
        vm.state.await { it.pendingCity != null }; vm.confirmCity(); vm.state.await { it.city == City.MONTERREY && !it.busy }
        assertEquals(rule, settings.settings.first().threshold)
        assertEquals("elegida por ti", vm.state.value.citySource)
        val recreated = AccountViewModel(auth, settings, SavedStateHandle()); observe(recreated, recreated.state)
        assertEquals(City.MONTERREY, recreated.state.await { it.loaded }.city)
    }
    @Test fun `the city confirmation says the city changes and prints the limits with their unit and basis`() = runBlocking {
        seed()
        settings.saveLimits(PlatformThreshold(11.0, 280.0, 9.0, 230.0), PreferredMetric.IPH, RateBasis.GROSS)
        val vm = AccountViewModel(auth, settings, SavedStateHandle()); observe(vm, vm.state)
        val state = vm.state.await { it.loaded && it.limits.endsWith("bruto") }
        assertEquals("$280 · $230 por hora, bruto", state.limits)
        assertEquals("Tu ciudad cambia a León. Tu meta y tu mínimo siguen en $280 · $230 por hora, bruto.", cityConfirmation(state, City.LEON))
    }
    @Test fun `logout keeps history and reader available and profile draft restores`() = runBlocking {
        val id = seed()
        val saved = SavedStateHandle(mapOf("profileSheet" to "name", "profileName" to "Alex"))
        val vm = AccountViewModel(auth, settings, saved); observe(vm, vm.state)
        val loaded = vm.state.await { it.loaded }
        assertEquals("Alex", loaded.nameDraft); assertEquals("name", loaded.sheet)
        vm.logout(); vm.state.await { it.message == "Sesión cerrada" }
        assertNotNull(db.offerDao().findById(id)); assertFalse(reader.state.value.paused)
        assertEquals(mx.kompara.ui.onboarding.RootRoute.MAIN, mx.kompara.ui.onboarding.RootRouter.route(true, false))
    }
    @Test fun `free and promotional access cannot imply a Play subscription in deletion copy`() {
        assertFalse(deletionBody(false).contains("Google Play"))
        assertTrue(deletionBody(true).contains("borrar la cuenta no la cancela"))
    }
}
