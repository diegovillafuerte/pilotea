package mx.kompara.ui.notifications

import android.app.NotificationManager
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.*
import androidx.work.testing.TestListenableWorkerBuilder
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import mx.kompara.data.db.KomparaDatabase
import mx.kompara.data.db.entity.*
import mx.kompara.data.service.DrivingActivity
import mx.kompara.data.settings.*
import mx.kompara.metrics.PeriodMoneyRepository
import mx.kompara.ui.fiscal.FiscalMonthEndWorker
import mx.kompara.ui.share.WeekCloseWorker
import mx.kompara.ui.stats.AppClock
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.Shadows.shadowOf
import java.time.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "es-rMX")
class SummaryWorkerTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val zone = ZoneId.of("America/Mexico_City")
    private var now = LocalDate.parse("2026-10-19").atTime(21, 12).atZone(zone).toInstant().toEpochMilli()
    private val clock = AppClock { now }
    private val settings = SettingsRepository(NoticePreferences())
    private lateinit var db: KomparaDatabase
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private fun delivery() = SummaryDelivery(context, settings, NoticeChannels(context, settings), NoticePoster(context),
        SummarySafety(db.offerDao(), db.tripDao(), db.shiftDao(), clock), PeriodMoneyRepository(db, CostProfileRepository(db.costProfileDao()),
            CarCostRepository(db.carCostDao())), clock, zone)
    @Before fun setup() {
        db = Room.inMemoryDatabaseBuilder(context, KomparaDatabase::class.java).build()
        allowNotices(context); DrivingActivity.foreground(null)
    }
    @After fun cleanup() { db.close(); DrivingActivity.foreground(null) }
    private suspend fun seed(day: String = "2026-10-19", platform: String = "UBER"): Long {
        val start = LocalDate.parse(day).atTime(10, 0).atZone(zone).toInstant().toEpochMilli()
        val offer = db.offerDao().insert(OfferEntity(seenAt = start, platform = platform, fareMxn = 148.0,
            distanceKm = 12.0, durationMin = 24.0, outcome = "ACCEPTED"))
        return db.tripDao().insert(TripEntity(offerId = offer, startedAt = start, endedAt = start + 1_440_000,
            platform = platform, grossMxn = 148.0, distanceKm = 12.0, durationMin = 24.0, lifecycle = "FINISHED"))
    }
    private fun target() = NoticeTarget.parse(shadowOf(shadowOf(manager).allNotifications.single().contentIntent).savedIntent.data)

    private fun worker(kind: NoticeKind, delivery: SummaryDelivery): CoroutineWorker {
        val factory = object : WorkerFactory() {
            override fun createWorker(appContext: Context, workerClassName: String, params: WorkerParameters): ListenableWorker = when (kind) {
                NoticeKind.DAY -> DailySummaryWorker(appContext, params, delivery)
                NoticeKind.WEEK -> WeekCloseWorker(appContext, params, delivery)
                NoticeKind.MONTH -> FiscalMonthEndWorker(appContext, params, delivery)
                NoticeKind.IMPORT -> ImportReminderWorker(appContext, params, delivery)
                else -> error("summary")
            }
        }
        return when (kind) {
            NoticeKind.DAY -> TestListenableWorkerBuilder<DailySummaryWorker>(context).setWorkerFactory(factory).build()
            NoticeKind.WEEK -> TestListenableWorkerBuilder<WeekCloseWorker>(context).setWorkerFactory(factory).build()
            NoticeKind.IMPORT -> TestListenableWorkerBuilder<ImportReminderWorker>(context).setWorkerFactory(factory).build()
            else -> TestListenableWorkerBuilder<FiscalMonthEndWorker>(context).setWorkerFactory(factory).build()
        }
    }
    @Test fun `daily worker defers in host and navigation with known offer or trip then delivers original day after restart`() = runTest {
        settings.setOnboardingCompleted(true); seed()
        val first = worker(NoticeKind.DAY, delivery())
        DrivingActivity.unknown()
        assertEquals(ListenableWorker.Result.retry(), first.doWork())
        DrivingActivity.foreground("com.ubercab.driver")
        assertEquals(ListenableWorker.Result.retry(), first.doWork())
        DrivingActivity.foreground("com.google.android.apps.maps")
        val offer = db.offerDao().insert(OfferEntity(seenAt = now, platform = "DIDI", fareMxn = null, distanceKm = null, durationMin = null))
        assertEquals(ListenableWorker.Result.retry(), first.doWork())
        db.tripDao().accept(TripEntity(offerId = offer, startedAt = now, platform = "DIDI", grossMxn = null,
            distanceKm = null, durationMin = null, lifecycle = "IN_PROGRESS"))
        assertEquals(ListenableWorker.Result.retry(), first.doWork())
        now += ShiftEntity.INACTIVITY_GAP_MS - 1
        assertEquals(ListenableWorker.Result.retry(), worker(NoticeKind.DAY, delivery()).doWork())
        // 0.3.1: 30 min without an event ends the shift. The open trip and the pending offer were left by a shift that
        // has ended (their end went unseen), so they no longer hold the summary back; before, they held it forever.
        now += Duration.ofHours(11).toMillis()
        assertEquals(ListenableWorker.Result.success(), worker(NoticeKind.DAY, delivery()).doWork())
        assertEquals(NoticeTarget(NoticeKind.DAY, "2026-10-19"), target())
        assertEquals("Tu resumen del 19 oct está listo", shadowOf(manager).allNotifications.single().extras.getString(android.app.Notification.EXTRA_TITLE))
        manager.cancelAll()
        assertEquals(ListenableWorker.Result.success(), worker(NoticeKind.DAY, delivery()).doWork())
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
    }
    @Test fun `week worker keeps denied period across another Monday and never opens share preview`() = runTest {
        settings.setOnboardingCompleted(true); seed("2026-10-12")
        shadowOf(manager).setNotificationsEnabled(false)
        assertEquals(ListenableWorker.Result.retry(), worker(NoticeKind.WEEK, delivery()).doWork())
        now += Duration.ofDays(7).toMillis()
        shadowOf(manager).setNotificationsEnabled(true)
        assertEquals(ListenableWorker.Result.success(), worker(NoticeKind.WEEK, delivery()).doWork())
        assertEquals(NoticeTarget(NoticeKind.WEEK, "2026-10-12"), target())
    }
    // B-07: a 0.2.x statement chosen for its trips may not replace the reader's count in the Monday summary.
    @Test fun `the week summary counts the reader's trips even with a dormant statement chosen`() = runTest {
        settings.setOnboardingCompleted(true); seed("2026-10-12"); imported(trips = 5)
        db.importDao().putSelection(mx.kompara.data.imports.ImportSelectionEntity("UBER", "2026-10-12", "UBER", "PAYMENT,TRIPS"))
        assertEquals(ListenableWorker.Result.success(), worker(NoticeKind.WEEK, delivery()).doWork())
        val text = shadowOf(manager).allNotifications.single().extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString()
        assertTrue(text, text.startsWith("1 viaje ·"))
    }
    /** M2: a taken trip whose fare was never read: no money, but a trip of its day and week, as Hoy and Semana count it. */
    private suspend fun seedUnread(day: String) {
        val start = LocalDate.parse(day).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val offer = db.offerDao().insert(OfferEntity(seenAt = start, platform = "DIDI", fareMxn = null, distanceKm = 3.3,
            durationMin = 22.0, outcome = "ACCEPTED", paymentBasis = "UNCONFIRMED"))
        db.tripDao().insert(TripEntity(offerId = offer, startedAt = start, endedAt = start + 1_320_000, platform = "DIDI",
            grossMxn = null, distanceKm = 3.3, durationMin = 22.0, lifecycle = "FINISHED", paymentBasis = "UNCONFIRMED"))
    }
    private fun text() = shadowOf(manager).allNotifications.single().extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString()
    @Test fun `the week and day summaries count a taken trip whose fare was never read`() = runTest {
        settings.setOnboardingCompleted(true); seed("2026-10-12"); seedUnread("2026-10-13")
        assertEquals(ListenableWorker.Result.success(), worker(NoticeKind.WEEK, delivery()).doWork())
        assertTrue(text(), text().startsWith("2 viajes ·"))
        manager.cancelAll()
        seed(); seedUnread("2026-10-19")
        assertEquals(ListenableWorker.Result.success(), worker(NoticeKind.DAY, delivery()).doWork())
        assertTrue(text(), text().startsWith("2 viajes"))
    }
    @Test fun `month worker is factual without regulatory gate and defers until safe`() = runTest {
        settings.setOnboardingCompleted(true); seed("2026-09-20")
        DrivingActivity.foreground("com.didiglobal.driver")
        assertEquals(ListenableWorker.Result.retry(), worker(NoticeKind.MONTH, delivery()).doWork())
        DrivingActivity.foreground(null)
        assertEquals(ListenableWorker.Result.success(), worker(NoticeKind.MONTH, delivery()).doWork())
        assertEquals(NoticeTarget(NoticeKind.MONTH, "2026-09"), target())
        val extras = shadowOf(manager).allNotifications.single().extras
        val text = listOf(android.app.Notification.EXTRA_TITLE, android.app.Notification.EXTRA_TEXT,
            android.app.Notification.EXTRA_BIG_TEXT).joinToString { extras.getCharSequence(it).toString() }
        assertFalse(text.contains("cubierto")); assertFalse(text.contains("148")); assertFalse(text.contains("$"))
    }
    @Test fun `periodic and app open race posts only once and dismissing never replays`() = runTest {
        settings.setOnboardingCompleted(true); seed()
        val delivery = delivery()
        listOf(async { delivery.deliver(NoticeKind.DAY) }, async { delivery.deliver(NoticeKind.DAY) }).awaitAll()
        assertEquals(1, shadowOf(manager).allNotifications.size)
        manager.cancelAll()
        assertFalse(delivery.deliver(NoticeKind.DAY))
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
    }
    @Test fun `disabled no data and onboarding branches never generate empty sample summaries`() = runTest {
        val delivery = delivery()
        assertFalse(delivery.deliver(NoticeKind.DAY))
        settings.setOnboardingCompleted(true)
        assertFalse(delivery.deliver(NoticeKind.MONTH))
        seed("2026-10-12"); settings.setShareWeeklyReminderEnabled(false)
        assertFalse(delivery.deliver(NoticeKind.WEEK))
        settings.setShareWeeklyReminderEnabled(true)
        assertFalse(delivery.deliver(NoticeKind.WEEK))
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
    }
    @Test fun `empty live day stays pending so work after the evening check can still be summarized`() = runTest {
        settings.setOnboardingCompleted(true)
        val delivery = delivery()
        assertTrue(delivery.deliver(NoticeKind.DAY))
        seed()
        assertFalse(delivery.deliver(NoticeKind.DAY))
        assertEquals(NoticeTarget(NoticeKind.DAY, "2026-10-19"), target())
    }
    /**
     * An open trip stays unsafe while its shift is live, however long past its advertised minutes, and the reader's
     * heartbeat on the shift keeps it live. This used to assert that a day-old open trip kept busy() true: that
     * contradicted 0.3.1's own rule that 30 min without an event ends the shift, and a DiDi trip whose end went
     * unseen then withheld every summary until the next shift's first signal.
     */
    @Test fun `unknown open trip remains unsafe while its shift is live without assuming end from elapsed minutes`() = runTest {
        val safety = SummarySafety(db.offerDao(), db.tripDao(), db.shiftDao(), clock)
        val start = now - Duration.ofMinutes(50).toMillis()
        val shift = db.shiftDao().insert(ShiftEntity(startedAt = start, lastEventAt = now - Duration.ofMinutes(4).toMillis()))
        db.tripDao().insert(TripEntity(shiftId = shift, startedAt = start, platform = "UBER",
            grossMxn = null, distanceKm = null, durationMin = 1.0, lifecycle = "UNKNOWN"))
        assertTrue(safety.busy())
        now += Duration.ofMinutes(26).toMillis()
        assertFalse(safety.busy())
    }
    @Test fun `an offer left pending and a trip left open by an earlier shift do not hold back Monday's week summary`() = runTest {
        settings.setOnboardingCompleted(true); seed("2026-10-12")
        val sunday = LocalDate.parse("2026-10-18").atTime(23, 10).atZone(zone).toInstant().toEpochMilli()
        val shift = db.shiftDao().insert(ShiftEntity(startedAt = sunday, lastEventAt = sunday))
        db.offerDao().insert(OfferEntity(seenAt = sunday, platform = "DIDI", fareMxn = 90.0, distanceKm = 5.0,
            durationMin = 15.0, shiftId = shift))
        db.tripDao().insert(TripEntity(shiftId = shift, startedAt = sunday, platform = "DIDI", grossMxn = null,
            distanceKm = null, durationMin = null, lifecycle = "UNKNOWN"))
        assertEquals(ListenableWorker.Result.success(), worker(NoticeKind.WEEK, delivery()).doWork())
        assertEquals(NoticeTarget(NoticeKind.WEEK, "2026-10-12"), target())
    }

    private suspend fun imported(platform: String = "UBER", end: String = "2026-10-18", trips: Int = 1) {
        db.importDao().putStatement(mx.kompara.data.imports.ImportStatementEntity(
            id = platform, platform = platform, start = "2026-10-12", endInclusive = end,
            payment = "100", trips = trips, km = null, hours = null, source = "PARSED_STATEMENT",
            uploadType = "pdf", savedAt = now))
    }
    @Test fun `import worker uses Monday morning boundary then opens consent once with no amounts`() = runTest {
        settings.setOnboardingCompleted(true); seed("2026-10-12")
        now = LocalDate.parse("2026-10-19").atTime(8, 59).atZone(zone).toInstant().toEpochMilli()
        assertEquals(ListenableWorker.Result.success(), worker(NoticeKind.IMPORT, delivery()).doWork())
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
        now += Duration.ofMinutes(1).toMillis()
        val delivery = delivery()
        listOf(async { delivery.deliver(NoticeKind.IMPORT) }, async { delivery.deliver(NoticeKind.IMPORT) }).awaitAll()
        val notice = shadowOf(manager).allNotifications.single()
        assertEquals("Trae tu resumen", notice.extras.getString(android.app.Notification.EXTRA_TITLE))
        assertEquals("12 – 18 oct", notice.extras.getString(android.app.Notification.EXTRA_TEXT))
        // Statement import waits until after launch (plan §3): the dormant worker's notice opens Ganancias, not import.
        assertEquals("ganancias", NoticeNavigation.destination(target()!!))
        assertNull(notice.publicVersion.extras.getString(android.app.Notification.EXTRA_TEXT))
        manager.cancelAll()
        assertEquals(ListenableWorker.Result.success(), worker(NoticeKind.IMPORT, delivery()).doWork())
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
    }
    @Test fun `import retry respects driving permission and newly saved uncertified summaries`() = runTest {
        settings.setOnboardingCompleted(true); seed("2026-10-12")
        DrivingActivity.foreground("com.ubercab.driver")
        assertEquals(ListenableWorker.Result.retry(), worker(NoticeKind.IMPORT, delivery()).doWork())
        DrivingActivity.foreground(null)
        shadowOf(manager).setNotificationsEnabled(false)
        assertEquals(ListenableWorker.Result.retry(), worker(NoticeKind.IMPORT, delivery()).doWork())
        shadowOf(manager).setNotificationsEnabled(true)
        // Saving locally is enough; absent server certification must not solicit another import.
        imported()
        assertEquals(ListenableWorker.Result.success(), worker(NoticeKind.IMPORT, delivery()).doWork())
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
    }
    @Test fun `import permission and channel recovery delivers the retained week once`() = runTest {
        settings.setOnboardingCompleted(true); seed("2026-10-12")
        shadowOf(context as android.app.Application).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        assertEquals(ListenableWorker.Result.retry(), worker(NoticeKind.IMPORT, delivery()).doWork())
        allowNotices(context)
        manager.deleteNotificationChannel(NoticeChannels.SUMMARIES)
        manager.createNotificationChannel(android.app.NotificationChannel(NoticeChannels.SUMMARIES, "Resúmenes", NotificationManager.IMPORTANCE_NONE))
        assertEquals(ListenableWorker.Result.retry(), worker(NoticeKind.IMPORT, delivery()).doWork())
        // Simulate the driver restoring the channel in Android settings.
        manager.getNotificationChannel(NoticeChannels.SUMMARIES).importance = NotificationManager.IMPORTANCE_DEFAULT
        now += Duration.ofDays(7).toMillis()
        assertEquals(ListenableWorker.Result.success(), worker(NoticeKind.IMPORT, delivery()).doWork())
        assertEquals(NoticeTarget(NoticeKind.IMPORT, "2026-10-12"), target())
    }
    @Test fun `import reminder needs coverage for every driven supported app but never empty weeks`() = runTest {
        settings.setOnboardingCompleted(true)
        val window = mx.kompara.data.accounting.PeriodWindow(LocalDate.parse("2026-10-12"), LocalDate.parse("2026-10-18"),
            Instant.ofEpochMilli(now), zone)
        val money = PeriodMoneyRepository(db, CostProfileRepository(db.costProfileDao()), CarCostRepository(db.carCostDao()))
        assertFalse(needsImportReminder(money.weekSnapshot(window)))
        seed("2026-10-12"); seed("2026-10-13", "DIDI"); imported()
        assertTrue(needsImportReminder(money.weekSnapshot(window)))
        imported("DIDI", "2026-10-17")
        assertTrue(needsImportReminder(money.weekSnapshot(window)))
        imported("DIDI")
        assertFalse(needsImportReminder(money.weekSnapshot(window)))
    }
    @Test fun `disabled import choice cancels posted notice and suppresses pending retries`() = runTest {
        settings.setOnboardingCompleted(true); seed("2026-10-12")
        assertEquals(ListenableWorker.Result.success(), worker(NoticeKind.IMPORT, delivery()).doWork())
        assertEquals(1, shadowOf(manager).allNotifications.size)
        settings.setImportReminderEnabled(false)
        assertEquals(ListenableWorker.Result.success(), worker(NoticeKind.IMPORT, delivery()).doWork())
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
        settings.setImportReminderEnabled(true)
        assertEquals(ListenableWorker.Result.success(), worker(NoticeKind.IMPORT, delivery()).doWork())
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
    }
}
