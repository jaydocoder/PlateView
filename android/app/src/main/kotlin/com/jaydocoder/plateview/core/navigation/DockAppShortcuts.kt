package com.jaydocoder.plateview.core.navigation

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.pm.PackageManager
import androidx.compose.foundation.layout.RowScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import com.jaydocoder.plateview.component.glass.GlassNavigationItem

private enum class DockApp(val label: String, val packageName: String, val icon: ImageVector) {
    Douyin("抖音", "com.ss.android.ugc.aweme", Icons.Outlined.MusicNote),
    Wechat("微信", "com.tencent.mm", Icons.Outlined.ChatBubbleOutline),
}

@Composable
internal fun RowScope.DockAppShortcuts(douyinDockEnabled: Boolean = false) {
    val context = LocalContext.current
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    DockApp.entries.filter { it != DockApp.Douyin || douyinDockEnabled }.forEach { app ->
        GlassNavigationItem(app.label, app.icon, selected = false, isShortcut = true) {
            error = openDockApp(context, app)
        }
    }
    error?.let { message ->
        AlertDialog(
            onDismissRequest = { error = null },
            title = { Text(message) },
            confirmButton = { TextButton(onClick = { error = null }) { Text("知道了") } },
        )
    }
}

private fun openDockApp(context: Context, app: DockApp): String? {
    val cannotOpen = "暂时无法打开${app.label}"
    return try {
        val manager = context.packageManager
        val intent = manager.getLaunchIntentForPackage(app.packageName)
        if (intent != null) {
            context.startActivity(intent)
            null
        } else {
            manager.getApplicationInfo(app.packageName, PackageManager.MATCH_DISABLED_COMPONENTS)
            cannotOpen
        }
    } catch (_: PackageManager.NameNotFoundException) {
        "未安装${app.label}"
    } catch (_: ActivityNotFoundException) {
        cannotOpen
    } catch (_: SecurityException) {
        cannotOpen
    }
}
