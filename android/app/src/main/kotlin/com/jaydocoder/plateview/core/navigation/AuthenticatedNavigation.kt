package com.jaydocoder.plateview.core.navigation

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.PaddingValues
import com.jaydocoder.plateview.component.glass.shouldUseLiquidBackdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavDestination
import androidx.compose.ui.Modifier
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.QueryStats
import androidx.compose.runtime.getValue
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.compose.material3.Scaffold
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.jaydocoder.plateview.feature.admin.AdminWorkspaceRoute
import com.jaydocoder.plateview.feature.search.SearchRoute
import com.jaydocoder.plateview.feature.schedule.ScheduleScreen
import com.jaydocoder.plateview.feature.schedule.SchedulePlannerRoute
import com.jaydocoder.plateview.feature.statistics.StatisticsRoute
import com.jaydocoder.plateview.feature.profile.ProfileRoute
import com.jaydocoder.plateview.feature.vehicle.VehicleDetailRoute
import com.jaydocoder.plateview.feature.workorder.WorkOrderDetailRoute
import com.jaydocoder.plateview.feature.workorder.WechatMessageDetailRoute
import com.jaydocoder.plateview.PlateViewDimensions
import com.jaydocoder.plateview.component.glass.GlassNavigationBar
import com.jaydocoder.plateview.component.glass.GlassNavigationItem

internal val LocalDockContentPadding = compositionLocalOf<Dp> { 0.dp }

@Composable
fun AuthenticatedNavigation(
    username: String,
    role: String,
    scheduleEnabled: Boolean,
    onLogout: () -> Unit,
    onOpenUpdate: (() -> Unit)? = null,
    onCheckForUpdate: () -> Unit = {},
    onQueryScreenVisible: () -> Unit = {},
    onQueryScreenHidden: () -> Unit = {},
) {
    val navController = rememberNavController()
    val navigateToHome: () -> Unit = remember(navController) {
        {
            navController.navigate(SearchDestination) {
                popUpTo<SearchDestination> { inclusive = false }
                launchSingleTop = true
            }
        }
    }
    val isPrimaryAdministrator = role == "SUPER_ADMIN"
    val isAdministrator = role == "ADMIN" || isPrimaryAdministrator
    val navigateToVehicle = remember(navController) {
        { vehicleId: Long -> navController.navigate(VehicleDetailDestination(vehicleId)) }
    }
    val navigateToWorkOrder: (Long, String) -> Unit = remember(navController) {
        { recordId, query -> navController.navigate(WorkOrderDetailDestination(recordId, query)) }
    }
    val navigateToWechatMessage: (Long) -> Unit = remember(navController) {
        { messageId -> navController.navigate(WechatMessageDetailDestination(messageId)) }
    }
    val navigateToAdmin = remember(navController, isAdministrator) {
        if (isAdministrator) {
            { navController.navigate(AdminWorkspaceDestination) }
        } else {
            null
        }
    }
    val backStackEntry by navController.currentBackStackEntryAsState()
    val destination = backStackEntry?.destination
    val topLevelDestinations = buildList {
        add(SearchDestination)
        if (scheduleEnabled) add(ScheduleDestination)
        add(StatisticsDestination)
        add(ProfileDestination)
    }
    val showBottomNavigation = topLevelDestinations.any { destination?.hasRoute(it::class) == true }
    val overlapDock = showBottomNavigation && destination?.hasRoute<ScheduleDestination>() != true &&
        android.os.Build.VERSION.SDK_INT == android.os.Build.VERSION_CODES.BAKLAVA &&
        shouldUseLiquidBackdrop(LocalContext.current, LocalView.current.isHardwareAccelerated)
    val dockBackdrop = if (overlapDock) rememberLayerBackdrop() else null
    val shouldReturnToHome = destination?.hasRoute<ScheduleDestination>() == true ||
        destination?.hasRoute<StatisticsDestination>() == true ||
        destination?.hasRoute<ProfileDestination>() == true
    BackHandler(enabled = shouldReturnToHome) {
        navigateToHome()
    }
    Scaffold(
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        bottomBar = {
            if (showBottomNavigation) {
                GlassNavigationBar(
                    contentBackdrop = dockBackdrop,
                    modifier = androidx.compose.ui.Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PlateViewDimensions.pageHorizontal, vertical = PlateViewDimensions.compactSpacing)
                        .navigationBarsPadding(),
                ) {
                    BottomNavigationItem("首页", Icons.Outlined.Home, destination?.hasRoute<SearchDestination>() == true, navigateToHome)
                    if (scheduleEnabled) BottomNavigationItem("排班", Icons.Outlined.CalendarMonth, destination?.hasRoute<ScheduleDestination>() == true) { navController.navigate(ScheduleDestination) { launchSingleTop = true } }
                    BottomNavigationItem("统计", Icons.Outlined.QueryStats, destination?.hasRoute<StatisticsDestination>() == true) { navController.navigate(StatisticsDestination) { launchSingleTop = true } }
                    BottomNavigationItem("我的", Icons.Outlined.Person, destination?.hasRoute<ProfileDestination>() == true) { navController.navigate(ProfileDestination) { launchSingleTop = true } }
                }
            }
        },
    ) { padding ->
        val contentPadding = if (overlapDock) PaddingValues(top = padding.calculateTopPadding()) else padding
        PlateViewNavHost(
            navController = navController,
            modifier = Modifier.padding(contentPadding).consumeWindowInsets(padding).imePadding()
                .then(if (dockBackdrop != null) Modifier.layerBackdrop(dockBackdrop) else Modifier),
            dockContentPadding = if (overlapDock) padding else null,
        ) {
            composable<SearchDestination> {
                SearchRoute(
                    onNavigateToVehicle = navigateToVehicle,
                    onNavigateToWorkOrder = navigateToWorkOrder,
                    onNavigateToWechatMessage = navigateToWechatMessage,
                    onNavigateToProfile = { navController.navigate(ProfileDestination) },
                    onScreenVisible = onQueryScreenVisible,
                    onScreenHidden = onQueryScreenHidden,
                )
            }
            if (scheduleEnabled) composable<ScheduleDestination> { ScheduleScreen() }
            composable<StatisticsDestination> { StatisticsRoute(onNavigateToVehicle = navigateToVehicle) }
            composable<ProfileDestination> {
                ProfileRoute(
                    onNavigateUp = navigateToHome,
                    onOpenAdmin = navigateToAdmin,
                    onCheckForUpdate = onCheckForUpdate,
                    onLogout = onLogout,
                )
            }
            composable<VehicleDetailDestination> {
                VehicleDetailRoute(onNavigateUp = navController::navigateUp, onOpenUpdate = onOpenUpdate)
            }
            composable<WorkOrderDetailDestination> {
                WorkOrderDetailRoute(onNavigateUp = navController::navigateUp)
            }
            composable<WechatMessageDetailDestination> {
                WechatMessageDetailRoute(onNavigateUp = navController::navigateUp)
            }
            if (isAdministrator) {
                composable<AdminWorkspaceDestination> {
                    AdminWorkspaceRoute(
                        onNavigateUp = navController::navigateUp,
                        onOpenUpdate = onOpenUpdate,
                        onOpenSchedulePlanner = if (isPrimaryAdministrator) {
                            { navController.navigate(SchedulePlannerDestination) }
                        } else {
                            {}
                        },
                    )
                }
            }
            if (isPrimaryAdministrator) {
                composable<SchedulePlannerDestination> { SchedulePlannerRoute(onNavigateUp = navController::navigateUp) }
            }
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.BottomNavigationItem(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
) = GlassNavigationItem(label, icon, selected, onClick)

@Composable
internal fun PlateViewNavHost(
    navController: NavHostController,
    modifier: Modifier = Modifier,
    dockContentPadding: PaddingValues? = null,
    builder: NavGraphBuilder.() -> Unit,
) {
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1
    CompositionLocalProvider(LocalDockContentPadding provides (dockContentPadding?.calculateBottomPadding() ?: 0.dp)) {
        NavHost(
            navController = navController,
            startDestination = SearchDestination,
            modifier = modifier,
            enterTransition = { fadeIn(tween(ScreenFadeMillis)) + detailEnter(direction, returning = false) },
            exitTransition = { fadeOut(tween(ScreenFadeMillis)) + detailExit(direction, returning = false) },
            popEnterTransition = { fadeIn(tween(ScreenFadeMillis)) + detailEnter(direction, returning = true) },
            popExitTransition = { fadeOut(tween(ScreenFadeMillis)) + detailExit(direction, returning = true) },
            builder = builder,
        )
    }
}

private const val ScreenFadeMillis = 150
private val ScreenEaseOut = CubicBezierEasing(0.23f, 1f, 0.32f, 1f)

private fun NavDestination.isBottomTab(): Boolean = hasRoute<SearchDestination>() ||
    hasRoute<ScheduleDestination>() || hasRoute<StatisticsDestination>() || hasRoute<ProfileDestination>()

private fun AnimatedContentTransitionScope<NavBackStackEntry>.detailEnter(direction: Int, returning: Boolean) =
    slideInHorizontally(tween(com.jaydocoder.plateview.PlateViewAnimations.shortDuration, easing = ScreenEaseOut)) { width ->
        direction * screenMotionOffset(width, initialState.destination.isBottomTab() && targetState.destination.isBottomTab(), returning, entering = true)
    }

private fun AnimatedContentTransitionScope<NavBackStackEntry>.detailExit(direction: Int, returning: Boolean) =
    slideOutHorizontally(tween(com.jaydocoder.plateview.PlateViewAnimations.shortDuration, easing = ScreenEaseOut)) { width ->
        direction * screenMotionOffset(width, initialState.destination.isBottomTab() && targetState.destination.isBottomTab(), returning, entering = false)
    }

internal fun screenMotionOffset(width: Int, betweenTabs: Boolean, returning: Boolean, entering: Boolean): Int =
    if (betweenTabs) 0 else if (returning == entering) -width / 10 else width / 5
