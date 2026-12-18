package mx.kompara.ui.nav

import android.annotation.SuppressLint
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import mx.kompara.ui.R
import mx.kompara.ui.components.DrawnIcon
import mx.kompara.ui.theme.KomparaType
import mx.kompara.ui.screens.HoyRecoveryScreen
import mx.kompara.ui.screens.HoyBatteryScreen
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import mx.kompara.ui.imports.importDestination
import mx.kompara.ui.paywall.paywallDestinations
import mx.kompara.ui.referral.referralDestination
import mx.kompara.ui.screens.AccountScreen
import mx.kompara.ui.screens.AjustesScreen
import mx.kompara.ui.screens.CompararScreen
import mx.kompara.ui.screens.CostProfileScreen
import mx.kompara.ui.screens.DayDetailScreen
import mx.kompara.ui.screens.GananciasScreen
import mx.kompara.ui.screens.HelpScreen
import mx.kompara.ui.screens.ImssScreen
import mx.kompara.ui.screens.LectorScreen
import mx.kompara.ui.screens.ThresholdsScreen
import mx.kompara.ui.screens.WeekScreen
import mx.kompara.ui.share.ShareCardScreen
import mx.kompara.ui.stats.DayDetailViewModel
import mx.kompara.ui.stats.GananciasViewModel
import mx.kompara.ui.theme.KomparaTheme

/**
 * The whole app: [KomparaShell] over the three tab roots and their drill-ins. Launches into
 * [KomparaDestination.START] (Ganancias). `:app`'s MainActivity just wraps this in [KomparaTheme],
 * keeping the app module thin.
 *
 * [registerExtraDestinations] lets modules outside :ui supply optional routes.
 *
 * The after-launch surfaces (premium, statement import, the share card, referrals, the IMSS PDF; plan §3) keep
 * their registrations below but have no entry point: no launch-set screen links them, and no intent can open
 * them. The share-card and share-target launch flags 0.2.x read here are gone; to bring one back, restore its
 * one-shot `LaunchedEffect` and the extra in MainActivity.
 */
@Composable
fun KomparaApp(
    modifier: Modifier = Modifier,
    notification: mx.kompara.ui.notifications.NoticeTarget? = null,
    onNotificationConsumed: () -> Unit = {},
    registerExtraDestinations: NavGraphBuilder.(NavController) -> Unit = {},
) {
    val navController = rememberNavController()

    if (notification != null) {
        val dispatcher = hiltViewModel<mx.kompara.ui.notifications.NoticeNavigation>()
        LaunchedEffect(notification) {
            val destination = dispatcher.route(notification)
            navController.navigate(destination) {
                popUpTo(navController.graph.startDestinationId) { inclusive = destination == KomparaDestination.START.route }
                launchSingleTop = true
            }
            onNotificationConsumed()
        }
    }

    val limitsSnackbar = androidx.compose.runtime.remember { mx.kompara.ui.components.SaveSnackbarState() }
    LaunchedEffect(limitsSnackbar.sequence) {
        if (limitsSnackbar.message != null) { kotlinx.coroutines.delay(4_000); limitsSnackbar.clear() }
    }
    // S-025: the icon beside the gear shows only while the server says Pregúntale a Kompara is on.
    val askEntry = hiltViewModel<mx.kompara.ui.ask.AskEntryViewModel>()
    val ask by askEntry.enabled.collectAsStateWithLifecycle()
    // TD-V4-91: back in the foreground, the config is read again under its TTL (no request within it).
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_START) { askEntry.foreground() }
    androidx.compose.runtime.CompositionLocalProvider(mx.kompara.ui.components.LocalLimitsSnackbar provides limitsSnackbar) {
        KomparaShell(navController, modifier, askEnabled = ask) {
            tabScreens(navController)
            statsScreens(navController, limitsSnackbar)
            registerExtraDestinations(navController)
        }
    }
}

/**
 * The frame around every screen: the header (root title and gear on a tab root, back arrow on the
 * drill-ins it titles), the bottom bar on the roots and a past day, and the [NavHost] over [graph].
 */
// currentBackStack is @RestrictTo(LIBRARY_GROUP) but is the only way to read the FULL back stack as
// a state (needed for the B-074 tab-highlight + re-tap-to-pop behavior); the public
// currentBackStackEntryAsState exposes only the top entry. It is de-facto stable and widely used;
// a deliberate, reviewed use rather than a public-API alternative that would change tab behavior.
@SuppressLint("RestrictedApi")
@Composable
internal fun KomparaShell(navController: NavHostController, modifier: Modifier = Modifier, askEnabled: Boolean = false,
    graph: NavGraphBuilder.() -> Unit) {
    val backStack by navController.currentBackStack.collectAsStateWithLifecycle()
    // The highlighted tab is the topmost tab in the back stack: on a detail screen (Ayuda, a past
    // day…) this lights the tab it was opened from, so a re-tap can pop that detail stack back to
    // the tab root (B-074 F5).
    val current = KomparaDestination.activeTab(backStack.map { it.destination.route })
    val currentRoute = backStack.lastOrNull()?.destination?.route
    val isTabRoot = KomparaDestination.barItems.any { it.route == currentRoute }
    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            KomparaDestination.headerTitle(currentRoute)?.let { title ->
                NavigationHeader(title,
                    onBack = if (isTabRoot) null else ({ navController.popBackStack(); Unit }),
                    onSettings = if (isTabRoot) ({ navController.navigate(KomparaDestination.AJUSTES.route) }) else null,
                    onAsk = if (isTabRoot && askEnabled) ({ navController.navigate(KomparaDestination.ASK_ROUTE) }) else null)
            }
        },
        bottomBar = {
            if (KomparaDestination.showsBottomBar(currentRoute)) KomparaBottomBar(
                current = current,
                onSelect = { navController.selectRoot(it, current) },
            )
        },
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = KomparaDestination.START.route,
            modifier = Modifier.padding(innerPadding).consumeWindowInsets(innerPadding),
            builder = graph,
        )
    }
}

/** A root retap drops its drill-in; switching roots restores that root's saved stack. */
internal fun NavController.selectRoot(destination: KomparaDestination, current: KomparaDestination) {
    if (destination == current && popBackStack(destination.route, inclusive = false)) return
    navigate(destination.route) {
        popUpTo(KomparaDestination.START.route) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}

/**
 * A root carries its title and the gear (58 dp, as the v4 kit's `.bar`); a drill-in its back arrow. [onAsk]: Pregúntale a
 * Kompara's icon, beside the gear (S-025).
 */
@Composable
internal fun NavigationHeader(title: String, onBack: (() -> Unit)?, onSettings: (() -> Unit)?, onAsk: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
        .heightIn(min = if (onBack == null) 58.dp else 64.dp)
        // The gear's 48 dp target overhangs the 20 dp gutter so the glyph itself sits on it.
        .padding(start = 20.dp, end = if (onSettings != null) 8.dp else 20.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) IconButton(onBack, Modifier.size(48.dp)) { DrawnIcon(R.drawable.v3_back, description = "Volver") }
        Text(title, Modifier.weight(1f), style = if (onBack == null) KomparaType.rootTitle else KomparaType.title)
        if (onAsk != null) IconButton(onAsk, Modifier.size(48.dp)) {
            DrawnIcon(R.drawable.v5_ask, description = "Pregúntale a Kompara", tint = KomparaTheme.colors.ink)
        }
        if (onSettings != null) IconButton(onSettings, Modifier.size(48.dp)) {
            DrawnIcon(R.drawable.v4_gear, description = "Ajustes", tint = KomparaTheme.colors.ink)
        }
    }
}

/** Registers the three tab roots, the Semáforo screen and Ajustes. */
private fun NavGraphBuilder.tabScreens(navController: NavController) {
    composable(KomparaDestination.GANANCIAS.route) {
        GananciasScreen(
            onSemaforo = { navController.navigate(KomparaDestination.SEMAFORO.route) },
            onDay = { navController.navigate(KomparaDestination.dayRoute(it.toString())) },
            onLimits = { navController.navigate(KomparaDestination.THRESHOLDS_ROUTE) },
            onCosts = { navController.navigate(KomparaDestination.COST_PROFILE_ROUTE) },
            onRecovery = { navController.navigate(KomparaDestination.RECOVERY_ROUTE) },
            onBattery = { navController.navigate(KomparaDestination.BATTERY_ROUTE) },
        )
    }
    composable(KomparaDestination.COMPARAR.route) { CompararScreen() }
    composable(KomparaDestination.IMSS.route) { ImssScreen() }
    composable(KomparaDestination.SEMAFORO.route) {
        LectorScreen(
            onBack = { navController.popBackStack() },
            onHelp = { navController.navigate("help?answer=semaforo") },
            onPermission = { navController.navigate(KomparaDestination.RECOVERY_ROUTE) },
            onBattery = { navController.navigate(KomparaDestination.BATTERY_ROUTE) },
        )
    }
    composable(KomparaDestination.AJUSTES.route) {
        AjustesScreen(
            onOpenReader = { navController.navigate(KomparaDestination.SEMAFORO.route) },
            onOpenCostProfile = { navController.navigate(KomparaDestination.COST_PROFILE_ROUTE) },
            onOpenPermission = { navController.navigate(KomparaDestination.RECOVERY_ROUTE) },
            onSignIn = { navController.navigate("settings-signin") },
            onOpenThresholds = { navController.navigate(KomparaDestination.THRESHOLDS_ROUTE) },
            onOpenHelp = { navController.navigate(KomparaDestination.HELP_ROUTE) },
            onOpenAccount = { navController.navigate(KomparaDestination.ACCOUNT_ROUTE) },
            onOpenData = { navController.navigate(KomparaDestination.DATA_ROUTE) },
        )
    }
}

/**
 * The B-040 stats detail screens (not bottom-bar tabs): cost-profile editor, history weeks list,
 * day detail (today by default, or a specific ISO day), and week summary.
 */
private fun NavGraphBuilder.statsScreens(navController: NavController, snackbar: mx.kompara.ui.components.SaveSnackbarState) {
    composable(KomparaDestination.RECOVERY_ROUTE) { HoyRecoveryScreen { navController.popBackStack() } }
    composable(KomparaDestination.BATTERY_ROUTE) { HoyBatteryScreen { navController.popBackStack() } }
    composable(KomparaDestination.COST_PROFILE_ROUTE) {
        CostProfileScreen(onBack = { navController.popBackStack() })
    }
    composable("cost-efficiency") { CostProfileScreen(onBack = { navController.popBackStack() }, efficiency = true) }
    composable("settings-signin") { mx.kompara.ui.auth.SignupFlowScreen(onComplete = { navController.popBackStack() }, onCancel = { navController.popBackStack() }) }
    // B-070 threshold editor and B-071 help center, both reached from Ajustes.
    composable(KomparaDestination.THRESHOLDS_ROUTE) {
        ThresholdsScreen(onBack = { navController.popBackStack() }, onSaved = { message ->
            navController.popBackStack()
            snackbar.saved(message)
        })
    }
    composable("${KomparaDestination.HELP_ROUTE}?answer={answer}", arguments = listOf(navArgument("answer") { type = NavType.StringType; defaultValue = "" })) { entry ->
        HelpScreen(initialAnswer = entry.arguments?.getString("answer"), onBack = { navController.popBackStack() })
    }
    // B-069 account management ("Tu cuenta"), reached from Ajustes.
    composable(KomparaDestination.ACCOUNT_ROUTE) {
        AccountScreen(onBack = { navController.popBackStack() }, onSignIn = { navController.navigate("settings-signin") },
            onHelp = { navController.navigate(KomparaDestination.HELP_ROUTE) })
    }
    composable(KomparaDestination.ASK_ROUTE) { mx.kompara.ui.ask.AskScreen(onBack = { navController.popBackStack() }) }
    composable(KomparaDestination.DATA_ROUTE) {
        mx.kompara.ui.screens.TusDatosScreen(onBack = { navController.popBackStack() }, onSignIn = { navController.navigate("settings-signin") })
    }
    // After launch (plan §3): registered, unreachable. V4ContractTest fails on a launch-set link to them.
    paywallDestinations(navController)
    importDestination(navController)
    referralDestination(navController)
    // A day (L6); with no arg, today.
    composable(KomparaDestination.DAY_DETAIL_ROUTE) { DayDetailScreen(onBack = { navController.popBackStack() }) }
    composable(
        route = "${KomparaDestination.DAY_DETAIL_ROUTE}/{${DayDetailViewModel.ARG_DAY}}?offerId={offerId}&ledger={ledger}",
        arguments = listOf(navArgument(DayDetailViewModel.ARG_DAY) { type = NavType.StringType },
            navArgument("offerId") { type = NavType.LongType; defaultValue = -1L },
            navArgument("ledger") { type = NavType.BoolType; defaultValue = false }),
    ) { DayDetailScreen(onBack = { navController.popBackStack() }) }
    // "Tu semana está lista" opens its week (NoticeNavigation).
    composable(
        route = "${KomparaDestination.WEEK_SUMMARY_ROUTE}/{${GananciasViewModel.ARG_WEEK_START}}",
        arguments = listOf(navArgument(GananciasViewModel.ARG_WEEK_START) { type = NavType.StringType }),
    ) { WeekScreen(onDay = { navController.navigate(KomparaDestination.dayRoute(it.toString())) }) }
    // The share card (after launch): registered, unreachable.
    composable("${KomparaDestination.SHARE_CARD_ROUTE}?weekStart={weekStart}&month={month}&app={app}&city={city}&metric={metric}",
        arguments = listOf(navArgument("weekStart") { type = NavType.StringType; defaultValue = "" },
            navArgument("month") { type = NavType.StringType; defaultValue = "" },
            navArgument("app") { type = NavType.StringType; defaultValue = "UBER" },
            navArgument("city") { type = NavType.StringType; defaultValue = "" },
            navArgument("metric") { type = NavType.StringType; defaultValue = "PER_TRIP" })) { ShareCardScreen(onClose = { navController.popBackStack() }) }
}

@Preview(showBackground = true, name = "KomparaApp shell")
@Composable
private fun KomparaAppPreview() {
    KomparaTheme { KomparaApp() }
}
