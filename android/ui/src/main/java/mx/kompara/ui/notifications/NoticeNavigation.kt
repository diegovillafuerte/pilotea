package mx.kompara.ui.notifications

import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import mx.kompara.ui.nav.KomparaDestination
import java.time.*
import javax.inject.Inject

@HiltViewModel
class NoticeNavigation @Inject constructor() : ViewModel() {
    /**
     * A notice opens its period through the route's own argument, never a stored choice: the week (Semana's next visit)
     * and the month (TD-V4-100). A malformed month still fails here, before any navigation, as it did before.
     */
    fun route(target: NoticeTarget): String {
        if (target.kind == NoticeKind.MONTH) YearMonth.parse(target.period)
        return destination(target)
    }
    companion object {
        fun destination(target: NoticeTarget): String = when (target.kind) {
            NoticeKind.READER -> KomparaDestination.GANANCIAS.route
            NoticeKind.DAY -> KomparaDestination.dayRoute(target.period)
            NoticeKind.WEEK -> "${KomparaDestination.WEEK_SUMMARY_ROUTE}/${target.period}"
            NoticeKind.MONTH -> KomparaDestination.imssMonthRoute(target.period)
            // Statement import waits until after launch (plan §3): a 0.2.x import reminder still in the shade opens
            // Ganancias instead. Restore KomparaDestination.IMPORT_ROUTE when import returns.
            NoticeKind.IMPORT -> KomparaDestination.GANANCIAS.route
        }
    }
}
