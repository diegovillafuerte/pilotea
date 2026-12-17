package mx.kompara.ui.screens

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.compose.runtime.*
import mx.kompara.data.service.ReaderReadinessReducer
import mx.kompara.ui.onboarding.*

/** Return to the actual opener; Hoy derives B2/B2r/B3/B3n from saved history and live evidence. */
@Composable
fun HoyRecoveryScreen(onDone: () -> Unit) {
    OnboardingNavGraph(onComplete = onDone, entry = OnboardingEntry.RECOVERY)
}

@Composable
fun HoyBatteryScreen(onDone: () -> Unit) {
    OnboardingNavGraph(onComplete = onDone, entry = OnboardingEntry.BATTERY)
}

/** The driver apps the first day can open, Uber first (the drawn case): [label] names the button, [title] the toast. */
enum class RideApp(val pkg: String, val label: String, val title: String) {
    UBER(ReaderReadinessReducer.UBER, "Uber", "Uber Driver"),
    DIDI(ReaderReadinessReducer.DIDI, "DiDi", "DiDi Conductor"),
}

/** User-initiated host launch/settings only; no interaction with an offer or host controls. */
object HoyHostLinks {
    /** The installed ride app the first day offers, or null: a button that can only fail is never shown. */
    fun rideApp(context: Context): RideApp? = RideApp.entries.firstOrNull { context.packageManager.getLaunchIntentForPackage(it.pkg) != null }
    fun openRideApp(context: Context, app: RideApp) {
        val launch = context.packageManager.getLaunchIntentForPackage(app.pkg)
        if (launch != null && runCatching { context.startActivity(launch) }.isSuccess) return
        Toast.makeText(context, "No encontramos ${app.title} en este teléfono.", Toast.LENGTH_LONG).show()
    }
    /** The app's notification settings, or [channel]'s own page when only that category is blocked (S6). */
    fun notifications(context: Context, channel: String? = null) {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        val page = channel?.let { Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .putExtra(Settings.EXTRA_CHANNEL_ID, it) } ?: intent
        runCatching { context.startActivity(page) }.recoverCatching { context.startActivity(intent) }.recoverCatching {
            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
        }
    }
}
