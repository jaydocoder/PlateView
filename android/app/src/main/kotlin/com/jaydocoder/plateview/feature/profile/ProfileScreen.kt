package com.jaydocoder.plateview.feature.profile

import com.jaydocoder.plateview.core.navigation.LocalDockContentPadding
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.widget.ImageView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.DashboardCustomize
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.ManageAccounts
import androidx.compose.material.icons.outlined.QueryStats
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.SystemUpdateAlt
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.jaydocoder.plateview.PlateViewDimensions
import com.jaydocoder.plateview.R
import com.jaydocoder.plateview.component.glass.GlassSurface
import com.jaydocoder.plateview.component.glass.GlassDetailInset
import com.jaydocoder.plateview.component.glass.GlassStatusBadge
import com.jaydocoder.plateview.component.glass.LiquidGlassDialog
import com.jaydocoder.plateview.feature.auth.AvatarCacheEntry
import java.io.File

@Composable
fun ProfileRoute(
    onNavigateUp: () -> Unit,
    onOpenAdmin: (() -> Unit)?,
    onOpenStatistics: () -> Unit,
    onCheckForUpdate: () -> Unit,
    onLogout: () -> Unit,
    viewModel: ProfileViewModel = hiltViewModel(),
) {
    val state = viewModel.uiState.collectAsStateWithLifecycle().value
    ProfileScreen(
        state = state,
        onNavigateUp = onNavigateUp,
        onOpenAdmin = onOpenAdmin,
        onOpenStatistics = onOpenStatistics,
        onCheckForUpdate = onCheckForUpdate,
        onLogout = onLogout,
        onUploadAvatar = viewModel::uploadAvatar,
        onDeleteAvatar = viewModel::deleteAvatar,
        onSaveProfile = viewModel::updateProfile,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ProfileScreen(
    state: ProfileUiState,
    onNavigateUp: () -> Unit,
    onOpenAdmin: (() -> Unit)?,
    onCheckForUpdate: () -> Unit,
    onLogout: () -> Unit,
    onUploadAvatar: (Uri) -> Unit,
    onDeleteAvatar: () -> Unit,
    onSaveProfile: (String, String?, String?) -> Unit,
    onOpenStatistics: () -> Unit = {},
) {
    val context = LocalContext.current
    var showAccountSettings by remember { mutableStateOf(false) }
    var showLogoutConfirmation by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(onUploadAvatar) }

    if (showAccountSettings) {
        AccountSettingsScreen(
            username = state.username,
            error = state.error,
            saving = state.saving,
            onNavigateUp = { showAccountSettings = false },
            onSave = onSaveProfile,
        )
        return
    }

    if (showLogoutConfirmation) {
        LogoutConfirmationDialog(
            onDismiss = { showLogoutConfirmation = false },
            onConfirm = {
                showLogoutConfirmation = false
                onLogout()
            },
        )
    }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
        .background(MaterialTheme.colorScheme.background),
        topBar = {
            CenterAlignedTopAppBar(
                modifier = Modifier.testTag("profile_top_bar"),
                title = { Text("我的", modifier = Modifier.testTag("profile_title")) },
                colors = TopAppBarDefaults.centerAlignedTopAppBarColors(
                    containerColor = Color.Transparent,
                ),
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = 20.dp,
                end = 20.dp,
                top = padding.calculateTopPadding() + 12.dp,
                bottom = padding.calculateBottomPadding() + 28.dp + LocalDockContentPadding.current,
            ),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            item {
                ProfileIdentityHeader(
                    state = state,
                    onChooseAvatar = { picker.launch(SUPPORTED_MIME_TYPES) },
                    onDeleteAvatar = onDeleteAvatar,
                    onEditAccount = { showAccountSettings = true },
                )
            }
            item {
                GlassSurface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    elevated = true,
                ) {
                    Column {
                    ProfileActionRow(
                        title = "账号与安全",
                        icon = Icons.Outlined.ManageAccounts,
                        tone = ProfileActionTone.Primary,
                        onClick = { showAccountSettings = true },
                    )
                    onOpenAdmin?.let { openAdmin ->
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                        ProfileActionRow(
                            title = "管理工作台",
                            icon = Icons.Outlined.DashboardCustomize,
                            tone = ProfileActionTone.Secondary,
                            onClick = openAdmin,
                        )
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                    ProfileActionRow(
                        title = "查询统计",
                        icon = Icons.Outlined.QueryStats,
                        onClick = onOpenStatistics,
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                    ProfileActionRow(
                        title = "软件更新",
                        icon = Icons.Outlined.SystemUpdateAlt,
                        tone = ProfileActionTone.Primary,
                        onClick = onCheckForUpdate,
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                    ProfileActionRow(
                        title = "项目源码",
                        icon = Icons.Outlined.Code,
                        tone = ProfileActionTone.Tertiary,
                        onClick = {
                            context.startActivity(
                                android.content.Intent(
                                    android.content.Intent.ACTION_VIEW,
                                    Uri.parse("https://github.com/jaydocoder/PlateView"),
                                ),
                            )
                        },
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                    ProfileActionRow(
                        title = "退出登录",
                        icon = Icons.AutoMirrored.Outlined.Logout,
                        testTag = "profile_logout_action",
                        destructive = true,
                        onClick = { showLogoutConfirmation = true },
                    )
                    }
                }
            }
            state.error?.let { error ->
                item {
                    GlassSurface(
                        modifier = Modifier.fillMaxWidth(),
                        material = com.jaydocoder.plateview.component.glass.GlassMaterial.Tinted,
                        level = com.jaydocoder.plateview.component.glass.GlassSurfaceLevel.Inset,
                        color = MaterialTheme.colorScheme.errorContainer,
                        opacity = 0.36f,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    ) {
                        Text(
                            text = error,
                            modifier = Modifier.padding(16.dp),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ProfileIdentityHeader(
    state: ProfileUiState,
    onChooseAvatar: () -> Unit,
    onDeleteAvatar: () -> Unit,
    onEditAccount: () -> Unit,
) {
    GlassSurface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        elevated = true,
    ) {
        Box {
            Box(
                modifier = Modifier.matchParentSize(),
            ) {
                Image(
                    painter = painterResource(R.drawable.profile_header_mountain_road),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.14f)),
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 14.dp, top = 38.dp, bottom = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(modifier = Modifier.size(88.dp)) {
                AvatarImage(
                    entry = state.avatar,
                    modifier = Modifier
                        .size(82.dp)
                        .align(Alignment.TopStart)
                        .clickable(onClick = onChooseAvatar),
                )
                    IconButton(
                        modifier = Modifier.align(Alignment.BottomEnd),
                        onClick = onChooseAvatar,
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.CameraAlt,
                            contentDescription = "更换头像",
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                Spacer(Modifier.width(14.dp))
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(state.username, style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
                    AssistChip(
                        onClick = {},
                        label = { Text(state.roleLabel) },
                        colors = AssistChipDefaults.assistChipColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            labelColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        ),
                        border = null,
                    )
                    if (state.avatar.file != null) {
                        TextButton(onClick = onDeleteAvatar, contentPadding = PaddingValues(0.dp)) {
                            Text("移除头像")
                        }
                    }
                }
                IconButton(onClick = onEditAccount) {
                    Icon(Icons.Outlined.Edit, contentDescription = "编辑账号资料")
                }
            }
        }
    }
}

@Composable
private fun ProfileActionRow(
    title: String,
    subtitle: String? = null,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onClick: () -> Unit,
    tone: ProfileActionTone = ProfileActionTone.Neutral,
    testTag: String? = null,
    destructive: Boolean = false,
) {
    val palette = profileActionPalette(tone, destructive)
    val contentColor = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 68.dp)
            .then(if (testTag == null) Modifier else Modifier.testTag(testTag))
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GlassSurface(
            shape = RoundedCornerShape(16.dp),
            color = palette.container,
            contentColor = palette.content,
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.padding(11.dp))
        }
        Spacer(Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = contentColor)
            subtitle?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Icon(Icons.Outlined.ChevronRight, contentDescription = null, tint = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outline)
    }
}

private enum class ProfileActionTone {
    Primary,
    Secondary,
    Tertiary,
    Neutral,
}

private data class ProfileActionPalette(
    val container: Color,
    val content: Color,
)

@Composable
private fun profileActionPalette(tone: ProfileActionTone, destructive: Boolean): ProfileActionPalette {
    if (destructive) {
        return ProfileActionPalette(MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.error)
    }
    return when (tone) {
        ProfileActionTone.Primary -> ProfileActionPalette(MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.onPrimaryContainer)
        ProfileActionTone.Secondary -> ProfileActionPalette(MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer)
        ProfileActionTone.Tertiary -> ProfileActionPalette(MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer)
        ProfileActionTone.Neutral -> ProfileActionPalette(MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun LogoutConfirmationDialog(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    LiquidGlassDialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier.padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(PlateViewDimensions.compactSpacing),
        ) {
            Text("退出当前账号？", style = MaterialTheme.typography.titleLarge)
            Text("重新登录后即可继续核验车辆。", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(onClick = onDismiss) { Text("取消") }
                TextButton(
                    onClick = onConfirm,
                    modifier = Modifier.testTag("profile_confirm_logout"),
                ) {
                    Text("退出登录")
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AccountSettingsScreen(
    username: String,
    error: String?,
    saving: Boolean,
    onNavigateUp: () -> Unit,
    onSave: (String, String?, String?) -> Unit,
) {
    var editedUsername by remember(username) { mutableStateOf(username) }
    var currentPassword by remember { mutableStateOf("") }
    var newPassword by remember { mutableStateOf("") }
    var confirmation by remember { mutableStateOf("") }
    val changesPassword = currentPassword.isNotEmpty() || newPassword.isNotEmpty() || confirmation.isNotEmpty()
    val passwordValid = !changesPassword || (
        currentPassword.isNotBlank() && newPassword.isNotBlank() && newPassword == confirmation
    )
    val canSave = !saving && editedUsername.isNotBlank() && passwordValid &&
        (editedUsername.trim() != username || changesPassword)
    BackHandler(onBack = onNavigateUp)
    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text("编辑账号资料") },
                navigationIcon = {
                    IconButton(onClick = onNavigateUp) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "返回我的页面")
                    }
                },
                colors = TopAppBarDefaults.centerAlignedTopAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                ),
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().navigationBarsPadding().imePadding().testTag("profile_editor_list"),
            contentPadding = PaddingValues(
                start = 20.dp,
                end = 20.dp,
                top = padding.calculateTopPadding() + 16.dp,
                bottom = padding.calculateBottomPadding() + 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            error?.let { message ->
                item {
                    Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                }
            }
            item {
                ProfileEditorField(label = "用户名") {
                    GlassDetailInset(modifier = Modifier.fillMaxWidth()) {
                        OutlinedTextField(
                            value = editedUsername,
                            onValueChange = { editedUsername = it },
                            enabled = !saving,
                            singleLine = true,
                            shape = RoundedCornerShape(18.dp),
                            colors = profileEditorTextFieldColors(),
                            modifier = Modifier.fillMaxWidth().testTag("profile_username"),
                        )
                    }
                }
            }
            item {
                Text("密码留空则保持不变", style = MaterialTheme.typography.bodyMedium)
            }
            item {
                ProfileEditorField(label = "当前密码") {
                    PasswordInput(currentPassword, { currentPassword = it }, !saving, "profile_current_password")
                }
            }
            item {
                ProfileEditorField(label = "新密码") {
                    PasswordInput(newPassword, { newPassword = it }, !saving, "profile_new_password")
                }
            }
            item {
                ProfileEditorField(label = "确认新密码") {
                    PasswordInput(confirmation, { confirmation = it }, !saving, "profile_confirm_password")
                }
                if (confirmation.isNotEmpty() && newPassword != confirmation) {
                    Text("两次输入的新密码不一致", color = MaterialTheme.colorScheme.error)
                }
            }
            item {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    Button(
                        onClick = {
                            if (canSave) {
                                onSave(
                                    editedUsername.trim(),
                                    currentPassword.takeIf { changesPassword },
                                    newPassword.takeIf { changesPassword },
                                )
                            }
                        },
                        enabled = canSave,
                        modifier = Modifier.testTag("profile_save"),
                    ) {
                        Text(if (saving) "正在保存…" else "保存并重新登录")
                    }
                }
            }
        }
    }
}

@Composable
private fun ProfileEditorField(label: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        content()
    }
}

@Composable
private fun PasswordInput(
    value: String,
    onValueChange: (String) -> Unit,
    enabled: Boolean = true,
    tag: String = "",
) {
    var visible by remember { mutableStateOf(false) }
    GlassDetailInset(modifier = Modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = enabled,
            singleLine = true,
            visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                IconButton(onClick = { visible = !visible }) {
                    Icon(
                        imageVector = if (visible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                        contentDescription = if (visible) "隐藏密码" else "显示密码",
                    )
                }
            },
            shape = RoundedCornerShape(18.dp),
            colors = profileEditorTextFieldColors(),
            modifier = Modifier.fillMaxWidth().testTag(tag),
        )
    }
}

@Composable
private fun profileEditorTextFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedContainerColor = Color.Transparent,
    unfocusedContainerColor = Color.Transparent,
    focusedBorderColor = Color.Transparent,
    unfocusedBorderColor = Color.Transparent,
)

@Composable
fun AvatarImage(entry: AvatarCacheEntry, modifier: Modifier = Modifier) {
    val file = entry.file
    if (file == null) {
        Image(
            painter = painterResource(R.drawable.ic_plateview_launcher_foreground),
            contentDescription = "用户头像",
            contentScale = ContentScale.Crop,
            modifier = modifier
                .clip(CircleShape),
        )
    } else {
        AndroidView(
            factory = { context ->
                ImageView(context).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    setImageDrawable(ImageDecoder.decodeDrawable(ImageDecoder.createSource(file)))
                }
            },
            update = { imageView -> imageView.setImageDrawable(ImageDecoder.decodeDrawable(ImageDecoder.createSource(file))) },
            modifier = modifier.clip(CircleShape),
        )
    }
}

private val SUPPORTED_MIME_TYPES = arrayOf("image/jpeg", "image/png", "image/webp", "image/gif", "image/bmp")
