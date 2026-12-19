package mx.kompara.ui.screens

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import mx.kompara.ui.contract.v4.V4Contract
import mx.kompara.ui.contract.v4.V4Snapshot
import mx.kompara.ui.fixtures.GananciasFixture
import mx.kompara.ui.fixtures.GananciasFixtureHost
import mx.kompara.ui.stats.DayDetailUiState
import mx.kompara.ui.stats.GananciasStats
import mx.kompara.ui.theme.KomparaTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate

/** Ganancias (v4 L1–L8) in the real shell on the kit's fixture: its strings, its doors and its reviewed baselines. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GananciasScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val fixture get() = GananciasFixture(ApplicationProvider.getApplicationContext())

    @Test fun `L1 to L8 show the kit's strings and match their reviewed baselines with nothing clipped`() {
        var frame by mutableStateOf("L1")
        var dark by mutableStateOf(false)
        var font by mutableFloatStateOf(1f)
        var width by mutableIntStateOf(393)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, font)) {
                KomparaTheme(darkTheme = dark) {
                    Box(Modifier.width(width.dp).height(852.dp)) { key(frame) { GananciasFixtureHost(frame, Modifier.fillMaxSize()) } }
                }
            }
        }
        val frames = listOf("L1", "L2", "L3", "L4", "L5", "L6", "L7", "L8")
        val cases = frames.flatMap { listOf(Case(it, false, 1f, 393), Case(it, true, 1f, 393), Case(it, false, 1.3f, 393), Case(it, true, 2f, 320)) }
        for (case in cases) {
            compose.runOnIdle { frame = case.frame; dark = case.dark; font = case.font; width = case.width }
            compose.waitForIdle()
            V4Contract.assertFrame(compose, case.frame)
            val name = V4Snapshot.name("ganancias", case.frame, case.dark, case.width, case.font)
            V4Snapshot.assertNothingClipped(compose, name)
            V4Snapshot.assertMatchesBaseline(name, compose.runOnIdle { V4Snapshot.capture(compose.activity, case.width) })
        }
    }
    private data class Case(val frame: String, val dark: Boolean, val font: Float, val width: Int)

    /** TD-V4-36: the week screens tell their view model when they leave the screen and when they are back on it. */
    @Test fun `the week's screens report leaving the screen and coming back`() {
        val owner = object : androidx.lifecycle.LifecycleOwner {
            val registry = androidx.lifecycle.LifecycleRegistry.createUnsafe(this)
            override val lifecycle get() = registry
        }
        owner.registry.currentState = androidx.lifecycle.Lifecycle.State.RESUMED
        val calls = mutableListOf<String>()
        compose.setContent {
            CompositionLocalProvider(androidx.lifecycle.compose.LocalLifecycleOwner provides owner) {
                WeekChoiceReturns({ calls += "left" }, { calls += "back" })
            }
        }
        compose.runOnIdle { calls.clear(); owner.registry.currentState = androidx.lifecycle.Lifecycle.State.CREATED }
        compose.runOnIdle { owner.registry.currentState = androidx.lifecycle.Lifecycle.State.RESUMED }
        compose.runOnIdle { assertEquals(listOf("left", "back"), calls) }
    }

    /**
     * C-11: Semana's ordinary bars carry the comparison, so they are drawn at least 3:1 against the page (the divider
     * colour was 1.24:1 by day, 1.34:1 at night); a day still to come stays a hairline. An offer not taken stays dimmer
     * than a taken one but readable: its app and rate at least 4.5:1.
     */
    @Test fun `Semana's bars and the offers not taken are readable against the page`() {
        val f = fixture
        var dark by mutableStateOf(false)
        var period by mutableIntStateOf(1)
        compose.setContent { KomparaTheme(darkTheme = dark) {
            GananciasContent(f.ganancias("L1"), period, DayDetailUiState.Loaded(f.dayPresentation("L1")), f.weekState("L4"), GananciasActions())
        } }
        for (night in listOf(false, true)) {
            compose.runOnIdle { dark = night; period = 1 }
            compose.waitForIdle()
            val colors = if (night) mx.kompara.ui.theme.NightColors else mx.kompara.ui.theme.DayColors
            val bars = compose.onNodeWithTag("week-bars").fetchSemanticsNode().boundsInRoot
            val bitmap = compose.runOnIdle { V4Snapshot.capture(compose.activity, 393) }
            val columns = f.weekState("L4").week!!.bars
            columns.forEachIndexed { i, bar ->
                val x = (bars.left + (i + 0.5f) * bars.width / columns.size).toInt()
                val drawn = mx.kompara.ui.theme.Contrast.pixel(bitmap.getPixel(x, bars.bottom.toInt() - 1))
                val contrast = mx.kompara.ui.theme.Contrast.ratio(drawn, colors.paper)
                assertTrue("night=$night bar $i ${bar.value} contrast $contrast", bar.value == null || contrast >= 3.0)
            }
            compose.runOnIdle { period = 0 }
            compose.waitForIdle()
            // 12:25 DiDi, not taken: its app name and its rate.
            for (text in listOf("DiDi", "$6.39/km")) {
                val color = compose.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().first().let { node ->
                    mutableListOf<androidx.compose.ui.text.TextLayoutResult>().also { node.config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action?.invoke(it) }
                        .single().layoutInput.style.color
                }
                val contrast = mx.kompara.ui.theme.Contrast.ratio(color, colors.paper)
                assertTrue("night=$night $text contrast $contrast", contrast >= 4.5)
                assertNotEquals("night=$night $text stays dimmer than a taken offer", colors.ink, color)
            }
        }
    }

    /**
     * C-09: with the reader off, the recovery no longer hides the driver's money: "Ver mis ganancias" opens Hoy and Semana
     * without the permission, under the same status line, which then opens the Semáforo screen (the cause and its button).
     * A reader that was never on has nothing to look back on and offers nothing.
     */
    @Test fun `with the reader off the driver can still open Hoy and Semana`() {
        val f = fixture
        var state by mutableStateOf(f.ganancias("L3"))
        var earnings by mutableStateOf(false)
        val opened = mutableListOf<String>()
        compose.setContent { KomparaTheme { GananciasContent(state, 1, DayDetailUiState.Loaded(f.dayPresentation("L1")), f.weekState("L4"),
            GananciasActions(semaforo = { opened += "semaforo" }, earnings = { earnings = true }), earnings = earnings) } }
        compose.onNodeWithText("Falta el permiso de Accesibilidad").assertExists()
        compose.onNode(isSelectable() and hasText("Semana")).assertDoesNotExist()
        compose.onNodeWithText("Semáforo apagado", substring = true).performClick()
        assertTrue("the tab shows the cause, so the line opens nothing", opened.isEmpty())
        // The row sits with the buttons, outside the scrolling cause (C-09 follow-up): no scroll is needed to reach it.
        compose.onNodeWithText("Ver mis ganancias").assertIsDisplayed().performClick()
        compose.onNode(isSelectable() and hasText("Semana")).assertExists()
        compose.onNodeWithText("$6,480").assertExists()
        compose.onNodeWithText("Falta el permiso de Accesibilidad").assertDoesNotExist()
        compose.onNodeWithText("Semáforo apagado", substring = true).performClick()
        assertEquals(listOf("semaforo"), opened)
        compose.runOnIdle { earnings = false; state = GananciasStats.of(f.today("L2"), f.readiness("L3").copy(apps = f.readiness("L2").apps),
            mx.kompara.data.settings.Settings.DEFAULT) }
        compose.onNodeWithText("Activa el semáforo").assertExists()
        compose.onNodeWithText("Ver mis ganancias").assertDoesNotExist()
    }

    /**
     * C-09 follow-up: at 320 dp and 2× text the cause fills the scrolling part of L3, and "Ver mis ganancias" sat below it
     * with no hint. It now sits with the buttons, on screen without scrolling.
     */
    @Test fun `at 320 dp and twice the text the way to the earnings is on screen without scrolling`() {
        var frame by mutableStateOf("L3")
        compose.setContent { CompositionLocalProvider(LocalDensity provides Density(1f, 2f)) { KomparaTheme(darkTheme = true) {
            Box(Modifier.width(320.dp).height(852.dp)) { key(frame) { GananciasFixtureHost(frame, Modifier.fillMaxSize()) } }
        } } }
        for (id in listOf("L3", "stopped")) {
            compose.runOnIdle { frame = id }
            compose.waitForIdle()
            compose.onNodeWithText("Ver mis ganancias").assertIsDisplayed()
        }
    }

    /** C-07: the notices' permission is asked from a row that says what they are for; only its tap opens Android's dialog. */
    @Test fun `the notices are asked for from a row that says why`() {
        val f = fixture
        var asks = 0
        var due by mutableStateOf(true)
        compose.setContent { KomparaTheme { GananciasContent(f.ganancias("L2"), 0, DayDetailUiState.Loading(""), f.weekState("L5"),
            GananciasActions(), notifications = if (due) ({ asks++ }) else null) } }
        compose.onNodeWithText("Recibe un aviso si dejamos de leer tus ofertas y cuando tu semana esté lista.").assertIsDisplayed()
        compose.onNodeWithText("Activar avisos").assertIsDisplayed().performClick()
        assertEquals(1, asks)
        compose.runOnIdle { due = false }
        compose.onNodeWithText("Activar avisos").assertDoesNotExist()
        compose.onNodeWithText("Listo. Abre tu app de viajes.").assertExists()
    }

    /** The first day's example chip never covers its "Ejemplo" label; at 1.3× it used to hide the label's last letter. */
    @Test fun `the first day's example chip stays clear of its label at every text size`() {
        var font by mutableFloatStateOf(1f)
        compose.setContent { CompositionLocalProvider(LocalDensity provides Density(1f, font)) { KomparaTheme {
            Box(Modifier.width(393.dp).height(852.dp)) { GananciasFixtureHost("L2", Modifier.fillMaxSize()) }
        } } }
        for (scale in listOf(1f, 1.1f, 1.15f, 1.2f, 1.3f, 1.5f, 2f)) {
            compose.runOnIdle { font = scale }
            compose.waitForIdle()
            val label = compose.onNodeWithText("Ejemplo").fetchSemanticsNode().boundsInRoot
            val chip = compose.onAllNodes(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.Role,
                androidx.compose.ui.semantics.Role.Image)).fetchSemanticsNodes().single().boundsInRoot
            assertTrue("at ${scale}x the chip $chip covers the label $label", !chip.overlaps(label))
        }
    }

    /** TD-V4-17 follow-up: with the battery restricted before any read, the battery step sits under the main button, as on L3. */
    @Test fun `a restricted battery on the first day offers the battery step under the main button`() {
        val f = fixture
        var state by mutableStateOf(f.ganancias("L2"))
        var opened = 0
        compose.setContent { KomparaTheme { GananciasContent(state, 0, DayDetailUiState.Loading(""), f.weekState("L5"),
            GananciasActions(battery = { opened++ })) } }
        compose.onNodeWithText("Abrir Uber para probar").assertIsDisplayed()
        compose.onNodeWithText(GananciasStats.SECONDARY).assertDoesNotExist()
        compose.runOnIdle { state = GananciasStats.of(f.today("L2"), f.readiness("battery"), mx.kompara.data.settings.Settings.DEFAULT) }
        compose.onNodeWithText(GananciasStats.SECONDARY).assertIsDisplayed().performClick()
        assertEquals(1, opened)
    }

    /** C-07's row has no kit frame: "avisos" is L2 with the ask due, day at 393 dp and night at 320 dp / 2×. */
    @Test fun `the notices' row matches its reviewed baselines`() {
        var dark by mutableStateOf(false)
        var font by mutableFloatStateOf(1f)
        var width by mutableIntStateOf(393)
        compose.setContent { CompositionLocalProvider(LocalDensity provides Density(1f, font)) { KomparaTheme(darkTheme = dark) {
            Box(Modifier.width(width.dp).height(852.dp)) { GananciasFixtureHost("avisos", Modifier.fillMaxSize()) }
        } } }
        for (case in listOf(Case("avisos", false, 1f, 393), Case("avisos", true, 2f, 320))) {
            compose.runOnIdle { dark = case.dark; font = case.font; width = case.width }
            compose.waitForIdle()
            compose.onNodeWithText("Activar avisos").assertIsDisplayed()
            val name = V4Snapshot.name("ganancias", case.frame, case.dark, case.width, case.font)
            V4Snapshot.assertNothingClipped(compose, name)
            V4Snapshot.assertMatchesBaseline(name, compose.runOnIdle { V4Snapshot.capture(compose.activity, case.width) })
        }
    }

    @Test fun `Hoy and Semana open the Semáforo screen the offer sheet the calculation and the days`() {
        val f = fixture
        val day = f.dayPresentation("L1")
        var period by mutableIntStateOf(0)
        var week by mutableStateOf(f.weekState("L4"))
        val opened = mutableListOf<String>()
        compose.setContent { KomparaTheme { GananciasContent(f.ganancias("L1"), period, DayDetailUiState.Loaded(day), week, GananciasActions(
            period = { period = it }, semaforo = { opened += "semaforo" }, offer = { opened += "offer:$it" }, calculation = { opened += "calculation" },
            day = { opened += "day:$it" }, previousWeek = { opened += "previous" }, nextWeek = { opened += "next" }, weekCalculation = { opened += "week" })) } }
        compose.onNodeWithText("Semáforo funcionando").performClick()
        compose.onNodeWithTag("calculation").performClick()
        val live = day.rows.first { day.clock(it) == "14:32" }.offerId
        compose.onNodeWithTag("offer-$live").performClick()
        compose.onNodeWithTag("offer-${day.rows.last().offerId}").performScrollTo().assertIsDisplayed()
        assertEquals(listOf("semaforo", "calculation", "offer:$live"), opened)
        compose.onNode(isSelectable() and hasText("Semana")).performClick()
        assertEquals(1, period)
        compose.onNodeWithText("Ganaste").assertExists()
        compose.onNodeWithContentDescription("Viernes 16 oct: $1,380").performClick()
        compose.onNodeWithContentDescription("Semana anterior").performClick()
        compose.onNodeWithContentDescription("Semana siguiente").assertIsEnabled().performClick()
        compose.onNodeWithTag("calculation").performClick()
        assertEquals(listOf("day:2026-10-16", "previous", "next", "week"), opened.drop(3))
        compose.runOnIdle { week = f.weekState("L5"); opened.clear() }
        compose.onNodeWithText("19 – 25 oct · en curso").assertExists()
        compose.onNodeWithContentDescription("Semana siguiente").assertIsNotEnabled()
        // A day that has not come yet opens nothing.
        compose.onNodeWithContentDescription("Martes 20 oct").performClick()
        assertTrue(opened.isEmpty())
    }

    @Test fun `an empty Hoy offers yesterday and no offer list`() {
        val f = fixture
        var opened: LocalDate? = null
        compose.setContent { KomparaTheme { GananciasContent(f.ganancias("empty"), 0, DayDetailUiState.Loaded(f.dayPresentation("empty")),
            f.weekState("L5"), GananciasActions(day = { opened = it })) } }
        compose.onNodeWithText("$0").assertExists()
        compose.onNodeWithText("Aún no hay viajes hoy").assertExists()
        compose.onNodeWithText("Ofertas de hoy").assertDoesNotExist()
        compose.onNodeWithText("Semáforo preparado", substring = true).assertExists()
        compose.onNodeWithText("Ayer, lunes 19 oct, ganaste $1,240.").performClick()
        assertEquals(f.date, opened)
    }

    @Test fun `the first day opens the limits the costs and the driver's ride app`() {
        val f = fixture
        val opened = mutableListOf<String>()
        compose.setContent { KomparaTheme { GananciasContent(f.ganancias("L2"), 0, DayDetailUiState.Loading(""), f.weekState("L5"),
            GananciasActions(limits = { opened += "limits" }, costs = { opened += "costs" }, openRideApp = { opened += "ride:$it" })) } }
        compose.onNodeWithText("Hoy").assertDoesNotExist()
        compose.onNodeWithText("Tu meta $8.00 · tu mínimo $6.00").performClick()
        compose.onNodeWithText("Manejar te cuesta $2.84 por km").performClick()
        compose.onNodeWithText("Abrir Uber para probar").performClick()
        assertEquals(listOf("limits", "costs", "ride:UBER"), opened)
        compose.onNodeWithContentDescription("9.49 pesos por kilómetro, neto", substring = true).assertExists()
    }

    @Test fun `a DiDi-only first day opens DiDi and with no ride app there is no button`() {
        val f = fixture
        val opened = mutableListOf<RideApp>()
        var app by mutableStateOf<RideApp?>(RideApp.DIDI)
        compose.setContent { KomparaTheme { GananciasContent(f.ganancias("L2"), 0, DayDetailUiState.Loading(""), f.weekState("L5"),
            GananciasActions(openRideApp = { opened += it }), rideApp = app) } }
        compose.onNodeWithText("Abrir Uber para probar").assertDoesNotExist()
        compose.onNodeWithText("Abrir DiDi para probar").performClick()
        assertEquals(listOf(RideApp.DIDI), opened)
        compose.runOnIdle { app = null }
        compose.onNodeWithText("Listo. Abre tu app de viajes.").assertExists()
        compose.onAllNodesWithText("para probar", substring = true).assertCountEquals(0)
    }

    @Test fun `off the tab becomes the cause with the permission and battery buttons`() {
        val f = fixture
        val opened = mutableListOf<String>()
        compose.setContent { KomparaTheme { GananciasContent(f.ganancias("L3"), 0, DayDetailUiState.Loading(""), f.weekState("L5"),
            GananciasActions(semaforo = { opened += "semaforo" }, recovery = { opened += "recovery" }, battery = { opened += "battery" },
                day = { opened += "day:$it" })) } }
        compose.onNodeWithText("Semana").assertDoesNotExist()
        compose.onNodeWithText("Semáforo apagado", substring = true).assertHasNoClickAction()
        compose.onNodeWithText("Falta el permiso de Accesibilidad").assertExists()
        compose.onNodeWithText("Hoy no hemos leído ofertas.").assertExists()
        compose.onNodeWithText("Volver a dar el permiso").performClick()
        compose.onNodeWithText("Que no se vuelva a apagar").performClick()
        compose.onNodeWithText("Ayer, lunes 19 oct, ganaste $1,240.").performClick()
        assertEquals(listOf("recovery", "battery", "day:2026-10-19"), opened)
    }

    @Test fun `a stopped reader shows its cause and one button that turns it back on`() {
        val f = fixture
        val opened = mutableListOf<String>()
        compose.setContent { KomparaTheme { Box(Modifier.width(393.dp).height(852.dp)) {
            GananciasContent(f.ganancias("stopped"), 0, DayDetailUiState.Loading(""), f.weekState("L5"),
                GananciasActions(semaforo = { opened += "semaforo" }, recovery = { opened += "primary" }, battery = { opened += "battery" }))
        } } }
        compose.onNodeWithText("Semáforo apagado", substring = true).assertHasNoClickAction()
        compose.onNodeWithText("Detuviste el semáforo").assertExists()
        compose.onNodeWithText("Enciéndelo cuando quieras; mientras tanto no leemos tus ofertas.").assertExists()
        compose.onNodeWithText("Que no se vuelva a apagar").assertDoesNotExist()
        compose.onAllNodesWithText("mañana", substring = true).assertCountEquals(0)
        compose.onNodeWithText("Encender el semáforo").performClick()
        assertEquals(listOf("primary"), opened)
    }

    @Test fun `a stopped reader matches its reviewed baseline`() {
        compose.setContent { KomparaTheme { Box(Modifier.width(393.dp).height(852.dp)) { GananciasFixtureHost("stopped", Modifier.fillMaxSize()) } } }
        compose.waitForIdle()
        val name = V4Snapshot.name("ganancias", "stopped", false, 393, 1f)
        V4Snapshot.assertNothingClipped(compose, name)
        V4Snapshot.assertMatchesBaseline(name, compose.runOnIdle { V4Snapshot.capture(compose.activity, 393) })
    }

    /**
     * No kit frame: L3 after "No acepto" with Android's permission still granted (S1, "declined"), and the first day after
     * "Ahora no" on the screen-sharing step of a phone that reads only while sharing it (S7, "capture"). Day at 393 dp and
     * night at 320 dp / 2×.
     */
    @Test fun `a refused disclosure and a missing screen share say why and match their reviewed baselines`() {
        var frame by mutableStateOf("declined")
        var dark by mutableStateOf(false)
        var font by mutableFloatStateOf(1f)
        var width by mutableIntStateOf(393)
        compose.setContent { CompositionLocalProvider(LocalDensity provides Density(1f, font)) { KomparaTheme(darkTheme = dark) {
            Box(Modifier.width(width.dp).height(852.dp)) { key(frame) { GananciasFixtureHost(frame, Modifier.fillMaxSize()) } }
        } } }
        for (case in listOf(Case("declined", false, 1f, 393), Case("declined", true, 2f, 320), Case("capture", false, 1f, 393),
                Case("capture", true, 2f, 320))) {
            compose.runOnIdle { frame = case.frame; dark = case.dark; font = case.font; width = case.width }
            compose.waitForIdle()
            compose.onNodeWithText("Semáforo apagado", substring = true).assertHasNoClickAction()
            if (case.frame == "declined") {
                compose.onNodeWithText("Activa el semáforo").assertExists()
                compose.onNodeWithText("Para leer tus ofertas, acepta lo que hace Kompara.").assertExists()
                compose.onNodeWithText("Activar el semáforo").assertIsDisplayed()
                compose.onNodeWithText("Ver mis ganancias").assertIsDisplayed()
            } else {
                compose.onNodeWithText("falta otro permiso", substring = true).assertExists()
                compose.onNodeWithText("Este teléfono necesita otro permiso").assertExists()
                compose.onNodeWithText("Continuar").assertIsDisplayed()
                compose.onNodeWithText("Semáforo preparado", substring = true).assertDoesNotExist()
                compose.onNodeWithText("Listo. Abre tu app de viajes.").assertDoesNotExist()
                compose.onNodeWithText("En tu primera oferta verás el semáforo.").assertDoesNotExist()
            }
            compose.onNodeWithText(GananciasStats.SECONDARY).assertDoesNotExist()
            val name = V4Snapshot.name("ganancias", case.frame, case.dark, case.width, case.font)
            V4Snapshot.assertNothingClipped(compose, name)
            V4Snapshot.assertMatchesBaseline(name, compose.runOnIdle { V4Snapshot.capture(compose.activity, case.width) })
        }
    }

    /** S7: the live tab's "Continuar" asks Android to share the screen at once, as onboarding's does. */
    @Test fun `with screen sharing missing Continuar asks Android to share the screen`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val f = fixture
        val db = androidx.room.Room.inMemoryDatabaseBuilder(context, mx.kompara.data.db.KomparaDatabase::class.java).allowMainThreadQueries().build()
        val prefs = mx.kompara.data.settings.SettingsRepository(object : androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences> {
            override val data = kotlinx.coroutines.flow.MutableStateFlow(androidx.datastore.preferences.core.emptyPreferences())
            override suspend fun updateData(transform: suspend (androidx.datastore.preferences.core.Preferences) ->
                androidx.datastore.preferences.core.Preferences) = transform(data.value).also { data.value = it }
        })
        val running = mx.kompara.data.settings.CostProfileRepository(db.costProfileDao())
        kotlinx.coroutines.runBlocking { running.saveRunningCosts(f.fixture.schedule.running.single().inputs, 0, 0) }
        val repo = mx.kompara.metrics.PeriodMoneyRepository(db, running, mx.kompara.data.settings.CarCostRepository(db.carCostDao()))
        val clock = mx.kompara.ui.stats.AppClock { f.afternoon.toEpochMilli() }
        val snapshots = mx.kompara.ui.stats.TodaySnapshots(clock, repo, f.zone)
        val reader = mx.kompara.data.service.ReaderReadinessRepository(object : mx.kompara.data.service.ReaderMemoryStore {
            override fun load() = mx.kompara.data.service.ReaderMemory()
            override fun save(memory: mx.kompara.data.service.ReaderMemory) = Unit
        }, java.time.Clock.fixed(f.afternoon, f.zone)).apply { disclosure(true); observeEnvironment(true, false); bound() }
        val rollup = mx.kompara.metrics.rollup.RollupRecomputer(db, db.offerDao(), db.tripDao(), db.shiftDao(), db.aggregateDao(), running,
            java.time.Clock.fixed(f.afternoon, f.zone))
        val vm = mx.kompara.ui.stats.GananciasViewModel(androidx.lifecycle.SavedStateHandle(),
            snapshots, reader, prefs, repo, clock, f.zone)
        val day = mx.kompara.ui.stats.DayDetailViewModel(androidx.lifecycle.SavedStateHandle(), snapshots, repo, prefs,
            mx.kompara.metrics.OfferCorrections(db, rollup, f.zone), clock)
        val store = androidx.lifecycle.ViewModelStore().apply { put("ganancias", vm); put("day", day) }
        mx.kompara.data.service.ScreenReaderState.setRunning(false); mx.kompara.data.service.ScreenReaderState.setSilentLaneActive(false)
        mx.kompara.data.service.ScreenReaderState.setSilentLaneFailed(true)
        try {
            compose.setContent { KomparaTheme { GananciasScreen({}, {}, {}, {}, {}, {}, viewModel = vm, today = day) } }
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Continuar").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Continuar").performClick()
            val started = org.robolectric.Shadows.shadowOf(compose.activity).nextStartedActivity
            assertEquals(mx.kompara.data.service.ScreenReaderState.ACTION_START, started.action)
            assertEquals(compose.activity.packageName, started.`package`)
        } finally {
            mx.kompara.data.service.ScreenReaderState.setSilentLaneFailed(false)
            compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.DESTROYED); store.clear(); db.close()
        }
    }

    /** TD-V4-17: the first day after "Ahora no" on the battery step (no kit frame): the status line says the risk. */
    @Test fun `a restricted battery before any read matches its reviewed baselines`() {
        var dark by mutableStateOf(false)
        var font by mutableFloatStateOf(1f)
        var width by mutableIntStateOf(393)
        compose.setContent { CompositionLocalProvider(LocalDensity provides Density(1f, font)) { KomparaTheme(darkTheme = dark) {
            Box(Modifier.width(width.dp).height(852.dp)) { GananciasFixtureHost("battery", Modifier.fillMaxSize()) }
        } } }
        for (case in listOf(Case("battery", false, 1f, 393), Case("battery", true, 2f, 320))) {
            compose.runOnIdle { dark = case.dark; font = case.font; width = case.width }
            compose.waitForIdle()
            val name = V4Snapshot.name("ganancias", case.frame, case.dark, case.width, case.font)
            V4Snapshot.assertMatchesBaseline(name, compose.runOnIdle { V4Snapshot.capture(compose.activity, case.width) })
            compose.onNodeWithText("Batería con restricciones", substring = true).assertExists()
            compose.onNodeWithText("puede apagar el semáforo", substring = true).assertExists()
            compose.onNodeWithText("Abre tu app de viajes.").assertExists()
            compose.onNodeWithText(GananciasStats.SECONDARY).assertIsDisplayed()
            V4Snapshot.assertNothingClipped(compose, name)
            V4Snapshot.assertMatchesBaseline(name, compose.runOnIdle { V4Snapshot.capture(compose.activity, case.width) })
        }
    }

    @Test fun `a report shows its text before sharing and removing a trip asks first`() {
        val day = fixture.dayPresentation("L1")
        val model = day.offer(day.rows.first { day.clock(it) == "14:32" }.offerId)!!
        var cancellations = 0
        compose.setContent { KomparaTheme { OfferDetailSheet(model, day.date.toString(), {}, { cancellations++ }, reportAvailable = true) } }
        compose.onNodeWithText("Avisar que se leyó mal").performScrollTo().performClick()
        compose.onNodeWithText("Se compartirán la fecha", substring = true).assertExists()
        compose.onNodeWithText("Cancelar").performClick()
        assertNull(org.robolectric.Shadows.shadowOf(compose.activity).nextStartedActivity)
        compose.onNodeWithText("Quitar de mi día").performScrollTo().performClick()
        compose.onNodeWithText("¿Se canceló el viaje?").assertExists()
        assertEquals(0, cancellations)
        compose.onAllNodesWithText("Quitar de mi día").onLast().performClick()
        assertEquals(1, cancellations)
        compose.onNodeWithText("Avisar que se leyó mal").performScrollTo().performClick()
        compose.onNodeWithText("Compartir").performClick()
        val launched = org.robolectric.Shadows.shadowOf(compose.activity).nextStartedActivity
        val draft = if (launched.action == android.content.Intent.ACTION_CHOOSER)
            launched.getParcelableExtra(android.content.Intent.EXTRA_INTENT, android.content.Intent::class.java)!! else launched
        assertEquals(android.content.Intent.ACTION_SEND, draft.action)
        assertEquals(offerReadingReport(model, day.date.toString()), draft.getStringExtra(android.content.Intent.EXTRA_TEXT))
        assertFalse(draft.hasExtra(android.content.Intent.EXTRA_STREAM))
    }

    @Test fun `without configured support the sheet keeps only the local action`() {
        val day = fixture.dayPresentation("L1")
        compose.setContent { KomparaTheme { OfferDetailSheet(day.offer(day.rows.first { day.clock(it) == "14:32" }.offerId)!!, day.date.toString(), {}, {},
            reportAvailable = false) } }
        compose.onNodeWithText("Avisar que se leyó mal").assertDoesNotExist()
        compose.onNodeWithText("Quitar de mi día").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("$9.49 por km neto · arriba de tu meta de $8.00").assertExists()
    }

    /**
     * M2: Monday's only trip, a DiDi offer taken before its fare was read, is in no day's money. Semana's headings say
     * one trip and the missing fare; its bar must not tell TalkBack "$0", which is what a day without trips says.
     */
    @Test fun `a day whose only trip has no read fare is announced with its missing fare, not $0`() {
        val db = androidx.room.Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(),
            mx.kompara.data.db.KomparaDatabase::class.java).build()
        try {
            val monday = LocalDate.parse("2026-10-19")
            val zone = java.time.ZoneId.of("America/Mexico_City")
            fun at(h: Int) = monday.atTime(h, 0).atZone(zone).toInstant().toEpochMilli()
            val week = kotlinx.coroutines.runBlocking {
                val running = mx.kompara.data.settings.CostProfileRepository(db.costProfileDao())
                running.saveRunningCosts(mx.kompara.data.accounting.RunningCostInputs.TYPICAL, at(0), at(0))
                val offer = db.offerDao().insert(mx.kompara.data.db.entity.OfferEntity(seenAt = at(14), platform = "DIDI", fareMxn = null,
                    distanceKm = 3.3, durationMin = 22.0, pickupKm = 1.2, tripKm = 2.1, pickupMin = 8.0, tripMin = 14.0,
                    sessionId = "bid", paymentBasis = "UNCONFIRMED"))
                db.tripDao().accept(mx.kompara.data.db.entity.TripEntity(offerId = offer, startedAt = at(14) + 5_000, platform = "DIDI",
                    grossMxn = null, distanceKm = null, durationMin = null))
                val repo = mx.kompara.metrics.PeriodMoneyRepository(db, running, mx.kompara.data.settings.CarCostRepository(db.carCostDao()))
                mx.kompara.ui.stats.WeekPresentation(repo.weekSnapshot(mx.kompara.data.accounting.PeriodWindow(monday, monday.plusDays(6),
                    java.time.Instant.ofEpochMilli(at(15)), zone)))
            }
            assertEquals("1 viaje\nFalta la tarifa de 1 viaje", week.quietLine)
            val f = fixture
            compose.setContent { KomparaTheme {
                GananciasContent(f.ganancias("L1"), 1, DayDetailUiState.Loaded(f.dayPresentation("L1")),
                    mx.kompara.ui.stats.WeekUiState(monday, loading = false, week = week), GananciasActions())
            } }
            compose.onNodeWithContentDescription("Lunes 19 oct: Falta la tarifa de 1 viaje").assertExists()
            compose.onAllNodesWithContentDescription("Lunes 19 oct: $0").assertCountEquals(0)
        } finally { db.close() }
    }
}
