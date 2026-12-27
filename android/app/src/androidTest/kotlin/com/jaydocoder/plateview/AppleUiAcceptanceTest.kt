package com.jaydocoder.plateview

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import com.jaydocoder.plateview.domain.vehicle.VehicleCandidate
import com.jaydocoder.plateview.domain.vehicle.VehicleDetail
import com.jaydocoder.plateview.feature.vehicle.VehicleDetailContent
import com.jaydocoder.plateview.feature.vehicle.VehicleDetailScreen
import com.jaydocoder.plateview.feature.vehicle.VehicleDetailUiState
import androidx.compose.ui.unit.Density
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.jaydocoder.plateview.core.navigation.PlateViewNavHost
import com.jaydocoder.plateview.core.navigation.SearchDestination
import com.jaydocoder.plateview.core.navigation.StatisticsDestination
import com.jaydocoder.plateview.core.navigation.VehicleDetailDestination
import com.jaydocoder.plateview.data.network.AppError
import com.jaydocoder.plateview.data.network.AppErrorKind
import com.jaydocoder.plateview.feature.auth.AvatarCacheEntry
import com.jaydocoder.plateview.feature.auth.WechatSyncHealth
import com.jaydocoder.plateview.feature.search.SearchResultState
import com.jaydocoder.plateview.feature.search.SearchScreen
import com.jaydocoder.plateview.feature.search.SearchSectionState
import com.jaydocoder.plateview.feature.search.SearchUiState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class AppleUiAcceptanceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun 深色大字的同步异常保留状态和时间说明() {
        compose.setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, fontScale = 2f)) {
                PlateViewTheme(useDarkTheme = true) {
                    SearchScreen(
                        uiState = SearchUiState(workOrderSectionState = SearchSectionState.Loading,
                            wechatSyncHealth = WechatSyncHealth("UNKNOWN", null, null)),
                        onQueryChanged = {}, onCandidateSelected = {}, onHistorySelected = {},
                        onDeleteHistory = {}, onClearHistory = {}, onRetry = {},
                        avatar = AvatarCacheEntry(null, null, 0L), onOpenProfile = {},
                    )
                }
            }
        }
        compose.onNodeWithText("微信异常").assertIsDisplayed()
        compose.onNodeWithText("尚无成功同步记录").assertIsDisplayed()
    }

    @Test fun 车辆查询失败保留诊断编号并可重试() {
        var retries = 0
        compose.setContent {
            PlateViewTheme(useDarkTheme = false) {
                SearchScreen(
                    uiState = SearchUiState(resultState = SearchResultState.Error(
                        AppError("车辆查询", AppErrorKind.Timeout, "fixture-101", "查询超时，请重试", true),
                    )),
                    onQueryChanged = {}, onCandidateSelected = {}, onHistorySelected = {},
                    onDeleteHistory = {}, onClearHistory = {}, onRetry = { retries++ },
                    avatar = AvatarCacheEntry(null, null, 0L), onOpenProfile = {},
                )
            }
        }
        compose.onNodeWithText("诊断编号：fixture-101").assertIsDisplayed()
        compose.onNodeWithText("重新查询").performClick()
        compose.runOnIdle { assertEquals(1, retries) }
    }

    @Test fun 底栏和详情往返后仍可继续操作() {
        compose.setContent {
            val nav = rememberNavController()
            PlateViewTheme {
                PlateViewNavHost(nav) {
                    composable<SearchDestination> {
                        Column {
                            Button(onClick = { nav.navigate(StatisticsDestination) }) { Text("打开统计") }
                            Button(onClick = { nav.navigate(VehicleDetailDestination(1)) }) { Text("打开车辆详情") }
                        }
                    }
                    composable<StatisticsDestination> {
                        Button(onClick = { nav.popBackStack() }) { Text("从统计返回") }
                    }
                    composable<VehicleDetailDestination> {
                        Button(onClick = { nav.popBackStack() }) { Text("从详情返回") }
                    }
                }
            }
        }
        compose.onNodeWithText("打开统计").performClick()
        compose.onNodeWithText("从统计返回").performClick()
        repeat(2) {
            compose.onNodeWithText("打开车辆详情").performClick()
            compose.onNodeWithText("从详情返回").performClick()
        }
        compose.onNodeWithText("打开统计").assertIsDisplayed()
    }

    @Test fun 真实搜索与车辆详情可以连续往返() {
        val candidate = VehicleCandidate(101, "新A12345", "RESIDENT", "村民车辆")
        val detail = VehicleDetail(
            id = 101, plateNumber = "新A12345", normalizedPlate = "新A12345", category = "RESIDENT",
            categoryLabel = "村民车辆", vehicleType = "小型汽车", status = "ACTIVE", attributes = emptyList(),
            residentProfile = null, longTermProfile = null,
        )
        compose.setContent {
            val nav = rememberNavController()
            PlateViewTheme {
                PlateViewNavHost(nav) {
                    composable<SearchDestination> {
                        SearchScreen(
                            uiState = SearchUiState(query = "12345", candidates = listOf(candidate)),
                            onQueryChanged = {}, onCandidateSelected = { nav.navigate(VehicleDetailDestination(it.id)) },
                            onHistorySelected = {}, onDeleteHistory = {}, onClearHistory = {}, onRetry = {},
                            avatar = AvatarCacheEntry(null, null, 0L), onOpenProfile = {},
                        )
                    }
                    composable<VehicleDetailDestination> {
                        VehicleDetailScreen(VehicleDetailUiState(VehicleDetailContent.Data(detail)), { nav.popBackStack() }, {})
                    }
                }
            }
        }
        repeat(2) {
            compose.onNodeWithTag("candidate_101").assertIsDisplayed().performClick()
            compose.onNodeWithTag("vehicle_detail_identity_banner").assertIsDisplayed()
            Thread.sleep(450) // 为隔离录屏保留可辨识的页面停留。
            compose.onNodeWithContentDescription("返回查询结果").performClick()
            compose.onNodeWithTag("candidate_101").assertIsDisplayed()
            Thread.sleep(250)
        }
    }
}
