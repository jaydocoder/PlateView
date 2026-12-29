package com.jaydocoder.plateview.feature.admin

import com.jaydocoder.plateview.domain.admin.ManagedAuditEntry
import com.jaydocoder.plateview.domain.admin.ManagedAuditActor
import com.jaydocoder.plateview.domain.admin.ManagedAuditSummary
import com.jaydocoder.plateview.domain.admin.AuditFilter
import com.jaydocoder.plateview.domain.admin.ManagedImportBatch
import com.jaydocoder.plateview.domain.admin.ManagedImportBatchSummary
import com.jaydocoder.plateview.domain.admin.ImportRowFilter
import com.jaydocoder.plateview.domain.admin.ManagedImportRowDetail
import com.jaydocoder.plateview.domain.admin.ManagedLongTermProfile
import com.jaydocoder.plateview.domain.admin.ManagedResidentProfile
import com.jaydocoder.plateview.domain.admin.ManagedUser
import com.jaydocoder.plateview.domain.admin.ManagedVehicle
import com.jaydocoder.plateview.domain.admin.ManagedVehicleSummary
import com.jaydocoder.plateview.domain.admin.UserUpdatePolicy
import com.jaydocoder.plateview.feature.auth.AvatarCacheEntry
import com.jaydocoder.plateview.domain.admin.WechatSyncSource
import com.jaydocoder.plateview.domain.admin.WechatSyncIssue
import com.jaydocoder.plateview.domain.admin.WechatWorkOrderSearchItem
import com.jaydocoder.plateview.domain.admin.WechatPassageSender
import com.jaydocoder.plateview.domain.admin.CachedAdminAttachment
import com.jaydocoder.plateview.data.network.AppError
import com.jaydocoder.plateview.domain.admin.CacheResetStatus
import com.jaydocoder.plateview.domain.admin.WechatRebuildRun
import com.jaydocoder.plateview.domain.admin.WechatBackup

data class AdminUiState(
    val tab: AdminTab = AdminTab.Dashboard,
    val isLoading: Boolean = true,
    val isDashboardRefreshing: Boolean = false,
    val isSaving: Boolean = false,
    val policySavingAction: PolicySavingAction? = null,
    val policySaveFeedback: PolicySaveFeedback? = null,
    val isVehicleEditorLoading: Boolean = false,
    val isVehiclePageLoading: Boolean = false,
    val isImportPageLoading: Boolean = false,
    val isAuditPageLoading: Boolean = false,
    val isWechatCachePageLoading: Boolean = false,
    val failure: AppError? = null,
    val vehicles: List<ManagedVehicleSummary> = emptyList(),
    val vehicleSearchQuery: String = "",
    val vehicleStatusFilter: VehicleStatusFilter = VehicleStatusFilter.All,
    val vehicleTotalCount: Int = 0,
    val dashboardUserCount: Int = 0,
    val dashboardImportCount: Int = 0,
    val dashboardUpdatedAt: String? = null,
    val showSchedulePlanner: Boolean = false,
    val showWechatSync: Boolean = false,
    val creatableVehicleCategories: List<String> = emptyList(),
    val canChangeVehicleCategory: Boolean = false,
    val users: List<ManagedUser> = emptyList(),
    val userAvatars: Map<Long, AvatarCacheEntry> = emptyMap(),
    val canManageOtherUserProfiles: Boolean = false,
    val isPrimaryAdministrator: Boolean = false,
    val canReadUsers: Boolean = false,
    val canReadAudit: Boolean = false,
    val importBatches: List<ManagedImportBatchSummary> = emptyList(),
    val auditEntries: List<ManagedAuditEntry> = emptyList(),
    val auditFilter: AuditFilter = AuditFilter(),
    val auditTotalCount: Int = 0,
    val auditSummary: ManagedAuditSummary = ManagedAuditSummary(),
    val auditActors: List<ManagedAuditActor> = emptyList(),
    val auditActionTypes: List<String> = emptyList(),
    val vehicleEditor: VehicleEditorState? = null,
    val userEditor: UserEditorState? = null,
    val selectedImportBatch: ManagedImportBatch? = null,
    val importRowFilter: ImportRowFilter = ImportRowFilter.REVIEW,
    val selectedImportRowDetail: ManagedImportRowDetail? = null,
    val isImportDetailLoading: Boolean = false,
    val pendingVehicleStatusChange: PendingVehicleStatusChange? = null,
    val wechatSyncSources: List<WechatSyncSource> = emptyList(),
    val wechatSyncIssues: List<WechatSyncIssue> = emptyList(),
    val totalWechatAttachmentCount: Int = 0,
    val completedWechatAttachmentCount: Int = 0,
    val pendingWechatAttachmentCount: Int = 0,
    val wechatSyncIntegrity: com.jaydocoder.plateview.domain.admin.WechatSyncIntegrity = com.jaydocoder.plateview.domain.admin.WechatSyncIntegrity(),
    val wechatCacheStatus: com.jaydocoder.plateview.domain.admin.WechatCacheStatusSummary = com.jaydocoder.plateview.domain.admin.WechatCacheStatusSummary(),
    val wechatAttachmentFiles: Map<Long, CachedAdminAttachment> = emptyMap(),
    val wechatAttachmentFailures: Set<Long> = emptySet(),
    val selectedWechatAttachment: WechatSyncIssue? = null,
    val isWechatAttachmentLoading: Boolean = false,
    val wechatAttachmentFailure: AppError? = null,
    val wechatWorkOrderCandidates: Map<Long, List<WechatWorkOrderSearchItem>> = emptyMap(),
    val wechatPassageSenders: List<WechatPassageSender> = emptyList(),
    val clientPolicy: ClientPolicyEditorState? = null,
    val apiEndpointTestMessage: String? = null,
    val updateEndpointTestMessage: String? = null,
    val pendingCacheResetUser: ManagedUser? = null,
    val cacheResetStatuses: Map<Long, CacheResetStatus> = emptyMap(),
    val wechatRebuild: WechatRebuildRun? = null,
    val pendingWechatRebuild: Boolean = false,
    val wechatBackups: List<WechatBackup> = emptyList(),
    val pendingWechatBackupRestore: WechatBackup? = null,
)

data class PolicySaveFeedback(
    val title: String,
    val message: String,
    val success: Boolean,
)

enum class PolicySavingAction {
    LIMITS,
    API_ENDPOINT,
    UPDATE_ENDPOINT,
    WECHAT_REBUILD,
}

enum class VehicleStatusFilter(val requestValue: String?, val label: String) {
    All(null, "全部"),
    Active("ACTIVE", "启用"),
    StrictCheck("STRICT_CHECK", "严查"),
    Blacklisted("BLACKLISTED", "拉黑"),
    Inactive("INACTIVE", "失效"),
    Deleted("DELETED", "删除"),
}

data class PendingVehicleStatusChange(
    val vehicle: ManagedVehicleSummary,
    val targetStatus: String,
)

enum class AdminTab {
    Dashboard,
    Vehicles,
    Users,
    Imports,
    Audit,
    WechatSync,
    DataAccess,
}

data class ClientPolicyEditorState(
    val revision: Long,
    val vehicleResultLimit: String,
    val workOrderResultLimit: String,
    val wechatMessageResultLimit: String,
    val apiBaseUrl: String,
    val previousApiBaseUrl: String?,
    val updateBaseUrl: String,
    val previousUpdateBaseUrl: String?,
    val updatedAt: String,
    val clientCount: Int,
    val appliedClientCount: Int,
    val lastConfirmedAt: String?,
)

data class VehicleEditorState(
    val id: Long? = null,
    val version: Int = 0,
    val plateNumber: String = "",
    val category: String = "RESIDENT",
    val status: String = "ACTIVE",
    val vehicleType: String = "",
    val ownerName: String = "",
    val identityCardNumber: String = "",
    val contactPhone: String = "",
    val organizationName: String = "",
    val passHolder: String = "",
    val passageDetails: String = "",
    val remarks: String = "",
    val vehicleUse: String = "",
    val passageArea: String = "",
    val position: String = "",
    val brandModel: String = "",
    val approvedCapacity: String = "",
    val plateColor: String = "",
    val error: String? = null,
) {
    val isResident: Boolean get() = category == "RESIDENT"
    val isOtherLongTerm: Boolean get() = category == "OTHER_LONG_TERM"

    fun validate(): String? = when {
        plateNumber.isBlank() -> "请输入车牌号"
        isResident && (ownerName.isBlank() || identityCardNumber.isBlank()) -> "村民车辆必须填写姓名和身份证号"
        isOtherLongTerm && organizationName.isBlank() -> "其他长期通行车辆必须填写单位名称"
        else -> null
    }

    fun toCommand() = com.jaydocoder.plateview.domain.admin.VehicleWriteCommand(
        plateNumber = plateNumber,
        category = category,
        vehicleType = vehicleType.trim().ifEmpty { null },
        status = status,
        attributes = listOf(
            "vehicleUse" to vehicleUse,
            "passageArea" to passageArea,
            "position" to position,
            "brandModel" to brandModel,
            "approvedCapacity" to approvedCapacity,
            "plateColor" to plateColor,
        ).mapNotNull { (key, value) -> value.trim().takeIf(String::isNotEmpty)?.let { key to it } }.toMap(),
        residentProfile = if (isResident) {
            ManagedResidentProfile(ownerName, identityCardNumber, contactPhone.trim().ifEmpty { null }, remarks.trim().ifEmpty { null })
        } else {
            null
        },
        longTermProfile = if (isResident) {
            null
        } else {
            ManagedLongTermProfile(
                organizationName.trim().ifEmpty { null },
                passHolder.trim().ifEmpty { null },
                passageDetails.trim().ifEmpty { null },
                remarks.trim().ifEmpty { null },
            )
        },
    )
}

data class UserEditorState(
    val id: Long? = null,
    val version: Int = 0,
    val username: String = "",
    val originalUsername: String = "",
    val password: String = "",
    val realName: String = "",
    val originalRealName: String = "",
    val scheduleAccessEnabled: Boolean = false,
    val originalScheduleAccessEnabled: Boolean = false,
    val douyinDockEnabled: Boolean = false,
    val originalDouyinDockEnabled: Boolean = false,
    val updatePolicy: UserUpdatePolicy = UserUpdatePolicy.OPTIONAL,
    val originalUpdatePolicy: UserUpdatePolicy = UserUpdatePolicy.OPTIONAL,
    val otherLongTermAccessEnabled: Boolean = false,
    val originalOtherLongTermAccessEnabled: Boolean = false,
    val residentRemarksAccessEnabled: Boolean = false,
    val originalResidentRemarksAccessEnabled: Boolean = false,
    val wechatWorkOrderAccessEnabled: Boolean = false,
    val originalWechatWorkOrderAccessEnabled: Boolean = false,
    val canEditProfile: Boolean = false,
    val role: String = "USER",
    val status: String = "ACTIVE",
    val error: String? = null,
) {
    val isCreate: Boolean get() = id == null

    fun validate(): String? = when {
        isCreate && username.trim().length !in 3..64 -> "账号名称长度应为3至64个字符"
        isCreate && password.length !in 6..128 -> "密码长度应为6至128个字符"
        else -> null
    }
}

fun ManagedVehicle.toEditor(): VehicleEditorState = VehicleEditorState(
    id = id,
    version = version,
    plateNumber = plateNumber,
    category = category,
    status = status,
    vehicleType = vehicleType.orEmpty(),
    ownerName = residentProfile?.ownerName.orEmpty(),
    identityCardNumber = residentProfile?.identityCardNumber.orEmpty(),
    contactPhone = residentProfile?.contactPhone.orEmpty(),
    organizationName = longTermProfile?.organizationName.orEmpty(),
    passHolder = longTermProfile?.passHolder.orEmpty(),
    passageDetails = longTermProfile?.passageDetails.orEmpty(),
    remarks = residentProfile?.remarks ?: longTermProfile?.remarks.orEmpty(),
    vehicleUse = attributes["vehicleUse"].orEmpty(),
    passageArea = attributes["passageArea"].orEmpty(),
    position = attributes["position"].orEmpty(),
    brandModel = attributes["brandModel"].orEmpty(),
    approvedCapacity = attributes["approvedCapacity"].orEmpty(),
    plateColor = attributes["plateColor"].orEmpty(),
)

fun ManagedUser.toEditor(canEditProfile: Boolean): UserEditorState = UserEditorState(
    id = id,
    version = version,
    username = username,
    originalUsername = username,
    realName = realName.orEmpty(),
    originalRealName = realName.orEmpty(),
    scheduleAccessEnabled = scheduleAccessEnabled,
    originalScheduleAccessEnabled = scheduleAccessEnabled,
    douyinDockEnabled = douyinDockEnabled,
    originalDouyinDockEnabled = douyinDockEnabled,
    updatePolicy = updatePolicy,
    originalUpdatePolicy = updatePolicy,
    otherLongTermAccessEnabled = otherLongTermAccessEnabled,
    originalOtherLongTermAccessEnabled = otherLongTermAccessEnabled,
    residentRemarksAccessEnabled = residentRemarksAccessEnabled,
    originalResidentRemarksAccessEnabled = residentRemarksAccessEnabled,
    wechatWorkOrderAccessEnabled = wechatWorkOrderAccessEnabled,
    originalWechatWorkOrderAccessEnabled = wechatWorkOrderAccessEnabled,
    role = role,
    status = status,
    canEditProfile = canEditProfile,
)
