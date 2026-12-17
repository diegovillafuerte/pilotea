package mx.kompara.ui.notifications

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import mx.kompara.data.service.ReaderPhase
import mx.kompara.data.service.ReaderReadiness

/**
 * The two launch notices need POST_NOTIFICATIONS from API 33. 0.2.20 asked from Hoy's "Avisarme si se apaga"; the
 * launch set has no such row, so Ganancias asks once per install, after a first run that left the reader on. C-07: it
 * asks from a row that says what the notices are for ([WHY]); Android's own dialog opens only from the driver's tap.
 * A decline is never asked again automatically; the Semáforo screen offers the app's notification settings instead.
 */
object NotificationAsk {
    const val LABEL = "Activar avisos"
    const val WHY = "Recibe un aviso si dejamos de leer tus ofertas y cuando tu semana esté lista."

    fun eligible(onboarded: Boolean, asked: Boolean, reader: ReaderReadiness) = onboarded && !asked &&
        reader.permission == true && reader.phase != ReaderPhase.OFF && !reader.paused

    /** S6: either notice's own category, blocked in Android's settings while the app's switch stays on; null when none. */
    fun blockedChannel(context: Context): String? = context.getSystemService(NotificationManager::class.java).let { manager ->
        listOf(NoticeChannels.READER, NoticeChannels.SUMMARIES)
            .firstOrNull { manager.getNotificationChannel(it)?.importance == NotificationManager.IMPORTANCE_NONE }
    }
}

/**
 * The tap that shows the system dialog while the ask is [eligible] on API 33+ without the permission, or null when no
 * ask is due. [onAnswered] records the ask from the dialog's result, granted or declined: at most once per answered
 * dialog, not strictly once per install, since a process lost while the dialog is up leaves it unrecorded and the row
 * stays. The activity result registry delivers an answer that arrives across a configuration change to the new launcher.
 */
@Composable
fun rememberNotificationAsk(eligible: Boolean, onAnswered: () -> Unit): (() -> Unit)? {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { onAnswered() }
    val due = eligible && Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context,
        Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    return if (due) ({ launcher.launch(Manifest.permission.POST_NOTIFICATIONS) }) else null
}
