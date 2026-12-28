package com.jaydocoder.plateview.feature.search

import com.jaydocoder.plateview.core.navigation.LocalDockContentPadding
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.Image
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.jaydocoder.plateview.PlateViewDimensions
import com.jaydocoder.plateview.R
import com.jaydocoder.plateview.component.InactiveVehicleStatusBadge
import com.jaydocoder.plateview.component.VehiclePlateBadge
import com.jaydocoder.plateview.component.rememberCurrentBeijingTime
import com.jaydocoder.plateview.component.glass.GlassMaterial
import com.jaydocoder.plateview.component.glass.GlassSurface
import com.jaydocoder.plateview.component.glass.LiquidGlassInput
import com.jaydocoder.plateview.domain.history.SearchHistoryItem
import com.jaydocoder.plateview.domain.vehicle.VehicleCandidate
import com.jaydocoder.plateview.domain.vehicle.formatPlateForDisplay
import com.jaydocoder.plateview.domain.workorder.WorkOrder
import com.jaydocoder.plateview.domain.workorder.WechatMessage
import com.jaydocoder.plateview.domain.workorder.WorkOrderPassageState
import com.jaydocoder.plateview.domain.workorder.displayLabel
import com.jaydocoder.plateview.domain.workorder.extractWorkOrderPassageTimeRemark
import com.jaydocoder.plateview.domain.workorder.resolveWorkOrderPassageState
import com.jaydocoder.plateview.domain.workorder.resolveWechatMessagePassageState
import com.jaydocoder.plateview.domain.workorder.resolvedSenderName
import com.jaydocoder.plateview.domain.workorder.selectWorkOrderCandidatePlate
import com.jaydocoder.plateview.domain.workorder.selectWechatMessageCandidatePlate
import com.jaydocoder.plateview.feature.auth.AvatarViewModel
import com.jaydocoder.plateview.feature.auth.WechatSyncHealth
import com.jaydocoder.plateview.feature.profile.AvatarImage
import java.text.DateFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date

@Composable
fun SearchRoute(
    onNavigateToVehicle: (Long) -> Unit,
    onNavigateToWorkOrder: (Long, String) -> Unit,
    onNavigateToWechatMessage: (Long) -> Unit,
    onNavigateToProfile: () -> Unit,
    onScreenVisible: () -> Unit = {},
    onScreenHidden: () -> Unit = {},
    viewModel: SearchViewModel = hiltViewModel(),
    avatarViewModel: AvatarViewModel = hiltViewModel(),
) {
    val uiState = viewModel.uiState.collectAsStateWithLifecycle().value
    val avatarState = avatarViewModel.uiState.collectAsStateWithLifecycle().value
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(Unit) {
        onScreenVisible()
        onDispose(onScreenHidden)
    }

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is SearchEvent.OpenVehicle -> onNavigateToVehicle(event.vehicleId)
                is SearchEvent.OpenWorkOrder -> onNavigateToWorkOrder(event.recordId, event.query)
                is SearchEvent.OpenWechatMessage -> onNavigateToWechatMessage(event.messageId)
            }
        }
    }
    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.onAppForeground()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    SearchScreen(
        uiState = uiState,
        onQueryChanged = viewModel::updateQuery,
        onCandidateSelected = viewModel::selectCandidate,
        onWorkOrderSelected = viewModel::selectWorkOrder,
        onWechatMessageSelected = viewModel::selectWechatMessage,
        onHistorySelected = viewModel::selectHistory,
        onDeleteHistory = viewModel::deleteHistory,
        onClearHistory = viewModel::clearHistory,
        onRetry = viewModel::retrySearch,
        avatar = avatarState.entry,
        onOpenProfile = onNavigateToProfile,
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun SearchScreen(
    uiState: SearchUiState,
    onQueryChanged: (String) -> Unit,
    onCandidateSelected: (VehicleCandidate) -> Unit,
    onWorkOrderSelected: (WorkOrder) -> Unit = {},
    onWechatMessageSelected: (WechatMessage) -> Unit = {},
    onHistorySelected: (SearchHistoryItem) -> Unit,
    onDeleteHistory: (Long) -> Unit,
    onClearHistory: () -> Unit,
    onRetry: () -> Unit,
    avatar: com.jaydocoder.plateview.feature.auth.AvatarCacheEntry,
    onOpenProfile: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Scaffold(
        modifier = modifier,
        topBar = {
            CenterAlignedTopAppBar(
                modifier = Modifier.testTag("search_top_bar"),
                title = {
                    Row(
                        modifier = Modifier.testTag("search_title_group"),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(
                            onClick = onOpenProfile,
                            modifier = Modifier.testTag("search_profile_avatar"),
                        ) {
                            AvatarImage(
                                avatar,
                                Modifier
                                    .size(34.dp)
                                    .clip(CircleShape),
                            )
                        }
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "车辆核验",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Transparent,
                ),
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .padding(innerPadding),
        ) {
            SearchBar(
                query = uiState.query,
                onQueryChanged = onQueryChanged,
                modifier = Modifier.padding(
                    horizontal = PlateViewDimensions.pageHorizontal,
                    vertical = PlateViewDimensions.pageVertical,
                ),
            )

            LazyColumn(
                modifier = Modifier.weight(1f).testTag("search_result_list"),
                contentPadding = PaddingValues(
                    start = PlateViewDimensions.pageHorizontal,
                    end = PlateViewDimensions.pageHorizontal,
                    bottom = PlateViewDimensions.pageVertical + LocalDockContentPadding.current,
                ),
                verticalArrangement = Arrangement.spacedBy(PlateViewDimensions.itemSpacing),
            ) {
            item(key = "search_feedback") {
                SearchFeedback(
                    resultState = uiState.resultState,
                    onRetry = onRetry,
                )
            }

            if (uiState.candidates.isNotEmpty() || uiState.vehicleSectionState is SearchSectionState.Loading || uiState.vehicleSectionState is SearchSectionState.Error) {
                stickyHeader(key = "candidate_heading") {
                    SearchStickyHeader(
                        title = stringResource(R.string.search_candidates_title),
                        state = uiState.vehicleSectionState,
                        count = uiState.candidates.size,
                        testTag = "search_section_header_vehicle",
                    )
                }
                items(
                    items = uiState.candidates,
                    key = { candidate -> "vehicle_${candidate.id}" },
                    contentType = { "vehicle_candidate" },
                ) { candidate ->
                    VehicleCandidateRow(
                        candidate = candidate,
                        freshnessLabel = if (uiState.dataConfirmed) "核验就绪" else uiState.freshnessLabel,
                        onSelected = onCandidateSelected,
                    )
                }
            }

            if (uiState.workOrderCandidates.isNotEmpty() || uiState.workOrderSectionState is SearchSectionState.Loading || uiState.workOrderSectionState is SearchSectionState.Error) {
                stickyHeader(key = "work_order_heading") {
                    SearchStickyHeader(
                        title = "微信车单",
                        state = uiState.workOrderSectionState,
                        count = uiState.workOrderCandidates.size,
                        testTag = "search_section_header_work_order",
                        health = uiState.wechatSyncHealth,
                    )
                }
                items(
                    items = uiState.workOrderCandidates,
                    key = { candidate -> "work_order_${candidate.id}" },
                    contentType = { "work_order_candidate" },
                ) { candidate ->
                    WorkOrderCandidateRow(candidate, uiState.query, onWorkOrderSelected)
                }
            }

            if (uiState.wechatMessages.isNotEmpty() || uiState.wechatMessageSectionState is SearchSectionState.Loading || uiState.wechatMessageSectionState is SearchSectionState.Error) {
                stickyHeader(key = "wechat_message_heading") {
                    SearchStickyHeader(
                        title = "聊天记录",
                        state = uiState.wechatMessageSectionState,
                        count = uiState.wechatMessages.size,
                        testTag = "search_section_header_wechat_message",
                        health = uiState.wechatSyncHealth,
                    )
                }
                items(
                    items = uiState.wechatMessages,
                    key = { message -> "wechat_message_${message.id}" },
                    contentType = { "wechat_message_candidate" },
                ) { message ->
                    WechatMessageCandidateRow(message, uiState.query, onWechatMessageSelected)
                }
            }

            if (uiState.history.isNotEmpty()) {
                stickyHeader(key = "history_heading") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.background)
                            .padding(top = PlateViewDimensions.sectionSpacing),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        SectionTitle(
                            text = stringResource(R.string.search_history_title),
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = onClearHistory) {
                            Text(
                                text = stringResource(R.string.search_history_clear),
                                color = MaterialTheme.colorScheme.outline
                            )
                        }
                    }
                }
                items(
                    items = uiState.history,
                    key = { item -> "history_${item.id}" },
                    contentType = { "search_history" },
                ) { item ->
                    SearchHistoryRow(
                        item = item,
                        onSelected = onHistorySelected,
                        onDelete = onDeleteHistory,
                    )
                }
            }
            }
        }
    }
}

@Composable
private fun SearchStickyHeader(
    title: String,
    state: SearchSectionState,
    count: Int,
    testTag: String,
    health: WechatSyncHealth? = null,
) {
    Surface(
        modifier = Modifier.fillMaxWidth().testTag(testTag),
        color = MaterialTheme.colorScheme.background,
    ) {
        if (LocalDensity.current.fontScale >= 1.3f) {
            Column(
                Modifier.fillMaxWidth().padding(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                SectionTitle(title)
                SearchSectionStatus(state, count)
                if (health != null) WechatSyncHealthBadge(health, Modifier.fillMaxWidth())
            }
            return@Surface
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            SectionTitle(
                text = title,
                modifier = Modifier.widthIn(min = 88.dp, max = 96.dp),
            )
            if (health != null) {
                WechatSyncHealthBadge(
                    health = health,
                    modifier = Modifier.weight(1f),
                )
            } else {
                Spacer(Modifier.weight(1f))
            }
            SearchSectionStatus(state, count)
        }
    }
}

@Composable
private fun WechatSyncHealthBadge(health: WechatSyncHealth, modifier: Modifier = Modifier) {
    val healthy = health.state == "ONLINE_HEALTHY"
    val colors = MaterialTheme.colorScheme
    val statusColor = if (healthy) colors.primary else colors.error
    val title = if (healthy) "微信正常" else "微信异常"
    val time = health.lastSuccessfulSyncAt?.let(::formatWechatSyncTime) ?: "尚无成功同步记录"
    GlassSurface(
        modifier = modifier.heightIn(min = 38.dp).testTag("wechat_sync_health_badge"),
        material = GlassMaterial.Input,
        color = if (healthy) colors.secondaryContainer else colors.errorContainer,
        opacity = 0.88f,
        sampleBackdrop = true,
        shape = CircleShape,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Box(Modifier.size(6.dp).background(statusColor, CircleShape))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    title,
                    color = colors.onSurface,
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                )
                Text(
                    text = time,
                    color = colors.onSurface,
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                )
            }
        }
    }
}

private fun formatWechatSyncTime(value: String): String = runCatching {
    Instant.parse(value).atZone(ZoneId.of("Asia/Shanghai"))
        .format(DateTimeFormatter.ofPattern("M月d日 HH:mm"))
}.getOrDefault("时间未知")

@Composable
private fun WechatMessageCandidateRow(message: WechatMessage, query: String, onSelected: (WechatMessage) -> Unit) {
    val importantSender = message.importantSender()
    val accent = importantSender?.color(isSystemInDarkTheme())
    GlassSurface(
        modifier = Modifier.fillMaxWidth().clickable { onSelected(message) }.testTag("wechat_message_${message.id}"),
        shape = RoundedCornerShape(PlateViewDimensions.cornerLarge),
        elevated = true,
        sampleBackdrop = false,
        color = accent ?: MaterialTheme.colorScheme.background,
        opacity = accent?.let { if (isSystemInDarkTheme()) 0.18f else 0.12f },
        borderColor = accent,
        borderOpacity = accent?.let { 0.42f },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(PlateViewDimensions.itemSpacing),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                selectWechatMessageCandidatePlate(message.plateNumbers, query)?.let { plate ->
                    VehiclePlateBadge(plateNumber = plate, compact = true)
                    Spacer(Modifier.width(8.dp))
                }
                Column(Modifier.weight(1f)) {
                    WechatSenderName(message)
                    resolveWechatMessagePassageState(message, rememberCurrentBeijingTime())?.let { state ->
                        CandidateCompactBadge(
                            text = state.displayLabel(),
                            containerColor = when (state) {
                                WorkOrderPassageState.VALID -> MaterialTheme.colorScheme.primaryContainer
                                WorkOrderPassageState.EXPIRED,
                                WorkOrderPassageState.VOID,
                                WorkOrderPassageState.AREA_MISMATCH,
                                -> MaterialTheme.colorScheme.errorContainer
                                WorkOrderPassageState.AREA_UNKNOWN -> MaterialTheme.colorScheme.tertiaryContainer
                                else -> MaterialTheme.colorScheme.tertiaryContainer
                            },
                            contentColor = when (state) {
                                WorkOrderPassageState.VALID -> MaterialTheme.colorScheme.onPrimaryContainer
                                WorkOrderPassageState.EXPIRED,
                                WorkOrderPassageState.VOID,
                                WorkOrderPassageState.AREA_MISMATCH,
                                -> MaterialTheme.colorScheme.onErrorContainer
                                WorkOrderPassageState.AREA_UNKNOWN -> MaterialTheme.colorScheme.onTertiaryContainer
                                else -> MaterialTheme.colorScheme.onTertiaryContainer
                            },
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                    Text(
                        text = "${message.sourceName} · ${formatWechatMessageTime(message.sentAt)}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.outline,
                    )
                }
                Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = "查看微信聊天详情", tint = MaterialTheme.colorScheme.outline)
            }
            Text(
                text = message.matchedSnippet,
                modifier = Modifier.fillMaxWidth(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 4,
            )
        }
    }
}

@Composable
private fun WechatSenderName(message: WechatMessage) {
    val importantSender = message.importantSender()
    val darkTheme = isSystemInDarkTheme()
    Text(
        text = message.resolvedSenderName(),
        modifier = importantSender?.let { Modifier.testTag("important_sender_${it.testTagSuffix}") } ?: Modifier,
        style = MaterialTheme.typography.titleMedium.copy(
            fontSize = if (importantSender != null) 20.sp else MaterialTheme.typography.titleMedium.fontSize,
            fontWeight = if (importantSender != null) FontWeight.Bold else FontWeight.SemiBold,
        ),
        color = importantSender?.color(darkTheme) ?: MaterialTheme.colorScheme.onSurface,
        maxLines = 1,
    )
}

private data class ImportantWechatSender(val testTagSuffix: String, val lightColor: Color, val darkColor: Color) {
    fun color(darkTheme: Boolean): Color = if (darkTheme) darkColor else lightColor

    companion object {
        fun forAccount(username: String): ImportantWechatSender = when (username) {
            "wxid_b0rmsm0lwqjk22" -> ImportantWechatSender("director", Color(0xFF804700), Color(0xFFFFC15C))
            "xurujun9599" -> ImportantWechatSender("station_master", Color(0xFF005D53), Color(0xFF5DD5C5))
            "wxid_2493514935112" -> ImportantWechatSender("uncle", Color(0xFF224D86), Color(0xFF8AB4F8))
            else -> {
                val seed = java.util.zip.CRC32().apply { update(username.toByteArray(Charsets.UTF_8)) }.value
                val hue = (seed % 36000L) / 100f
                ImportantWechatSender("dynamic_${username.hashCode()}", Color.hsl(hue, .68f, .20f), Color.hsl(hue, .75f, .76f))
            }
        }
    }
}

private fun WechatMessage.importantSender() = importantSender(senderUsername, passageSenderAlias)

private fun WorkOrder.importantSender() = importantSender(senderUsername, passageSenderAlias)

private fun importantSender(username: String?, alias: String?) =
    if (username.isNullOrBlank() || alias.isNullOrBlank()) null else ImportantWechatSender.forAccount(username)

private fun formatWechatMessageTime(value: String): String = runCatching {
    java.time.Instant.parse(value).atZone(java.time.ZoneId.of("Asia/Shanghai"))
        .format(java.time.format.DateTimeFormatter.ofPattern("yyyy年M月d日 HH:mm"))
}.getOrDefault(value)

@Composable
private fun WorkOrderCandidateRow(candidate: WorkOrder, query: String, onSelected: (WorkOrder) -> Unit) {
    val selectedPlate = selectWorkOrderCandidatePlate(
        rawPlate = candidate.rawPlate,
        orderNumber = candidate.orderNumber,
        query = query,
        rawContent = candidate.rawContent,
    )
    val passageTimeRemark = extractWorkOrderPassageTimeRemark(candidate.remarks)
    val importantSender = candidate.importantSender()
    val darkTheme = isSystemInDarkTheme()
    val accent = importantSender?.color(darkTheme)
    GlassSurface(
        modifier = Modifier.fillMaxWidth().clickable { onSelected(candidate) }.testTag("work_order_${candidate.id}"),
        shape = RoundedCornerShape(PlateViewDimensions.cornerLarge),
        elevated = true,
        sampleBackdrop = false,
        color = accent ?: MaterialTheme.colorScheme.background,
        opacity = accent?.let { if (darkTheme) 0.18f else 0.12f },
        borderColor = accent,
        borderOpacity = accent?.let { 0.42f },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(PlateViewDimensions.itemSpacing),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (selectedPlate != null) {
                    VehiclePlateBadge(
                        plateNumber = selectedPlate,
                        compact = true,
                        modifier = Modifier.testTag("work_order_plate_${candidate.id}"),
                    )
                    Spacer(Modifier.width(8.dp))
                }
                Column(Modifier.weight(1f)) {
                    CandidatePrimaryText(
                        text = candidate.orderNumber?.let { orderNumber ->
                            val year = candidate.displayOrderYear()
                            if (year != null) "$orderNumber · $year" else orderNumber
                        } ?: "未识别",
                        color = MaterialTheme.colorScheme.onSurface,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                    )
                    if (importantSender != null) {
                        Text(
                            text = candidate.resolvedSenderName(),
                            modifier = Modifier.testTag("important_work_order_sender_${importantSender.testTagSuffix}"),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = accent ?: MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                        )
                    }
                    WorkOrderStatusBadge(
                        candidate,
                        selectedPlate,
                        Modifier.padding(top = 4.dp).testTag("work_order_status_${candidate.id}"),
                    )
                }
                Spacer(Modifier.width(8.dp))
                Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = "查看车单详情", tint = MaterialTheme.colorScheme.outline)
            }
            val supportingInformation = listOfNotNull(
                candidate.rawValidTime?.takeIf(String::isNotBlank),
                candidate.location?.takeIf(String::isNotBlank),
                candidate.sourceName.takeIf(String::isNotBlank),
                passageTimeRemark,
            )
            if (supportingInformation.isNotEmpty()) {
                Text(
                    text = supportingInformation.joinToString(" · "),
                    modifier = Modifier.fillMaxWidth(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private fun WorkOrder.displayOrderYear(): Int? {
    orderYear.takeIf(::isDisplayYear)?.let { return it }

    // 车单数据来自不同版本的同步接口，年份可能落在来源群名、显示名或原文中。
    // 统一从所有摘要字段提取，避免后端字段迁移导致标题丢失年份。
    val embeddedYear = sequenceOf(
        sourceName,
        displayName,
        sourceKey,
        rawContent,
        remarks,
        rawValidTime,
        sentAt,
    ).filterNotNull()
        .mapNotNull { YEAR_PATTERN.find(it)?.value?.toIntOrNull() }
        .firstOrNull(::isDisplayYear)
    if (embeddedYear != null) return embeddedYear

    return runCatching {
        Instant.parse(sentAt).atZone(ZoneId.of("Asia/Shanghai")).year
    }.getOrNull()?.takeIf(::isDisplayYear)
}

private val YEAR_PATTERN = Regex("(?:19|20)\\d{2}")

private fun isDisplayYear(year: Int): Boolean = year in 1900..2100

@Composable
private fun WorkOrderStatusBadge(workOrder: WorkOrder, selectedPlate: String?, modifier: Modifier = Modifier) {
    val passageState = resolveWorkOrderPassageState(workOrder, rememberCurrentBeijingTime(), selectedPlate)
    val containerColor = when (passageState) {
        WorkOrderPassageState.VALID -> MaterialTheme.colorScheme.primaryContainer
        WorkOrderPassageState.NOT_STARTED,
        WorkOrderPassageState.OUTSIDE_ALLOWED_HOURS,
        WorkOrderPassageState.UNKNOWN,
        -> MaterialTheme.colorScheme.tertiaryContainer
        WorkOrderPassageState.EXPIRED,
        WorkOrderPassageState.VOID,
        WorkOrderPassageState.AREA_MISMATCH,
        -> MaterialTheme.colorScheme.errorContainer
        WorkOrderPassageState.AREA_UNKNOWN -> MaterialTheme.colorScheme.tertiaryContainer
    }
    val contentColor = when (passageState) {
        WorkOrderPassageState.VALID -> MaterialTheme.colorScheme.onPrimaryContainer
        WorkOrderPassageState.NOT_STARTED,
        WorkOrderPassageState.OUTSIDE_ALLOWED_HOURS,
        WorkOrderPassageState.UNKNOWN,
        -> MaterialTheme.colorScheme.onTertiaryContainer
        WorkOrderPassageState.EXPIRED,
        WorkOrderPassageState.VOID,
        WorkOrderPassageState.AREA_MISMATCH,
        -> MaterialTheme.colorScheme.onErrorContainer
        WorkOrderPassageState.AREA_UNKNOWN -> MaterialTheme.colorScheme.onTertiaryContainer
    }
    CandidateCompactBadge(
        text = passageState.displayLabel(),
        modifier = modifier,
        containerColor = containerColor,
        contentColor = contentColor,
    )
}

@Composable
private fun CandidateCompactBadge(
    text: String,
    containerColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        color = containerColor,
        contentColor = contentColor,
        shape = RoundedCornerShape(PlateViewDimensions.cornerSmall),
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun CandidatePrimaryText(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
    style: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.titleMedium,
    maxLines: Int = 1,
) {
    Text(
        text = text,
        modifier = modifier,
        style = style,
        fontWeight = FontWeight.SemiBold,
        color = color,
        maxLines = maxLines,
        softWrap = maxLines > 1,
    )
}

@Composable
private fun SearchBar(
    query: String,
    onQueryChanged: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    LiquidGlassInput(
        value = query,
        onValueChange = onQueryChanged,
        modifier = modifier.fillMaxWidth().testTag("search_input_surface"),
        inputModifier = Modifier.testTag("search_input"),
        sampleBackdrop = true,
        placeholder = { Text("输入车牌号码") },
        leadingIcon = {
            Icon(
                imageVector = Icons.Outlined.Search,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
        },
        trailingIcon = {
            if (query.isNotBlank()) {
                IconButton(
                    onClick = { onQueryChanged("") },
                    modifier = Modifier.testTag("search_clear_action"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = "清空车牌输入",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters),
    )
}

@Composable
private fun SearchFeedback(
    resultState: SearchResultState,
    onRetry: () -> Unit,
) {
    AnimatedVisibility(
        visible = resultState != SearchResultState.Idle,
        enter = fadeIn(tween(100)),
        exit = fadeOut(tween(100)),
    ) {
        when (resultState) {
            SearchResultState.Idle -> Unit
            SearchResultState.AwaitingInput -> StatusStrip(
                message = stringResource(R.string.search_awaiting_input),
                isError = false,
            )

            SearchResultState.Loading -> Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = PlateViewDimensions.compactSpacing),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                Spacer(modifier = Modifier.width(PlateViewDimensions.compactSpacing))
                Text(
                    text = stringResource(R.string.search_loading),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.outline
                )
            }

            SearchResultState.Empty -> StatusStrip(
                message = stringResource(R.string.search_empty),
                isError = false,
            )

            is SearchResultState.Error -> Column(
                verticalArrangement = Arrangement.spacedBy(PlateViewDimensions.compactSpacing),
            ) {
                StatusStrip(
                    message = resultState.error.message,
                    isError = true,
                )
                Text(
                    text = "诊断编号：${resultState.error.requestId}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline,
                )
                if (resultState.error.retryable) {
                    TextButton(
                        onClick = onRetry,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("search_retry"),
                    ) {
                        Text(stringResource(R.string.search_retry))
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusStrip(
    message: String,
    isError: Boolean,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = if (isError) {
            MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f)
        } else {
            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f)
        },
        contentColor = if (isError) {
            MaterialTheme.colorScheme.onErrorContainer
        } else {
            MaterialTheme.colorScheme.onSecondaryContainer
        },
        shape = RoundedCornerShape(PlateViewDimensions.cornerMedium),
    ) {
        Row(
            modifier = Modifier.padding(PlateViewDimensions.itemSpacing),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (icon != null) {
                Icon(imageVector = icon, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
            }
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
private fun SearchSectionStatus(state: SearchSectionState, count: Int) {
    when (state) {
        SearchSectionState.Loading -> CircularProgressIndicator(
            modifier = Modifier.size(16.dp),
            strokeWidth = 2.dp,
        )
        is SearchSectionState.Error -> Text(
            text = "加载失败",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.error,
        )
        else -> Surface(
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            shape = RoundedCornerShape(PlateViewDimensions.cornerSmall),
        ) {
            Text(
                text = "$count 条",
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
}

@Composable
private fun SectionTitle(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        modifier = modifier.padding(vertical = 4.dp),
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.onBackground,
        fontWeight = FontWeight.SemiBold,
    )
}

@Composable
private fun VehicleCandidateRow(
    candidate: VehicleCandidate,
    freshnessLabel: String?,
    onSelected: (VehicleCandidate) -> Unit,
) {
    GlassSurface(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = PlateViewDimensions.candidateMinimumHeight)
            .testTag("candidate_${candidate.id}")
            .clickable(enabled = candidate.detailAccessible) { onSelected(candidate) },
        shape = RoundedCornerShape(PlateViewDimensions.cornerLarge),
        elevated = true,
        sampleBackdrop = false,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(PlateViewDimensions.itemSpacing),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            VehiclePlateBadge(
                plateNumber = candidate.plateNumber,
                compact = true,
                plateColor = candidate.plateColor,
            )
            
            Spacer(modifier = Modifier.width(8.dp))
            
            Column(modifier = Modifier.weight(1f)) {
                CandidatePrimaryText(
                    text = candidate.categoryLabel,
                    color = candidateCategoryColor(candidate.category),
                )
                if (candidate.status == "STRICT_CHECK" || candidate.status == "BLACKLISTED" || candidate.status == "INACTIVE") {
                    InactiveVehicleStatusBadge(candidate.status, modifier = Modifier.padding(top = 4.dp))
                }
                if (candidate.category == "OTHER_LONG_TERM") {
                    Text(
                        text = "单位名称：${candidate.organizationName.orEmpty().ifBlank { "未填写" }}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                freshnessLabel?.let { label ->
                    CandidateCompactBadge(
                        text = label,
                        modifier = Modifier.padding(top = 4.dp),
                        containerColor = if (label == "核验就绪") MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.errorContainer,
                        contentColor = if (label == "核验就绪") MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            }
            
            if (candidate.detailAccessible) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                    contentDescription = "查看车辆详情",
                    tint = MaterialTheme.colorScheme.outline,
                )
            }
        }
    }
}

@Composable
private fun candidateCategoryColor(category: String): Color = when (category) {
    "RESIDENT" -> MaterialTheme.colorScheme.secondary
    "SCENIC_UNIT" -> MaterialTheme.colorScheme.primary
    "SCENIC_ENTERPRISE" -> MaterialTheme.colorScheme.tertiary
    "CADRE" -> MaterialTheme.colorScheme.onSurfaceVariant
    "KANAS_TOURISM_DEVELOPMENT" -> MaterialTheme.colorScheme.onPrimaryContainer
    "OTHER_LONG_TERM" -> MaterialTheme.colorScheme.primary
    else -> MaterialTheme.colorScheme.onSurface
}

@Composable
private fun SearchHistoryRow(
    item: SearchHistoryItem,
    onSelected: (SearchHistoryItem) -> Unit,
    onDelete: (Long) -> Unit,
) {
    Surface(
        onClick = { onSelected(item) },
        modifier = Modifier.fillMaxWidth(),
        color = Color.Transparent
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Outlined.History,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.outline
                )
            }
            
            Spacer(modifier = Modifier.width(12.dp))

            Column(
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = formatPlateForDisplay(item.plateNumber),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = "${item.categoryLabel} · ${formatSearchTime(item.searchedAtEpochMillis)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline
                )
            }
            IconButton(onClick = { onDelete(item.id) }) {
                Icon(
                    imageVector = Icons.Outlined.DeleteOutline,
                    contentDescription = stringResource(
                        R.string.search_history_delete,
                        item.plateNumber,
                    ),
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.outline
                )
            }
        }
    }
}

@Composable
private fun formatSearchTime(timestamp: Long): String = androidx.compose.runtime.remember(timestamp) {
    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(timestamp))
}
