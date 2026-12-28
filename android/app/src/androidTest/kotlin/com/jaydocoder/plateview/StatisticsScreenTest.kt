package com.jaydocoder.plateview

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import com.jaydocoder.plateview.data.statistics.VehicleCategoryPoint
import com.jaydocoder.plateview.data.statistics.VehicleQueryHistoryItem
import com.jaydocoder.plateview.data.statistics.VehicleStatistics
import com.jaydocoder.plateview.data.statistics.VehicleTopPlatePoint
import com.jaydocoder.plateview.feature.statistics.StatisticsRange
import com.jaydocoder.plateview.feature.statistics.StatisticsScope
import com.jaydocoder.plateview.feature.statistics.StatisticsScreen
import com.jaydocoder.plateview.feature.statistics.StatisticsUiState
import org.junit.Rule
import org.junit.Test

class StatisticsScreenTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun 深色大字统计保留完整类别和日期筛选() {
        var range: StatisticsRange? = null
        composeRule.setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, fontScale = 2f)) {
                PlateViewTheme(useDarkTheme = true) {
                    StatisticsScreen(state(null), onRange = { range = it }, onCategory = {}, onScope = {})
                }
            }
        }
        composeRule.onNodeWithTag("statistics_content_list").performScrollToNode(hasTestTag("statistics_time_range_ALL_TIME"))
        composeRule.onNodeWithTag("statistics_time_range_ALL_TIME").assertIsDisplayed().performClick()
        composeRule.runOnIdle { org.junit.Assert.assertEquals(StatisticsRange.ALL_TIME, range) }
        composeRule.onNodeWithTag("statistics_content_list").performScrollToNode(hasTestTag("statistics_category_list"))
        composeRule.onNodeWithTag("statistics_category_list").assertIsDisplayed()
    }

    @Test
    fun 全部类别显示柱状图和历史搜索并可通过下拉菜单选择类别() {
        var selected by mutableStateOf<String?>(null)
        var selectedRange: StatisticsRange? = null
        var openedVehicleId: Long? = null
        var historyQuery: String? = null
        composeRule.setContent {
            PlateViewTheme {
                StatisticsScreen(
                    state = state(category = selected),
                    onRange = { selectedRange = it },
                    onCategory = { selected = it },
                    onScope = {},
                    onHistoryQueryChanged = { historyQuery = it },
                    onNavigateToVehicle = { openedVehicleId = it },
                )
            }
        }

        composeRule.onNodeWithTag("statistics_top_plate_ranking").assertIsDisplayed()
        composeRule.onNodeWithTag("statistics_top_plate_新A12345").assertIsDisplayed()
        composeRule.onNodeWithTag("statistics_category_count_chart").assertIsDisplayed()
        composeRule.onNodeWithTag("statistics_category_value_RESIDENT").assertIsDisplayed()
        composeRule.onNodeWithTag("statistics_category_value_RESIDENT").assertIsDisplayed()
        composeRule.onNodeWithTag("statistics_time_range_selector").assertIsDisplayed()
        composeRule.onNodeWithText("全部时间").assertIsDisplayed().performClick()
        composeRule.runOnIdle { org.junit.Assert.assertEquals(StatisticsRange.ALL_TIME, selectedRange) }
        composeRule.onAllNodesWithText("类别占比").assertCountEquals(0)
        composeRule.onNodeWithTag("statistics_content_list").performScrollToIndex(4)
        composeRule.onNodeWithTag("statistics_history_vehicle_1").performClick()
        composeRule.runOnIdle { org.junit.Assert.assertEquals(1L, openedVehicleId) }
        composeRule.onNodeWithTag("statistics_content_list").performScrollToNode(hasTestTag("statistics_category_selector"))
        composeRule.onNodeWithTag("statistics_category_selector").performClick()
        composeRule.onNodeWithTag("statistics_category_option_RESIDENT").performClick()
        composeRule.runOnIdle { org.junit.Assert.assertEquals("RESIDENT", selected) }
        composeRule.onAllNodesWithTag("statistics_category_count_chart").assertCountEquals(0)
        composeRule.onNodeWithText("搜索历史车牌").performTextInput("12345")
        composeRule.runOnIdle { org.junit.Assert.assertEquals("12345", historyQuery) }
    }

    @Test
    fun 具体类别隐藏类别图表并展示筛选后的查询记录() {
        composeRule.setContent {
            PlateViewTheme {
                StatisticsScreen(
                    state = state(category = "RESIDENT"),
                    onRange = {},
                    onCategory = {},
                    onScope = {},
                )
            }
        }

        composeRule.onNodeWithText("查询记录").assertIsDisplayed()
        composeRule.onNodeWithText("新A·12345").assertIsDisplayed()
        composeRule.onAllNodesWithText("类别占比").assertCountEquals(0)
        composeRule.onAllNodesWithText("查询最多的车牌").assertCountEquals(0)
        composeRule.onAllNodesWithText("类别查询数量").assertCountEquals(0)
    }

    @Test
    fun 其他管理员只显示我的统计() {
        composeRule.setContent {
            PlateViewTheme {
                StatisticsScreen(
                    state = state(category = null, isAdministrator = true),
                    onRange = {},
                    onCategory = {},
                    onScope = {},
                )
            }
        }

        composeRule.onNodeWithText("我的统计").assertIsDisplayed()
        composeRule.onAllNodesWithText("全员统计").assertCountEquals(0)
    }

    @Test
    fun admin账号显示全员统计() {
        composeRule.setContent {
            PlateViewTheme {
                StatisticsScreen(
                    state = state(category = null, isAdministrator = true, canViewAllStatistics = true),
                    onRange = {},
                    onCategory = {},
                    onScope = {},
                )
            }
        }

        composeRule.onNodeWithText("全员统计").assertIsDisplayed()
    }

    @Test
    fun 历史记录超过首屏时显示继续加载提示() {
        composeRule.setContent {
            PlateViewTheme {
                StatisticsScreen(
                    state = state(category = null).copy(historyTotal = 2),
                    onRange = {},
                    onCategory = {},
                    onScope = {},
                )
            }
        }

        composeRule.onNodeWithTag("statistics_history_search").assertIsDisplayed()
        composeRule.onNodeWithTag("statistics_filter_panel").assertIsDisplayed()
        composeRule.onNodeWithTag("statistics_content_list").performScrollToIndex(5)
        composeRule.onNodeWithText("继续下滑加载更早记录").assertIsDisplayed()
    }

    private fun state(
        category: String?,
        isAdministrator: Boolean = false,
        canViewAllStatistics: Boolean = false,
    ) = StatisticsUiState(
        range = StatisticsRange.TODAY,
        category = category,
        scope = StatisticsScope.ME,
        statistics = VehicleStatistics(
            totalQueries = 1,
            distinctPlates = 1,
            activeUsers = 1,
            trend = emptyList(),
            categories = listOf(
                VehicleCategoryPoint("RESIDENT", 4),
                VehicleCategoryPoint("SCENIC_UNIT", 2),
            ),
            topPlates = listOf(
                VehicleTopPlatePoint("新A12345", 6),
                VehicleTopPlatePoint("新A22345", 3),
            ),
        ),
        history = listOf(
            VehicleQueryHistoryItem(1, "新A12345", "RESIDENT", 1_000L),
        ),
        loading = false,
        isAdministrator = isAdministrator,
        canViewAllStatistics = canViewAllStatistics,
    )
}
