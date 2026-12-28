package com.jaydocoder.plateview.server.client

import com.jaydocoder.plateview.server.infrastructure.database.JooqConfiguration
import com.jaydocoder.plateview.server.infrastructure.web.ApiErrorResponse
import com.jaydocoder.plateview.server.infrastructure.web.requestContext
import com.jaydocoder.plateview.server.infrastructure.web.respondApiError
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.sse.SSEServerContent
import io.ktor.server.sse.ServerSSESession
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import javax.sql.DataSource
import org.jooq.impl.DSL
import org.slf4j.Logger

internal const val CATALOG_EVENTS_PATH = "/client/catalog-events"
private const val HEARTBEAT_MILLIS = 15_000L
private const val WRITE_TIMEOUT_MILLIS = 5_000L

internal class CatalogEventStream(
    private val scope: CoroutineScope,
    private val dataSource: DataSource,
    private val state: CatalogStateService,
    private val signals: MutableStateFlow<Long>,
    private val log: Logger,
    private val enabled: Boolean,
    private val accountLimit: Int,
    private val instanceLimit: Int,
) {
    private val accounts = mutableMapOf<Long, Account>()
    private var activeStreams = 0

    suspend fun serve(call: ApplicationCall, principal: JWTPrincipal) {
        if (!enabled) return call.reject(HttpStatusCode.ServiceUnavailable, "CATALOG_SSE_DISABLED", "目录通知未启用", 60)
        val userId = principal.payload.getClaim("userId").asLong()
        val authVersion = principal.payload.getClaim("authVersion").asLong()
        val role = principal.payload.getClaim("role").asString()
        val expiresAt = principal.payload.expiresAt?.toInstant()
        if (userId == null || authVersion == null || role == null || expiresAt == null || !expiresAt.isAfter(Instant.now())) {
            return call.reject(HttpStatusCode.Unauthorized, "UNAUTHENTICATED", "登录状态已失效，请重新登录")
        }
        val account = acquire(userId)
            ?: return call.reject(HttpStatusCode.TooManyRequests, "CATALOG_SSE_LIMIT", "目录通知连接数已达上限", 15)
        try {
            val initial = withTimeoutOrNull(WRITE_TIMEOUT_MILLIS) { account.checks.filterNotNull().first() }
            if (initial == null || initial.failed) {
                return call.reject(HttpStatusCode.ServiceUnavailable, "CATALOG_SSE_UNAVAILABLE", "目录通知暂不可用", 15)
            }
            if (!initial.authorizes(authVersion, role) || !expiresAt.isAfter(Instant.now())) {
                return call.reject(HttpStatusCode.Unauthorized, "UNAUTHENTICATED", "登录状态已失效，请重新登录")
            }
            call.response.header(HttpHeaders.CacheControl, "no-store, no-transform")
            call.response.header("X-Accel-Buffering", "no")
            // 用官方流响应配合 documentedGet，在发送 200 前完成鉴权及限流。
            call.respond(SSEServerContent(call, { stream(account, authVersion, role, expiresAt) }))
        } finally {
            release(userId, account)
        }
    }

    private suspend fun ServerSSESession.stream(account: Account, authVersion: Long, role: String, expiresAt: Instant) {
        var reason = "连接结束"
        try {
            val initial = account.checks.value ?: return
            if (!initial.authorizes(authVersion, role)) {
                reason = "会话已失效"
                return
            }
            val remaining = expiresAt.toEpochMilli() - System.currentTimeMillis()
            if (remaining <= 0) return
            withTimeoutOrNull(remaining) {
                sendFrame("ready")
                var previous = initial
                var notified = initial.vector
                var lastSignal = initial.signal
                while (true) {
                    val fresh = account.checks.filterNotNull().first { it !== previous }
                    if (!fresh.authorizes(authVersion, role)) {
                        reason = if (fresh.failed) "权限复核失败" else "会话已失效"
                        return@withTimeoutOrNull
                    }
                    if (fresh.signal != lastSignal) {
                        if (fresh.vector != notified) sendFrame("catalog-changed")
                        notified = fresh.vector
                        lastSignal = fresh.signal
                    }
                    if (fresh.heartbeat != previous.heartbeat) {
                        withTimeout(WRITE_TIMEOUT_MILLIS) { send(comments = "keepalive") }
                    }
                    previous = fresh
                }
            } ?: run { reason = "令牌到期" }
        } catch (_: TimeoutCancellationException) {
            reason = "写入超时"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            reason = "传输中断"
        } finally {
            log.debug("目录事件流断开；原因={}", reason)
        }
    }

    private suspend fun ServerSSESession.sendFrame(event: String) =
        withTimeout(WRITE_TIMEOUT_MILLIS) { send(event = event, data = "{}") }

    @Synchronized
    private fun acquire(userId: Long): Account? {
        val existing = accounts[userId]
        if (activeStreams >= instanceLimit || (existing?.streams ?: 0) >= accountLimit) return null
        val account = existing ?: Account().also { created ->
            accounts[userId] = created
            created.job = scope.launch(Dispatchers.IO) { checkAccount(userId, created) }
        }
        activeStreams++
        account.streams++
        return account
    }

    @Synchronized
    private fun release(userId: Long, account: Account) {
        activeStreams--
        if (--account.streams == 0) {
            accounts.remove(userId)
            account.job.cancel()
        }
    }

    private suspend fun CoroutineScope.checkAccount(userId: Long, account: Account) {
        var signal = signals.value
        var heartbeat = 0L
        var nextBeat = System.nanoTime() + HEARTBEAT_MILLIS * 1_000_000L
        while (isActive) {
            val check = try {
                val revisions = state.currentSnapshot()
                JooqConfiguration.repeatableRead(dataSource) { connection ->
                    val row = JooqConfiguration.dsl(connection).fetchOne(
                        """SELECT u.auth_version, COALESCE(r.role_code, 'USER')
                           FROM users u LEFT JOIN user_roles r ON r.user_id = u.id
                           WHERE u.id = ? AND u.status = 'ACTIVE'""", userId,
                    )
                    val visible = row?.let { state.state(connection, userId, revisions) }
                    Check(signal, heartbeat, row?.get(0, Long::class.java), row?.get(1, String::class.java), visible?.eventVector())
                }
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                log.warn("目录事件流权限复核失败；类型={}", failure.javaClass.simpleName)
                Check(signal, heartbeat, null, null, null, failed = true)
            }
            account.checks.value = check
            val wait = ((nextBeat - System.nanoTime()) / 1_000_000L).coerceAtLeast(1L)
            signal = withTimeoutOrNull(wait) { signals.first { it != signal } } ?: signals.value
            if (System.nanoTime() >= nextBeat) {
                heartbeat++
                nextBeat += HEARTBEAT_MILLIS * 1_000_000L
                if (nextBeat <= System.nanoTime()) nextBeat = System.nanoTime() + HEARTBEAT_MILLIS * 1_000_000L
            }
        }
    }

    private class Account {
        val checks = MutableStateFlow<Check?>(null)
        var streams = 0
        lateinit var job: Job
    }

    private class Check(
        val signal: Long,
        val heartbeat: Long,
        val authVersion: Long?,
        val role: String?,
        val vector: List<Long>?,
        val failed: Boolean = false,
    ) {
        fun authorizes(version: Long, claimedRole: String) = !failed && authVersion == version && role == claimedRole
    }
}

private fun CatalogStateResponse.eventVector() = listOf(
    vehicleRevision, workOrderRevision, wechatMessageRevision, attachmentManifestRevision,
    if (workOrderRevision >= 0 || wechatMessageRevision >= 0) rebuildGeneration else -1,
)

private suspend fun ApplicationCall.reject(status: HttpStatusCode, code: String, message: String, retry: Int? = null) {
    if (retry != null) response.header(HttpHeaders.RetryAfter, retry.toString())
    respondApiError(status, ApiErrorResponse(code, message, requestContext().requestId))
}
