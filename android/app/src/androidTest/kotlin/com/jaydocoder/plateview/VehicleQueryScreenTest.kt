package com.jaydocoder.plateview

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.jaydocoder.plateview.domain.history.SearchHistoryItem
import com.jaydocoder.plateview.domain.vehicle.LongTermProfile
import com.jaydocoder.plateview.domain.vehicle.ResidentProfile
import com.jaydocoder.plateview.domain.vehicle.VehicleCandidate
import com.jaydocoder.plateview.domain.vehicle.VehicleDetail
import com.jaydocoder.plateview.domain.workorder.WorkOrder
import com.jaydocoder.plateview.domain.workorder.WechatMessage
import com.jaydocoder.plateview.feature.auth.AvatarCacheEntry
import com.jaydocoder.plateview.feature.search.SearchScreen
import com.jaydocoder.plateview.feature.search.SearchUiState
import com.jaydocoder.plateview.feature.vehicle.VehicleDetailContent
import com.jaydocoder.plateview.feature.vehicle.VehicleDetailScreen
import com.jaydocoder.plateview.feature.vehicle.VehicleDetailUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class VehicleQueryScreenTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun 首页搜索输入时不同分组使用相同数字ID不会闪退() {
        val state = mutableStateOf(
            SearchUiState(
                candidates = listOf(VehicleCandidate(1, "新A12345", "RESIDENT", "村民车辆")),
                workOrderCandidates = listOf(
                    WorkOrder(
                        id = 1,
                        orderNumber = "0920014",
                        rawPlate = "新A12345",
                        normalizedPlate = "新A12345",
                        vehicleType = null,
                        declaredPeople = null,
                        rawValidTime = null,
                        location = null,
                        verificationMethod = null,
                        reason = null,
                        remarks = null,
                        status = "ACTIVE",
                        parseQuality = "HIGH",
                        catalogRevision = 1,
                        rawContent = "新A12345",
                        sentAt = "2026-10-19T12:00:00Z",
                        sourceKey = "group-1",
                        sourceName = "测试群",
                        senderUsername = null,
                        senderDisplay = "测试发送者",
                        senderGroupNickname = null,
                        people = emptyList(),
                        images = emptyList(),
                        orderYear = 2026,
                    ),
                ),
                wechatMessages = listOf(
                    WechatMessage(
                        id = 1,
                        businessType = "OTHER",
                        rawContent = "新A12345 测试消息",
                        matchedSnippet = "新A12345",
                        sentAt = "2026-10-19T12:00:00Z",
                        sourceKey = "group-1",
                        sourceName = "测试群",
                        senderUsername = null,
                        senderDisplay = "测试发送者",
                        senderGroupNickname = null,
                        displayName = "测试发送者",
                        plateNumbers = listOf("新A12345"),
                        attachments = emptyList(),
                    ),
                ),
                history = listOf(
                    SearchHistoryItem(1, 1, "新A12345", "RESIDENT", "村民车辆", 0L),
                ),
            ),
        )

        composeRule.setContent {
            PlateViewTheme {
                SearchScreen(
                    uiState = state.value,
                    onQueryChanged = { state.value = state.value.copy(query = it) },
                    onCandidateSelected = {},
                    onWorkOrderSelected = {},
                    onWechatMessageSelected = {},
                    onHistorySelected = {},
                    onDeleteHistory = {},
                    onClearHistory = {},
                    onRetry = {},
                    avatar = AvatarCacheEntry(null, null, 0L),
                    onOpenProfile = {},
                )
            }
        }

        composeRule.onNodeWithTag("search_input").performTextInput("新")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("search_result_list").performScrollToIndex(8)

        composeRule.onNodeWithText("历史查询").assertExists()
        composeRule.onNodeWithTag("search_result_list").performScrollToIndex(2)
        composeRule.onNodeWithTag("candidate_1").assertIsDisplayed()
    }

    @Test
    fun 搜索框不显示占位说明文字() {
        var profileOpenCalls = 0
        composeRule.setContent {
            PlateViewTheme {
                SearchScreen(
                    uiState = SearchUiState(),
                    onQueryChanged = {},
                    onCandidateSelected = {},
                    onHistorySelected = {},
                    onDeleteHistory = {},
                    onClearHistory = {},
                    onRetry = {},
                    avatar = AvatarCacheEntry(null, null, 0L),
                    onOpenProfile = { profileOpenCalls++ },
                )
            }
        }

        composeRule.onNodeWithTag("search_top_bar").assertIsDisplayed()
        composeRule.onNodeWithTag("search_title_group").assertIsDisplayed()
        composeRule.onNodeWithText("车辆核验").assertIsDisplayed()
        composeRule.onAllNodesWithText("车牌、姓名、单位或备注").assertCountEquals(0)
        composeRule.onNodeWithTag("search_profile_avatar").performClick()
        composeRule.runOnIdle { assertEquals(1, profileOpenCalls) }
    }

    @Test
    fun 候选仅展示车牌和车辆所属类型并支持点击进入详情() {
        val candidate = VehicleCandidate(101, "新A12345", "RESIDENT", "村民车辆")
        var selectedVehicleId: Long? = null

        composeRule.setContent {
            PlateViewTheme {
                SearchScreen(
                    uiState = SearchUiState(candidates = listOf(candidate)),
                    onQueryChanged = {},
                    onCandidateSelected = { selectedVehicleId = it.id },
                    onHistorySelected = {},
                    onDeleteHistory = {},
                    onClearHistory = {},
                    onRetry = {},
                    avatar = AvatarCacheEntry(null, null, 0L),
                    onOpenProfile = {},
                )
            }
        }

        composeRule.onAllNodesWithTag("search_input").assertCountEquals(1)
        composeRule.onAllNodesWithTag("vehicle_plate_badge", useUnmergedTree = true).assertCountEquals(1)
        composeRule.onAllNodesWithText("新A·12345").assertCountEquals(1)
        composeRule.onAllNodesWithText("村民车辆").assertCountEquals(1)
        composeRule.onNodeWithTag("candidate_101").performClick()

        assertEquals(101L, selectedVehicleId)
    }

    @Test
    fun 首页候选按档案号牌颜色展示黄色车牌() {
        val candidate = VehicleCandidate(
            id = 101,
            plateNumber = "新A12345",
            category = "RESIDENT",
            categoryLabel = "村民车辆",
            plateColor = "黄色",
        )

        composeRule.setContent {
            PlateViewTheme {
                SearchScreen(
                    uiState = SearchUiState(candidates = listOf(candidate)),
                    onQueryChanged = {},
                    onCandidateSelected = {},
                    onHistorySelected = {},
                    onDeleteHistory = {},
                    onClearHistory = {},
                    onRetry = {},
                    avatar = AvatarCacheEntry(null, null, 0L),
                    onOpenProfile = {},
                )
            }
        }

        composeRule.onNodeWithContentDescription("黄色号牌", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun 搜索输入不为空时可快速清空并隐藏清空按钮() {
        val query = mutableStateOf("新A12345")

        composeRule.setContent {
            val currentQuery = remember { query }
            PlateViewTheme {
                SearchScreen(
                    uiState = SearchUiState(query = currentQuery.value),
                    onQueryChanged = { currentQuery.value = it },
                    onCandidateSelected = {},
                    onHistorySelected = {},
                    onDeleteHistory = {},
                    onClearHistory = {},
                    onRetry = {},
                    avatar = AvatarCacheEntry(null, null, 0L),
                    onOpenProfile = {},
                )
            }
        }

        composeRule.onNodeWithTag("search_clear_action").assertIsDisplayed().performClick()

        composeRule.runOnIdle { assertEquals("", query.value) }
        composeRule.onAllNodesWithTag("search_clear_action").assertCountEquals(0)
    }

    @Test
    fun 候选列表展示六类车辆类别与其他长期车辆单位名称() {
        val candidates = listOf(
            VehicleCandidate(101, "新A12345", "RESIDENT", "村民车辆"),
            VehicleCandidate(102, "新A12346", "SCENIC_UNIT", "驻景区单位车辆"),
            VehicleCandidate(103, "新A12347", "SCENIC_ENTERPRISE", "驻景区企业车辆"),
            VehicleCandidate(104, "新A12348", "CADRE", "干部车辆"),
            VehicleCandidate(105, "新A12349", "KANAS_TOURISM_DEVELOPMENT", "喀旅公司车辆"),
            VehicleCandidate(106, "新A12350", "OTHER_LONG_TERM", "其他长期通行车辆", "内部维护单位"),
        )

        composeRule.setContent {
            PlateViewTheme {
                SearchScreen(
                    uiState = SearchUiState(candidates = candidates),
                    onQueryChanged = {},
                    onCandidateSelected = {},
                    onHistorySelected = {},
                    onDeleteHistory = {},
                    onClearHistory = {},
                    onRetry = {},
                    avatar = AvatarCacheEntry(null, null, 0L),
                    onOpenProfile = {},
                )
            }
        }

        candidates.forEach { candidate ->
            val index = candidates.indexOf(candidate) + 2
            composeRule.onNodeWithTag("search_result_list").performScrollToIndex(index)
            composeRule.onNodeWithText(candidate.categoryLabel).assertIsDisplayed()
        }
        composeRule.onNodeWithText("单位名称：内部维护单位").assertIsDisplayed()
    }

    @Test
    fun 严查车辆仍可展示并给出黄色警戒提示() {
        val candidate = VehicleCandidate(107, "新A12351", "CADRE", "干部车辆", status = "STRICT_CHECK")

        composeRule.setContent {
            PlateViewTheme {
                SearchScreen(
                    uiState = SearchUiState(candidates = listOf(candidate)),
                    onQueryChanged = {},
                    onCandidateSelected = {},
                    onHistorySelected = {},
                    onDeleteHistory = {},
                    onClearHistory = {},
                    onRetry = {},
                    avatar = AvatarCacheEntry(null, null, 0L),
                    onOpenProfile = {},
                )
            }
        }

        composeRule.onNodeWithTag("candidate_107").assertIsDisplayed()
        composeRule.onNodeWithText("严查").assertIsDisplayed()
    }

    @Test
    fun 无权限的其他长期风险车辆显示候选但不可点击详情() {
        var selectedCount = 0
        val candidate = VehicleCandidate(
            id = 108,
            plateNumber = "新H12345",
            category = "OTHER_LONG_TERM",
            categoryLabel = "其他长期通行车辆",
            status = "BLACKLISTED",
            detailAccessible = false,
        )

        composeRule.setContent {
            PlateViewTheme {
                SearchScreen(
                    uiState = SearchUiState(candidates = listOf(candidate)),
                    onQueryChanged = {},
                    onCandidateSelected = { selectedCount++ },
                    onHistorySelected = {},
                    onDeleteHistory = {},
                    onClearHistory = {},
                    onRetry = {},
                    avatar = AvatarCacheEntry(null, null, 0L),
                    onOpenProfile = {},
                )
            }
        }

        composeRule.onNodeWithTag("candidate_108").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithText("已拉黑").assertIsDisplayed()
        composeRule.onAllNodesWithContentDescription("查看车辆详情").assertCountEquals(0)
        composeRule.runOnIdle { assertEquals(0, selectedCount) }
    }

    @Test
    fun 详情页显示村民核验字段() {
        val vehicle = VehicleDetail(
            id = 101,
            plateNumber = "新A12345",
            normalizedPlate = "新A12345",
            category = "RESIDENT",
            categoryLabel = "村民车辆",
            vehicleType = "小型汽车",
            status = "ACTIVE",
            attributes = emptyList(),
            residentProfile = ResidentProfile(
                ownerName = "测试姓名",
                identityCardNumber = "测试证件号",
                contactPhone = "测试联系方式",
                remarks = "测试备注",
            ),
            longTermProfile = null,
        )

        composeRule.setContent {
            PlateViewTheme {
                VehicleDetailScreen(
                    uiState = VehicleDetailUiState(VehicleDetailContent.Data(vehicle)),
                    onNavigateUp = {},
                    onRetry = {},
                )
            }
        }

        composeRule.onNodeWithText("村民核验信息").assertIsDisplayed()
        composeRule.onAllNodesWithText("数据已确认", substring = true).assertCountEquals(0)
        composeRule.onAllNodesWithText("核验就绪").assertCountEquals(0)
        composeRule.onNodeWithTag("vehicle_detail_identity_banner").assertIsDisplayed()
        composeRule.onNodeWithTag("vehicle_detail_identity_glass_panel").assertIsDisplayed()
        composeRule.onNodeWithTag("vehicle_detail_section_村民核验信息").assertIsDisplayed()
        assertDetailFieldInset("村民核验信息", "身份证号")
        composeRule.onNodeWithContentDescription("景区道路插画").assertIsDisplayed()
        val imageBounds = composeRule.onNodeWithContentDescription("景区道路插画").getUnclippedBoundsInRoot()
        val panelBounds = composeRule.onNodeWithTag("vehicle_detail_identity_glass_panel").getUnclippedBoundsInRoot()
        assertTrue("车牌面板应叠在风景图内", panelBounds.top > imageBounds.top && panelBounds.bottom <= imageBounds.bottom)
        assertTrue("车牌面板右侧应露出风景", panelBounds.right < imageBounds.right)
        composeRule.onAllNodesWithTag("vehicle_plate_badge", useUnmergedTree = true).assertCountEquals(1)
        composeRule.onNodeWithText("测试姓名").assertIsDisplayed()
        composeRule.onNodeWithText("测试证件号").assertIsDisplayed()
    }

    @Test
    fun 详情横幅按档案号牌颜色展示黄色车牌() {
        val vehicle = VehicleDetail(
            id = 101,
            plateNumber = "新A12345",
            normalizedPlate = "新A12345",
            category = "RESIDENT",
            categoryLabel = "村民车辆",
            vehicleType = "小型汽车",
            status = "ACTIVE",
            attributes = listOf(com.jaydocoder.plateview.domain.vehicle.VehicleAttribute("号牌颜色", "黄色")),
            residentProfile = null,
            longTermProfile = null,
        )

        composeRule.setContent {
            PlateViewTheme {
                VehicleDetailScreen(
                    uiState = VehicleDetailUiState(VehicleDetailContent.Data(vehicle)),
                    onNavigateUp = {},
                    onRetry = {},
                )
            }
        }

        composeRule.onNodeWithContentDescription("黄色号牌", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("vehicle_detail_field_号牌颜色").assertIsDisplayed()
        assertDetailFieldInset("车辆信息", "号牌颜色")
        composeRule.onAllNodesWithText("黄色").assertCountEquals(1)
    }

    @Test
    fun 详情页对缺失村民核验字段显示未填写() {
        val vehicle = VehicleDetail(
            id = 102,
            plateNumber = "新A12346",
            normalizedPlate = "新A12346",
            category = "RESIDENT",
            categoryLabel = "村民车辆",
            vehicleType = null,
            status = "ACTIVE",
            attributes = emptyList(),
            residentProfile = ResidentProfile(
                ownerName = null,
                identityCardNumber = null,
                contactPhone = null,
                remarks = null,
            ),
            longTermProfile = null,
        )

        composeRule.setContent {
            PlateViewTheme {
                VehicleDetailScreen(
                    uiState = VehicleDetailUiState(VehicleDetailContent.Data(vehicle)),
                    onNavigateUp = {},
                    onRetry = {},
                )
            }
        }

        composeRule.onAllNodesWithText("未填写").assertCountEquals(2)
    }

    @Test
    fun 字体放大时身份证号在同一行完整显示() {
        val identityCardNumber = "654321199410183210"
        val vehicle = VehicleDetail(
            id = 109,
            plateNumber = "新A12348",
            normalizedPlate = "新A12348",
            category = "RESIDENT",
            categoryLabel = "村民车辆",
            vehicleType = null,
            status = "ACTIVE",
            attributes = emptyList(),
            residentProfile = ResidentProfile(
                ownerName = "测试姓名",
                identityCardNumber = identityCardNumber,
                contactPhone = null,
                remarks = null,
            ),
            longTermProfile = null,
        )

        composeRule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(density = 1f, fontScale = 1.5f)) {
                PlateViewTheme {
                    VehicleDetailScreen(
                        uiState = VehicleDetailUiState(VehicleDetailContent.Data(vehicle)),
                        onNavigateUp = {},
                        onRetry = {},
                    )
                }
            }
        }

        composeRule.onNodeWithTag("vehicle_detail_field_身份证号").assertIsDisplayed()
        composeRule.onNodeWithText("身份证号").assertIsDisplayed()
        composeRule.onNodeWithText(identityCardNumber).assertIsDisplayed()
    }

    @Test
    fun 详情页完整显示长期车辆长字段() {
        val longRemarks = "黄色皮卡，车身喷燃气设备标识，需保持长期通行资格"
        val passageDetails = "车辆用途：应急抢险车辆为燃气用户检查、维护燃气设备；通行区域：喀纳斯、禾木、白哈巴"
        val vehicle = VehicleDetail(
            id = 108,
            plateNumber = "新HC0C21",
            normalizedPlate = "新HC0C21",
            category = "SCENIC_ENTERPRISE",
            categoryLabel = "驻景区企业车辆",
            vehicleType = "皮卡",
            status = "ACTIVE",
            attributes = emptyList(),
            residentProfile = null,
            longTermProfile = LongTermProfile(
                organizationName = "测试单位",
                passHolder = "测试通行人员",
                passageDetails = passageDetails,
                remarks = longRemarks,
            ),
        )

        composeRule.setContent {
            PlateViewTheme {
                VehicleDetailScreen(
                    uiState = VehicleDetailUiState(VehicleDetailContent.Data(vehicle)),
                    onNavigateUp = {},
                    onRetry = {},
                )
            }
        }
        assertDetailFieldInset("长期车辆通行信息", "单位名称")

        composeRule.onNodeWithText(passageDetails).assertIsDisplayed()
        composeRule.onNodeWithText(longRemarks).assertIsDisplayed()
        composeRule.onNodeWithTag("vehicle_detail_field_通行说明").assertHeightIsAtLeast(100.dp)
        composeRule.onNodeWithTag("vehicle_detail_top_bar").assertIsDisplayed()
    }

    private fun assertDetailFieldInset(title: String, label: String) {
        val section = composeRule.onNodeWithTag("vehicle_detail_section_$title").getUnclippedBoundsInRoot()
        val field = composeRule.onNodeWithTag("vehicle_detail_field_$label").getUnclippedBoundsInRoot()
        assertTrue(
            "$title 的字段左右应各留约 16dp",
            field.left - section.left in 15.dp..17.dp && section.right - field.right in 15.dp..17.dp,
        )
    }

    @Test
    fun 停用车辆详情显示通行资格限制() {
        val vehicle = VehicleDetail(
            id = 103,
            plateNumber = "新A12347",
            normalizedPlate = "新A12347",
            category = "CADRE",
            categoryLabel = "干部车辆",
            vehicleType = null,
            status = "INACTIVE",
            attributes = emptyList(),
            residentProfile = null,
            longTermProfile = null,
        )

        composeRule.setContent {
            PlateViewTheme {
                VehicleDetailScreen(
                    uiState = VehicleDetailUiState(VehicleDetailContent.Data(vehicle)),
                    onNavigateUp = {},
                    onRetry = {},
                )
            }
        }

        composeRule.onNodeWithText("该车辆档案已失效，不具备有效通行核验资格").assertIsDisplayed()
    }

    @Test
    fun 严查车辆详情提示核实三证合一和人员信息() {
        val vehicle = VehicleDetail(
            id = 104,
            plateNumber = "新A12348",
            normalizedPlate = "新A12348",
            category = "CADRE",
            categoryLabel = "干部车辆",
            vehicleType = null,
            status = "STRICT_CHECK",
            attributes = emptyList(),
            residentProfile = null,
            longTermProfile = null,
        )

        composeRule.setContent {
            PlateViewTheme {
                VehicleDetailScreen(
                    uiState = VehicleDetailUiState(VehicleDetailContent.Data(vehicle)),
                    onNavigateUp = {},
                    onRetry = {},
                )
            }
        }

        composeRule.onNodeWithText("严查").assertIsDisplayed()
        composeRule.onNodeWithText("该车辆需严查：请核实三证合一、车辆信息与驾驶人员信息后再放行。")
            .assertIsDisplayed()
    }

    @Test
    fun 历史记录显示后支持清空命令() {
        var clearCalled = false
        val history = SearchHistoryItem(
            id = 1,
            vehicleId = 101,
            plateNumber = "新A12345",
            category = "RESIDENT",
            categoryLabel = "村民车辆",
            searchedAtEpochMillis = 0L,
        )

        composeRule.setContent {
            PlateViewTheme {
                SearchScreen(
                    uiState = SearchUiState(history = listOf(history)),
                    onQueryChanged = {},
                    onCandidateSelected = {},
                    onHistorySelected = {},
                    onDeleteHistory = {},
                    onClearHistory = { clearCalled = true },
                    onRetry = {},
                    avatar = AvatarCacheEntry(null, null, 0L),
                    onOpenProfile = {},
                )
            }
        }

        composeRule.onNodeWithText("历史查询").assertIsDisplayed()
        composeRule.onNodeWithText("清空").performClick()

        assertEquals(true, clearCalled)
    }
}
