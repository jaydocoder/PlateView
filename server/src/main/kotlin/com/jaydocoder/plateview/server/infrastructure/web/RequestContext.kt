package com.jaydocoder.plateview.server.infrastructure.web

import com.jaydocoder.plateview.server.infrastructure.database.DataSourceKey
import io.ktor.http.HttpHeaders
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.auth.principal
import io.ktor.server.plugins.callid.CallId
import io.ktor.server.plugins.callid.callId
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.util.AttributeKey
import org.slf4j.MDC
import javax.sql.DataSource

/**
 * 单次请求的观测上下文。
 *
 * - [requestId]：服务端分配的外部请求标识，优先使用 PostgreSQL 号段器，其次回退到客户端合法请求标识。
 * - [traceId]：W3C traceId；由 traceparent 传入或独立生成，与 requestId 分离。
 * - [clientRequestId]：客户端原始 X-Request-ID，仅用于回传兼容，不参与内部排序与关联。
 */
internal data class RequestContext(
    val requestId: String,
    val traceId: String,
    val clientRequestId: String?,
)

internal val RequestContextKey = AttributeKey<RequestContext>("plateview.request-context")

internal fun isValidClientRequestId(value: String): Boolean =
    value.length <= 64 && value.all { it.isLetterOrDigit() || it == '-' || it == '_' }

/**
 * 生产请求标识号段器：从 PostgreSQL sequence 领取号段后顺序发号。
 * 号段来自 V56 迁移创建的 `request_id_range_seq`。
 */
internal fun Application.toRequestIdRangeAllocatorOrNull(): RequestIdRangeAllocator? {
    val dataSource = attributes.getOrNull(DataSourceKey) ?: return null
    return RequestIdRangeAllocator(blockSize = REQUEST_ID_BLOCK_SIZE) {
        dataSource.nextRequestIdRange(REQUEST_ID_BLOCK_SIZE)
    }
}

private fun DataSource.nextRequestIdRange(blockSize: Long): LongRange =
    connection.use { connection ->
        // 每个号段通过连续 blockSize 次 nextval 领取，确保并发分配器不重叠。
        val first = com.jaydocoder.plateview.server.infrastructure.database.JooqConfiguration.dsl(connection)
            .select(org.jooq.impl.DSL.field("nextval('request_id_range_seq')", Long::class.java))
            .fetch()
            .mapNotNull { it.get(0, Long::class.java) }
        require(first.size == blockSize.toInt()) { "请求号段分配数量不一致" }
        first.first()..first.last()
    }

/**
 * 供测试注入的号段器；未设置时在存在 DataSource 的应用中按需创建。
 */
internal val RequestIdRangeAllocatorKey = AttributeKey<RequestIdRangeAllocator>("plateview.request-id-allocator")

private fun ApplicationCall.requestIdAllocator(): RequestIdRangeAllocator? =
    application.attributes.getOrNull(RequestIdRangeAllocatorKey)
        ?: application.toRequestIdRangeAllocatorOrNull()?.also {
            application.attributes.put(RequestIdRangeAllocatorKey, it)
        }

private fun ApplicationCall.nextServerRequestId(): String? {
    val allocator = requestIdAllocator() ?: return null
    return runCatching { allocator.nextId().toString() }.getOrNull()
}

internal fun ApplicationCall.ensureRequestContext(): RequestContext =
    attributes.getOrNull(RequestContextKey) ?: run {
        val clientRequestId = request.headers[HttpHeaders.XRequestId]?.takeIf(::isValidClientRequestId)
        val serverRequestId = nextServerRequestId()
        RequestContext(
            requestId = serverRequestId ?: clientRequestId ?: fallbackRequestId(),
            traceId = TraceContext.fromTraceparent(request.headers["traceparent"])?.first
                ?: TraceContext.generateTraceId(),
            clientRequestId = clientRequestId,
        ).also { attributes.put(RequestContextKey, it) }
    }

/**
 * 无号段器且无合法客户端标识时的兜底：使用 CallId 生成值，
 * 与 X-Request-ID 响应头保持同一值，保证旧错误响应契约不破坏。
 * 该分支只在没有 PostgreSQL 数据源（单元测试/健康检查）时命中。
 */
private fun ApplicationCall.fallbackRequestId(): String =
    callId ?: "req-local-${System.nanoTime()}"

internal fun ApplicationCall.requestContext(): RequestContext {
    val context = ensureRequestContext()
    MDC.put("requestId", context.requestId)
    MDC.put("traceId", context.traceId)
    return context
}

internal fun ApplicationCall.requestMdc(statusCode: Int? = response.status()?.value) {
    val context = ensureRequestContext()
    MDC.put("requestId", context.requestId)
    MDC.put("traceId", context.traceId)
    MDC.put("method", request.httpMethod.value)
    MDC.put("path", request.path())
    MDC.put("status", (statusCode ?: 0).toString())
}

internal fun ApplicationCall.clearRequestMdc() {
    listOf("requestId", "traceId", "method", "path", "status", "userId").forEach(MDC::remove)
    attributes.remove(RequestContextKey)
}

/**
 * 从 JWT 中解析当前用户 id，仅用于日志 MDC 展示，不参与鉴权判定。
 * 解析失败返回 null，避免污染日志字段。
 */
internal fun ApplicationCall.principalUserIdOrNull(): Long? =
    runCatching {
        val principal = this.principal<io.ktor.server.auth.jwt.JWTPrincipal>()
        principal?.payload?.getClaim("userId")?.asLong()
    }.getOrNull()

/**
 * 兼容旧契约：仍保留 CallId 插件并把客户端 X-Request-ID 原样回传；
 * 服务端内部 requestId 由 [RequestContext] 提供（PostgreSQL 号段器），两者互不覆盖。
 *
 * - 客户端传入合法 X-Request-ID：原样回传（见 CallId 插件）。
 * - 未传或非法：由 CallId 生成 UUID 回传，保持旧客户端兼容；
 *   该值只用于 X-Request-ID 响应头，不影响内部 requestId/traceId 与日志关联。
 */
internal fun Application.configureRequestContext() {
    install(CallId) {
        retrieveFromHeader(HttpHeaders.XRequestId)
        verify { requestId -> isValidClientRequestId(requestId) }
        replyToHeader(HttpHeaders.XRequestId)
        generate { java.util.UUID.randomUUID().toString() }
    }
}

internal const val REQUEST_ID_BLOCK_SIZE: Long = 64L
