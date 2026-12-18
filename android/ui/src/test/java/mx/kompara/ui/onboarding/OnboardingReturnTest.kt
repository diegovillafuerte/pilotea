package mx.kompara.ui.onboarding

import android.app.ActivityManager
import android.content.*
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.os.PowerManager
import android.provider.Settings
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import mx.kompara.data.service.*
import mx.kompara.data.settings.SettingsRepository
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild
import org.robolectric.shadows.ShadowToast
import java.time.*

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OnboardingReturnTest {
    private class Memory : DataStore<Preferences> {
        var fail = false
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            if (fail) error("disk full")
            return transform(data.value).also { data.value = it }
        }
    }
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val prefs = Memory()
    private val settings = SettingsRepository(prefs)
    private val records = mutableListOf<OnboardingStep>()
    private val models = mutableListOf<OnboardingViewModel>()
    private val reader = ReaderReadinessRepository(object : ReaderMemoryStore {
        override fun load() = ReaderMemory()
        override fun save(memory: ReaderMemory) {}
    }, Clock.fixed(Instant.parse("2026-10-19T20:40:00Z"), ZoneId.of("America/Mexico_City")))
    private fun vm(saved: SavedStateHandle = SavedStateHandle(), funnel: OnboardingFunnel = object : OnboardingFunnel {
        override suspend fun record(step: OnboardingStep) { records += step }
    }) = OnboardingViewModel(settings, funnel, reader, saved, context).also { models += it }
    private fun grant(value: Boolean) {
        Settings.Secure.putInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, if (value) 1 else 0)
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            if (value) ReaderDeviceEnvironment.component(context).flattenToString() else "")
    }
    private fun exempt(value: Boolean) =
        shadowOf(context.getSystemService(PowerManager::class.java)).setIgnoringBatteryOptimizations(context.packageName, value)
    private fun support(intent: Intent) {
        shadowOf(context.packageManager).addResolveInfoForIntent(intent, ResolveInfo().apply {
            activityInfo = ActivityInfo().apply { packageName = "com.android.settings"; name = "Settings"; exported = true }
        })
    }
    @Before fun setup() {
        ScreenReaderState.setRunning(false); ScreenReaderState.setSilentLaneActive(false); ScreenReaderState.setSilentLaneFailed(false)
        grant(false)
    }
    @After fun cleanup() { models.forEach { it.viewModelScope.cancel() }; Dispatchers.resetMain() }
    private val stillRestricted = "Aún falta elegir «Sin restricciones». Puedes intentarlo otra vez."

    @Test fun `a saved page this build no longer shows restores as the first page`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        // The bytes 0.2.20 parcelled for its sign-in page: the enum OnboardingPage, constant SIGNIN, by name.
        val bytes = java.io.ByteArrayOutputStream().also { java.io.ObjectOutputStream(it).use { out -> out.writeObject(OnboardingPage.DONE) } }.toByteArray()
        val done = byteArrayOf(0x74, 0, 4) + "DONE".toByteArray()
        val at = (0..bytes.size - done.size).first { i -> done.indices.all { bytes[i + it] == done[it] } }
        val signIn = bytes.copyOfRange(0, at) + byteArrayOf(0x74, 0, 6) + "SIGNIN".toByteArray() + bytes.copyOfRange(at + done.size, bytes.size)
        val restored = java.io.ObjectInputStream(signIn.inputStream()).use { it.readObject() }
        for (page in listOf(restored, "SIGNIN", 3)) {
            val vm = vm(SavedStateHandle(mapOf("entry" to OnboardingEntry.FIRST_RUN, "page" to page)))
            vm.start(OnboardingEntry.FIRST_RUN); vm.onResume(); runCurrent()
            assertEquals(OnboardingPage.PITCH, vm.page.value)
            vm.begin(); runCurrent()
            assertEquals(OnboardingPage.DISCLOSURE, vm.page.value)
        }
    }
    @Test fun `short run has no account cost profile limited or done detour`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val vm = vm(); vm.start(OnboardingEntry.FIRST_RUN); vm.onResume(); runCurrent()
        assertEquals(OnboardingPage.PITCH, vm.page.value)
        vm.begin(); vm.consent(false); runCurrent()
        assertTrue(settings.isOnboardingCompleted()); assertEquals(OnboardingPage.DONE, vm.page.value)
        assertFalse(settings.settings.first().readerDisclosureAccepted)
        assertFalse(records.contains(OnboardingStep.SIGNUP)); assertFalse(records.contains(OnboardingStep.ACCESSIBILITY))
    }
    @Test fun `permission is acknowledged for 800ms without service binding or reading proof`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val vm = vm(); vm.start(OnboardingEntry.FIRST_RUN); vm.onResume(); runCurrent()
        vm.begin(); vm.consent(true); runCurrent()
        assertTrue(settings.settings.first().readerDisclosureAccepted)
        support(AccessibilitySettings.candidates(context).last()); vm.openSettings(); vm.onPause()
        grant(true); vm.onResume(); runCurrent()
        assertTrue(vm.permissionReturn.value.ready); assertFalse(reader.state.value.bound)
        advanceTimeBy(799); runCurrent(); assertEquals(OnboardingPage.ACCESSIBILITY, vm.page.value)
        advanceTimeBy(1); runCurrent(); assertEquals(OnboardingPage.DONE, vm.page.value)
        assertEquals(ReaderPhase.PREPARED, reader.state.value.phase)
        assertEquals(1, records.count { it == OnboardingStep.ACCESSIBILITY_GRANTED })
    }
    @Test fun `declined return survives recreation then retry grants and returns to recovery caller`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        settings.setReaderDisclosureAccepted(true)
        val saved = SavedStateHandle(); val first = vm(saved)
        first.start(OnboardingEntry.RECOVERY); first.onResume(); runCurrent()
        support(AccessibilitySettings.candidates(context).last()); first.openSettings(); first.onPause()
        first.viewModelScope.cancel()
        val restored = vm(SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) }))
        restored.start(OnboardingEntry.RECOVERY); restored.onResume(); runCurrent()
        assertTrue(restored.permissionReturn.value.missing)
        assertEquals(OnboardingPage.ACCESSIBILITY, restored.page.value)
        restored.openSettings(); restored.onPause(); grant(true); restored.onResume(); runCurrent()
        advanceTimeBy(800); runCurrent()
        assertEquals(OnboardingPage.DONE, restored.page.value)
        assertFalse(settings.isOnboardingCompleted()) // Recovery does not rewrite first-run completion.
        assertFalse(records.contains(OnboardingStep.DISCLOSURE))
    }
    @Test fun `battery step is conditional and returning from battery never grants accessibility`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        shadowOf(context.getSystemService(ActivityManager::class.java)).setBackgroundRestricted(true)
        grant(true)
        val vm = vm(); vm.start(OnboardingEntry.FIRST_RUN); vm.onResume(); runCurrent()
        vm.begin(); vm.consent(true); runCurrent(); advanceTimeBy(800); runCurrent()
        assertEquals(OnboardingPage.BATTERY, vm.page.value)
        support(BatterySettings.candidates(context).first()); vm.openSettings(); vm.onPause()
        grant(false); vm.onResume(); runCurrent()
        // Back without choosing anything: the restriction is still there, so the step stays and says what is missing.
        assertEquals(OnboardingPage.BATTERY, vm.page.value); assertEquals(stillRestricted, vm.error.value)
        assertEquals(false, reader.state.value.permission)
        assertFalse(settings.isOnboardingCompleted())
        vm.finish(); runCurrent() // "Ahora no"
        assertEquals(OnboardingPage.DONE, vm.page.value); assertTrue(settings.isOnboardingCompleted())
    }
    @Test fun `a battery trip across process death that changed nothing stays on the battery step`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        shadowOf(context.getSystemService(ActivityManager::class.java)).setBackgroundRestricted(true); grant(true)
        val saved = SavedStateHandle(); val first = vm(saved)
        first.start(OnboardingEntry.FIRST_RUN); first.onResume(); runCurrent()
        first.begin(); first.consent(true); runCurrent(); advanceTimeBy(800); runCurrent()
        assertEquals(OnboardingPage.BATTERY, first.page.value)
        support(BatterySettings.candidates(context).first()); first.openSettings(); first.onPause()
        first.viewModelScope.cancel()
        val restored = vm(SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) }))
        restored.start(OnboardingEntry.FIRST_RUN); restored.onResume(); runCurrent()
        assertEquals(OnboardingPage.BATTERY, restored.page.value); assertEquals(stillRestricted, restored.error.value)
        assertFalse(settings.isOnboardingCompleted())
    }
    @Test fun `returning with the background restriction lifted finishes the first run`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val activities = shadowOf(context.getSystemService(ActivityManager::class.java))
        activities.setBackgroundRestricted(true); grant(true)
        val vm = vm(); vm.start(OnboardingEntry.FIRST_RUN); vm.onResume(); runCurrent()
        vm.begin(); vm.consent(true); runCurrent(); advanceTimeBy(800); runCurrent()
        assertEquals(OnboardingPage.BATTERY, vm.page.value)
        support(BatterySettings.candidates(context).first()); vm.openSettings(); vm.onPause()
        activities.setBackgroundRestricted(false); vm.onResume(); runCurrent()
        assertEquals(OnboardingPage.DONE, vm.page.value); assertNull(vm.error.value)
        assertTrue(settings.isOnboardingCompleted())
    }
    @Test fun `a samsung still not exempt on return stays on the battery step and can try again`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        ShadowBuild.setManufacturer("samsung"); exempt(false); grant(true)
        val vm = vm(); vm.start(OnboardingEntry.FIRST_RUN); vm.onResume(); runCurrent()
        vm.begin(); vm.consent(true); runCurrent(); advanceTimeBy(800); runCurrent()
        assertEquals(OnboardingPage.BATTERY, vm.page.value)
        support(BatterySettings.candidates(context).first()); vm.openSettings(); vm.onPause()
        vm.onResume(); runCurrent()
        assertEquals(OnboardingPage.BATTERY, vm.page.value); assertEquals(stillRestricted, vm.error.value)
        assertTrue(reader.state.value.batteryRestricted); assertFalse(settings.isOnboardingCompleted())
        vm.openSettings(); vm.onPause()
        exempt(true); vm.onResume(); runCurrent()
        assertEquals(OnboardingPage.DONE, vm.page.value); assertTrue(settings.isOnboardingCompleted())
    }
    @Test fun `a maker that freezes apps gets the battery step and the exemption updates the reader on return`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        ShadowBuild.setManufacturer("samsung"); exempt(false); grant(true)
        val vm = vm(); vm.start(OnboardingEntry.FIRST_RUN); vm.onResume(); runCurrent()
        vm.begin(); vm.consent(true); runCurrent(); advanceTimeBy(800); runCurrent()
        assertEquals(OnboardingPage.BATTERY, vm.page.value); assertTrue(reader.state.value.batteryRestricted)
        assertTrue(records.contains(OnboardingStep.OEM))
        support(BatterySettings.candidates(context).first()); vm.openSettings(); vm.onPause()
        exempt(true); vm.onResume(); runCurrent()
        assertEquals(OnboardingPage.DONE, vm.page.value); assertFalse(reader.state.value.batteryRestricted)
        assertTrue(settings.isOnboardingCompleted())
    }
    @Test fun `an exempt samsung or another maker finishes the first run without the battery step`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        grant(true)
        for ((maker, isExempt) in listOf("samsung" to true, "Xiaomi" to false, "Google" to false)) {
            ShadowBuild.setManufacturer(maker); exempt(isExempt)
            val vm = vm(); vm.start(OnboardingEntry.FIRST_RUN); vm.onResume(); runCurrent()
            vm.begin(); vm.consent(true); runCurrent(); advanceTimeBy(800); runCurrent()
            assertEquals(maker, OnboardingPage.DONE, vm.page.value)
        }
        assertFalse(records.contains(OnboardingStep.OEM))
    }
    @Test fun `battery only entry preserves off state and exits to its opener`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val vm = vm(); vm.start(OnboardingEntry.BATTERY); vm.onResume(); runCurrent()
        assertEquals(OnboardingPage.BATTERY, vm.page.value); assertEquals(false, reader.state.value.permission)
        vm.back(); runCurrent(); assertEquals(OnboardingPage.DONE, vm.page.value)
        assertFalse(settings.isOnboardingCompleted()); assertFalse(records.contains(OnboardingStep.ACCESSIBILITY_GRANTED))
    }
    @Test fun `battery only entry stays on a restricted return and back still exits to its opener`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        shadowOf(context.getSystemService(ActivityManager::class.java)).setBackgroundRestricted(true)
        val vm = vm(); vm.start(OnboardingEntry.BATTERY); vm.onResume(); runCurrent()
        assertEquals(OnboardingPage.BATTERY, vm.page.value)
        support(BatterySettings.candidates(context).first()); vm.openSettings(); vm.onPause()
        vm.onResume(); runCurrent()
        assertEquals(OnboardingPage.BATTERY, vm.page.value); assertEquals(stillRestricted, vm.error.value)
        vm.back(); runCurrent(); assertEquals(OnboardingPage.DONE, vm.page.value)
        assertFalse(settings.isOnboardingCompleted())
    }
    @Test fun `background and permission revocation cancel the success transition`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        settings.setReaderDisclosureAccepted(true); grant(true)
        val vm = vm(); vm.start(OnboardingEntry.RECOVERY); vm.onResume(); runCurrent()
        advanceTimeBy(400); vm.onPause(); advanceTimeBy(1_000); runCurrent()
        assertEquals(OnboardingPage.ACCESSIBILITY, vm.page.value)
        grant(false); vm.onResume(); runCurrent(); advanceTimeBy(800); runCurrent()
        assertFalse(vm.permissionReturn.value.ready); assertEquals(OnboardingPage.ACCESSIBILITY, vm.page.value)
        assertFalse(records.contains(OnboardingStep.ACCESSIBILITY_GRANTED))
    }
    /**
     * S1: Android keeps the accessibility permission after "No acepto". Granted and bound during the 800 ms "Permiso listo",
     * Back returns to the disclosure and the driver refuses: the shared gate closes and a frame already on its way is dropped.
     */
    @Test fun `after No acepto the reader reads nothing even with Android's permission granted`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        grant(true)
        val vm = vm(); vm.start(OnboardingEntry.FIRST_RUN); vm.onResume(); runCurrent()
        vm.begin(); vm.consent(true); runCurrent()
        // The stored yes reaches the gate (ReaderReadinessMonitor in the app); the service binds and reads.
        reader.disclosure(settings.settings.first().readerDisclosureAccepted)
        reader.supportedApps(setOf(ReaderReadinessReducer.UBER)); reader.bound()
        assertTrue(reader.canRead(ReaderReadinessReducer.UBER))
        val inFlight = reader.captureToken()
        vm.back(); runCurrent()
        assertEquals(OnboardingPage.DISCLOSURE, vm.page.value)
        vm.consent(false); runCurrent()
        assertEquals(OnboardingPage.DONE, vm.page.value)
        assertFalse(settings.settings.first().readerDisclosureAccepted)
        assertFalse(reader.canRead(ReaderReadinessReducer.UBER))
        assertFalse(reader.canRead(ReaderReadinessReducer.UBER, inFlight))
        // The stored no, as the gate loads it at the next start, keeps it closed: the reader is off, with no outage.
        reader.disclosure(settings.settings.first().readerDisclosureAccepted)
        assertFalse(reader.canRead(ReaderReadinessReducer.UBER))
        assertEquals(ReaderPhase.OFF, reader.state.value.phase)
        // The way back: "Activar el semáforo" opens the recovery flow, which starts at the disclosure.
        val later = vm(); later.start(OnboardingEntry.RECOVERY); later.onResume(); runCurrent()
        assertEquals(OnboardingPage.DISCLOSURE, later.page.value)
        later.consent(true); runCurrent()
        reader.disclosure(settings.settings.first().readerDisclosureAccepted)
        assertTrue(reader.canRead(ReaderReadinessReducer.UBER))
    }
    /**
     * S1: "No acepto" closes the gate at the tap, before its answer is stored. When that save fails, the yes already
     * stored stays, so "Acepto" writes nothing new and the stored answer never changes: the gate must open anyway.
     */
    @Test fun `after a failed save of No acepto, Acepto opens the gate again`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        // ReaderReadinessMonitor's line: the stored answer feeds the gate.
        settings.settings.map { it.readerDisclosureAccepted }.distinctUntilChanged().onEach(reader::disclosure).launchIn(backgroundScope)
        grant(true)
        val vm = vm(); vm.start(OnboardingEntry.FIRST_RUN); vm.onResume(); runCurrent()
        vm.begin(); vm.consent(true); runCurrent()
        reader.supportedApps(setOf(ReaderReadinessReducer.UBER)); reader.bound()
        assertTrue(reader.canRead(ReaderReadinessReducer.UBER))
        vm.back(); runCurrent()
        prefs.fail = true; vm.consent(false); runCurrent()
        assertEquals(OnboardingPage.DISCLOSURE, vm.page.value); assertNotNull(vm.error.value)
        assertFalse(reader.canRead(ReaderReadinessReducer.UBER))
        prefs.fail = false; vm.consent(true); runCurrent()
        assertEquals(OnboardingPage.ACCESSIBILITY, vm.page.value)
        assertTrue(settings.settings.first().readerDisclosureAccepted)
        assertTrue(reader.canRead(ReaderReadinessReducer.UBER))
    }
    /**
     * A full phone fails the funnel's counts: the page change's own launch (go), the count after a saved "Acepto", and
     * the one after the 800 ms permission confirmation. None may crash or stop the first run (0.3.1 crashed at "Empezar").
     */
    @Test fun `funnel counts that cannot be saved never stop the first run`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val full = Memory().apply { fail = true }
        val vm = vm(funnel = DataStoreOnboardingFunnel(full)); vm.start(OnboardingEntry.FIRST_RUN); vm.onResume(); runCurrent()
        vm.begin(); runCurrent()
        assertEquals(OnboardingPage.DISCLOSURE, vm.page.value)
        vm.consent(true); runCurrent()
        assertEquals(OnboardingPage.ACCESSIBILITY, vm.page.value); assertNull(vm.error.value)
        assertTrue(settings.settings.first().readerDisclosureAccepted)
        support(AccessibilitySettings.candidates(context).last()); vm.openSettings(); vm.onPause()
        grant(true); vm.onResume(); runCurrent(); advanceTimeBy(800); runCurrent()
        assertEquals(OnboardingPage.DONE, vm.page.value)
        assertTrue(settings.isOnboardingCompleted())
    }
    /**
     * A stored answer whose reads fail while [unreadable] is set. Writes fail then too, as DataStore reads the file before
     * it writes; [writes] counts the writes that landed, the answer's and the funnel's counts alike.
     */
    private class Unreadable(accepted: Boolean) : DataStore<Preferences> {
        var unreadable = true
        var writes = 0
        val prefs = MutableStateFlow(preferencesOf(booleanPreferencesKey("reader_disclosure_v3") to accepted))
        val answer get() = prefs.value[booleanPreferencesKey("reader_disclosure_v3")]
        override val data = flow { if (unreadable) throw java.io.IOException("unreadable"); emitAll(prefs) }
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            if (unreadable) throw java.io.IOException("unreadable")
            return transform(prefs.value).also { prefs.value = it; writes++ }
        }
    }
    /** The recovery flow on [store], with production's funnel writing its counts to the same store. */
    private fun recovery(store: DataStore<Preferences>) =
        OnboardingViewModel(SettingsRepository(store), DataStoreOnboardingFunnel(store), reader, SavedStateHandle(), context).also { models += it }

    /**
     * TD-V4-110: a driver who had accepted, whose stored answer cannot be read when "Activar el semáforo" opens the
     * recovery flow, is asked the disclosure again: never skipped to Accessibility, and the unread answer is neither
     * given nor refused. The answer is not written and the reader's gate is untouched; the flow's only write, the
     * funnel's count for the disclosure page, needs the file too and is dropped, so nothing lands.
     */
    @Test fun `an answer that cannot be read is asked again, never skipped`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = Unreadable(accepted = true)
        val vm = recovery(store); vm.start(OnboardingEntry.RECOVERY); vm.onResume(); runCurrent()
        assertTrue(vm.loaded.value)
        assertEquals(OnboardingPage.DISCLOSURE, vm.page.value)
        assertNull(reader.state.value.disclosureAccepted)
        assertEquals(0, store.writes)
        assertEquals(true, store.answer)
    }
    /** ...and answering it then is a normal answer: "Acepto" saves and opens Accessibility, "No acepto" closes the reader. */
    @Test fun `the disclosure asked again after a failed read takes a normal answer`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val yes = Unreadable(accepted = true)
        val accepting = recovery(yes); accepting.start(OnboardingEntry.RECOVERY); accepting.onResume(); runCurrent()
        yes.unreadable = false
        accepting.consent(true); runCurrent()
        assertEquals(OnboardingPage.ACCESSIBILITY, accepting.page.value)
        assertEquals(true, reader.state.value.disclosureAccepted)
        assertEquals(true, yes.answer)
        val no = Unreadable(accepted = true)
        val refusing = recovery(no); refusing.start(OnboardingEntry.RECOVERY); refusing.onResume(); runCurrent()
        no.unreadable = false
        refusing.consent(false); runCurrent()
        assertEquals(OnboardingPage.DONE, refusing.page.value)
        assertEquals(false, reader.state.value.disclosureAccepted)
        assertEquals(false, no.answer)
    }
    /**
     * Passes before and after: with a file that reads, a stored yes opens on Accessibility and a stored no on the
     * disclosure. Only the funnel's page counts are written; the answers stay as stored.
     */
    @Test fun `with a readable answer the recovery flow opens as before`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val yes = Unreadable(accepted = true).apply { unreadable = false }
        val opened = recovery(yes); opened.start(OnboardingEntry.RECOVERY); opened.onResume(); runCurrent()
        assertEquals(OnboardingPage.ACCESSIBILITY, opened.page.value)
        val no = Unreadable(accepted = false).apply { unreadable = false }
        val asked = recovery(no); asked.start(OnboardingEntry.RECOVERY); asked.onResume(); runCurrent()
        assertEquals(OnboardingPage.DISCLOSURE, asked.page.value)
        assertEquals(true, yes.answer); assertEquals(false, no.answer)
    }
    /**
     * Codex: a refusal that could not be saved must not let a later recovery skip the disclosure on the old stored yes,
     * or the reader stays closed by the live refusal with no way back to the disclosure in this process. One reader.
     */
    @Test fun `a refusal that was not saved keeps a later recovery asking the disclosure`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = Unreadable(accepted = true)
        val first = recovery(store); first.start(OnboardingEntry.RECOVERY); first.onResume(); runCurrent()
        assertEquals(OnboardingPage.DISCLOSURE, first.page.value)
        first.consent(false); runCurrent()
        assertEquals("the live gate closes", false, reader.state.value.disclosureAccepted)
        assertNotNull("the save failed", first.error.value)
        first.back(); runCurrent()
        assertEquals(OnboardingPage.DONE, first.page.value)
        store.unreadable = false // space freed: the old yes is readable again
        val second = recovery(store); second.start(OnboardingEntry.RECOVERY); second.onResume(); runCurrent()
        assertEquals("not skipped on the old yes", OnboardingPage.DISCLOSURE, second.page.value)
        second.consent(true); runCurrent()
        assertEquals(OnboardingPage.ACCESSIBILITY, second.page.value)
        assertEquals("Acepto opens the reader", true, reader.state.value.disclosureAccepted)
        assertEquals(true, store.answer)
        val third = recovery(store); third.start(OnboardingEntry.RECOVERY); third.onResume(); runCurrent()
        assertEquals("with no live refusal a stored yes still skips it", OnboardingPage.ACCESSIBILITY, third.page.value)
    }
    @Test fun `disclosure persistence failure cannot open permission and is retryable`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val vm = vm(); vm.start(OnboardingEntry.RECOVERY); vm.onResume(); runCurrent()
        prefs.fail = true; vm.consent(true); runCurrent()
        assertEquals(OnboardingPage.DISCLOSURE, vm.page.value); assertNotNull(vm.error.value)
        prefs.fail = false; vm.consent(true); runCurrent()
        assertEquals(OnboardingPage.ACCESSIBILITY, vm.page.value)
    }
    @Test fun `measured silent failure needs capture consent and delayed projection start completes it`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        settings.setReaderDisclosureAccepted(true); grant(true); ScreenReaderState.setSilentLaneFailed(true)
        val vm = vm(); vm.start(OnboardingEntry.RECOVERY); vm.onResume(); runCurrent(); advanceTimeBy(800); runCurrent()
        assertEquals(OnboardingPage.CAPTURE, vm.page.value)
        vm.beforeCapture(); vm.onPause(); vm.onResume(); runCurrent()
        assertEquals(OnboardingPage.CAPTURE, vm.page.value); assertNotNull(vm.error.value)
        ScreenReaderState.setRunning(true); runCurrent(); assertEquals(OnboardingPage.DONE, vm.page.value)
        assertTrue(OnboardingViewModel.needsCaptureConsent(29, false, false, false))
        assertFalse(OnboardingViewModel.needsCaptureConsent(34, false, false, false)) // Not yet bound is not failure.
        assertFalse(OnboardingViewModel.needsCaptureConsent(34, true, true, false))
    }
    @Test fun `settings resolves service page or list and posts the matching long native toast`() {
        val candidates = AccessibilitySettings.candidates(context)
        support(candidates.last())
        assertTrue(AccessibilitySettings.open(context))
        assertEquals("Busca «Kompara» y activa el interruptor", ShadowToast.getTextOfLatestToast())
        support(candidates.first())
        assertTrue(AccessibilitySettings.open(context))
        assertEquals("Activa el interruptor", ShadowToast.getTextOfLatestToast())
        assertEquals(ReaderDeviceEnvironment.component(context).flattenToString(), candidates.first().getStringExtra(Intent.EXTRA_COMPONENT_NAME))
        assertEquals(android.widget.Toast.LENGTH_LONG, ShadowToast.getLatestToast().duration)
    }
    @Test fun `failed deep launch falls back and battery targets app restriction rather than Doze`() {
        AccessibilitySettings.candidates(context).forEach(::support)
        val launches = mutableListOf<String?>()
        val rejecting = object : ContextWrapper(context) {
            override fun startActivity(intent: Intent) {
                launches += intent.action
                if (intent.action == AccessibilitySettings.DETAILS_ACTION) throw ActivityNotFoundException()
            }
        }
        assertTrue(AccessibilitySettings.open(rejecting))
        assertEquals(listOf(AccessibilitySettings.DETAILS_ACTION, Settings.ACTION_ACCESSIBILITY_SETTINGS), launches)
        assertEquals("Busca «Kompara» y activa el interruptor", ShadowToast.getTextOfLatestToast())
        val battery = BatterySettings.candidates(context)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, battery.first().action)
        assertEquals("package:${context.packageName}", battery.first().data.toString())
        assertFalse(battery.any { it.action == Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS })
    }
    @Test fun `missing Settings handler remains retryable and never looks like a completed return`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        settings.setReaderDisclosureAccepted(true)
        val vm = vm(); vm.start(OnboardingEntry.RECOVERY); vm.onResume(); runCurrent()
        vm.openSettings(); vm.onResume(); runCurrent()
        assertNotNull(vm.error.value); assertEquals(OnboardingPage.ACCESSIBILITY, vm.page.value)
        assertFalse(vm.permissionReturn.value.ready)
        vm.finish(); runCurrent(); assertEquals(OnboardingPage.DONE, vm.page.value)
    }
}
