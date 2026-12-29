package com.jaydocoder.plateview

import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Home
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.jaydocoder.plateview.component.glass.GlassNavigationBar
import com.jaydocoder.plateview.component.glass.GlassNavigationItem
import com.jaydocoder.plateview.core.navigation.DockAppShortcuts
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class DockAppShortcutsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun 默认隐藏抖音但保留微信() {
        compose.setContent { PlateViewTheme { GlassNavigationBar { DockAppShortcuts() } } }
        compose.onNodeWithTag("glass_navigation_item_抖音").assertDoesNotExist()
        compose.onNodeWithTag("glass_navigation_item_微信").assertIsDisplayed()
    }

    @Test
    fun 未安装时分别提示且保留当前底栏选中项() {
        val apps = listOf("抖音" to "com.ss.android.ugc.aweme", "微信" to "com.tencent.mm")
        assumeTrue(apps.none { (_, name) ->
            try {
                compose.activity.packageManager.getApplicationInfo(name, 0)
                true
            } catch (_: PackageManager.NameNotFoundException) {
                false
            }
        })
        compose.setContent {
            PlateViewTheme {
                GlassNavigationBar {
                    GlassNavigationItem("首页", Icons.Outlined.Home, selected = true) {}
                    DockAppShortcuts(douyinDockEnabled = true)
                }
            }
        }
        apps.forEach { (label, _) ->
            compose.onNodeWithTag("glass_navigation_item_$label").performClick()
            compose.onNodeWithText("未安装$label").assertIsDisplayed()
            compose.onNodeWithText("知道了").performClick()
            compose.onNodeWithTag("glass_navigation_item_首页").assertIsSelected()
        }
    }
}
