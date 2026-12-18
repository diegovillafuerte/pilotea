package mx.kompara.ui.stats

import mx.kompara.data.accounting.CostConfirmation
import mx.kompara.data.service.ReaderPhase
import mx.kompara.data.service.ReaderReadiness
import mx.kompara.data.settings.PreferredMetric
import mx.kompara.data.settings.Settings
import mx.kompara.metrics.NetProfitEngine
import mx.kompara.metrics.TodayMoneySnapshot
import mx.kompara.metrics.TripOffer
import mx.kompara.metrics.VerdictLevel
import mx.kompara.metrics.rate
import mx.kompara.ui.components.*
import mx.kompara.ui.format.Formatters
import mx.kompara.ui.service.captureMissing
import mx.kompara.ui.service.statusLabel
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate

/** Hoy's body: the day (L1), the first day (L2), or the semáforo off (L3). */
enum class HoyMode { LOADING, ERROR, OFF, FIRST_DAY, DAY }

/** The one status line at the top of the tab; it opens the Semáforo screen unless the tab already shows the cause. */
data class GananciasStatus(val title: String, val detail: String?, val glyph: StatusGlyph, val opens: Boolean)

/**
 * What L3's primary button does: open the permission flow, open the Semáforo screen, turn a stopped reader back on, or
 * ask Android to share the screen (S7).
 */
enum class OffAction { RECOVERY, SEMAFORO, RESUME, CAPTURE }

/**
 * L3: the cause and its primary button. A reader the driver stopped has no secondary (Android did not
 * turn it off), and neither has one that was never on.
 */
data class ReaderOff(val headline: String, val body: String, val primary: String, val action: OffAction,
    val secondary: Boolean = action != OffAction.RESUME)

/** "Ayer, lunes 19 oct, ganaste $1,240." — a dated line that opens that day; [amount] is drawn strong. */
data class DayLine(val prefix: String, val amount: String, val suffix: String, val day: LocalDate) {
    val text get() = prefix + amount + suffix
}

/** L2: its headline and line, the two defaults, one tap from being changed, and the example chip. */
/** [battery]: the battery is restricted before any read; the battery step sits under the main button, as on L3. */
data class FirstDay(val limits: String, val limitsDetail: String, val cost: String?, val costDetail: String?, val example: ReglaModel,
    val headline: String = "Listo. Abre tu app de viajes.", val line: String = "En tu primera oferta verás el semáforo.",
    val battery: Boolean = false)

data class GananciasUiState(
    val mode: HoyMode = HoyMode.LOADING,
    val status: GananciasStatus? = null,
    val off: ReaderOff? = null,
    /** Yesterday's line when it had trips: under an empty Hoy and under the cause in L3. */
    val yesterday: DayLine? = null,
    /** L3's line about today. */
    val today: DayLine? = null,
    val todayUnread: Boolean = false,
    val firstDay: FirstDay? = null,
    /** C-09: L3 offers "Ver mis ganancias": the driver has trips or reads to look back on. */
    val earnings: Boolean = false,
)

/** Projection only: the reader's state, the shared day snapshot and the settings (plan 4.5). */
object GananciasStats {
    const val SECONDARY = "Que no se vuelva a apagar"

    /**
     * [needsCaptureConsent]: this phone reads only while it shares the screen (onboarding's condition), and it does not.
     */
    fun of(snapshot: TodayMoneySnapshot, reader: ReaderReadiness, settings: Settings, needsCaptureConsent: Boolean = false,
        sdk: Int = android.os.Build.VERSION.SDK_INT): GananciasUiState {
        if (reader.permission == null) return GananciasUiState()
        val money = snapshot.today.money
        val date = money.window.start
        val zone = money.window.zone
        val hasHistory = snapshot.hasHistory || reader.apps.values.any { it.lastReadAt != null }
        // S7: "Ahora no" on the screen-sharing step leaves nothing to read with; the semáforo is off, not prepared.
        val capture = reader.captureMissing(needsCaptureConsent)
        val status = if (capture && reader.phase != ReaderPhase.OFF) {
            GananciasStatus("Semáforo apagado", "falta otro permiso", StatusGlyph.OFF, opens = false)
        } else when (reader.phase) {
            // F8: after "No acepto" what is missing is the driver's yes to Kompara, whatever Android's permission says.
            ReaderPhase.OFF -> GananciasStatus("Semáforo apagado", reader.incident?.let { Formatters.formatSince(it.firstSeenAt, date, zone) }
                ?: DISCLOSURE_MISSING.takeIf { reader.disclosureAccepted == false }
                ?: "falta el permiso".takeIf { reader.permission == false }, StatusGlyph.OFF, opens = false)
            ReaderPhase.WORKING -> GananciasStatus("Semáforo funcionando", null, StatusGlyph.HEALTHY, true)
            ReaderPhase.ATTENTION -> GananciasStatus(reader.statusLabel(), null, StatusGlyph.ATTENTION, true)
            // TD-V4-17: before a read can raise ATTENTION, a restricted battery is said here too; the Semáforo screen lifts it.
            ReaderPhase.PREPARED -> if (reader.batteryRestricted) GananciasStatus("Batería con restricciones", "puede apagar el semáforo", StatusGlyph.ATTENTION, true)
                else GananciasStatus("Semáforo preparado", "permiso listo", StatusGlyph.WAITING, true)
            // A 0.2.x pause is cleared at startup; the screen-capture fallback's own stop can still store one (below Android 11).
            ReaderPhase.PAUSED -> GananciasStatus("Semáforo apagado", null, StatusGlyph.OFF, opens = false)
        }
        val yesterday = snapshot.yesterday.money.takeIf { it.trips > 0 }?.tripContribution?.let { value ->
            DayLine("${Formatters.formatDatedRelativeLabel(date.minusDays(1), date)}, ganaste ", Formatters.formatMxnWhole(value),
                "." + missingFaresSuffix(snapshot.yesterday.unreadFares), date.minusDays(1))
        }
        if (reader.phase == ReaderPhase.OFF || reader.paused || capture) {
            val off = when {
                reader.paused -> ReaderOff(STOPPED_TITLE, STOPPED_LINE, "Encender el semáforo", OffAction.RESUME)
                // S1: after "No acepto" nothing is read; the way back is the disclosure itself.
                reader.disclosureAccepted == false -> ReaderOff("Activa el semáforo",
                    "Para leer tus ofertas, acepta lo que hace Kompara.", "Activar el semáforo", OffAction.RECOVERY, secondary = false)
                reader.permission == false && !hasHistory -> ReaderOff("Activa el semáforo",
                    "Sin el permiso de Accesibilidad, Kompara no ve tus ofertas.", "Activar el semáforo", OffAction.RECOVERY, secondary = false)
                reader.permission == false -> ReaderOff("Falta el permiso de Accesibilidad",
                    "Android a veces lo apaga, por ejemplo al ahorrar batería. Sin él, Kompara no ve tus ofertas.", "Volver a dar el permiso", OffAction.RECOVERY)
                // Onboarding's screen-sharing page, plus F4's line where Android offers the choice (one app shared cannot show
                // the other ride app); its button asks Android at once.
                capture -> ReaderOff("Este teléfono necesita otro permiso", "Android te pedirá compartir la pantalla para leer tus ofertas. " +
                    "${captureWholeScreen(sdk)}Kompara toma tarifa, distancia y tiempo; no guarda imágenes ni toca botones.", "Continuar",
                    OffAction.CAPTURE, secondary = false)
                else -> ReaderOff("Dejamos de leer tus ofertas",
                    "Revisa el estado del semáforo para volver a leer tus ofertas.", "Revisar el semáforo", OffAction.SEMAFORO)
            }
            val unread = snapshot.today.offers.isEmpty()
            return GananciasUiState(HoyMode.OFF, status, off, yesterday,
                money.tripContribution?.takeUnless { unread || money.trips == 0 && snapshot.today.unreadFares > 0 }
                    ?.let { DayLine("Hoy llevas ", Formatters.formatMxnWhole(it), "." + missingFaresSuffix(snapshot.today.unreadFares), date) }, unread,
                earnings = hasHistory)
        }
        if (!hasHistory) return GananciasUiState(HoyMode.FIRST_DAY, status, yesterday = yesterday, firstDay = firstDay(snapshot, settings)
            .let { if (reader.batteryRestricted) it.copy(headline = "Abre tu app de viajes.", battery = true) else it }
            // C-08: a card the reader showed "Sin lectura" on is not a read, so the first day stays; its promise changes,
            // on the day it happened only.
            .let { first -> reader.lastUnreadAt?.takeIf { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() == date }
                ?.let { first.copy(line = "Vimos una oferta, pero no pudimos leerla. Probaremos con la siguiente.") } ?: first })
        return GananciasUiState(HoyMode.DAY, status, yesterday = yesterday)
    }

    /** M2: " Falta la tarifa de 1 viaje." after a day's amount that lacks it. */
    private fun missingFaresSuffix(unreadFares: Int) = if (unreadFares > 0) " ${missingFares(unreadFares)}." else ""

    private fun firstDay(snapshot: TodayMoneySnapshot, settings: Settings): FirstDay {
        val hour = settings.preferredMetric == PreferredMetric.IPH
        val threshold = settings.effectiveThreshold
        val goal = (if (hour) threshold.minPerHourMxn else threshold.minPerKmMxn).toBigDecimal()
        val minimum = (if (hour) threshold.redPerHourMxn else threshold.redPerKmMxn).toBigDecimal()
        fun limit(value: BigDecimal) = if (hour && value.stripTrailingZeros().scale() <= 0) Formatters.formatMxnWhole(value) else Formatters.formatMxn(value)
        val cost = snapshot.today.activeCost
        // The labelled teaching offer ($148, 12 km, 24 min), judged by the engine so edited costs, limits, unit and basis stay true.
        val sample = NetProfitEngine().evaluate(TripOffer("EXAMPLE", 148.0, 2.0, 4.0, 10.0, 20.0),
            cost?.inputs?.costPerKm, threshold, settings.preferredMetric, settings.rateBasis)
        val position = when (sample.verdict.level) {
            VerdictLevel.GREEN -> ReglaPosition.ABOVE
            VerdictLevel.YELLOW -> ReglaPosition.MEETS
            VerdictLevel.RED -> ReglaPosition.BELOW
            else -> null
        }
        val rate = sample.rate(settings.preferredMetric, settings.rateBasis)
        val unit = if (hour) ReglaUnit.HOUR else ReglaUnit.KM
        val example = if (rate != null && position != null) ReglaModel.rated(position, rate, unit, settings.rateBasis, sample.verdict.under, sample.verdict.over)
            else ReglaModel(ReglaBand.Unavailable(ReglaUnavailable.UNCONFIRMED), unit, settings.rateBasis)
        val words = unitWords(settings.preferredMetric, settings.rateBasis).replaceFirstChar { it.uppercase() }
        return FirstDay("Tu meta ${limit(goal)} · tu mínimo ${limit(minimum)}",
            words + if (settings.threshold == null) ". Valores iniciales" else "",
            cost?.inputs?.costPerKm?.let { "Manejar te cuesta ${Formatters.formatMxn(it)} por km" },
            "Costo típico de un sedán".takeIf { cost?.confirmation == CostConfirmation.TYPICAL }, example)
    }
}
