package mx.kompara.ui.screens

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import mx.kompara.testing.BaselineComparison
import mx.kompara.ui.components.*
import mx.kompara.ui.fixtures.*
import mx.kompara.ui.stats.*
import mx.kompara.ui.theme.KomparaTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CostsScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val fixture get() = CostsFixture(ApplicationProvider.getApplicationContext())
    private val settings get() = SettingsFixture(ApplicationProvider.getApplicationContext())
    @Test fun `efficiency renders without clipping at supported sizes`() {
        var frame by mutableStateOf("A5")
        var scale by mutableFloatStateOf(1f)
        var width by mutableIntStateOf(393)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, scale)) {
                KomparaTheme(darkTheme = width == 320) {
                    Box(Modifier.width(width.dp).height(852.dp)) { key(frame, scale, width) { CostsFixtureHost(frame) } }
                }
            }
        }
        val cases = listOf(Triple("A5", 1f, 393), Triple("A5", 1.3f, 393), Triple("A5", 2f, 320))
        for ((id, font, size) in cases) {
            compose.runOnIdle { frame = id; scale = font; width = size }; compose.waitForIdle()
            mx.kompara.ui.contract.FrameContract.assertFrame(compose, id)
            val name = "costs_${id}_${size}_$font"
            compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true).fetchSemanticsNodes().forEach { node ->
                val results = mutableListOf<TextLayoutResult>(); node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(results)
                results.forEach { r -> assertFalse("$name clipped ${r.layoutInput.text}", r.didOverflowHeight || (0 until r.lineCount).any { r.getLineRight(it) > r.size.width + 1f }) }
            }
            val bitmap = compose.runOnIdle {
                val view = compose.activity.findViewById<android.view.View>(android.R.id.content)
                Bitmap.createBitmap(size, view.height, Bitmap.Config.ARGB_8888).also { view.draw(android.graphics.Canvas(it)) }
            }
            val output = File("build/outputs/v3-screenshots/$name.png").apply { parentFile!!.mkdirs() }
            output.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            val baseline = File("src/test/snapshots/v3/$name.png")
            if (System.getProperty("v3.recordScreenshots") == "true") output.copyTo(baseline, overwrite = true)
            else { assertTrue("Missing $name", baseline.exists()); BaselineComparison.assertMatches(BitmapFactory.decodeFile(baseline.path), bitmap, output) }
        }
    }
    @Test fun `Ajustes has six doors each with its own action and the retired rows are gone`() {
        val clicks = mutableListOf<String>()
        compose.setContent { KomparaTheme { AjustesContent(state = settings.ajustes(), actions = AjustesActions(
            limits = { clicks += "limits" }, costs = { clicks += "costs" }, reader = { clicks += "reader" },
            account = { clicks += "account" }, data = { clicks += "data" }, help = { clicks += "help" })) } }
        listOf("Tu meta y tu mínimo", "Tus costos", "Semáforo", "Tu cuenta", "Tus datos", "Ayuda").forEach {
            compose.onNodeWithText(it).performScrollTo().performClick()
        }
        assertEquals(listOf("limits", "costs", "reader", "account", "data", "help"), clicks)
        for (gone in listOf("Lo del coche", "Avisos", "Invita y gana", "Tema", "Plan gratis")) compose.onNodeWithText(gone).assertDoesNotExist()
    }
    @Test fun `formula rows open their own edits and the car opens its sheet`() {
        var selected: CostField? = null; var car = 0; val bases = mutableListOf<mx.kompara.data.settings.RateBasis>()
        compose.setContent { KomparaTheme { CostProfileContent(settings.costs("J3"), {}, { selected = it }, openCar = { car++ }, choose = { bases += it }) } }
        compose.onNodeWithText("Guardar").assertDoesNotExist()
        for ((row, field) in listOf("Rendimiento" to CostField.EFFICIENCY, "Gasolina" to CostField.FUEL, "Desgaste" to CostField.WEAR,
            "Escribir mi costo por km" to CostField.DIRECT)) {
            compose.onNodeWithText(row).performScrollTo().performClick(); assertEquals(field, selected)
        }
        compose.onNodeWithText("Renta, crédito o seguro").performScrollTo().performClick(); assertEquals(1, car)
        compose.onNodeWithText("Bruto").performScrollTo().performClick()
        assertEquals(listOf(mx.kompara.data.settings.RateBasis.GROSS), bases)
    }
    /** S-026: three rows open their own sheets; the earlier row only for a driver who has something there. */
    @Test fun `fixed expense rows open their sheets and the earlier row shows only when there is one`() {
        val opened = mutableListOf<mx.kompara.data.accounting.ExpenseCategory>(); var car = 0
        var state by mutableStateOf(settings.costs("gastos"))
        compose.setContent { KomparaTheme { CostProfileContent(state, {}, {}, openCar = { car++ }, openExpense = { opened += it }) } }
        compose.onNodeWithText("Tus gastos fijos").performScrollTo().assertExists()
        compose.onNodeWithText("El coche").assertDoesNotExist()
        compose.onNodeWithText("$9,600 al año · Qualitas").performScrollTo().assertExists()
        compose.onNodeWithText("$299 al mes · Telcel").performScrollTo().assertExists()
        compose.onNodeWithText("En total: $1,754 a la semana").performScrollTo().assertExists()
        compose.onNodeWithText("Lo ves en tu semana. No cambia el semáforo.").performScrollTo().assertExists()
        for (row in listOf("Renta o crédito", "Seguro", "Celular")) compose.onNodeWithText(row).performScrollTo().performClick()
        assertEquals(mx.kompara.data.accounting.ExpenseCategory.entries, opened)
        compose.onNodeWithText("Renta, crédito o seguro").performScrollTo().performClick(); assertEquals(1, car)
        compose.runOnIdle { state = state.copy(showEarlier = false, weekly = null) }
        compose.onNodeWithText("Renta, crédito o seguro").assertDoesNotExist()
        compose.onNodeWithText("En total", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Lo ves en tu semana. No cambia el semáforo.").performScrollTo().assertExists()
    }
    @Test fun `an expense sheet takes an amount and a frequency, then the optional plan, and says the earlier amount still counts`() {
        var state by mutableStateOf(settings.expense("renta"))
        val calls = mutableListOf<String>()
        compose.setContent { KomparaTheme { SheetContent("Renta o crédito") { FixedExpenseContent(state, ExpenseActions(
            amount = { state = state.copy(amount = it) }, frequency = { state = state.copy(frequency = it) },
            plan = { state = state.copy(plan = it) }, save = { calls += "save" }, remove = { calls += "remove" })) } } }
        compose.onNodeWithText("Tu monto de Renta, crédito o seguro ($1,500 a la semana) sigue contando. " +
            "Si ya incluye este gasto, quítalo ahí para no contarlo dos veces.").assertExists()
        compose.onNodeWithText("Quitar").assertDoesNotExist() // nothing saved yet
        compose.onNodeWithContentDescription("Cuánto pagas").performTextInput("3000")
        compose.onNodeWithText("semana").performClick()
        assertEquals(mx.kompara.data.accounting.PaymentFrequency.WEEK, state.frequency)
        compose.onNode(hasText("semana") and isSelectable()).assertIsSelected()
        compose.onNodeWithText("Crédito").performScrollTo().performClick()
        assertEquals(mx.kompara.data.accounting.ExpensePlan.FINANCING, state.plan)
        compose.onNodeWithText("Lo ves en tu semana. No cambia el semáforo.").performScrollTo().assertExists()
        compose.onNodeWithText("Guardar").performScrollTo().performClick(); assertEquals(listOf("save"), calls)
        compose.runOnIdle { state = settings.expense("celular") }
        compose.onNodeWithText("sigue contando", substring = true).assertDoesNotExist() // the phone is not part of the earlier amount
        compose.onNodeWithText("Quitar").performScrollTo().performClick(); assertEquals(listOf("save", "remove"), calls)
    }
    /**
     * "Datos ilimitados" looks like the fuel sheet's on/off row and is a checkbox to TalkBack (Codex review): its check glyph
     * has no semantics, so the row itself says on or off. Checked, the GB field is cleared and hidden; saving, it is disabled.
     */
    @Test fun `unlimited data is a checkbox row that hides the GB field`() {
        var state by mutableStateOf(settings.expense("celular"))
        compose.setContent { KomparaTheme { SheetContent("Celular") { FixedExpenseContent(state, ExpenseActions(
            unlimited = { state = state.copy(unlimitedData = !state.unlimitedData, dataGb = "") })) } } }
        val row = hasText("Datos ilimitados") and isToggleable() and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox)
        compose.onNodeWithContentDescription("Datos, en GB").assert(hasText("5"))
        compose.onNode(row).performScrollTo().assertIsOff().assertIsEnabled().performClick()
        assertTrue(state.unlimitedData)
        compose.onNode(row).assertIsOn()
        compose.onNodeWithContentDescription("Datos, en GB").assertDoesNotExist()
        compose.onNode(row).performClick()
        assertFalse(state.unlimitedData)
        compose.onNode(row).assertIsOff()
        compose.onNodeWithContentDescription("Datos, en GB").assertExists()
        compose.runOnIdle { state = state.copy(saving = true) }
        compose.onNode(row).assertIsNotEnabled()
    }
    @Test fun `the applied switch says the converted limits under the choice`() {
        compose.setContent { KomparaTheme { CostProfileContent(settings.costs("J3").copy(basis = mx.kompara.data.settings.RateBasis.GROSS,
            basisResult = "Tu meta y tu mínimo pasan a $11.00 y $9.00."), {}, {}) } }
        compose.onNodeWithText("Tu meta y tu mínimo pasan a $11.00 y $9.00.").assertExists()
        compose.onNode(hasText("Bruto") and isSelectable()).assertIsSelected()
    }
    @Test fun `input sheets switch fuel retain values and accept direct numeric entry`() {
        var state by mutableStateOf(settings.costs("J3").copy(field = CostField.FUEL))
        var saves = 0
        compose.setContent { KomparaTheme { SheetContent("Combustible") { CostInputContent(state, { state = state.copy(draft = it) }, { saves++ }) } } }
        compose.onNodeWithText("Eléctrico").performClick()
        compose.onNodeWithContentDescription("kWh por 100 km").performTextInput("18")
        compose.onNodeWithContentDescription("Precio por kWh").performTextInput("3,50")
        compose.onNodeWithText("Gasolina").performClick()
        compose.onNodeWithContentDescription("km por litro").assert(hasText("12"))
        compose.onNodeWithText("Eléctrico").performClick()
        compose.onNodeWithContentDescription("kWh por 100 km").assert(hasText("18"))
        compose.onNodeWithTag("cost-save").performScrollTo().performClick(); assertEquals(1, saves)
        compose.runOnIdle { state = state.copy(field = CostField.DIRECT, draft = state.draft!!.copy(direct = true)) }
        compose.onNodeWithContentDescription("Costo por km").performTextInput("0")
        assertEquals(java.math.BigDecimal.ZERO, CostPreview.compute(state.draft!!)!!.perKm)
    }
    /**
     * TD-V4-82: Gasolina / Eléctrico are one choice, so TalkBack hears two radio buttons in a group, the chosen one selected.
     * The last state is synthetic: opening the fuel sheet clears a typed cost (`CostProfileViewModel.open`, F7), so a draft
     * with `direct` set only stands for the row's rule that a typed cost is neither fuel.
     */
    @Test fun `the fuel rows say which fuel is chosen, and a draft holding a typed cost selects neither`() {
        var state by mutableStateOf(settings.costs("J3").copy(field = CostField.FUEL))
        compose.setContent { KomparaTheme { SheetContent("Combustible") { CostInputContent(state, { state = state.copy(draft = it) }, {}) } } }
        fun row(label: String) = compose.onNode(hasText(label) and isSelectable() and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
        row("Gasolina").assertIsSelected(); row("Eléctrico").assertIsNotSelected()
        row("Eléctrico").performClick()
        assertTrue(state.draft!!.isEv)
        row("Eléctrico").assertIsSelected(); row("Gasolina").assertIsNotSelected()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.SelectableGroup)).assertExists()
        // A typed cost per km is neither fuel: both rows read not selected.
        compose.runOnIdle { state = state.copy(draft = state.draft!!.copy(direct = true)) }
        row("Gasolina").assertIsNotSelected(); row("Eléctrico").assertIsNotSelected()
    }
    @Test fun `efficiency steps update preview and large type keeps footer reachable`() {
        var state by mutableStateOf(fixture.editor("A5"))
        var saves = 0; var direct = 0
        compose.setContent { CompositionLocalProvider(LocalDensity provides Density(1f, 2f)) { KomparaTheme {
            Box(Modifier.width(320.dp).height(640.dp)) { EfficiencyContent(state, {}, { state = state.copy(draft = it) }, { saves++ }, { direct++ }) }
        } } }
        compose.onNodeWithText("Usar 12 km/L").assertIsDisplayed()
        compose.onNodeWithContentDescription("Subir rendimiento").performScrollTo().performClick()
        assertEquals("13", state.draft!!.rendimientoKmPerLitre)
        compose.onNodeWithText("Continuar").performClick(); assertEquals(1, saves)
        compose.onNodeWithText("Ya sé mi costo por km").performClick(); assertEquals(1, direct)
    }
    @Test fun `weekly grouping preserves every cursor boundary and decimal digit`() {
        val rendered = mx.kompara.ui.format.DecimalGrouping.filter(androidx.compose.ui.text.AnnotatedString("1500.25"))
        assertEquals("1,500.25", rendered.text.text)
        for (offset in 0..7) assertEquals(offset, rendered.offsetMapping.transformedToOriginal(rendered.offsetMapping.originalToTransformed(offset)))
    }

    @Test fun `car sheet is a weekly amount with no daily charge and stays editable`() {
        var state by mutableStateOf(fixture.fixture.schedule.car.single().let { CarCostState(open = true, amount = it.weeklyMxn!!.toPlainString(),
            from = it.effectiveFrom, today = fixture.fixture.date, canRemove = true) })
        var saves = 0; var removes = 0
        compose.setContent { KomparaTheme { SheetContent("El coche") { CarCostContent(state, { state = state.copy(amount = it) }, {}, { saves++ }, { removes++ }) } } }
        compose.onNodeWithText("Lo ves en tu semana. No cambia el semáforo.").assertExists()
        compose.onNodeWithText("Se resta", substring = true).assertDoesNotExist()
        compose.onNodeWithContentDescription("Cada semana").performTextReplacement("700")
        compose.onNodeWithText("Guardar").performScrollTo().performClick(); assertEquals(1, saves)
        compose.onNodeWithText("Quitar").performScrollTo().performClick(); assertEquals(1, removes)
    }
}
