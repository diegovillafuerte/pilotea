package mx.kompara.app

import android.os.Bundle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import javax.inject.Inject
import androidx.compose.runtime.getValue
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import dagger.hilt.android.AndroidEntryPoint
import mx.kompara.ui.nav.KomparaRoot
import mx.kompara.ui.notifications.NoticeTarget
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import mx.kompara.ui.theme.KomparaTheme
import mx.kompara.ui.theme.KomparaSystemBars

/**
 * Single-activity host. [@AndroidEntryPoint][AndroidEntryPoint] makes this a Hilt injection target
 * so screens deeper in `:ui` can resolve their ViewModels (which pull injected dependencies from
 * `:data`) end-to-end.
 *
 * The activity stays deliberately thin: the design system and the whole navigable shell live in
 * `:ui` ([KomparaRoot] + [KomparaTheme]); `:app` only wires modules together and launches the root.
 * [KomparaRoot] routes between the onboarding funnel (B-036) and the main three-tab shell.
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @Inject lateinit var summaryDelivery: mx.kompara.ui.notifications.SummaryDelivery
    private var notice by mutableStateOf<NoticeTarget?>(null)

    /**
     * Only a notice target is read from a launch intent. MainActivity is exported (it is the launcher), so any app
     * can start it: the 0.2.x share-card and share-target extras are no longer read, and the activity keeps only
     * [NoticeTarget.launchIntent] of an intent, so no intent opens an after-launch surface (docs/v4-simple-launch-plan.md
     * §3; D-02: Navigation would open one named in the intent's own deep-link extras).
     */
    private fun readLaunch(source: android.content.Intent?) {
        notice = NoticeTarget.parse(source?.data)
    }
    override fun onNewIntent(intent: android.content.Intent) {
        val launch = NoticeTarget.launchIntent(intent)
        super.onNewIntent(launch)
        setIntent(launch)
        readLaunch(launch)
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("pendingNotice", notice?.uri?.toString())
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        mx.kompara.data.service.DrivingActivity.foreground(packageName)
        // A warm app open is a safe catchup opportunity even if WorkManager is in backoff.
        // The same durable outbox/mutex used by workers prevents duplicate delivery.
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            for (kind in mx.kompara.ui.notifications.LaunchNotices.summaries) {
                try { summaryDelivery.deliver(kind) }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { /* Scheduled workers retain retries. */ }
            }
        }
    }
    override fun onStop() {
        mx.kompara.data.service.DrivingActivity.unknown()
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setIntent(NoticeTarget.launchIntent(intent))
        enableEdgeToEdge()
        readLaunch(intent)
        if (savedInstanceState != null) notice = NoticeTarget.parse(savedInstanceState.getString("pendingNotice")?.let(android.net.Uri::parse))
        setContent {
            // The theme follows the system; a LIGHT/DARK choice stored by 0.2.x is ignored
            // (docs/v4-simple-launch-plan.md §3).
            KomparaTheme {
                KomparaSystemBars(window)
                KomparaRoot(
                    notification = notice,
                    onNotificationConsumed = { notice = null; intent?.data = null },
                )
            }
        }
    }

    companion object {
        /**
         * Set by [ShareImportActivity] to deep-link the import flow for a shared earnings file (PR-D3). After launch:
         * the activity is disabled and MainActivity ignores the extra (see [readLaunch]).
         */
        const val EXTRA_OPEN_IMPORT = "mx.kompara.extra.OPEN_IMPORT"
    }
}
