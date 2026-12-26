package com.jaydocoder.plateview.server.client

import com.jaydocoder.plateview.server.infrastructure.database.DataSourceKey
import com.jaydocoder.plateview.server.infrastructure.database.JooqConfiguration
import com.jaydocoder.plateview.server.infrastructure.web.MdcContextElement
import com.jaydocoder.plateview.server.jooq.tables.ClientCatalogState.CLIENT_CATALOG_STATE
import com.jaydocoder.plateview.server.jooq.tables.ClientRuntimePolicy.CLIENT_RUNTIME_POLICY
import io.ktor.server.application.Application
import io.ktor.util.AttributeKey
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.jooq.impl.DSL

internal val CatalogStateServiceKey = AttributeKey<CatalogStateService>("catalogStateService")
private const val INACCESSIBLE_REVISION = -1L

internal fun Application.catalogStateService(dataSource: DataSource): CatalogStateService =
    attributes.getOrNull(CatalogStateServiceKey) ?: synchronized(attributes) {
        attributes.getOrNull(CatalogStateServiceKey) ?: CatalogStateService(dataSource).also {
            attributes.put(CatalogStateServiceKey, it)
        }
    }

internal fun Application.configureCatalogChangeLogMaintenance() {
    val dataSource = attributes.getOrNull(DataSourceKey) ?: return
    // 后台维护任务没有请求上下文，显式带上后台任务的 MDC 标记，避免日志里出现
    // 无法归属的空 requestId/traceId。
    launch(Dispatchers.IO + MdcContextElement(mapOf("requestId" to "bg-catalog-cleanup", "traceId" to "bg-catalog-cleanup"))) {
        while (isActive) {
            runCatching { cleanupExpiredChangeLogs(dataSource) }
            delay(CHANGE_LOG_CLEANUP_INTERVAL_MILLIS)
        }
    }
}

internal class CatalogStateService(
    private val dataSource: DataSource,
    private val cacheLifetimeMillis: Long = 5_000L,
    private val clockMillis: () -> Long = System::currentTimeMillis,
) {
    private val snapshot = AtomicReference<CatalogRevisionSnapshot?>()

    fun state(userId: Long): CatalogStateResponse {
        val revisions = currentSnapshot()
        val permissions = com.jaydocoder.plateview.server.auth.AuthorizationService(dataSource).effectivePermissions(userId)
        return dataSource.connection.use { connection ->
            val row = JooqConfiguration.dsl(connection)
                .select(
                    DSL.field("p.revision", Long::class.java),
                    DSL.field("p.vehicle_result_limit", Int::class.java),
                    DSL.field("p.work_order_result_limit", Int::class.java),
                    DSL.field("p.wechat_message_result_limit", Int::class.java),
                )
                .from(CLIENT_RUNTIME_POLICY.`as`("p"))
                .where(DSL.field("p.id").eq(1))
                .fetchOne()
            val policy = row?.let {
                it.value1()!! to intArrayOf(it.value2() ?: 0, it.value3() ?: 0, it.value4() ?: 0)
            } ?: error("客户端策略尚未初始化")
            val visibility = CatalogVisibility.fromPermissions(
                permissions = permissions,
                policyRevision = policy.first,
                vehicleAllowedByPolicy = policy.second[0] > 0,
                workOrderAllowedByPolicy = policy.second[1] > 0,
                messageAllowedByPolicy = policy.second[2] > 0,
            )
            revisions.visibleTo(visibility)
        }
    }

    fun invalidate() {
        snapshot.set(null)
    }

    private fun currentSnapshot(): CatalogRevisionSnapshot {
        val now = clockMillis()
        snapshot.get()?.takeIf { now - it.loadedAtMillis < cacheLifetimeMillis }?.let { return it }
        return synchronized(this) {
            snapshot.get()?.takeIf { now - it.loadedAtMillis < cacheLifetimeMillis } ?: loadSnapshot(now).also(snapshot::set)
        }
    }

    private fun loadSnapshot(loadedAtMillis: Long): CatalogRevisionSnapshot = dataSource.connection.use { connection ->
        val row = JooqConfiguration.dsl(connection)
            .select(
                DSL.field("vehicle_revision", Long::class.java),
                DSL.field("work_order_revision", Long::class.java),
                DSL.field("wechat_message_revision", Long::class.java),
                DSL.field("attachment_manifest_revision", Long::class.java),
                DSL.field("rebuild_generation", Long::class.java),
            )
            .from(CLIENT_CATALOG_STATE)
            .where(DSL.field("id").eq(1))
            .fetchOne() ?: error("客户端目录状态尚未初始化")
        CatalogRevisionSnapshot(
            vehicleRevision = row.value1()!!,
            workOrderRevision = row.value2()!!,
            wechatMessageRevision = row.value3()!!,
            attachmentManifestRevision = row.value4()!!,
            rebuildGeneration = row.value5()!!,
            loadedAtMillis = loadedAtMillis,
        )
    }

}

private const val POLICY_REVISION_ACCOUNT_BITS = 32

internal fun combinePolicyRevision(globalRevision: Long, accountVersion: Int): Long =
    (globalRevision shl POLICY_REVISION_ACCOUNT_BITS) or (accountVersion.toLong() and 0xffffffffL)

internal suspend fun cleanupExpiredChangeLogs(dataSource: DataSource) = withContext(Dispatchers.IO) {
    JooqConfiguration.transaction(dataSource) { connection ->
        CHANGE_LOG_TABLES.forEach { table ->
            val changeLog = org.jooq.impl.DSL.table(table)
            val maxRevision = org.jooq.impl.DSL.select(org.jooq.impl.DSL.max(org.jooq.impl.DSL.field("revision", Long::class.java)))
                .from(changeLog)
            JooqConfiguration.dsl(connection).deleteFrom(changeLog)
                .where(
                    org.jooq.impl.DSL.field("changed_at", java.sql.Timestamp::class.java)
                        .lt(org.jooq.impl.DSL.field("CURRENT_TIMESTAMP - INTERVAL '90 days'", java.sql.Timestamp::class.java)),
                )
                .and(org.jooq.impl.DSL.field("revision", Long::class.java).lt(maxRevision))
                .execute()
        }
    }
}

private const val CHANGE_LOG_CLEANUP_INTERVAL_MILLIS = 6 * 60 * 60 * 1_000L
private val CHANGE_LOG_TABLES = listOf(
    "vehicle_catalog_changes",
    "work_order_catalog_changes",
    "wechat_message_catalog_changes",
)

@Serializable
data class CatalogStateResponse(
    val vehicleRevision: Long,
    val workOrderRevision: Long,
    val wechatMessageRevision: Long,
    val attachmentManifestRevision: Long,
    val rebuildGeneration: Long = 0,
    val policyRevision: Long,
    val serverTime: String,
)

internal data class CatalogVisibility(
    val vehicleBits: Long,
    val policyRevision: Long,
    val vehicleAllowed: Boolean,
    val wechatAccessEnabled: Boolean,
    val workOrderAllowedByPolicy: Boolean,
    val messageAllowedByPolicy: Boolean,
) {
    companion object {
        fun fromPermissions(
            permissions: Set<com.jaydocoder.plateview.server.auth.PermissionCode>,
            policyRevision: Long,
            vehicleAllowedByPolicy: Boolean,
            workOrderAllowedByPolicy: Boolean,
            messageAllowedByPolicy: Boolean,
        ) = CatalogVisibility(
            vehicleBits = (if (com.jaydocoder.plateview.server.auth.PermissionCode.VEHICLE_LONG_TERM_READ in permissions) 2L else 0L) +
                (if (com.jaydocoder.plateview.server.auth.PermissionCode.VEHICLE_RESIDENT_REMARKS_READ in permissions) 1L else 0L),
            policyRevision = policyRevision,
            vehicleAllowed = vehicleAllowedByPolicy,
            wechatAccessEnabled = com.jaydocoder.plateview.server.auth.PermissionCode.WORKORDER_READ in permissions,
            workOrderAllowedByPolicy = workOrderAllowedByPolicy,
            messageAllowedByPolicy = messageAllowedByPolicy,
        )
    }
}

internal data class CatalogRevisionSnapshot(
    val vehicleRevision: Long,
    val workOrderRevision: Long,
    val wechatMessageRevision: Long,
    val attachmentManifestRevision: Long,
    val rebuildGeneration: Long = 0,
    val loadedAtMillis: Long,
)

internal fun CatalogRevisionSnapshot.visibleTo(
    visibility: CatalogVisibility,
    serverTime: Instant = Instant.now(),
): CatalogStateResponse {
    val workOrderAllowed = visibility.wechatAccessEnabled && visibility.workOrderAllowedByPolicy
    val messageAllowed = visibility.wechatAccessEnabled && visibility.messageAllowedByPolicy
    return CatalogStateResponse(
        vehicleRevision = if (visibility.vehicleAllowed) vehicleRevision * 4L + visibility.vehicleBits else INACCESSIBLE_REVISION,
        workOrderRevision = if (workOrderAllowed) workOrderRevision else INACCESSIBLE_REVISION,
        wechatMessageRevision = if (messageAllowed) wechatMessageRevision else INACCESSIBLE_REVISION,
        attachmentManifestRevision = when {
            !workOrderAllowed && !messageAllowed -> INACCESSIBLE_REVISION
            else -> attachmentManifestRevision * 4L +
                (if (workOrderAllowed) 2L else 0L) +
                (if (messageAllowed) 1L else 0L)
        },
        rebuildGeneration = rebuildGeneration,
        policyRevision = visibility.policyRevision,
        serverTime = serverTime.toString(),
    )
}
