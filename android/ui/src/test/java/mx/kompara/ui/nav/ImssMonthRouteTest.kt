package mx.kompara.ui.nav

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.rememberNavController
import mx.kompara.ui.notifications.NoticeKind
import mx.kompara.ui.notifications.NoticeNavigation
import mx.kompara.ui.notifications.NoticeTarget
import mx.kompara.ui.stats.ImssViewModel
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * TD-V4-100 through the destinations the app registers (`imssDestinations`): a month notice's route reaches IMSS with
 * its month in the key ImssViewModel reads, over a month the driver had chosen on the IMSS tab before.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ImssMonthRouteTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun `a month notice opens the registered IMSS destination on its own month`() {
        lateinit var nav: NavHostController
        compose.setContent {
            nav = rememberNavController()
            NavHost(nav, KomparaDestination.IMSS.route) { imssDestinations { Text("IMSS") } }
        }
        // The driver had stepped the IMSS tab back to July.
        compose.runOnIdle { nav.currentBackStackEntry!!.savedStateHandle[ImssViewModel.ARG_MONTH] = "2026-07" }
        compose.runOnIdle { nav.navigate(NoticeNavigation().route(NoticeTarget(NoticeKind.MONTH, "2026-09"))) }
        compose.waitForIdle()
        compose.runOnIdle {
            val entry = nav.currentBackStackEntry!!
            assertEquals("imss/{${ImssViewModel.ARG_MONTH}}", entry.destination.route)
            assertEquals("2026-09", entry.savedStateHandle.get<String>(ImssViewModel.ARG_MONTH))
            assertEquals("the tab's own month is left as it was", "2026-07",
                nav.previousBackStackEntry!!.savedStateHandle.get<String>(ImssViewModel.ARG_MONTH))
        }
    }
}
