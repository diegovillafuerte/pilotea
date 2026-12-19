package mx.kompara.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import mx.kompara.data.accounting.*
import mx.kompara.ui.components.*
import mx.kompara.ui.format.Formatters
import mx.kompara.ui.stats.*
import mx.kompara.ui.theme.KomparaTheme
import mx.kompara.ui.theme.KomparaType

/** What a fixed-expense sheet can do; no-ops by default, for fixtures. */
data class ExpenseActions(
    val amount: (String) -> Unit = {}, val frequency: (PaymentFrequency) -> Unit = {}, val provider: (String) -> Unit = {},
    val plan: (ExpensePlan) -> Unit = {}, val coversApps: (AppCoverage) -> Unit = {}, val dataGb: (String) -> Unit = {},
    val unlimited: () -> Unit = {}, val save: () -> Unit = {}, val remove: () -> Unit = {}, val retry: () -> Unit = {},
)

@Composable
fun FixedExpenseSheet(state: ExpenseSheetState, actions: ExpenseActions, dismiss: () -> Unit, confirmRemove: (Boolean) -> Unit, remove: () -> Unit) {
    val category = state.category ?: return
    SheetScaffold(expenseTitle(category), dismiss) { FixedExpenseContent(state, actions.copy(remove = { confirmRemove(true) })) }
    if (state.confirmRemove) AlertDialog(onDismissRequest = { confirmRemove(false) },
        title = { Text(when (category) { ExpenseCategory.RENT -> "¿Quitar la renta o el crédito?"
            ExpenseCategory.INSURANCE -> "¿Quitar el seguro?"; ExpenseCategory.PHONE -> "¿Quitar el celular?" }, style = KomparaType.title) },
        text = { Text("Deja de aparecer en tu semana desde hoy, ${costDate(state.today)}. Lo anterior se conserva.", style = KomparaType.body) },
        confirmButton = { TextButton(remove, enabled = !state.saving) { Text("Quitar", color = KomparaTheme.colors.ink) } },
        dismissButton = { TextButton({ confirmRemove(false) }) { Text("Volver", color = KomparaTheme.colors.ink) } })
}

/**
 * S-026: the amount and how often it is paid, then what is optional (who is paid and the plan). Takes effect today; no
 * date to pick. Like the car sheet, it says the bill is seen in the week and never changes the semáforo.
 */
@Composable
fun FixedExpenseContent(state: ExpenseSheetState, actions: ExpenseActions = ExpenseActions()) {
    val category = state.category ?: return
    val c = KomparaTheme.colors
    state.earlier?.let {
        Text("Tu monto de Renta, crédito o seguro (${Formatters.formatMxnWhole(it)} a la semana) sigue contando. " +
            "Si ya incluye este gasto, quítalo ahí para no contarlo dos veces.", Modifier.padding(bottom = 12.dp), style = KomparaType.small)
    }
    CostNumberField("Cuánto pagas", state.amount, actions.amount, prefix = "$", grouped = true)
    ChoiceWords("Cada", listOf("semana", "quincena", "mes", "año"), state.frequency?.ordinal, enabled = !state.saving) {
        actions.frequency(PaymentFrequency.entries[it])
    }
    Text("Opcional", Modifier.padding(top = 20.dp, bottom = 8.dp), style = KomparaType.small, color = c.inkSecondary)
    ExpenseTextField(when (category) { ExpenseCategory.RENT -> "A quién le pagas"; ExpenseCategory.INSURANCE -> "Aseguradora"
        ExpenseCategory.PHONE -> "Compañía" }, state.provider, actions.provider)
    val plans = ExpensePlan.entries.filter { it.category == category }
    ChoiceWords(if (category == ExpenseCategory.INSURANCE) "Cobertura" else "Tipo", plans.map(::planWords),
        plans.indexOf(state.plan).takeIf { it >= 0 }, enabled = !state.saving) { actions.plan(plans[it]) }
    if (category == ExpenseCategory.INSURANCE) ChoiceWords("¿Cubre viajes por app?", listOf("Sí", "No", "No sé"),
        state.coversApps?.ordinal, enabled = !state.saving) { actions.coversApps(AppCoverage.entries[it]) }
    if (category == ExpenseCategory.PHONE) {
        Spacer(Modifier.height(8.dp))
        if (!state.unlimitedData) CostNumberField("Datos, en GB", state.dataGb, actions.dataGb)
        // The fuel sheet's on/off row (Gasolina / Eléctrico), and a checkbox to TalkBack: checked when unlimited, which clears
        // and hides the GB field.
        SettingsValueRow("Datos ilimitados", glyph = if (state.unlimitedData) StatusGlyph.DONE else null, onClick = actions.unlimited,
            checked = state.unlimitedData, enabled = !state.saving)
    }
    Spacer(Modifier.height(16.dp))
    // The bill is drawn on the week; no figure subtracts it and no verdict uses it (v4 plan 4.1, 4.5).
    Text("Lo ves en tu semana. No cambia el semáforo.", style = KomparaType.small, color = c.inkSecondary)
    state.error?.let { InkNotice(it); if (it.contains("cargar")) TextButton(actions.retry) { Text("Reintentar", color = c.ink) } }
    Spacer(Modifier.height(16.dp))
    PrimaryButton(if (state.saving) "Guardando…" else "Guardar", actions.save, enabled = !state.saving)
    if (state.canRemove) TextButton(actions.remove, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = !state.saving) {
        Text("Quitar", style = KomparaType.bodyStrong, color = c.inkSecondary)
    }
}

private fun planWords(plan: ExpensePlan): String = when (plan) {
    ExpensePlan.RENTAL -> "Renta"; ExpensePlan.FINANCING -> "Crédito"
    ExpensePlan.COMPREHENSIVE -> "Amplia"; ExpensePlan.LIMITED -> "Limitada"; ExpensePlan.LIABILITY -> "Responsabilidad civil"
    ExpensePlan.PREPAID -> "Prepago"; ExpensePlan.MONTHLY -> "Plan mensual"
}

/**
 * The kit's `.seg` words (as [SettingsChoice]), each its own item of a flowing row so they wrap at 2× text on a
 * 360 dp phone instead of running off it. The label sits above them.
 */
@Composable
private fun ChoiceWords(label: String, options: List<String>, selected: Int?, enabled: Boolean, onSelect: (Int) -> Unit) {
    val c = KomparaTheme.colors
    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Text(label, style = KomparaType.body, color = c.inkSecondary)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            options.forEachIndexed { i, option ->
                val chosen = i == selected
                Column(Modifier.width(IntrinsicSize.Max).heightIn(min = 48.dp)
                    .selectable(chosen, enabled = enabled, role = Role.RadioButton, onClick = { onSelect(i) }),
                    verticalArrangement = Arrangement.Center) {
                    Spacer(Modifier.height(8.dp))
                    Box {
                        Text(option, Modifier.alpha(0f).clearAndSetSemantics {}, style = KomparaType.bodyStrong)
                        Text(option, style = if (chosen) KomparaType.bodyStrong else KomparaType.body,
                            color = if (!enabled) c.inkTertiary else if (chosen) c.ink else c.inkSecondary)
                    }
                    Spacer(Modifier.height(6.dp))
                    Box(Modifier.fillMaxWidth().height(2.dp).background(if (chosen) c.activeNavigation else c.paper))
                }
            }
        }
    }
}

/** [CostNumberField]'s filled look for a short name; it grows with the font scale instead of clipping. */
@Composable
private fun ExpenseTextField(label: String, value: String, change: (String) -> Unit) {
    val c = KomparaTheme.colors
    Column(Modifier.fillMaxWidth().background(c.paperSecondary, RoundedCornerShape(8.dp))
        .heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 5.dp)) {
        Text(label, style = KomparaType.small, color = c.inkSecondary)
        BasicTextField(value, change, Modifier.fillMaxWidth().heightIn(min = 32.dp).semantics { contentDescription = label },
            textStyle = KomparaType.title.copy(color = c.ink), singleLine = true, cursorBrush = SolidColor(c.brand),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, keyboardType = KeyboardType.Text))
    }
}
