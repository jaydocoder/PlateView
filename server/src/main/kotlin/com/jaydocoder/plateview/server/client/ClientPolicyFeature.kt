package com.jaydocoder.plateview.server.client

import com.jaydocoder.plateview.server.auth.AuthorizationService
import com.jaydocoder.plateview.server.auth.PermissionCode
import com.jaydocoder.plateview.server.infrastructure.database.DataSourceKey
import com.jaydocoder.plateview.server.infrastructure.database.JooqConfiguration
import com.jaydocoder.plateview.server.infrastructure.web.ApiErrorResponse
import com.jaydocoder.plateview.server.infrastructure.web.OPENAPI_SPEC_ID
import com.jaydocoder.plateview.server.jooq.tables.AuditLogs.AUDIT_LOGS
import com.jaydocoder.plateview.server.jooq.tables.ClientInstanceState.CLIENT_INSTANCE_STATE
import com.jaydocoder.plateview.server.jooq.tables.ClientRuntimePolicy.CLIENT_RUNTIME_POLICY
import com.jaydocoder.plateview.server.jooq.tables.Users.USERS
import io.github.smiley4.ktorswaggerui.dsl.routing.get as documentedGet
import io.github.smiley4.ktorswaggerui.dsl.routing.post as documentedPost
import io.github.smiley4.ktorswaggerui.dsl.routing.put as documentedPut
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.application.log
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.principal
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.sql.Connection
import java.time.Duration
import javax.sql.DataSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jooq.impl.DSL

internal fun Application.configureClientPolicyFeature() {
    val dataSource = attributes.getOrNull(DataSourceKey) ?: return
    val service = ClientPolicyService(dataSource)
    val catalogStateService = catalogStateService(dataSource)
    val config = environment.config
    val catalogSignals = MutableStateFlow(0L)
    val catalogEvents = CatalogEventStream(
        this, dataSource, catalogStateService, catalogSignals, log,
        enabled = config.propertyOrNull("catalog.sseEnabled")?.getString()?.toBooleanStrictOrNull() == true,
        accountLimit = config.propertyOrNull("catalog.sseAccountLimit")?.getString()?.toIntOrNull()?.takeIf { it > 0 } ?: 5,
        instanceLimit = config.propertyOrNull("catalog.sseInstanceLimit")?.getString()?.toIntOrNull()?.takeIf { it > 0 } ?: 200,
    )
    startCatalogListener(catalogStateService, catalogSignals)
    routing {
        authenticate("access-token") {
            documentedGet("/client/runtime-policy", {
                specId = OPENAPI_SPEC_ID
                summary = "读取客户端运行时策略"
                description = "返回当前用户的策略版本、结果上限与端点配置"
                tags = setOf("ClientPolicy")
                response { code(HttpStatusCode.OK) { body<ClientRuntimePolicyResponse>() } }
            }) {
                val principal = call.principal<JWTPrincipal>()!!
                val userId = principal.payload.getClaim("userId").asLong()
                call.respond(service.runtimePolicy(userId))
            }
            documentedGet("/client/catalog-state", {
                specId = OPENAPI_SPEC_ID
                summary = "读取客户端目录状态"
                description = "返回车辆/工单/消息/附件目录修订号"
                tags = setOf("ClientPolicy")
                response { code(HttpStatusCode.OK) { body<CatalogStateResponse>() } }
            }) {
                val userId = call.principal<JWTPrincipal>()!!.payload.getClaim("userId").asLong()
                call.respond(catalogStateService.state(userId))
            }
            documentedGet(CATALOG_EVENTS_PATH, {
                specId = OPENAPI_SPEC_ID
                summary = "订阅客户端目录变更提示"
                description = "ready 和 catalog-changed 的数据均为固定空对象；每 15 秒发送保活注释。不重放事件；收到提示或重连时重新读取 /client/catalog-state，轮询不停止。"
                tags = setOf("ClientPolicy")
                response {
                    code(HttpStatusCode.OK) {
                        description = "目录提示流（无业务数据）"
                        body<String> { mediaTypes(ContentType.Text.EventStream) }
                    }
                    code(HttpStatusCode.Unauthorized) { body<ApiErrorResponse>() }
                    code(HttpStatusCode.TooManyRequests) { description = "连接数超限，遵守 Retry-After"; body<ApiErrorResponse>() }
                    code(HttpStatusCode.ServiceUnavailable) { description = "流未启用或暂不可用，遵守 Retry-After"; body<ApiErrorResponse>() }
                }
            }) {
                catalogEvents.serve(call, call.principal<JWTPrincipal>()!!)
            }
            documentedPost("/client/cache-reset/ack", {
                specId = OPENAPI_SPEC_ID
                summary = "客户端确认缓存重置"
                description = "客户端上报已应用的缓存重置与策略版本"
                tags = setOf("ClientPolicy")
                request { body<ClientPolicyAckRequest>() }
                response { code(HttpStatusCode.NoContent) { description = "确认成功" } }
            }) {
                val userId = call.principal<JWTPrincipal>()!!.payload.getClaim("userId").asLong()
                service.acknowledge(userId, call.receive())
                call.respond(HttpStatusCode.NoContent)
            }
            route("/admin/client-policy") {
                documentedGet({
                    specId = OPENAPI_SPEC_ID
                    summary = "读取管理端客户端策略"
                    tags = setOf("ClientPolicy")
                    response { code(HttpStatusCode.OK) { body<ClientPolicyResponse>() } }
                }) {
                    val actorId = call.requirePrimaryAdministrator(service) ?: return@documentedGet
                    call.respond(service.adminPolicy(actorId))
                }
                documentedPut({
                    specId = OPENAPI_SPEC_ID
                    summary = "更新客户端策略"
                    tags = setOf("ClientPolicy")
                    request { body<ClientPolicyUpdateRequest>() }
                    response { code(HttpStatusCode.OK) { body<ClientPolicyResponse>() } }
                }) {
                    val actorId = call.requirePrimaryAdministrator(service) ?: return@documentedPut
                    call.respond(service.updatePolicy(actorId, call.receive()))
                }
                documentedPut("/limits", {
                    specId = OPENAPI_SPEC_ID
                    summary = "更新结果数量上限"
                    tags = setOf("ClientPolicy")
                    request { body<ClientPolicyLimitsUpdateRequest>() }
                    response { code(HttpStatusCode.OK) { body<ClientPolicyResponse>() } }
                }) {
                    val actorId = call.requirePrimaryAdministrator(service) ?: return@documentedPut
                    call.respond(service.updateLimits(actorId, call.receive()))
                }
                documentedPut("/api-endpoint", {
                    specId = OPENAPI_SPEC_ID
                    summary = "更新 API 端点"
                    tags = setOf("ClientPolicy")
                    request { body<ClientEndpointUpdateRequest>() }
                    response { code(HttpStatusCode.OK) { body<ClientPolicyResponse>() } }
                }) {
                    val actorId = call.requirePrimaryAdministrator(service) ?: return@documentedPut
                    call.respond(service.updateApiEndpoint(actorId, call.receive()))
                }
                documentedPut("/update-endpoint", {
                    specId = OPENAPI_SPEC_ID
                    summary = "更新更新服务端点"
                    tags = setOf("ClientPolicy")
                    request { body<ClientEndpointUpdateRequest>() }
                    response { code(HttpStatusCode.OK) { body<ClientPolicyResponse>() } }
                }) {
                    val actorId = call.requirePrimaryAdministrator(service) ?: return@documentedPut
                    call.respond(service.updateUpdateEndpoint(actorId, call.receive()))
                }
                documentedPost("/api-endpoint/test", {
                    specId = OPENAPI_SPEC_ID
                    summary = "测试 API 端点连通性"
                    tags = setOf("ClientPolicy")
                    request { body<EndpointTestRequest>() }
                    response { code(HttpStatusCode.OK) { body<EndpointTestResponse>() } }
                }) {
                    call.requirePrimaryAdministrator(service) ?: return@documentedPost
                    val request = call.receive<EndpointTestRequest>()
                    call.respond(service.testApiEndpoint(request.baseUrl))
                }
                documentedPost("/update-endpoint/test", {
                    specId = OPENAPI_SPEC_ID
                    summary = "测试更新服务端点连通性"
                    tags = setOf("ClientPolicy")
                    request { body<EndpointTestRequest>() }
                    response { code(HttpStatusCode.OK) { body<EndpointTestResponse>() } }
                }) {
                    call.requirePrimaryAdministrator(service) ?: return@documentedPost
                    val request = call.receive<EndpointTestRequest>()
                    call.respond(service.testUpdateEndpoint(request.baseUrl))
                }
            }
            documentedPost("/admin/users/{userId}/cache-reset", {
                specId = OPENAPI_SPEC_ID
                summary = "触发用户缓存重置"
                description = "为指定用户发起客户端缓存重置并返回当前完成状态"
                tags = setOf("ClientPolicy")
                request { pathParameter<String>("userId") { description = "账号标识" } }
                response { code(HttpStatusCode.OK) { body<CacheResetStatusResponse>() } }
            }) {
                val actorId = call.requirePrimaryAdministrator(service) ?: return@documentedPost
                val userId = call.parameters["userId"]?.toLongOrNull()
                    ?: throw IllegalArgumentException("用户标识无效")
                call.respond(service.requestCacheReset(actorId, userId))
            }
        }
    }
}

private suspend fun io.ktor.server.application.ApplicationCall.requirePrimaryAdministrator(
    service: ClientPolicyService,
): Long? {
    val actorId = principal<JWTPrincipal>()!!.payload.getClaim("userId").asLong()
    if (!service.hasPermission(actorId, PermissionCode.CLIENT_POLICY_MANAGE)) {
        respond(HttpStatusCode.Forbidden, mapOf("message" to "没有客户端策略管理权限"))
        return null
    }
    return actorId
}

internal class ClientPolicyService(private val dataSource: DataSource) {
    private val authorization = AuthorizationService(dataSource)
    fun hasPermission(userId: Long, code: PermissionCode): Boolean = authorization.hasPermission(userId, code)

    fun runtimePolicy(userId: Long): ClientRuntimePolicyResponse = dataSource.connection.use { connection ->
        val policy = connection.readPolicy()
        val row = JooqConfiguration.dsl(connection).select(
                DSL.field("username", String::class.java), DSL.field("cache_reset_revision", Long::class.java),
            ).from(USERS).where(DSL.field("id").eq(userId)).fetchOne()
            ?: throw IllegalArgumentException("用户不存在")
        val user = row.get(0, String::class.java) to (row.get(1, Long::class.java) ?: 0L)
        policy.toRuntime(authorization.hasPermission(connection, userId, PermissionCode.CLIENT_POLICY_MANAGE), user.second)
    }

    fun resultLimits(userId: Long): ClientResultLimits {
        val policy = runtimePolicy(userId)
        return ClientResultLimits(
            vehicle = policy.vehicleResultLimit,
            workOrder = policy.workOrderResultLimit,
            wechatMessage = policy.wechatMessageResultLimit,
        )
    }

    fun adminPolicy(actorId: Long): ClientPolicyResponse = dataSource.connection.use { connection ->
        if (!authorization.hasPermission(actorId, PermissionCode.CLIENT_POLICY_MANAGE)) throw com.jaydocoder.plateview.server.auth.AuthorizationDeniedException(actorId, PermissionCode.CLIENT_POLICY_MANAGE)
        val policy = connection.readPolicy()
        val confirmationRow = JooqConfiguration.dsl(connection)
            .select(
                DSL.count(),
                DSL.count().filterWhere(DSL.field("applied_policy_revision", Long::class.java).ge(policy.revision)),
                DSL.max(DSL.field("last_seen_at", java.sql.Timestamp::class.java)).cast(String::class.java),
            )
            .from(CLIENT_INSTANCE_STATE)
            .fetchOne()!!
        val confirmation = Triple(confirmationRow.get(0, Int::class.java) ?: 0, confirmationRow.get(1, Int::class.java) ?: 0, confirmationRow.get(2, String::class.java))
        val cacheResetStatuses = JooqConfiguration.dsl(connection)
            .select(
                DSL.field("u.id", Long::class.java),
                DSL.field("u.cache_reset_revision", Long::class.java),
                DSL.count(DSL.field("c.client_instance_id", Long::class.java)),
                DSL.count(DSL.field("c.client_instance_id", Long::class.java))
                    .filterWhere(
                        DSL.field("c.applied_cache_reset_revision", Long::class.java)
                            .ge(DSL.field("u.cache_reset_revision", Long::class.java)),
                    ),
                DSL.max(DSL.field("c.last_seen_at", java.sql.Timestamp::class.java)).cast(String::class.java),
            )
            .from(USERS.`as`("u"))
            .leftJoin(CLIENT_INSTANCE_STATE.`as`("c"))
            .on(DSL.field("c.user_id").eq(DSL.field("u.id")))
            .where(DSL.field("u.cache_reset_requested_at").isNotNull)
            .groupBy(DSL.field("u.id"), DSL.field("u.cache_reset_revision"))
            .orderBy(DSL.field("u.id"))
            .fetch()
            .map { result ->
                val clients = result.value3() ?: 0
                val completed = result.value4() ?: 0
                CacheResetStatusResponse(
                    result.value1()!!, result.value2() ?: 0L, clients, completed,
                    when {
                        clients == 0 -> "WAITING"
                        completed == 0 -> "SENT"
                        completed < clients -> "PARTIAL"
                        else -> "COMPLETED"
                    },
                    result.value5(),
                )
            }
        policy.toResponse(confirmation.first, confirmation.second, confirmation.third, cacheResetStatuses)
    }

    fun updatePolicy(actorId: Long, request: ClientPolicyUpdateRequest): ClientPolicyResponse {
        require(request.vehicleResultLimit in 0..50) { "匹配车辆数量必须在0至50之间" }
        require(request.workOrderResultLimit in 0..50) { "微信车单数量必须在0至50之间" }
        require(request.wechatMessageResultLimit in 0..50) { "微信聊天数量必须在0至50之间" }
        val apiUrl = normalizeBaseUrl(request.apiBaseUrl)
        val updateUrl = normalizeBaseUrl(request.updateBaseUrl)
        val current = dataSource.connection.use { connection ->
            if (!authorization.hasPermission(actorId, PermissionCode.CLIENT_POLICY_MANAGE)) throw com.jaydocoder.plateview.server.auth.AuthorizationDeniedException(actorId, PermissionCode.CLIENT_POLICY_MANAGE)
            connection.readPolicy()
        }
        if (current.apiBaseUrl != apiUrl) testApiEndpoint(apiUrl)
        if (current.updateBaseUrl != updateUrl) testUpdateEndpoint(updateUrl)
        dataSource.connection.use { connection ->
            if (!authorization.hasPermission(actorId, PermissionCode.CLIENT_POLICY_MANAGE)) throw com.jaydocoder.plateview.server.auth.AuthorizationDeniedException(actorId, PermissionCode.CLIENT_POLICY_MANAGE)
            JooqConfiguration.dsl(connection)
                .update(CLIENT_RUNTIME_POLICY)
                .set(DSL.field("revision", Int::class.java), DSL.field("revision", Int::class.java).plus(1))
                .set(DSL.field("vehicle_result_limit", Int::class.java), request.vehicleResultLimit)
                .set(DSL.field("work_order_result_limit", Int::class.java), request.workOrderResultLimit)
                .set(DSL.field("wechat_message_result_limit", Int::class.java), request.wechatMessageResultLimit)
                .set(
                    DSL.field("previous_api_base_url", String::class.java),
                    DSL.`when`(
                        DSL.field("active_api_base_url", String::class.java).ne(apiUrl),
                        DSL.field("active_api_base_url", String::class.java),
                    ).otherwise(DSL.field("previous_api_base_url", String::class.java)),
                )
                .set(DSL.field("active_api_base_url", String::class.java), apiUrl)
                .set(
                    DSL.field("previous_update_base_url", String::class.java),
                    DSL.`when`(
                        DSL.field("active_update_base_url", String::class.java).ne(updateUrl),
                        DSL.field("active_update_base_url", String::class.java),
                    ).otherwise(DSL.field("previous_update_base_url", String::class.java)),
                )
                .set(DSL.field("active_update_base_url", String::class.java), updateUrl)
                .set(DSL.field("updated_at", java.sql.Timestamp::class.java), DSL.currentTimestamp())
                .set(DSL.field("updated_by", Long::class.java), actorId)
                .where(DSL.field("id", Int::class.java).eq(1))
                .execute()
            connection.writeAudit(actorId, "CLIENT_POLICY_UPDATE", "CLIENT_POLICY", 1)
        }
        return adminPolicy(actorId)
    }

    fun updateLimits(actorId: Long, request: ClientPolicyLimitsUpdateRequest): ClientPolicyResponse {
        require(request.vehicleResultLimit in 0..50) { "匹配车辆数量必须在0至50之间" }
        require(request.workOrderResultLimit in 0..50) { "微信车单数量必须在0至50之间" }
        require(request.wechatMessageResultLimit in 0..50) { "微信聊天数量必须在0至50之间" }
        dataSource.connection.use { connection ->
            if (!authorization.hasPermission(actorId, PermissionCode.CLIENT_POLICY_MANAGE)) throw com.jaydocoder.plateview.server.auth.AuthorizationDeniedException(actorId, PermissionCode.CLIENT_POLICY_MANAGE)
            JooqConfiguration.dsl(connection)
                .update(CLIENT_RUNTIME_POLICY)
                .set(DSL.field("revision", Int::class.java), DSL.field("revision", Int::class.java).plus(1))
                .set(DSL.field("vehicle_result_limit", Int::class.java), request.vehicleResultLimit)
                .set(DSL.field("work_order_result_limit", Int::class.java), request.workOrderResultLimit)
                .set(DSL.field("wechat_message_result_limit", Int::class.java), request.wechatMessageResultLimit)
                .set(DSL.field("updated_at", java.sql.Timestamp::class.java), DSL.currentTimestamp())
                .set(DSL.field("updated_by", Long::class.java), actorId)
                .where(DSL.field("id", Int::class.java).eq(1))
                .execute()
            connection.writeAudit(actorId, "CLIENT_POLICY_LIMITS_UPDATE", "CLIENT_POLICY", 1)
        }
        return adminPolicy(actorId)
    }

    fun updateApiEndpoint(actorId: Long, request: ClientEndpointUpdateRequest): ClientPolicyResponse {
        val apiUrl = normalizeBaseUrl(request.baseUrl)
        dataSource.connection.use { connection ->
            if (!authorization.hasPermission(actorId, PermissionCode.CLIENT_POLICY_MANAGE)) throw com.jaydocoder.plateview.server.auth.AuthorizationDeniedException(actorId, PermissionCode.CLIENT_POLICY_MANAGE)
            val current = connection.readPolicy()
            if (current.apiBaseUrl != apiUrl) testApiEndpoint(apiUrl)
            JooqConfiguration.dsl(connection)
                .update(CLIENT_RUNTIME_POLICY)
                .set(DSL.field("revision", Int::class.java), DSL.field("revision", Int::class.java).plus(1))
                .set(
                    DSL.field("previous_api_base_url", String::class.java),
                    DSL.`when`(
                        DSL.field("active_api_base_url", String::class.java).ne(apiUrl),
                        DSL.field("active_api_base_url", String::class.java),
                    ).otherwise(DSL.field("previous_api_base_url", String::class.java)),
                )
                .set(DSL.field("active_api_base_url", String::class.java), apiUrl)
                .set(DSL.field("updated_at", java.sql.Timestamp::class.java), DSL.currentTimestamp())
                .set(DSL.field("updated_by", Long::class.java), actorId)
                .where(DSL.field("id", Int::class.java).eq(1))
                .execute()
            connection.writeAudit(actorId, "CLIENT_POLICY_API_ENDPOINT_UPDATE", "CLIENT_POLICY", 1)
        }
        return adminPolicy(actorId)
    }

    fun updateUpdateEndpoint(actorId: Long, request: ClientEndpointUpdateRequest): ClientPolicyResponse {
        val updateUrl = normalizeBaseUrl(request.baseUrl)
        dataSource.connection.use { connection ->
            if (!authorization.hasPermission(actorId, PermissionCode.CLIENT_POLICY_MANAGE)) throw com.jaydocoder.plateview.server.auth.AuthorizationDeniedException(actorId, PermissionCode.CLIENT_POLICY_MANAGE)
            val current = connection.readPolicy()
            if (current.updateBaseUrl != updateUrl) testUpdateEndpoint(updateUrl)
            JooqConfiguration.dsl(connection)
                .update(CLIENT_RUNTIME_POLICY)
                .set(DSL.field("revision", Int::class.java), DSL.field("revision", Int::class.java).plus(1))
                .set(
                    DSL.field("previous_update_base_url", String::class.java),
                    DSL.`when`(
                        DSL.field("active_update_base_url", String::class.java).ne(updateUrl),
                        DSL.field("active_update_base_url", String::class.java),
                    ).otherwise(DSL.field("previous_update_base_url", String::class.java)),
                )
                .set(DSL.field("active_update_base_url", String::class.java), updateUrl)
                .set(DSL.field("updated_at", java.sql.Timestamp::class.java), DSL.currentTimestamp())
                .set(DSL.field("updated_by", Long::class.java), actorId)
                .where(DSL.field("id", Int::class.java).eq(1))
                .execute()
            connection.writeAudit(actorId, "CLIENT_POLICY_UPDATE_ENDPOINT_UPDATE", "CLIENT_POLICY", 1)
        }
        return adminPolicy(actorId)
    }

    fun requestCacheReset(actorId: Long, userId: Long): CacheResetStatusResponse = JooqConfiguration.transaction(dataSource) { connection ->
        if (!authorization.hasPermission(actorId, PermissionCode.CLIENT_POLICY_MANAGE)) throw com.jaydocoder.plateview.server.auth.AuthorizationDeniedException(actorId, PermissionCode.CLIENT_POLICY_MANAGE)
        val resetRevision = DSL.field("cache_reset_revision", Long::class.java)
        val revision = JooqConfiguration.dsl(connection).update(USERS)
            .set(resetRevision, resetRevision.plus(1))
            .set(DSL.field("cache_reset_requested_at", java.sql.Timestamp::class.java), DSL.currentTimestamp())
            .set(DSL.field("cache_reset_requested_by", Long::class.java), actorId)
            .where(DSL.field("id", Long::class.java).eq(userId))
            .returningResult(resetRevision).fetchOne()?.value1()
            ?: throw IllegalArgumentException("用户不存在")
        connection.writeAudit(actorId, "CLIENT_CACHE_RESET_REQUEST", "USER", userId)
        connection.cacheResetStatus(userId, revision)
    }

    fun acknowledge(userId: Long, request: ClientPolicyAckRequest) {
        require(request.clientInstanceId.matches(Regex("[A-Za-z0-9_-]{8,64}"))) { "客户端实例编号无效" }
        dataSource.connection.use { connection ->
            JooqConfiguration.dsl(connection).insertInto(CLIENT_INSTANCE_STATE)
                .set(DSL.field("user_id", Long::class.java), userId)
                .set(DSL.field("client_instance_id", String::class.java), request.clientInstanceId)
                .set(DSL.field("applied_cache_reset_revision", Long::class.java), request.appliedCacheResetRevision)
                .set(DSL.field("applied_policy_revision", Long::class.java), request.appliedPolicyRevision)
                .set(DSL.field("last_api_base_url", String::class.java), request.apiBaseUrl)
                .set(DSL.field("last_update_base_url", String::class.java), request.updateBaseUrl)
                .set(DSL.field("last_seen_at", java.sql.Timestamp::class.java), DSL.currentTimestamp())
                .onConflict(DSL.field("user_id"), DSL.field("client_instance_id"))
                .doUpdate()
                .set(
                    DSL.field("applied_cache_reset_revision", Long::class.java),
                    DSL.greatest(
                        DSL.field("client_instance_state.applied_cache_reset_revision", Long::class.java),
                        DSL.excluded(DSL.field("applied_cache_reset_revision", Long::class.java)),
                    ),
                )
                .set(
                    DSL.field("applied_policy_revision", Long::class.java),
                    DSL.greatest(
                        DSL.field("client_instance_state.applied_policy_revision", Long::class.java),
                        DSL.excluded(DSL.field("applied_policy_revision", Long::class.java)),
                    ),
                )
                .set(DSL.field("last_api_base_url", String::class.java), DSL.excluded(DSL.field("last_api_base_url", String::class.java)))
                .set(DSL.field("last_update_base_url", String::class.java), DSL.excluded(DSL.field("last_update_base_url", String::class.java)))
                .set(DSL.field("last_seen_at", java.sql.Timestamp::class.java), DSL.currentTimestamp())
                .execute()
        }
    }

    fun testApiEndpoint(value: String): EndpointTestResponse {
        val baseUrl = normalizeBaseUrl(value)
        val response = httpGet(URI.create(baseUrl).resolve("health"))
        require(response.statusCode() in 200..299) { "新后台健康检查失败：HTTP ${response.statusCode()}" }
        return EndpointTestResponse(true, "后台服务连接正常")
    }

    fun testUpdateEndpoint(value: String): EndpointTestResponse {
        val baseUrl = normalizeBaseUrl(value)
        val manifest = httpGet(URI.create(baseUrl).resolve("latest.json"))
        require(manifest.statusCode() in 200..299) { "更新清单加载失败：HTTP ${manifest.statusCode()}" }
        val json = Json.parseToJsonElement(manifest.body()).jsonObject
        require(json["versionName"]?.jsonPrimitive?.content?.isNotBlank() == true) { "更新清单缺少版本号" }
        val legacyArtifact = json["apkPath"]?.jsonPrimitive?.content?.let { path ->
            mapOf("apkPath" to path,
                "sha256" to json["sha256"]?.jsonPrimitive?.content.orEmpty(),
                "sizeBytes" to json["sizeBytes"]?.jsonPrimitive?.content.orEmpty())
        }
        val artifacts = json["artifacts"]?.jsonObject?.mapValues { (_, value) ->
            val item = value.jsonObject
            mapOf(
                "apkPath" to item["apkPath"]?.jsonPrimitive?.content.orEmpty(),
                "sha256" to item["sha256"]?.jsonPrimitive?.content.orEmpty(),
                "sizeBytes" to item["sizeBytes"]?.jsonPrimitive?.content.orEmpty(),
            )
        }.orEmpty().ifEmpty { mapOf("universal" to checkNotNull(legacyArtifact) { "更新清单缺少APK路径" }) }
        listOf("arm64-v8a", "armeabi-v7a", "universal").forEach { architecture ->
            val artifact = artifacts[architecture] ?: throw IllegalArgumentException("更新清单缺少$architecture APK")
            validateUpdateArtifact(baseUrl, artifact)
        }
        return EndpointTestResponse(true, "更新服务连接正常")
    }

    private fun validateUpdateArtifact(baseUrl: String, artifact: Map<String, String>) {
        val apkPath = artifact["apkPath"].orEmpty()
        require(apkPath.isNotBlank() && !URI.create(apkPath).isAbsolute) { "更新清单必须提供相对APK路径" }
        val expectedSha256 = artifact["sha256"].orEmpty().lowercase()
        require(expectedSha256.matches(Regex("[a-f0-9]{64}"))) { "更新清单摘要无效" }
        val expectedSize = artifact["sizeBytes"]?.toLongOrNull()
        require(expectedSize != null && expectedSize > 0) { "更新清单文件大小无效" }
        val apkUri = URI.create(baseUrl).resolve(apkPath)
        val range = httpRange(apkUri)
        require(range.statusCode() in listOf(200, 206) && range.body().isNotEmpty()) { "APK文件不可下载" }
        require(!range.headers().firstValue("Content-Type").orElse("").contains("text/html", ignoreCase = true)) { "APK地址返回了网页内容" }
        val apk = httpStream(apkUri)
        require(apk.statusCode() in 200..299) { "APK文件不可下载" }
        val digest = MessageDigest.getInstance("SHA-256")
        var actualSize = 0L
        apk.body().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
                actualSize += count
            }
        }
        require(actualSize == expectedSize) { "APK文件大小与清单不一致" }
        val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
        require(actualSha256 == expectedSha256) { "APK文件摘要与清单不一致" }
    }

    private fun httpGet(uri: URI): HttpResponse<String> = HTTP_CLIENT.send(
        HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).GET().build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private fun httpRange(uri: URI): HttpResponse<ByteArray> = HTTP_CLIENT.send(
        HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).header("Range", "bytes=0-1023").GET().build(),
        HttpResponse.BodyHandlers.ofByteArray(),
    )

    private fun httpStream(uri: URI): HttpResponse<java.io.InputStream> = HTTP_CLIENT.send(
        HttpRequest.newBuilder(uri).timeout(Duration.ofMinutes(5)).GET().build(),
        HttpResponse.BodyHandlers.ofInputStream(),
    )

    private fun Connection.readPolicy(): ClientPolicyRecord {
        val row = JooqConfiguration.dsl(this).select(
            DSL.field("revision", Long::class.java), DSL.field("vehicle_result_limit", Int::class.java),
            DSL.field("work_order_result_limit", Int::class.java), DSL.field("wechat_message_result_limit", Int::class.java),
            DSL.field("active_api_base_url", String::class.java), DSL.field("previous_api_base_url", String::class.java),
            DSL.field("active_update_base_url", String::class.java), DSL.field("previous_update_base_url", String::class.java),
            DSL.field("updated_at::text", String::class.java),
        ).from(CLIENT_RUNTIME_POLICY).where(DSL.field("id").eq(1)).fetchOne()
            ?: error("客户端策略尚未初始化")
        return ClientPolicyRecord(
            row.get(0, Long::class.java) ?: 0L, row.get(1, Int::class.java) ?: 0,
            row.get(2, Int::class.java) ?: 0, row.get(3, Int::class.java) ?: 0,
            row.get(4, String::class.java).orEmpty(), row.get(5, String::class.java),
            row.get(6, String::class.java).orEmpty(), row.get(7, String::class.java), row.get(8, String::class.java).orEmpty(),
        )
    }

    private fun normalizeBaseUrl(value: String): String {
        val normalized = value.trim().let { if (it.endsWith('/')) it else "$it/" }
        val uri = URI.create(normalized)
        require(uri.scheme == "https" || (uri.scheme == "http" && uri.host in LOCAL_HOSTS)) { "服务地址必须使用HTTPS" }
        require(!uri.host.isNullOrBlank() && uri.userInfo == null && uri.query == null && uri.fragment == null) { "服务地址格式无效" }
        return normalized
    }

    private fun Connection.cacheResetStatus(userId: Long, revision: Long): CacheResetStatusResponse {
        val row = JooqConfiguration.dsl(this).select(
            DSL.count(),
            DSL.count().filterWhere(DSL.field("applied_cache_reset_revision", Long::class.java).ge(revision)),
            DSL.max(DSL.field("last_seen_at", java.sql.Timestamp::class.java)).cast(String::class.java),
        )
            .from(CLIENT_INSTANCE_STATE)
            .where(DSL.field("user_id", Long::class.java).eq(userId))
            .fetchOne()!!
        val clients = row.get(0, Int::class.java) ?: 0
        val completed = row.get(1, Int::class.java) ?: 0
        return CacheResetStatusResponse(
            userId = userId,
            revision = revision,
            expectedClientCount = clients,
            completedClientCount = completed,
            status = when {
                clients == 0 -> "WAITING"
                completed == 0 -> "SENT"
                completed < clients -> "PARTIAL"
                else -> "COMPLETED"
            },
            lastConfirmedAt = row.get(2, String::class.java),
        )
    }

    private fun Connection.writeAudit(actorId: Long, action: String, targetType: String, targetId: Long) {
        JooqConfiguration.dsl(this).insertInto(AUDIT_LOGS)
            .set(DSL.field("actor_id", Long::class.java), actorId)
            .set(DSL.field("action_type", String::class.java), action)
            .set(DSL.field("target_type", String::class.java), targetType)
            .set(DSL.field("target_id", Long::class.java), targetId)
            .set(DSL.field("result_status", String::class.java), "SUCCESS")
            .execute()
    }

    private companion object {
        val HTTP_CLIENT: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NORMAL).build()
        val LOCAL_HOSTS = setOf("127.0.0.1", "localhost", "10.0.2.2")
    }
}

private data class ClientPolicyRecord(
    val revision: Long,
    val vehicleLimit: Int,
    val workOrderLimit: Int,
    val wechatMessageLimit: Int,
    val apiBaseUrl: String,
    val previousApiBaseUrl: String?,
    val updateBaseUrl: String,
    val previousUpdateBaseUrl: String?,
    val updatedAt: String,
) {
    fun toRuntime(primaryAdmin: Boolean, cacheResetRevision: Long) = ClientRuntimePolicyResponse(
        revision,
        effectiveLimit(vehicleLimit, primaryAdmin),
        effectiveLimit(workOrderLimit, primaryAdmin),
        effectiveLimit(wechatMessageLimit, primaryAdmin),
        apiBaseUrl,
        updateBaseUrl,
        cacheResetRevision,
    )

    fun toResponse(
        clientCount: Int,
        appliedClientCount: Int,
        lastConfirmedAt: String?,
        cacheResetStatuses: List<CacheResetStatusResponse>,
    ) = ClientPolicyResponse(
        revision, vehicleLimit, workOrderLimit, wechatMessageLimit, apiBaseUrl, previousApiBaseUrl,
        updateBaseUrl, previousUpdateBaseUrl, updatedAt, clientCount, appliedClientCount, lastConfirmedAt, cacheResetStatuses,
    )
}

internal fun effectiveLimit(configured: Int, primaryAdmin: Boolean): Int = if (primaryAdmin && configured == 0) 8 else configured

internal data class ClientResultLimits(
    val vehicle: Int,
    val workOrder: Int,
    val wechatMessage: Int,
)

@Serializable data class ClientRuntimePolicyResponse(
    val policyRevision: Long,
    val vehicleResultLimit: Int,
    val workOrderResultLimit: Int,
    val wechatMessageResultLimit: Int,
    val apiBaseUrl: String,
    val updateBaseUrl: String,
    val cacheResetRevision: Long,
)

@Serializable data class ClientPolicyLimitsUpdateRequest(
    val vehicleResultLimit: Int,
    val workOrderResultLimit: Int,
    val wechatMessageResultLimit: Int,
)

@Serializable data class ClientEndpointUpdateRequest(val baseUrl: String)

@Serializable internal data class ClientPolicyResponse(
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
    val cacheResetStatuses: List<CacheResetStatusResponse>,
)

@Serializable internal data class ClientPolicyUpdateRequest(
    val vehicleResultLimit: Int,
    val workOrderResultLimit: Int,
    val wechatMessageResultLimit: Int,
    val apiBaseUrl: String,
    val updateBaseUrl: String,
)

@Serializable private data class EndpointTestRequest(val baseUrl: String)
@Serializable internal data class EndpointTestResponse(val success: Boolean, val message: String)
@Serializable internal data class CacheResetStatusResponse(
    val userId: Long,
    val revision: Long,
    val expectedClientCount: Int,
    val completedClientCount: Int,
    val status: String,
    val lastConfirmedAt: String?,
)
@Serializable data class ClientPolicyAckRequest(
    val clientInstanceId: String,
    val appliedCacheResetRevision: Long,
    val appliedPolicyRevision: Long,
    val apiBaseUrl: String,
    val updateBaseUrl: String,
)
