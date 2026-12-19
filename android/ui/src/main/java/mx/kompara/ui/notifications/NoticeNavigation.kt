package mx.kompara.ui.notifications

import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import mx.kompara.ui.nav.KomparaDestination
import mx.kompara.ui.stats.AppClock
import mx.kompara.ui.stats.SelectedPeriod
import java.time.*
import javax.inject.Inject

@HiltViewModel
class NoticeNavigation @Inject constructor(private val selection: SelectedPeriod,
    private val clock: AppClock, private val zone: ZoneId) : ViewModel() {
    /** A week's notice opens its week through the route's own argument, never a stored choice (Semana's next visit). */
    suspend fun route(target: NoticeTarget): String {
        if (target.kind == NoticeKind.MONTH) selection.selectMonth(YearMonth.parse(target.period),
            Instant.ofEpochMilli(clock.nowMs()).atZone(zone).toLocalDate())
        return destination(target)
    }
    companion object {
        fun destination(target: NoticeTarget): String = when (target.kind) {
            NoticeKind.READER -> KomparaDestination.GANANCIAS.route
            NoticeKind.DAY -> KomparaDestination.dayRoute(target.period)
            NoticeKind.WEEK -> "${KomparaDestination.WEEK_SUMMARY_ROUTE}/${target.period}"
            NoticeKind.MONTH -> KomparaDestination.IMSS.route
            // Statement import waits until after launch (plan §3): a 0.2.x import reminder still in the shade opens
            // Ganancias instead. Restore KomparaDestination.IMPORT_ROUTE when import returns.
            NoticeKind.IMPORT -> KomparaDestination.GANANCIAS.route
        }
    }
}
