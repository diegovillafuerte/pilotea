package mx.kompara.ui.screens

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.io.File

/** The first day's button follows what is installed: Uber Driver first, else DiDi Conductor, else no button. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HoyHostLinksTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    private fun install(app: RideApp) {
        val main = ComponentName(app.pkg, "${app.pkg}.Main")
        shadowOf(context.packageManager).apply {
            addActivityIfNotPresent(main)
            addIntentFilterForActivity(main, IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) })
        }
    }

    @Test fun `neither app installed offers none`() = assertNull(HoyHostLinks.rideApp(context))

    @Test fun `uber only opens uber`() {
        install(RideApp.UBER)
        assertEquals(RideApp.UBER, HoyHostLinks.rideApp(context))
    }

    @Test fun `didi only opens didi`() {
        install(RideApp.DIDI)
        assertEquals(RideApp.DIDI, HoyHostLinks.rideApp(context))
    }

    @Test fun `both installed opens uber as drawn`() {
        install(RideApp.DIDI); install(RideApp.UBER)
        assertEquals(RideApp.UBER, HoyHostLinks.rideApp(context))
    }

    @Test fun `the app manifest queries every ride app`() {
        // Without its <queries> entry Android 11+ hides the app from getLaunchIntentForPackage, and that driver silently gets no button.
        val manifest = File(File("..").canonicalFile, "app/src/main/AndroidManifest.xml").readText()
        val queries = Regex("<queries>(.*?)</queries>", RegexOption.DOT_MATCHES_ALL).find(manifest)!!.groupValues[1]
            .replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")
        for (app in RideApp.entries) assertTrue("${app.pkg} is not in <queries>",
            Regex("<package\\s+android:name=\"${Regex.escape(app.pkg)}\"\\s*/>").containsMatchIn(queries))
    }

    @Test fun `the chosen app opens and a failed launch names it`() {
        install(RideApp.DIDI)
        HoyHostLinks.openRideApp(context, RideApp.DIDI)
        assertEquals(RideApp.DIDI.pkg, shadowOf(context as android.app.Application).nextStartedActivity.component?.packageName)
        val refusing = object : ContextWrapper(context) { override fun startActivity(intent: Intent) = throw android.content.ActivityNotFoundException() }
        HoyHostLinks.openRideApp(refusing, RideApp.DIDI)
        assertEquals("No encontramos DiDi Conductor en este teléfono.", ShadowToast.getTextOfLatestToast())
        HoyHostLinks.openRideApp(context, RideApp.UBER)
        assertEquals("No encontramos Uber Driver en este teléfono.", ShadowToast.getTextOfLatestToast())
    }
}
