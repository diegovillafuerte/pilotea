package mx.kompara.ui.fixtures

import android.content.Context
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.platform.LocalContext
import mx.kompara.data.accounting.*
import mx.kompara.data.model.City
import mx.kompara.data.service.*
import mx.kompara.data.settings.PlatformThreshold
import mx.kompara.data.settings.PreferredMetric
import mx.kompara.data.settings.RateBasis
import mx.kompara.ui.format.Formatters
import mx.kompara.ui.components.SheetContent
import mx.kompara.ui.onboarding.*
import mx.kompara.ui.screens.*
import mx.kompara.ui.service.statusGlyph
import mx.kompara.ui.stats.*
import mx.kompara.ui.theme.KomparaTheme
import org.json.JSONObject
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * J1–J7 and P1–P4 (WP-F) from the pinned v4 kit fixture (assets/v4/fixture.json), through the production
 * reducers. Debug only; never seeds production data.
 */
class SettingsFixture(context: Context) {
    val raw = JSONObject(context.assets.open("v4/fixture.json").bufferedReader().use { it.readText() })
    val zone: ZoneId = ZoneId.of("America/Mexico_City")
    val date: LocalDate = LocalDate.parse(raw.getString("today"))
    private fun JSONObject.decimal(key: String) = BigDecimal(get(key).toString())
    val inputs = raw.getJSONObject("costs").let {
        RunningCostInputs(RunningCostMode.GAS, it.decimal("wear_per_km"), it.decimal("fuel_price_per_l"), it.decimal("km_per_l"))
    }
    val cost: BigDecimal = requireNotNull(inputs.costPerKm)
    /** The kit driver's earlier weekly amount ($1,500 from 28 sep); [expenses] adds the S-026 entries for the "gastos" states. */
    val car = raw.getJSONObject("car_cost").let { CarCostVersion(1, LocalDate.parse(it.getString("from")), it.decimal("weekly"), 0) }
    val expenses = listOf(
        ExpenseVersion(1, ExpenseCategory.INSURANCE, date.minusDays(10), BigDecimal(9600), PaymentFrequency.YEAR, 0, "Qualitas",
            ExpensePlan.COMPREHENSIVE, AppCoverage.YES),
        ExpenseVersion(2, ExpenseCategory.PHONE, date.minusDays(10), BigDecimal("299"), PaymentFrequency.MONTH, 0, "Telcel",
            ExpensePlan.MONTHLY, dataGb = BigDecimal(5)))
    fun schedule(withExpenses: Boolean = false) = CostSchedule(emptyList(), listOf(car), if (withExpenses) expenses else emptyList())
    /** The 19 Oct driver's limits: by km from `floors`, by hour from the kit's per-hour example. */
    val threshold = PlatformThreshold(raw.getJSONObject("floors").getDouble("verde_min_per_km"),
        raw.getJSONObject("floors_per_hour_example").getDouble("verde_min_per_hour"),
        raw.getJSONObject("floors").getDouble("rojo_below_per_km"), raw.getJSONObject("floors_per_hour_example").getDouble("rojo_below_per_hour"))
    val bruto: JSONObject = raw.getJSONObject("v4").getJSONObject("chip_basis").getJSONObject("bruto_limits_per_km")
    fun at(day: LocalDate, time: String) = day.atTime(LocalTime.parse(time)).atZone(zone).toInstant().toEpochMilli()

    /**
     * J4: Uber read the 14:32 offer, DiDi the 12:25 one (the kit's second-app offer); inDrive is not read. "stopped" is a
     * stored pause, the screen-capture fallback's own stop (below Android 11). "attention" is J4 on a phone that can pause
     * the reader (battery restricted, or a Samsung without the battery exemption).
     */
    fun readiness(state: String = "working"): ReaderReadiness {
        val didi = raw.getJSONObject("v4").getJSONObject("today_second_app_offers").keys().asSequence().first { !it.startsWith("_") }
        val phase = when (state) { "off" -> ReaderPhase.OFF; "prepared" -> ReaderPhase.PREPARED; "stopped" -> ReaderPhase.PAUSED
            "attention" -> ReaderPhase.ATTENTION; else -> ReaderPhase.WORKING }
        val read = phase == ReaderPhase.WORKING || phase == ReaderPhase.ATTENTION
        return ReaderReadiness(phase, phase != ReaderPhase.OFF, phase != ReaderPhase.OFF, phase != ReaderPhase.OFF, phase == ReaderPhase.ATTENTION,
            linkedMapOf(ReaderReadinessReducer.UBER to AppReadiness(true, if (read) at(date, "14:32") else null, read),
                ReaderReadinessReducer.DIDI to AppReadiness(true, if (read) at(date, didi) else null, read),
                ReaderReadinessReducer.INDRIVE to AppReadiness(false, null, false)),
            if (phase == ReaderPhase.OFF) ReaderIncident(ReaderIncidentCause.PERMISSION_LOST, at(date.minusDays(1), "20:31")) else null,
            date, 0, disclosureAccepted = true)
    }

    fun ajustes(): AjustesState = readiness().let { reader ->
        AjustesState(ThresholdEditor.summary(LimitDraft.from(threshold, PreferredMetric.IPK)), costsSummary(cost, schedule().billAt(date)),
            settingsReaderText(reader), reader.statusGlyph(), accountSummary(null, City.entries.single { it.key == raw.getString("city").lowercase() }))
    }

    /** J2 is drawn after raising the mínimo to $6.50; J7 is the staged switch to bruto. */
    fun limits(frame: String): ThresholdsUiState {
        val saved = LimitDraft.from(threshold, PreferredMetric.IPK)
        val initial = LimitDraft.from(PlatformThreshold.DEFAULT, PreferredMetric.IPK)
        val draft = when (frame) {
            "J2" -> saved.edit(LimitField.MINIMUM, "6.50")
            "J7" -> ThresholdEditor.convert(saved, RateBasis.GROSS, cost)
            "hour" -> saved.copy(metric = PreferredMetric.IPH)
            else -> saved
        }
        return ThresholdsUiState(draft, saved, initial, ThresholdEditor.preview(draft, cost), draft.pair, cost = cost,
            switchedFrom = saved.takeIf { frame == "J7" })
    }

    fun costs(frame: String): CostEditorState {
        var editor = CostProfileInputs.from(inputs)
        if (frame == "electric") editor = editor.copy(isEv = true, kwhPer100Km = "18", costPerKwhMxn = "3.50")
        if (frame == "direct") editor = editor.copy(direct = true, directPerKm = Formatters.formatMxn(cost).removePrefix("$"))
        val fixed = fixedCostRows(schedule(withExpenses = frame == "gastos"), date, earlierPresent = true)
        return CostEditorState(editor, editor, typical = false, car = fixed.earlier, expenses = fixed.expenses,
            showEarlier = fixed.showEarlier, weekly = fixed.total)
    }

    /**
     * S-026 sheets: "seguro" over the earlier amount (its notice), "celular" with a plan and 5 GB, "celular-ilimitados" the
     * same plan with unlimited data, "renta" empty.
     */
    fun expense(frame: String): ExpenseSheetState {
        val category = when (frame) { "seguro" -> ExpenseCategory.INSURANCE; "celular", "celular-ilimitados" -> ExpenseCategory.PHONE
            else -> ExpenseCategory.RENT }
        val entry = schedule(withExpenses = true).expenseAt(category, date)
            ?.let { if (frame == "celular-ilimitados") it.copy(dataGb = null, unlimitedData = true) else it }
        return ExpenseSheetState(category, entry?.amount?.toPlainString().orEmpty(), entry?.frequency, entry?.provider.orEmpty(),
            entry?.plan, entry?.coversApps, entry?.dataGb?.toPlainString().orEmpty(), entry?.unlimitedData ?: false,
            earlier = car.weeklyMxn.takeIf { category.car }, today = date, canRemove = entry != null)
    }
}

@Composable
fun SettingsFixtureHost(frame: String) {
    val context = LocalContext.current
    val f = remember(context) { SettingsFixture(context) }
    Surface(Modifier.fillMaxSize(), color = KomparaTheme.colors.paper, contentColor = KomparaTheme.colors.ink) {
        when (frame) {
            // The shell draws Ajustes' header; the fixture draws the same one so the frame reads as the kit's.
            "J1" -> androidx.compose.foundation.layout.Column {
                mx.kompara.ui.nav.NavigationHeader("Ajustes", onBack = {}, onSettings = null)
                AjustesContent(state = f.ajustes())
            }
            "J2", "J7", "hour" -> ThresholdsContent(f.limits(frame), { _, _ -> }, { _, _ -> }, {}, {}, {}, {}, {})
            "J3", "electric", "direct", "gastos" -> CostProfileContent(f.costs(frame), {}, {})
            "renta", "seguro", "celular", "celular-ilimitados" -> SheetContent(expenseTitle(f.expense(frame).category!!)) { FixedExpenseContent(f.expense(frame)) }
            "J4", "off", "prepared", "stopped", "attention" -> SemaforoContent(semaforoState(f.readiness(if (frame == "J4") "working" else frame), f.zone), {}, {}, {})
            // S1: after "No acepto", Android's permission still granted.
            "declined" -> SemaforoContent(semaforoState(f.readiness("off").copy(permission = true, bound = true, incident = null,
                disclosureAccepted = false), f.zone), {}, {}, {})
            // C-07: J4 with the notices blocked.
            "avisos" -> SemaforoContent(semaforoState(f.readiness("working"), f.zone), {}, {}, {}, notifications = {})
            "J5", "signed-out" -> TusDatosContent(TusDatosState(loaded = true, signedIn = frame == "J5"), externalDeletion = "https://kompara.mx/borrar")
            "erased" -> TusDatosContent(TusDatosState(loaded = true, signedIn = true, result = "Datos del teléfono borrados"))
            "J6" -> HelpContent(supportAvailable = true)
            // C-12: the colours answer open, with the counter-offer tray's line.
            "colores" -> HelpContent(initialAnswer = "colores", supportAvailable = true)
            "P1" -> PitchScreen({}, autoplay = false)
            "P2" -> DisclosureScreen({}, {})
            "P3", "missing", "granted" -> AccessibilityGrantScreen(PermissionReturnState(ready = frame == "granted", missing = frame == "missing"), {}, {})
            "P4", "battery-first" -> OemSurvivalScreen(true, {}, {}, recovered = frame == "P4")
        }
    }
}
