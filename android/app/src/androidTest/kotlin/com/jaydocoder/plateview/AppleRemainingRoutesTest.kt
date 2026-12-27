package com.jaydocoder.plateview

import androidx.activity.ComponentActivity
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.jaydocoder.plateview.core.navigation.*
import com.jaydocoder.plateview.data.statistics.VehicleQueryHistoryItem
import com.jaydocoder.plateview.data.statistics.VehicleStatistics
import com.jaydocoder.plateview.domain.schedule.ScheduleWeek
import com.jaydocoder.plateview.domain.vehicle.VehicleDetail
import com.jaydocoder.plateview.feature.admin.AdminUiState
import com.jaydocoder.plateview.feature.admin.AdminWorkspaceScreen
import com.jaydocoder.plateview.feature.schedule.*
import com.jaydocoder.plateview.feature.statistics.StatisticsScreen
import com.jaydocoder.plateview.feature.statistics.StatisticsUiState
import com.jaydocoder.plateview.feature.vehicle.*
import java.time.LocalDate
import org.junit.Rule
import org.junit.Test

class AppleRemainingRoutesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun 统计进入车辆详情并返回() {
        val plate = "新A12345"
        val detail = VehicleDetail(101, plate, plate, "RESIDENT", "村民车辆", "小型汽车", "ACTIVE",
            attributes = emptyList(), residentProfile = null, longTermProfile = null)
        compose.setContent {
            val nav = rememberNavController()
            PlateViewTheme {
                PlateViewNavHost(nav) {
                    composable<SearchDestination> { Button(onClick = { nav.navigate(StatisticsDestination) }) { Text("打开统计") } }
                    composable<StatisticsDestination> {
                        StatisticsScreen(
                            state = StatisticsUiState(loading = false, category = "RESIDENT", statistics = VehicleStatistics(
                                totalQueries = 1, distinctPlates = 1, activeUsers = 1,
                                trend = emptyList(), categories = emptyList(), topPlates = emptyList(),
                            ), history = listOf(VehicleQueryHistoryItem(101, plate, "RESIDENT", 1000L))),
                            onRange = {}, onCategory = {}, onScope = {},
                            onNavigateToVehicle = { nav.navigate(VehicleDetailDestination(it)) },
                        )
                    }
                    composable<VehicleDetailDestination> {
                        VehicleDetailScreen(VehicleDetailUiState(VehicleDetailContent.Data(detail)), { nav.popBackStack() }, {})
                    }
                }
            }
        }
        compose.onNodeWithText("打开统计").performClick()
        compose.onNodeWithTag("statistics_content_list").performScrollToIndex(2)
        compose.onNodeWithTag("statistics_history_vehicle_101").assertIsDisplayed().performClick()
        compose.onNodeWithTag("vehicle_detail_identity_banner").assertIsDisplayed()
        Thread.sleep(450)
        compose.onNodeWithContentDescription("返回查询结果").performClick()
        compose.onNodeWithTag("statistics_history_search").assertIsDisplayed()
        holdReturnedScreen("statistics")
    }

    @Test fun 管理工作台进入排班规划并返回() {
        compose.setContent {
            val nav = rememberNavController()
            PlateViewTheme {
                PlateViewNavHost(nav) {
                    composable<SearchDestination> { Button(onClick = { nav.navigate(AdminWorkspaceDestination) }) { Text("打开工作台") } }
                    composable<AdminWorkspaceDestination> {
                        AdminWorkspaceScreen(
                            uiState = AdminUiState(isLoading = false, isPrimaryAdministrator = true, showSchedulePlanner = true),
                            onNavigateUp = { nav.popBackStack() }, onTabSelected = {}, onRefresh = {},
                            onCreateVehicle = {}, onEditVehicle = {}, onVehicleEditorChanged = {}, onDismissVehicleEditor = {}, onSaveVehicle = {},
                            onCreateUser = {}, onEditUser = {}, onUserEditorChanged = {}, onDismissUserEditor = {}, onSaveUser = {},
                            onChooseImport = {}, onOpenImportBatch = {}, onDismissImportBatch = {}, onImportResolution = { _, _ -> },
                            onPublishImport = {}, onRollbackImport = {}, onOpenSchedulePlanner = { nav.navigate(SchedulePlannerDestination) },
                        )
                    }
                    composable<SchedulePlannerDestination> {
                        SchedulePlannerScreen(SchedulePlannerState(loading = false), { nav.popBackStack() }, {}, {}, {}, {}, {}, { _, _, _ -> }, {})
                    }
                }
            }
        }
        compose.onNodeWithText("打开工作台").performClick()
        compose.onNodeWithTag("admin_dashboard_grid").performScrollToNode(hasText("排班规划"))
        compose.onNodeWithText("排班规划").performScrollTo().performClick()
        compose.onNodeWithTag("schedule_planner_top_bar").assertIsDisplayed()
        Thread.sleep(450)
        compose.onNodeWithContentDescription("返回").performClick()
        compose.onNodeWithTag("admin_top_bar").assertIsDisplayed()
        holdReturnedScreen("admin")
    }

    @Test fun 排班周选择器进入关闭后可再次打开() {
        compose.setContent {
            PlateViewTheme {
                ScheduleScreen(
                    state = ScheduleUiState(week = ScheduleWeek(LocalDate.of(2026, 8, 31), 6, emptyList()), loading = false),
                    onPreviousWeek = {}, onNextWeek = {}, onToday = {}, onWeekNumber = {},
                )
            }
        }
        repeat(2) {
            compose.onNodeWithTag("schedule_week_selector").performClick()
            compose.onNodeWithTag("schedule_week_wheel").assertIsDisplayed()
            Thread.sleep(450)
            compose.onNodeWithText("取消").performClick()
            compose.onNodeWithTag("schedule_week_grid").assertIsDisplayed()
        }
    }

    private fun holdReturnedScreen(route: String) {
        android.util.Log.i("AppleRouteCapture", "$route returned")
        Thread.sleep(4000) // 留出截屏和结束录制的窗口，之后才允许仪器关闭 Activity。
        android.util.Log.i("AppleRouteCapture", "$route test-body-exit")
    }
}
