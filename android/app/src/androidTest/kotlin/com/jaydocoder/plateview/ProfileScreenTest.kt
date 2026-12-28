package com.jaydocoder.plateview

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.jaydocoder.plateview.feature.auth.AvatarCacheEntry
import com.jaydocoder.plateview.feature.profile.ProfileScreen
import com.jaydocoder.plateview.feature.profile.ProfileUiState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ProfileScreenTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun 两个入口直接进入统一表单且只有一个保存按钮() {
        showEditor()
        composeRule.onNodeWithContentDescription("编辑账号资料").performClick()
        composeRule.onNodeWithText("编辑账号资料").assertIsDisplayed()
        composeRule.onNodeWithTag("profile_save").performScrollTo().assertIsNotEnabled()
        composeRule.onAllNodesWithText("保存并重新登录").assertCountEquals(1)
        composeRule.onNodeWithContentDescription("返回我的页面").performClick()
        composeRule.onNodeWithText("账号与安全").performClick()
        composeRule.onNodeWithText("编辑账号资料").assertIsDisplayed()
        composeRule.onNodeWithTag("profile_username").assertIsDisplayed()
    }

    @Test
    fun 仅改用户名提交空密码() {
        verifySave(changeUsername = true, changePassword = false)
    }

    @Test
    fun 仅改密码保留用户名() {
        verifySave(changeUsername = false, changePassword = true)
    }

    @Test
    fun 同时修改只回调一次并阻止保存中再次提交() {
        verifySave(changeUsername = true, changePassword = true)
    }

    @Test
    fun 密码不完整或确认不一致禁止提交() {
        showEditor()
        composeRule.onNodeWithText("账号与安全").performClick()
        composeRule.onNodeWithTag("profile_new_password").performScrollTo().performTextReplacement("new-fixture")
        composeRule.onNodeWithTag("profile_save").performScrollTo().assertIsNotEnabled()
        composeRule.onNodeWithTag("profile_current_password").performScrollTo().performTextReplacement("old-fixture")
        composeRule.onNodeWithTag("profile_confirm_password").performScrollTo().performTextReplacement("different")
        composeRule.onNodeWithTag("profile_save").performScrollTo().assertIsNotEnabled()
        composeRule.onNodeWithText("两次输入的新密码不一致").assertIsDisplayed()
    }

    private fun verifySave(changeUsername: Boolean, changePassword: Boolean) {
        val state = mutableStateOf(adminState())
        val calls = mutableListOf<Triple<String, String?, String?>>()
        composeRule.setContent {
            PlateViewTheme {
                ProfileScreen(
                    state.value, {}, {}, {}, {}, {}, {},
                    onSaveProfile = { username, current, password ->
                        calls.add(Triple(username, current, password))
                        state.value = state.value.copy(saving = true)
                    },
                )
            }
        }
        composeRule.onNodeWithText("账号与安全").performClick()
        if (changeUsername) {
            composeRule.onNodeWithTag("profile_username").performTextReplacement(" renamed ")
        }
        if (changePassword) {
            composeRule.onNodeWithTag("profile_current_password").performScrollTo().performTextReplacement(" old-fixture ")
            composeRule.onNodeWithTag("profile_new_password").performScrollTo().performTextReplacement(" new-fixture ")
            composeRule.onNodeWithTag("profile_confirm_password").performScrollTo().performTextReplacement(" new-fixture ")
        }
        composeRule.onNodeWithTag("profile_save").performScrollTo().performClick()
        composeRule.onNodeWithTag("profile_save").assertIsNotEnabled().performClick()
        composeRule.runOnIdle {
            assertEquals(listOf(Triple(
                if (changeUsername) "renamed" else "admin",
                if (changePassword) " old-fixture " else null,
                if (changePassword) " new-fixture " else null,
            )), calls)
        }
    }

    private fun showEditor() {
        composeRule.setContent {
            PlateViewTheme {
                ProfileScreen(adminState(), {}, {}, {}, {}, {}, {}, { _, _, _ -> })
            }
        }
    }

    @Test
    fun 退出登录显示独立确认文案() {
        var logoutCalls = 0
        composeRule.setContent {
            PlateViewTheme {
                ProfileScreen(
                    state = adminState(),
                    onNavigateUp = {},
                    onOpenAdmin = {},
                    onCheckForUpdate = {},
                    onLogout = { logoutCalls++ },
                    onUploadAvatar = {},
                    onDeleteAvatar = {},
                    onSaveProfile = { _, _, _ -> },
                )
            }
        }
        composeRule.onNodeWithTag("profile_logout_action").performScrollTo().performClick()
        composeRule.onAllNodesWithText("退出当前账号？").assertCountEquals(1)
        composeRule.onNodeWithTag("profile_confirm_logout").performClick()
        composeRule.runOnIdle { assertEquals(1, logoutCalls) }
    }

    @Test
    fun 系统更新始终显示且触发手动检查() {
        var updateChecks = 0
        composeRule.setContent {
            PlateViewTheme {
                ProfileScreen(
                    state = adminState(),
                    onNavigateUp = {},
                    onOpenAdmin = {},
                    onCheckForUpdate = { updateChecks++ },
                    onLogout = {},
                    onUploadAvatar = {},
                    onDeleteAvatar = {},
                    onSaveProfile = { _, _, _ -> },
                )
            }
        }

        composeRule.onNodeWithText("软件更新").performClick()
        composeRule.runOnIdle { assertEquals(1, updateChecks) }
    }

    @Test
    fun 我的页面使用单一操作列表且不显示分组说明文字() {
        composeRule.setContent {
            PlateViewTheme {
                ProfileScreen(
                    state = adminState(),
                    onNavigateUp = {},
                    onOpenAdmin = {},
                    onCheckForUpdate = {},
                    onLogout = {},
                    onUploadAvatar = {},
                    onDeleteAvatar = {},
                    onSaveProfile = { _, _, _ -> },
                )
            }
        }

        composeRule.onNodeWithTag("profile_top_bar").assertIsDisplayed()
        composeRule.onNodeWithTag("profile_title").assertIsDisplayed()
        composeRule.onNodeWithText("账号与安全").assertIsDisplayed()
        composeRule.onNodeWithText("查询统计").performScrollTo().assertIsDisplayed()
        composeRule.onAllNodesWithText("账户操作").assertCountEquals(0)
        composeRule.onAllNodesWithText("检查并下载最新版本").assertCountEquals(0)
        composeRule.onAllNodesWithText("切换账号").assertCountEquals(0)
    }

    @Test
    fun 账号保存失败保留编辑页和诊断编号并可返回() {
        val state = mutableStateOf(adminState())
        composeRule.setContent {
            PlateViewTheme {
                ProfileScreen(
                    state = state.value, onNavigateUp = {}, onOpenAdmin = {}, onCheckForUpdate = {},
                    onLogout = {}, onUploadAvatar = {}, onDeleteAvatar = {},
                    onSaveProfile = { _, _, _ ->
                        state.value = state.value.copy(error = "无法保存用户名。请重试。\n诊断编号：fixture-201")
                    },
                )
            }
        }
        composeRule.onNodeWithContentDescription("编辑账号资料").performClick()
        composeRule.onNodeWithTag("profile_username").performTextReplacement("renamed")
        composeRule.onNodeWithTag("profile_save").performScrollTo().performClick()
        composeRule.onNodeWithText("编辑账号资料").assertIsDisplayed()
        composeRule.onNodeWithText("诊断编号：fixture-201", substring = true).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithContentDescription("返回我的页面").performClick()
        composeRule.onNodeWithTag("profile_top_bar").assertIsDisplayed()
    }

    private fun adminState() = ProfileUiState(
        username = "admin",
        roleLabel = "管理员",
        avatar = AvatarCacheEntry(null, null, 0L),
    )
}
