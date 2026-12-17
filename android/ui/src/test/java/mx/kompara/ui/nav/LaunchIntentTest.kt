package mx.kompara.ui.nav

import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.Text
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import mx.kompara.ui.notifications.NoticeKind
import mx.kompara.ui.notifications.NoticeTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * D-02: MainActivity is exported (it is the launcher), and the pinned Navigation (2.9.8) opens any destination another
 * app names in its intent's explicit deep-link extras, whatever the graph declares. The activity keeps only
 * [NoticeTarget.launchIntent] of it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LaunchIntentTest {
    /** Another app's explicit intent naming a dormant destination: Navigation's own extras, the graph (id 0) and the route. */
    private val dormant = Intent(Intent.ACTION_MAIN).putExtra("android-support-nav:controller:deepLinkIds",
        intArrayOf(0, "android-app://androidx.navigation/paywall".hashCode()))

    /** The route the shell shows once an activity started with [intent] draws it. */
    private fun open(intent: Intent): String? {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java, intent).setup()
        try {
            lateinit var nav: NavHostController
            activity.get().setContent {
                nav = rememberNavController()
                KomparaShell(nav) {
                    composable("ganancias") { Text("Ganancias") }
                    composable("paywall") { Text("Premium") }
                }
            }
            shadowOf(Looper.getMainLooper()).idle()
            return nav.currentDestination?.route
        } finally { activity.pause().stop().destroy() }
    }

    @Test fun `the pinned Navigation opens a dormant destination another app names`() {
        assertEquals("paywall", open(dormant))
    }

    @Test fun `the launch intent MainActivity keeps opens Ganancias`() {
        assertEquals("ganancias", open(NoticeTarget.launchIntent(dormant)))
    }

    @Test fun `the launch intent keeps a notice's own address and nothing else`() {
        val notice = NoticeTarget(NoticeKind.WEEK, "2026-10-12")
        val kept = NoticeTarget.launchIntent(Intent(dormant).setData(notice.uri).putExtra("other", true))
        assertEquals(notice.uri, kept.data)
        assertNull(kept.extras)
        assertNull("Any other address is dropped", NoticeTarget.launchIntent(Intent(Intent.ACTION_VIEW, Uri.parse("kompara://referral/abc"))).data)
    }
}
