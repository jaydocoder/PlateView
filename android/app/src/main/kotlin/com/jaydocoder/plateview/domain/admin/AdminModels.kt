package com.jaydocoder.plateview.domain.admin

import java.io.File

data class ClientPolicy(
    val revision: Long,
    val vehicleResultLimit: Int,
    val workOrderResultLimit: Int,
    val wechatMessageResultLimit: Int,
    val apiBaseUrl: String,
    val previousApiBaseUrl: String?,
    val updateBaseUrl: String,
    val previousUpdateBaseUrl: String?,
    val updatedAt: String,
    val clientCount: Int,
    val appliedClientCount: Int,
    val lastConfirmedAt: String?,
    val cacheResetStatuses: List<CacheResetStatus>,
)

data class ClientPolicyUpdateCommand(
    val vehicleResultLimit: Int,
    val workOrderResultLimit: Int,
    val wechatMessageResultLimit: Int,
    val apiBaseUrl: String,
    val updateBaseUrl: String,
)

data class ClientPolicyLimitsCommand(
    val vehicleResultLimit: Int,
    val workOrderResultLimit: Int,
    val wechatMessageResultLimit: Int,
)

data class CacheResetStatus(
    val userId: Long,
    val revision: Long,
    val expectedClientCount: Int,
    val completedClientCount: Int,
    val status: String,
    val lastConfirmedAt: String?,
)

data class ManagedVehicleSummary(
    val id: Long,
    val plateNumber: String,
    val category: String,
    val categoryLabel: String,
    val status: String,
    val version: Int,
    val vehicleType: String?,
)

data class ManagedVehiclePage(
    val items: List<ManagedVehicleSummary>,
    val total: Int,
)

data class AdminDashboardSummary(
    val vehicleCount: Int,
    val userCount: Int,
    val importBatchCount: Int,
    val isPrimaryAdministrator: Boolean,
    val canReadUsers: Boolean = false,
    val canReadAudit: Boolean = false,
    val showSchedulePlanner: Boolean,
    val showWechatSync: Boolean,
    val updatedAt: String,
    val revision: Long,
)

data class VehicleCreationCapabilities(
    val creatableCategories: List<String>,
    val canChangeVehicleCategory: Boolean,
)

data class ManagedVehicle(
    val id: Long,
    val plateNumber: String,
    val normalizedPlate: String,
    val category: String,
    val categoryLabel: String,
    val status: String,
    val version: Int,
    val vehicleType: String?,
    val attributes: Map<String, String>,
    val residentProfile: ManagedResidentProfile?,
    val longTermProfile: ManagedLongTermProfile?,
)

data class ManagedResidentProfile(
    val ownerName: String,
    val identityCardNumber: String,
    val contactPhone: String?,
    val remarks: String?,
)

data class ManagedLongTermProfile(
    val organizationName: String?,
    val passHolder: String?,
    val passageDetails: String?,
    val remarks: String?,
)

data class VehicleWriteCommand(
    val plateNumber: String,
    val category: String,
    val vehicleType: String?,
    val status: String,
    val attributes: Map<String, String>,
    val residentProfile: ManagedResidentProfile?,
    val longTermProfile: ManagedLongTermProfile?,
)

data class ManagedUser(
    val id: Long,
    val username: String,
    val role: String,
    val status: String,
    val version: Int,
    val createdAt: String?,
    val updatedAt: String?,
    val avatarVersion: Long = 0L,
    val hasAvatar: Boolean = false,
    val realName: String? = null,
    val scheduleAccessEnabled: Boolean = false,
    val douyinDockEnabled: Boolean = false,
    val updatePolicy: UserUpdatePolicy = UserUpdatePolicy.OPTIONAL,
    val otherLongTermAccessEnabled: Boolean = true,
    val residentRemarksAccessEnabled: Boolean = true,
    val wechatWorkOrderAccessEnabled: Boolean = false,
)

enum class UserUpdatePolicy(val label: String) {
    OPTIONAL("用户自行选择更新"),
    FORCED("强制更新"),
}

data class UserCreateCommand(
    val username: String,
    val password: String,
    val role: String,
    val realName: String? = null,
    val scheduleAccessEnabled: Boolean = false,
)

data class UserUpdateCommand(
    val role: String,
    val status: String,
    val username: String? = null,
    val password: String? = null,
    val realName: String? = null,
    val scheduleAccessEnabled: Boolean? = null,
    val douyinDockEnabled: Boolean? = null,
    val updatePolicy: UserUpdatePolicy? = null,
    val otherLongTermAccessEnabled: Boolean? = null,
    val residentRemarksAccessEnabled: Boolean? = null,
    val wechatWorkOrderAccessEnabled: Boolean? = null,
)

data class ManagedImportBatchSummary(
    val id: Long,
    val sourceFileName: String,
    val status: String,
    val totalRows: Int,
    val validRows: Int,
    val duplicateRows: Int,
    val errorRows: Int,
    val version: Int,
    val createdAt: String?,
    val publishedAt: String?,
    val rollbackAt: String?,
)

data class WechatSyncSource(
    val sourceKey: String,
    val displayName: String,
    val status: String,
    val latestMessageAt: String?,
    val lastHeartbeatAt: String?,
    val lastUploadedAt: String?,
    val backlogCount: Int,
    val errorCode: String?,
)

data class WechatSyncIssue(
    val type: String,
    val recordId: Long?,
    val imageId: Long?,
    val sourceName: String,
    val sentAt: String,
    val summary: String,
    val attachmentKind: String? = null,
    val fileName: String? = null,
    val pageCount: Int? = null,
    val sha256: String? = null,
    val sourceQuality: String = "UNKNOWN",
    val availability: String = "UNKNOWN",
    val candidates: List<WechatAttachmentCandidate> = emptyList(),
)

data class WechatSyncOverview(
    val issues: List<WechatSyncIssue>,
    val totalAttachmentCount: Int,
    val completedAttachmentCount: Int,
    val pendingAttachmentCount: Int,
    val integrity: WechatSyncIntegrity = WechatSyncIntegrity(),
    val cacheStatus: WechatCacheStatusSummary = WechatCacheStatusSummary(),
)
data class WechatCacheStatusSummary(
    val clientCount: Int = 0,
    val completedCount: Int = 0,
    val completedPdfCount: Int = 0,
    val pendingCount: Int = 0,
    val failedCount: Int = 0,
    val sourceUnavailableCount: Int = 0,
    val totalBytes: Long = 0,
    val currentClient: WechatCacheClientStatus? = null,
    val clients: List<WechatCacheClientStatus> = emptyList(),
    val page: Int = 1,
    val pageSize: Int = 5,
    val totalItems: Int = 0,
    val totalPages: Int = 0,
)
data class WechatCacheClientStatus(
    val userId: Long,
    val username: String,
    val clientInstanceId: String,
    val completedCount: Int,
    val completedPdfCount: Int,
    val pendingCount: Int,
    val failedCount: Int,
    val sourceUnavailableCount: Int,
    val totalBytes: Long,
    val updatedAt: String,
    val current: Boolean,
)
data class WechatSyncIntegrity(
    val unconfirmedBatchCount: Int = 0,
    val retryTaskCount: Int = 0,
    val metadataOnlyAttachmentCount: Int = 0,
    val failedTaskCount: Int = 0,
    val status: String = "一致",
)

data class WechatAttachmentCandidate(val recordId: Long, val orderNumber: String?, val sentAt: String, val summary: String)
data class CachedAdminAttachment(val file: File, val variant: String)
data class WechatWorkOrderSearchItem(val recordId: Long, val orderNumber: String?, val sentAt: String, val summary: String)
data class PassageCandidate(val senderUsername: String, val displayName: String)
data class PassageCandidatePage(val items: List<PassageCandidate>, val hasMore: Boolean)
data class WechatPassageSender(val senderUsername: String, val originalDisplayName: String?, val displayAlias: String, val enabled: Boolean)
data class WechatRebuildRun(val runId: String, val actorId: Long, val status: String, val createdAt: String, val lockedAt: String?, val expiresAt: String, val completedAt: String?, val backupPath: String?, val backupSha256: String?, val previewReport: Map<String, Long>, val deletedCounts: Map<String, Long>, val fileReport: WechatRebuildFileReport, val lastError: String?)
data class WechatRebuildFileReport(val paths: List<String>, val listed: Long, val deleted: Long, val missing: Long, val rejected: Long)
data class WechatBackup(val id: String, val createdAt: String, val sizeBytes: Long, val sha256: String, val verified: Boolean)
data class WechatBackupRestore(val backupId: String, val accepted: Boolean, val message: String)

data class WorkOrderCorrectionCommand(
    val orderNumber: String?,
    val rawPlate: String?,
    val status: String = "ACTIVE",
)

data class ManagedImportBatch(
    val id: Long,
    val sourceFileName: String,
    val status: String,
    val stats: ImportBatchStats,
    val createdAt: String?,
    val publishedAt: String?,
    val rollbackAt: String?,
    val rowTotal: Int = 0,
    val rows: List<ManagedImportRow> = emptyList(),
)

data class ImportBatchStats(
    val totalRows: Int,
    val newRows: Int,
    val updateRows: Int,
    val reactivateRows: Int = 0,
    val deactivateRows: Int = 0,
    val duplicateRows: Int = 0,
    val errorRows: Int = 0,
    val warningRows: Int = 0,
    val publishableRows: Int = 0,
    val pendingReviewRows: Int = 0,
)

enum class ImportRowFilter(val requestValue: String, val label: String) {
    REVIEW("REVIEW", "全部待核对"),
    CREATE("CREATE", "新增"),
    UPDATE("UPDATE", "更新"),
    REACTIVATE("REACTIVATE", "恢复"),
    DEACTIVATE("DEACTIVATE", "待失效"),
    ERROR("ERROR", "异常"),
}

data class ManagedImportRow(
    val id: Long,
    val sourceSheetName: String,
    val sourceRowNumber: Int,
    val sourceItemIndex: Int,
    val plateNumber: String?,
    val category: String?,
    val primarySubject: String?,
    val resultStatus: String,
    val plannedAction: String,
    val resolution: String,
    val errorMessage: String?,
    val warningMessage: String?,
)

data class ManagedImportRowDetail(
    val row: ManagedImportRow,
    val sections: List<ManagedImportDiffSection>,
    val sourceValues: List<ManagedImportSourceValue>,
)

data class ManagedImportDiffSection(val title: String, val fields: List<ManagedImportFieldDifference>)

data class ManagedImportFieldDifference(val label: String, val before: String?, val after: String?)

data class ManagedImportSourceValue(val label: String, val value: String)

data class ManagedAuditEntry(
    val id: Long,
    val actorUsername: String?,
    val actionType: String,
    val targetType: String,
    val targetId: Long?,
    val resultStatus: String,
    val createdAt: String,
)

data class ManagedAuditPage(
    val items: List<ManagedAuditEntry>,
    val total: Int,
    val summary: ManagedAuditSummary,
    val actors: List<ManagedAuditActor>,
    val actionTypes: List<String>,
)

data class ManagedAuditSummary(
    val total: Int = 0,
    val successCount: Int = 0,
    val abnormalCount: Int = 0,
    val activeActorCount: Int = 0,
)

data class ManagedAuditActor(
    val id: Long,
    val username: String?,
)

data class AuditFilter(
    val range: AuditRange = AuditRange.DAY,
    val actorId: Long? = null,
    val actionType: String? = null,
    val result: AuditResult = AuditResult.ALL,
    val keyword: String = "",
)

enum class AuditRange(val requestValue: String, val label: String) {
    DAY("24h", "近24小时"),
    WEEK("7d", "近7天"),
    THIRTY_DAYS("30d", "近30天"),
    ALL("all", "全部时间"),
}

enum class AuditResult(val requestValue: String?, val label: String) {
    ALL(null, "全部结果"),
    SUCCESS("SUCCESS", "正常"),
    ABNORMAL("ABNORMAL", "异常"),
}
