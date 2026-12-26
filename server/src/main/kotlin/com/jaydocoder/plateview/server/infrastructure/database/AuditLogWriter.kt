package com.jaydocoder.plateview.server.infrastructure.database

import com.jaydocoder.plateview.server.jooq.tables.AuditLogs.AUDIT_LOGS
import javax.sql.DataSource
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.jooq.impl.DSL

internal data class AuditEvent(
    val actorId: Long?,
    val actionType: String,
    val targetType: String,
    val targetId: Long?,
    val resultStatus: String,
    val requestId: String?,
    val metadata: JsonObject,
)

internal interface AuditLogWriter {
    fun write(event: AuditEvent)
}

internal class JdbcAuditLogWriter(
    private val dataSource: DataSource,
) : AuditLogWriter {
    override fun write(event: AuditEvent) {
        validate(event)

        dataSource.connection.use { connection ->
            JooqConfiguration.dsl(connection).insertInto(AUDIT_LOGS)
                .columns(
                    DSL.field("actor_id"),
                    DSL.field("action_type"),
                    DSL.field("target_type"),
                    DSL.field("target_id"),
                    DSL.field("result_status"),
                    DSL.field("request_id"),
                    DSL.field("metadata"),
                )
                .values(
                    event.actorId, event.actionType, event.targetType, event.targetId,
                    event.resultStatus, event.requestId,
                    DSL.field("CAST(? AS JSONB)", Json.encodeToString(event.metadata)),
                )
                .execute()
        }
    }

    private fun validate(event: AuditEvent) {
        require(event.actionType.isNotBlank()) { "审计操作类型不能为空" }
        require(event.actionType.length <= 64) { "审计操作类型超出长度限制" }
        require(event.targetType.isNotBlank()) { "审计目标类型不能为空" }
        require(event.targetType.length <= 64) { "审计目标类型超出长度限制" }
        require(event.resultStatus in RESULT_STATUSES) { "审计结果状态无效" }
        require(event.requestId == null || event.requestId.length <= 64) { "请求标识超出长度限制" }
    }

    private companion object {
        val RESULT_STATUSES = setOf("SUCCESS", "FAILURE", "DENIED")
    }
}
