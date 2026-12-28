package com.jaydocoder.plateview

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasText
import com.jaydocoder.plateview.feature.profile.ProfileScreen
import com.jaydocoder.plateview.feature.profile.ProfileUiState
import com.jaydocoder.plateview.feature.vehicle.VehicleDetailContent
import com.jaydocoder.plateview.feature.vehicle.VehicleDetailScreen
import com.jaydocoder.plateview.feature.vehicle.VehicleDetailUiState
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import com.jaydocoder.plateview.data.network.AppError
import com.jaydocoder.plateview.data.network.AppErrorKind
import com.jaydocoder.plateview.feature.admin.AdminUiState
import com.jaydocoder.plateview.feature.admin.AdminWorkspaceScreen
import com.jaydocoder.plateview.feature.schedule.ScheduleScreen
import com.jaydocoder.plateview.feature.schedule.ScheduleUiState
import com.jaydocoder.plateview.feature.statistics.StatisticsScreen
import com.jaydocoder.plateview.feature.statistics.StatisticsUiState
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import com.jaydocoder.plateview.feature.auth.AvatarCacheEntry
import com.jaydocoder.plateview.feature.schedule.SchedulePlannerScreen
import com.jaydocoder.plateview.feature.schedule.SchedulePlannerState
import com.jaydocoder.plateview.feature.search.SearchResultState
import com.jaydocoder.plateview.feature.search.SearchScreen
import com.jaydocoder.plateview.feature.search.SearchUiState
import com.jaydocoder.plateview.component.AttachmentViewerDialog
import com.jaydocoder.plateview.domain.update.AppUpdate
import com.jaydocoder.plateview.feature.update.AppUpdateDialog
import com.jaydocoder.plateview.feature.update.UpdateDownloadState
import com.jaydocoder.plateview.feature.workorder.WechatMessageDetailScreen
import com.jaydocoder.plateview.feature.workorder.WechatMessageDetailUiState
import com.jaydocoder.plateview.feature.workorder.WorkOrderDetailScreen
import com.jaydocoder.plateview.feature.workorder.WorkOrderDetailUiState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class AppleErrorAppearanceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun 浅色大字统计错误可读() = verifyStatistics(false)
    @Test fun 深色大字统计错误可读() = verifyStatistics(true)
    @Test fun 浅色大字排班错误可读() = verifySchedule(false)
    @Test fun 深色大字排班错误可读() = verifySchedule(true)
    @Test fun 浅色大字工作台错误可读且可重试() = verifyAdmin(false)
    @Test fun 深色大字工作台错误可读且可重试() = verifyAdmin(true)
    @Test fun 浅色大字车辆详情失败可重试() = verifyVehicle(false)
    @Test fun 深色大字车辆详情失败可重试() = verifyVehicle(true)
    @Test fun 浅色大字个人资料保存错误可见() = verifyProfile(false)
    @Test fun 深色大字个人资料保存错误可见() = verifyProfile(true)
    @Test fun 浅色大字搜索超时可重试() = verifySearch(false)
    @Test fun 深色大字搜索超时可重试() = verifySearch(true)
    @Test fun 浅色大字排班规划错误不误报空态() = verifyPlanner(false)
    @Test fun 深色大字排班规划错误不误报空态() = verifyPlanner(true)
    @Test fun 浅色大字更新下载失败可以重试() = verifyUpdate(false)
    @Test fun 深色大字更新下载失败可以重试() = verifyUpdate(true)
    @Test fun 浅色大字附件长错误仍可重试() = verifyAttachment(false)
    @Test fun 深色大字附件长错误仍可重试() = verifyAttachment(true)
    @Test fun 浅色大字车单保留诊断和重试() = verifyWechatDetail(false, true)
    @Test fun 深色大字车单保留诊断和重试() = verifyWechatDetail(true, true)
    @Test fun 浅色大字无权查看消息不提供重试() = verifyWechatDetail(false, false)
    @Test fun 深色大字无权查看消息不提供重试() = verifyWechatDetail(true, false)

    private fun verifyWechatDetail(dark: Boolean, workOrder: Boolean) {
        val message = if (workOrder) "加载微信车单超时。检查网络后再试。" else "当前账号不能查看这条微信消息。"
        val error = AppError("微信详情", if (workOrder) AppErrorKind.Timeout else AppErrorKind.PermissionDenied,
            "fixture-305", message, workOrder)
        var retries = 0
        var returns = 0
        showLarge(dark) {
            if (workOrder) {
                WorkOrderDetailScreen(WorkOrderDetailUiState(isLoading = false, error = error), { returns++ }, { retries++ }, {}, {}, {})
            } else {
                WechatMessageDetailScreen(WechatMessageDetailUiState(isLoading = false, error = error), { returns++ }, { retries++ }, {}, {}, {})
            }
        }
        compose.onNodeWithText(message).assertIsDisplayed()
        compose.onNodeWithText("诊断编号：fixture-305").assertIsDisplayed()
        if (workOrder) compose.onNodeWithText("重试").performClick()
        else compose.onAllNodesWithText("重试", substring = false).assertCountEquals(0)
        compose.onNodeWithContentDescription("返回").performClick()
        compose.runOnIdle {
            assertEquals(if (workOrder) 1 else 0, retries)
            assertEquals(1, returns)
        }
    }

    private fun verifyUpdate(dark: Boolean) {
        val error = "下载中断。检查网络后再试。"
        val notes = List(15) { "第 ${it + 1} 项：更新车辆查询体验。" }.joinToString("\n")
        var requests = 0
        showLarge(dark) {
            AppUpdateDialog(AppUpdate("0.9.99", notes, "https://example.invalid/test.apk"),
                UpdateDownloadState.Failed(error), onDownload = { requests++ }, onInstall = {}, onDismiss = {})
        }
        compose.onNodeWithText(error).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("重新下载").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, requests) }
    }

    private fun verifyAttachment(dark: Boolean) {
        val error = List(10) { "无法预览附件。请检查文件后重试。" }.joinToString("\n")
        var requests = 0
        showLarge(dark) {
            AttachmentViewerDialog(title = "车辆通行申请及相关资料.pdf", file = null, kind = "PDF", variant = "original", pageCount = 1,
                failureMessage = error, onRetry = { requests++ }, onDismissRequest = {})
        }
        compose.onNodeWithText(error).assertExists()
        compose.onNodeWithText("重试").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, requests) }
    }

    private fun verifySearch(dark: Boolean) {
        val message = "查询超时。检查网络后再试。"
        var retries = 0
        showLarge(dark) {
            SearchScreen(
                uiState = SearchUiState(query = "12345", resultState = SearchResultState.Error(
                    AppError("车辆查询", AppErrorKind.Timeout, "fixture-304", message, true),
                )),
                onQueryChanged = {}, onCandidateSelected = {}, onHistorySelected = {},
                onDeleteHistory = {}, onClearHistory = {}, onRetry = { retries++ },
                avatar = AvatarCacheEntry(null, null, 0L), onOpenProfile = {},
            )
        }
        compose.onNodeWithText(message).assertIsDisplayed()
        compose.onNodeWithText("诊断编号：fixture-304").assertIsDisplayed()
        compose.onNodeWithText("重新查询").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, retries) }
    }

    private fun verifyPlanner(dark: Boolean) {
        val message = "无法加载排班模板。检查网络后再试。"
        showLarge(dark) {
            SchedulePlannerScreen(SchedulePlannerState(loading = false, error = message), {}, {}, {}, {}, {}, {}, { _, _, _ -> }, {})
        }
        compose.onNodeWithText(message).assertIsDisplayed()
        compose.onAllNodesWithText("还没有排班模板", substring = true).assertCountEquals(0)
    }

    private fun verifyVehicle(dark: Boolean) {
        val message = "无法加载车辆详情。检查网络后再试。"
        var retries = 0
        showLarge(dark) {
            VehicleDetailScreen(VehicleDetailUiState(VehicleDetailContent.Error(
                AppError("车辆详情", AppErrorKind.Timeout, "fixture-302", message, true),
            )), onNavigateUp = {}, onRetry = { retries++ })
        }
        compose.onNodeWithText(message).assertIsDisplayed()
        compose.onNodeWithText("诊断编号：fixture-302").assertIsDisplayed()
        compose.onNodeWithText("重试").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, retries) }
    }

    private fun verifyProfile(dark: Boolean) {
        val state = mutableStateOf(ProfileUiState(username = "测试账号", roleLabel = "核验员"))
        val message = "无法保存用户名。请重试。\n诊断编号：fixture-303"
        showLarge(dark) {
            ProfileScreen(
                state = state.value, onNavigateUp = {}, onOpenAdmin = null, onCheckForUpdate = {},
                onLogout = {}, onUploadAvatar = {}, onDeleteAvatar = {},
                onSaveProfile = { _, _, _ -> state.value = state.value.copy(error = message) },
            )
        }
        compose.onNodeWithContentDescription("编辑账号资料").performScrollTo().performClick()
        compose.onNodeWithTag("profile_username").performTextReplacement("新的测试账号")
        compose.onNodeWithTag("profile_editor_list").performScrollToNode(hasTestTag("profile_save"))
        compose.onNodeWithTag("profile_save").performScrollTo().performClick()
        compose.onNodeWithTag("profile_editor_list").performScrollToNode(hasText(message))
        compose.onNodeWithText(message).performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("返回我的页面").assertIsDisplayed()
    }

    private fun verifyStatistics(dark: Boolean) {
        val message = "无法加载查询统计。检查网络后再试。"
        showLarge(dark) {
            StatisticsScreen(StatisticsUiState(loading = false, error = message), {}, {}, {})
        }
        compose.onNodeWithText(message).assertIsDisplayed()
    }

    private fun verifySchedule(dark: Boolean) {
        val message = "无法加载排班。检查网络后再试。"
        showLarge(dark) {
            ScheduleScreen(ScheduleUiState(loading = false, error = message), {}, {}, {}, {})
        }
        compose.onNodeWithText(message).assertIsDisplayed()
    }

    private fun verifyAdmin(dark: Boolean) {
        val message = "无法加载管理工作台。检查网络后再试。"
        var retries = 0
        showLarge(dark) {
            AdminWorkspaceScreen(
                uiState = AdminUiState(isLoading = false, failure = AppError(
                    operation = "管理工作台", kind = AppErrorKind.Timeout,
                    requestId = "fixture-301", message = message, retryable = true,
                )),
                onNavigateUp = {}, onTabSelected = {}, onRefresh = { retries++ },
                onCreateVehicle = {}, onEditVehicle = {}, onVehicleEditorChanged = {},
                onDismissVehicleEditor = {}, onSaveVehicle = {}, onCreateUser = {}, onEditUser = {},
                onUserEditorChanged = {}, onDismissUserEditor = {}, onSaveUser = {}, onChooseImport = {},
                onOpenImportBatch = {}, onDismissImportBatch = {}, onImportResolution = { _, _ -> },
                onPublishImport = {}, onRollbackImport = {},
            )
        }
        compose.onNodeWithText(message).assertIsDisplayed()
        compose.onNodeWithText("诊断编号：fixture-301").assertIsDisplayed()
        compose.onNodeWithText("重试", substring = false).assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, retries) }
    }

    private fun showLarge(dark: Boolean, content: @Composable () -> Unit) {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                PlateViewTheme(useDarkTheme = dark, content = content)
            }
        }
    }
}
