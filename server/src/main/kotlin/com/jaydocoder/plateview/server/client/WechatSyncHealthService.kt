package com.jaydocoder.plateview.server.client

import com.jaydocoder.plateview.server.infrastructure.database.JooqConfiguration
import com.jaydocoder.plateview.server.jooq.tables.WechatSources.WECHAT_SOURCES
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import javax.sql.DataSource
import kotlinx.serialization.Serializable
import org.jooq.impl.DSL

internal class WechatSyncHealthService(private val dataSource: DataSource) {
    fun health(allowed: Boolean): WechatSyncHealthResponse? {
        if (!allowed) return null
        val sources = dataSource.connection.use { connection ->
            JooqConfiguration.dsl(connection)
                .select(
                    DSL.field("collector_status", String::class.java),
                    DSL.field("last_heartbeat_at", Timestamp::class.java),
                    DSL.field("last_uploaded_at", Timestamp::class.java),
                )
                .from(WECHAT_SOURCES)
                .fetch()
                .map { result ->
                    WechatSyncHealthSource(
                        status = result.value1()!!,
                        lastHeartbeatAt = result.value2()?.toInstant(),
                        lastUploadedAt = result.value3()?.toInstant(),
                    )
                }
        }
        return aggregateWechatSyncHealth(sources, Instant.now())
    }
}

internal data class WechatSyncHealthSource(
    val status: String,
    val lastHeartbeatAt: Instant?,
    val lastUploadedAt: Instant?,
)

@Serializable
internal data class WechatSyncHealthResponse(
    val state: String,
    val lastSuccessfulSyncAt: String?,
    val lastHeartbeatAt: String?,
)

internal fun aggregateWechatSyncHealth(
    sources: List<WechatSyncHealthSource>,
    now: Instant,
): WechatSyncHealthResponse {
    val online = sources.filter { source ->
        source.lastHeartbeatAt?.let { Duration.between(it, now) <= Duration.ofSeconds(90) } == true
    }
    val state = when {
        online.any { it.status == "HEALTHY" } -> "ONLINE_HEALTHY"
        online.any { it.status == "CATCHING_UP" } -> "ONLINE_SYNCING"
        online.isNotEmpty() -> "ONLINE_ERROR"
        else -> "OFFLINE"
    }
    return WechatSyncHealthResponse(
        state = state,
        // 首页显示的是各微信群最后一次成功上传的时间，而不是心跳时间。
        lastSuccessfulSyncAt = sources.mapNotNull { it.lastUploadedAt }.maxOrNull()?.toString(),
        lastHeartbeatAt = sources.mapNotNull { it.lastHeartbeatAt }.maxOrNull()?.toString(),
    )
}
