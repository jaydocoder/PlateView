package com.jaydocoder.plateview.server.admin

import com.jaydocoder.plateview.server.infrastructure.web.OPENAPI_SPEC_ID
import io.github.smiley4.ktorswaggerui.dsl.routing.put as documentedPut
import io.github.smiley4.ktorswaggerui.dsl.routing.post as documentedPost
import io.github.smiley4.ktorswaggerui.dsl.routing.get as documentedGet
import io.github.smiley4.ktorswaggerui.dsl.routing.delete as documentedDelete
import com.jaydocoder.plateview.server.auth.requirePermission
import com.jaydocoder.plateview.server.auth.receiveAvatarUpload
import com.jaydocoder.plateview.server.infrastructure.database.AuditEvent
import com.jaydocoder.plateview.server.infrastructure.database.AuditLogWriterKey
import com.jaydocoder.plateview.server.infrastructure.database.DataSourceKey
import com.jaydocoder.plateview.server.infrastructure.web.ApiErrorResponse
import com.jaydocoder.plateview.server.infrastructure.web.requestContext
import com.jaydocoder.plateview.server.auth.AuthorizationDeniedException
import com.jaydocoder.plateview.server.auth.AuthorizationService
import com.jaydocoder.plateview.server.auth.PermissionCode
import com.jaydocoder.plateview.server.auth.PermissionEffect
import com.jaydocoder.plateview.server.vehicle.VehicleCategory
import kotlinx.serialization.json.buildJsonObject
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
internal fun Application.configureAdminManagementFeature() {
    val dataSource = attributes.getOrNull(DataSourceKey) ?: return
    val service = AdminManagementService(dataSource)
    val authorization = AuthorizationService(dataSource)

    routing {
        authenticate("access-token") {
            route("/admin") {
                documentedGet("/dashboard-summary", {
                    specId = OPENAPI_SPEC_ID
                    summary = "dashboard-summary"
                    description = "管理端工作台概览统计（车辆数、账号数、导入批次数）"
                    tags = setOf("AdminManagement")
                    response { code(HttpStatusCode.OK) { body<AdminDashboardSummaryResponse>() } }
                }) {
                    val actorId = call.requirePermission(PermissionCode.ADMIN_DASHBOARD_READ) ?: return@documentedGet
                    call.respond(service.dashboardSummary(actorId).toResponse())
                }
                route("/vehicles") {
                    documentedGet("/creation-capabilities", {
                        specId = OPENAPI_SPEC_ID
                        summary = "creation-capabilities"
                        description = "读取当前管理员可创建的车辆类别能力"
                        tags = setOf("AdminManagement")
                        response { code(HttpStatusCode.OK) { body<AdminVehicleCreationCapabilitiesResponse>() } }
                    }) {
                        val actorId = call.requirePermission(PermissionCode.ADMIN_VEHICLES_WRITE) ?: return@documentedGet
                        call.respond(service.vehicleCreationCapabilities(actorId).toResponse())
                    }
                    documentedGet({
                        specId = OPENAPI_SPEC_ID
                        summary = "查询管理端车辆列表"
                        description = "按关键词与状态筛选车辆，分页返回"
                        tags = setOf("AdminManagement")
                        request {
                            queryParameter<String>("keyword") { description = "车牌关键词（模糊匹配）" }
                            queryParameter<String>("status") { description = "车辆状态筛选" }
                            queryParameter<String>("limit") { description = "分页大小" }
                            queryParameter<String>("offset") { description = "分页偏移" }
                        }
                        response { code(HttpStatusCode.OK) { body<AdminVehicleListResponse>() } }
                    }) {
                        val actorId = call.requirePermission(PermissionCode.ADMIN_VEHICLES_READ) ?: return@documentedGet
                        val page = service.listVehicles(
                            actorId = actorId,
                            keyword = call.request.queryParameters["keyword"],
                            status = call.request.queryParameters["status"]?.let { value ->
                                parseEnum<AdminVehicleStatus>(value, "车辆状态") { AdminValidationException("车辆状态无效") }
                            },
                            limit = call.pageLimit(),
                            offset = call.pageOffset(),
                        )
                        call.auditAdmin(actorId, "VEHICLE_LIST", "VEHICLE", null)
                        call.respond(AdminVehicleListResponse(page.items.map(AdminVehicleListItem::toResponse), page.total))
                    }
                    documentedPost({
                        specId = OPENAPI_SPEC_ID
                        summary = "创建管理端车辆"
                        description = "创建车辆档案及村民/长期车辆资料"
                        tags = setOf("AdminManagement")
                        request { body<AdminVehicleUpsertRequest>() }
                        response {
                            code(HttpStatusCode.Created) { body<AdminVehicleResponse>() }
                        }
                    }) {
                        val actorId = call.requirePermission(PermissionCode.ADMIN_VEHICLES_WRITE) ?: return@documentedPost
                        val vehicle = try {
                            service.createVehicle(call.receive<AdminVehicleUpsertRequest>().toCommand(), actorId)
                        } catch (exception: AdminValidationException) {
                            call.auditAdmin(actorId, "VEHICLE_CREATE", "VEHICLE", null, resultStatus = "FAILURE")
                            throw exception
                        }
                        call.auditAdmin(actorId, "VEHICLE_CREATE", "VEHICLE", vehicle.id)
                        call.respond(HttpStatusCode.Created, vehicle.toResponse())
                    }
                    documentedGet("/{vehicleId}", {
                        specId = OPENAPI_SPEC_ID
                        summary = "读取管理端车辆详情"
                        tags = setOf("AdminManagement")
                        request { pathParameter<String>("vehicleId") { description = "车辆标识" } }
                        response {
                            code(HttpStatusCode.OK) { body<AdminVehicleResponse>() }
                            code(HttpStatusCode.NotFound) { description = "车辆不存在" }
                        }
                    }) {
                        val actorId = call.requirePermission(PermissionCode.ADMIN_VEHICLES_READ) ?: return@documentedGet
                        val vehicle = service.getVehicle(call.vehicleId(), actorId)
                        call.auditAdmin(actorId, "VEHICLE_VIEW", "VEHICLE", vehicle.id)
                        call.respond(vehicle.toResponse())
                    }
                    documentedPut("/{vehicleId}", {
                        specId = OPENAPI_SPEC_ID
                        summary = "更新管理端车辆"
                        description = "乐观锁更新车辆档案；需带 If-Match-Version 请求头"
                        tags = setOf("AdminManagement")
                        request {
                            pathParameter<String>("vehicleId") { description = "车辆标识" }
                            body<AdminVehicleUpsertRequest>()
                        }
                        response { code(HttpStatusCode.OK) { body<AdminVehicleResponse>() } }
                    }) {
                        val actorId = call.requirePermission(PermissionCode.ADMIN_VEHICLES_WRITE) ?: return@documentedPut
                        val vehicle = service.updateVehicle(
                            vehicleId = call.vehicleId(),
                            command = call.receive<AdminVehicleUpsertRequest>().toCommand(),
                            expectedVersion = call.expectedVersion(),
                            actorId = actorId,
                        )
                        call.auditAdmin(actorId, "VEHICLE_UPDATE", "VEHICLE", vehicle.id)
                        call.respond(vehicle.toResponse())
                    }
                    documentedPost("/{vehicleId}/status", {
                        specId = OPENAPI_SPEC_ID
                        summary = "更新车辆状态"
                        description = "按状态更新车辆；需带 If-Match-Version 请求头"
                        tags = setOf("AdminManagement")
                        request {
                            pathParameter<String>("vehicleId") { description = "车辆标识" }
                            body<AdminVehicleStatusUpdateRequest>()
                        }
                        response { code(HttpStatusCode.OK) { body<AdminVehicleResponse>() } }
                    }) {
                        val actorId = call.requirePermission(PermissionCode.ADMIN_VEHICLES_WRITE) ?: return@documentedPost
                        val status = call.receive<AdminVehicleStatusUpdateRequest>().toStatus()
                        val vehicle = service.updateVehicleStatus(
                            vehicleId = call.vehicleId(),
                            status = status,
                            expectedVersion = call.expectedVersion(),
                            actorId = actorId,
                        )
                        call.auditAdmin(actorId, "VEHICLE_STATUS_${status.name}", "VEHICLE", vehicle.id)
                        call.respond(vehicle.toResponse())
                    }
                    documentedDelete("/{vehicleId}", {
                        specId = OPENAPI_SPEC_ID
                        summary = "将车辆标记为黑名单"
                        description = "等价于把车辆状态更新为 BLACKLISTED"
                        tags = setOf("AdminManagement")
                        request { pathParameter<String>("vehicleId") { description = "车辆标识" } }
                        response { code(HttpStatusCode.OK) { body<AdminVehicleResponse>() } }
                    }) {
                        val actorId = call.requirePermission(PermissionCode.ADMIN_VEHICLES_WRITE) ?: return@documentedDelete
                        val vehicle = service.updateVehicleStatus(
                            vehicleId = call.vehicleId(),
                            status = AdminVehicleStatus.BLACKLISTED,
                            expectedVersion = call.expectedVersion(),
                            actorId = actorId,
                        )
                        call.auditAdmin(actorId, "VEHICLE_STATUS_BLACKLISTED", "VEHICLE", vehicle.id)
                        call.respond(vehicle.toResponse())
                    }
                }

                route("/users") {
                    documentedGet({
                        specId = OPENAPI_SPEC_ID
                        summary = "查询管理端账号列表"
                        description = "返回账号列表，字段包含由有效权限投影的兼容布尔值"
                        tags = setOf("AdminManagement")
                        request {
                            queryParameter<String>("limit") { description = "分页大小" }
                            queryParameter<String>("offset") { description = "分页偏移" }
                        }
                        response { code(HttpStatusCode.OK) { body<AdminUserListResponse>() } }
                    }) {
                        val actorId = call.requirePermission(PermissionCode.ADMIN_USERS_READ) ?: return@documentedGet
                        val canManageProfiles = call.hasPermission(PermissionCode.ADMIN_USERS_MANAGE)
                        val users = service.listUsers(call.pageLimit(), call.pageOffset())
                        call.auditAdmin(actorId, "USER_LIST", "USER", null)
                        call.respond(AdminUserListResponse(users.map { it.toResponse(canManageProfiles) }))
                    }
                    documentedPost({
                        specId = OPENAPI_SPEC_ID
                        summary = "创建账号"
                        tags = setOf("AdminManagement")
                        request { body<AdminUserCreateRequest>() }
                        response { code(HttpStatusCode.Created) { body<AdminUserResponse>() } }
                    }) {
                        val actorId = call.requirePermission(PermissionCode.ADMIN_USERS_MANAGE) ?: return@documentedPost
                        val user = service.createUser(call.receive<AdminUserCreateRequest>().toCommand(), actorId)
                        call.auditAdmin(actorId, "USER_CREATE", "USER", user.id)
                        call.respond(HttpStatusCode.Created, user.toResponse(service.isPrimaryAdministrator(actorId)))
                    }
                    documentedPut("/{userId}", {
                        specId = OPENAPI_SPEC_ID
                        summary = "更新账号"
                        description = "乐观锁更新账号角色、状态、资料与数据访问开关；需带 If-Match-Version 请求头"
                        tags = setOf("AdminManagement")
                        request {
                            pathParameter<String>("userId") { description = "账号标识" }
                            body<AdminUserUpdateRequest>()
                        }
                        response { code(HttpStatusCode.OK) { body<AdminUserResponse>() } }
                    }) {
                        val actorId = call.requirePermission(PermissionCode.ADMIN_USERS_MANAGE) ?: return@documentedPut
                        val command = call.receive<AdminUserUpdateRequest>()
                        val user = service.updateUser(
                            userId = call.userId(),
                            command = command.toCommand(),
                            expectedVersion = call.expectedVersion(),
                            actorId = actorId,
                        )
                        call.auditAdmin(
                            actorId,
                            if (command.otherLongTermAccessEnabled != null || command.residentRemarksAccessEnabled != null || command.wechatWorkOrderAccessEnabled != null) "USER_DATA_ACCESS_UPDATE" else if (command.updatePolicy != null) "USER_UPDATE_POLICY" else "USER_UPDATE",
                            "USER",
                            user.id,
                        )
                        call.respond(user.toResponse(service.isPrimaryAdministrator(actorId)))
                    }
                    documentedPut("/{userId}/permissions/{permissionCode}", {
                        specId = OPENAPI_SPEC_ID
                        summary = "设置用户权限覆盖"
                        description = "为用户设置 ALLOW/DENY 权限覆盖，DENY 优先；权限变更会递增 auth_version 并使旧会话失效"
                        tags = setOf("AdminManagement")
                        request {
                            pathParameter<String>("userId") { description = "账号标识" }
                            pathParameter<String>("permissionCode") { description = "权限代码，如 schedule.read" }
                            body<PermissionOverrideRequest>()
                        }
                        response { code(HttpStatusCode.NoContent) { description = "设置成功" } }
                    }) {
                        val actorId = call.principalUserId()
                        val code = call.permissionCode()
                        val effect = call.receive<PermissionOverrideRequest>().toEffect()
                        authorization.setUserOverride(actorId, call.userId(), code, effect, call.requestContext().requestId)
                        call.respond(HttpStatusCode.NoContent)
                    }
                    documentedDelete("/{userId}/permissions/{permissionCode}", {
                        specId = OPENAPI_SPEC_ID
                        summary = "删除用户权限覆盖"
                        description = "移除用户的权限覆盖，回到角色继承"
                        tags = setOf("AdminManagement")
                        request {
                            pathParameter<String>("userId") { description = "账号标识" }
                            pathParameter<String>("permissionCode") { description = "权限代码" }
                        }
                        response { code(HttpStatusCode.NoContent) { description = "删除成功" } }
                    }) {
                        val actorId = call.principalUserId()
                        authorization.setUserOverride(actorId, call.userId(), call.permissionCode(), null, call.requestContext().requestId)
                        call.respond(HttpStatusCode.NoContent)
                    }
                    documentedPost("/{userId}/avatar", {
                        specId = OPENAPI_SPEC_ID
                        summary = "上传用户头像"
                        description = "multipart/form-data 上传指定用户头像（字段名 avatar）"
                        tags = setOf("AdminManagement")
                        request {
                            pathParameter<String>("userId") { description = "账号标识" }
                            multipartBody {
                                part("avatar", io.github.smiley4.ktorswaggerui.data.type<ByteArray>()) {
                                    mediaTypes(io.ktor.http.ContentType.Image.Any)
                                }
                            }
                        }
                        response { code(HttpStatusCode.OK) { body<AdminUserResponse>() } }
                    }) {
                        val actorId = call.requirePermission(PermissionCode.ADMIN_USERS_MANAGE) ?: return@documentedPost
                        val user = service.updateUserAvatar(
                            userId = call.userId(),
                            avatar = call.receiveAvatarUpload(),
                            expectedVersion = call.expectedVersion(),
                            actorId = actorId,
                        )
                        call.auditAdmin(actorId, "USER_AVATAR_UPDATE", "USER", user.id)
                        call.respond(user.toResponse(service.isPrimaryAdministrator(actorId)))
                    }
                    documentedPost("/{userId}/avatar/delete", {
                        specId = OPENAPI_SPEC_ID
                        summary = "删除用户头像"
                        tags = setOf("AdminManagement")
                        request { pathParameter<String>("userId") { description = "账号标识" } }
                        response { code(HttpStatusCode.OK) { body<AdminUserResponse>() } }
                    }) {
                        val actorId = call.requirePermission(PermissionCode.ADMIN_USERS_MANAGE) ?: return@documentedPost
                        val user = service.deleteUserAvatar(call.userId(), call.expectedVersion(), actorId)
                        call.auditAdmin(actorId, "USER_AVATAR_DELETE", "USER", user.id)
                        call.respond(user.toResponse(service.isPrimaryAdministrator(actorId)))
                    }
                    documentedGet("/{userId}/avatar", {
                        specId = OPENAPI_SPEC_ID
                        summary = "读取用户头像"
                        description = "返回指定用户头像二进制内容，未上传返回 404"
                        tags = setOf("AdminManagement")
                        request { pathParameter<String>("userId") { description = "账号标识" } }
                        response {
                            code(HttpStatusCode.OK) { description = "头像图片内容" }
                            code(HttpStatusCode.NotFound) { description = "未上传头像" }
                        }
                    }) {
                        call.requirePermission(PermissionCode.ADMIN_USERS_READ) ?: return@documentedGet
                        val avatar = service.userAvatar(call.userId())
                        if (avatar == null) {
                            call.respond(HttpStatusCode.NotFound)
                        } else {
                            call.response.headers.append(io.ktor.http.HttpHeaders.ContentType, avatar.contentType)
                            call.respondBytes(avatar.content)
                        }
                    }
                }

                documentedGet("/imports", {
                    specId = OPENAPI_SPEC_ID
                    summary = "查询导入批次列表"
                    tags = setOf("AdminManagement")
                    request {
                        queryParameter<String>("limit") { description = "分页大小" }
                        queryParameter<String>("offset") { description = "分页偏移" }
                    }
                    response { code(HttpStatusCode.OK) { body<AdminImportBatchListResponse>() } }
                }) {
                    val actorId = call.requirePermission(PermissionCode.ADMIN_IMPORTS_MANAGE) ?: return@documentedGet
                    val batches = service.listImportBatches(call.pageLimit(), call.pageOffset())
                    call.auditAdmin(actorId, "IMPORT_LIST", "IMPORT_BATCH", null)
                    call.respond(AdminImportBatchListResponse(batches.map(AdminImportBatchSummary::toResponse)))
                }

                documentedGet("/audit", {
                    specId = OPENAPI_SPEC_ID
                    summary = "查询管理审计"
                    description = "按时间范围、操作人、操作类型、结果与关键词筛选审计记录"
                    tags = setOf("AdminManagement")
                    request {
                        queryParameter<String>("range") { description = "时间范围：24h/7d/30d/all" }
                        queryParameter<String>("actorId") { description = "操作人账号标识" }
                        queryParameter<String>("actionType") { description = "操作类型" }
                        queryParameter<String>("result") { description = "结果状态：ALL/SUCCESS/ABNORMAL" }
                        queryParameter<String>("keyword") { description = "关键词（用户名/操作类型/目标类型/目标标识）" }
                        queryParameter<String>("limit") { description = "分页大小" }
                        queryParameter<String>("offset") { description = "分页偏移" }
                    }
                    response { code(HttpStatusCode.OK) { body<AdminAuditListResponse>() } }
                }) {
                    val actorId = call.requirePermission(PermissionCode.ADMIN_AUDIT_READ) ?: return@documentedGet
                    val page = service.listAuditEntries(
                        filter = AdminAuditFilter(
                            range = AdminAuditRange.fromRequest(call.request.queryParameters["range"]),
                            actorId = call.request.queryParameters["actorId"]?.toLongOrNull()
                                ?: call.request.queryParameters["actorId"]?.let { throw AdminValidationException("审计操作人标识无效") },
                            actionType = call.request.queryParameters["actionType"],
                            result = AdminAuditResult.fromRequest(call.request.queryParameters["result"]),
                            keyword = call.request.queryParameters["keyword"],
                        ),
                        limit = call.auditPageLimit(),
                        offset = call.pageOffset(),
                    )
                    call.auditAdmin(actorId, "AUDIT_LIST", "AUDIT", null)
                    call.respond(
                        AdminAuditListResponse(
                            items = page.items.map(AdminAuditEntry::toResponse),
                            total = page.summary.total,
                            summary = page.summary.toResponse(),
                            actors = page.actors.map(AdminAuditActor::toResponse),
                            actionTypes = page.actionTypes,
                        ),
                    )
                }
            }
        }
    }
}

private fun ApplicationCall.principalId(): Long =
    principal<io.ktor.server.auth.jwt.JWTPrincipal>()?.payload?.getClaim("userId")?.asLong()
        ?: throw AuthorizationDeniedException(0, PermissionCode.ADMIN_DASHBOARD_READ)

private fun ApplicationCall.hasPermission(code: PermissionCode): Boolean =
    AuthorizationService(application.attributes[DataSourceKey]).hasPermission(principalId(), code)

private fun ApplicationCall.vehicleId(): Long = parameters["vehicleId"]?.toLongOrNull()
    ?: throw AdminValidationException("车辆标识无效")

private fun ApplicationCall.userId(): Long = parameters["userId"]?.toLongOrNull()
    ?: throw AdminValidationException("账号标识无效")

private fun ApplicationCall.permissionCode(): PermissionCode = parameters["permissionCode"]?.let(PermissionCode::fromCode)
    ?: throw AdminValidationException("权限代码无效")
private fun ApplicationCall.principalUserId(): Long =
    principal<io.ktor.server.auth.jwt.JWTPrincipal>()?.payload?.getClaim("userId")?.asLong()
        ?: throw com.jaydocoder.plateview.server.auth.AuthorizationDeniedException(0, PermissionCode.ADMIN_USERS_MANAGE)
private fun ApplicationCall.expectedVersion(): Int = request.headers["If-Match-Version"]?.toIntOrNull()
    ?: throw AdminValidationException("缺少或无效的版本号")

@Serializable
private data class PermissionOverrideRequest(val effect: String) {
    fun toEffect(): PermissionEffect = parseEnum(effect, "权限效应") { AdminValidationException("权限效应无效") }
}

private fun ApplicationCall.pageLimit(): Int = request.queryParameters["limit"]?.toIntOrNull() ?: DEFAULT_PAGE_LIMIT
private fun ApplicationCall.pageOffset(): Int = request.queryParameters["offset"]?.toIntOrNull() ?: 0
private fun ApplicationCall.auditPageLimit(): Int = request.queryParameters["limit"]?.toIntOrNull() ?: DEFAULT_AUDIT_PAGE_LIMIT

private fun ApplicationCall.auditAdmin(
    actorId: Long,
    action: String,
    targetType: String,
    targetId: Long?,
    resultStatus: String = "SUCCESS",
) {
    application.attributes.getOrNull(AuditLogWriterKey)?.write(
        AuditEvent(
            actorId = actorId,
            actionType = action,
            targetType = targetType,
            targetId = targetId,
            resultStatus = resultStatus,
            requestId = requestContext().requestId,
            metadata = buildJsonObject { },
        ),
    )
}

@Serializable
private data class AdminVehicleUpsertRequest(
    val plateNumber: String,
    val category: String,
    val vehicleType: String? = null,
    val status: String = "ACTIVE",
    val attributes: JsonObject = JsonObject(emptyMap()),
    val residentProfile: AdminResidentProfileRequest? = null,
    val longTermProfile: AdminLongTermProfileRequest? = null,
) {
    fun toCommand(): AdminVehicleCommand = AdminVehicleCommand(
        plateNumber = plateNumber,
        category = parseEnum(category, "车辆类别") { AdminValidationException("车辆类别无效") },
        vehicleType = vehicleType,
        status = parseEnum(status, "车辆状态") { AdminValidationException("车辆状态无效") },
        attributes = attributes,
        residentProfile = residentProfile?.toModel(),
        longTermProfile = longTermProfile?.toModel(),
    )
}

@Serializable
private data class AdminVehicleStatusUpdateRequest(val status: String) {
    fun toStatus(): AdminVehicleStatus = parseEnum(status, "车辆状态") { AdminValidationException("车辆状态无效") }
}

@Serializable
private data class AdminResidentProfileRequest(
    val ownerName: String,
    val identityCardNumber: String,
    val contactPhone: String? = null,
    val remarks: String? = null,
) {
    fun toModel(): AdminResidentProfile = AdminResidentProfile(ownerName, identityCardNumber, contactPhone, remarks)
}

@Serializable
private data class AdminLongTermProfileRequest(
    val organizationName: String? = null,
    val passHolder: String? = null,
    val passageDetails: String? = null,
    val remarks: String? = null,
) {
    fun toModel(): AdminLongTermProfile = AdminLongTermProfile(organizationName, passHolder, passageDetails, remarks)
}

@Serializable
private data class AdminUserCreateRequest(
    val username: String,
    val password: String,
    val role: String,
    val realName: String? = null,
    val scheduleAccessEnabled: Boolean? = null,
) {
    fun toCommand(): AdminUserCreateCommand = AdminUserCreateCommand(
        username = username,
        password = password,
        role = parseEnum(role, "账号角色") { AdminValidationException("账号角色无效") },
        realName = realName,
        scheduleAccessEnabled = scheduleAccessEnabled ?: false,
    )
}

@Serializable
private data class AdminUserUpdateRequest(
    val role: String,
    val status: String,
    val username: String? = null,
    val password: String? = null,
    val realName: String? = null,
    val scheduleAccessEnabled: Boolean? = null,
    val updatePolicy: String? = null,
    val otherLongTermAccessEnabled: Boolean? = null,
    val residentRemarksAccessEnabled: Boolean? = null,
    val wechatWorkOrderAccessEnabled: Boolean? = null,
    val douyinDockEnabled: Boolean? = null,
) {
    fun toCommand(): AdminUserUpdateCommand = AdminUserUpdateCommand(
        role = parseEnum(role, "账号角色") { AdminValidationException("账号角色无效") },
        status = parseEnum(status, "账号状态") { AdminValidationException("账号状态无效") },
        username = username,
        password = password,
        realName = realName,
        scheduleAccessEnabled = scheduleAccessEnabled,
        updatePolicy = updatePolicy?.let { parseEnum<AdminUpdatePolicy>(it, "更新策略") { AdminValidationException("更新策略无效") } },
        otherLongTermAccessEnabled = otherLongTermAccessEnabled,
        residentRemarksAccessEnabled = residentRemarksAccessEnabled,
        wechatWorkOrderAccessEnabled = wechatWorkOrderAccessEnabled,
        douyinDockEnabled = douyinDockEnabled,
    )
}

private inline fun <reified T : Enum<T>> parseEnum(value: String, name: String, failure: () -> RuntimeException): T = try {
    enumValueOf<T>(value)
} catch (_: IllegalArgumentException) {
    throw failure()
}

private fun AdminVehicleListItem.toResponse(): AdminVehicleListItemResponse = AdminVehicleListItemResponse(
    id = id,
    plateNumber = plateNumber,
    category = category.name,
    categoryLabel = category.displayName,
    status = status.name,
    version = version,
    vehicleType = vehicleType,
)

private fun AdminVehicleRecord.toResponse(): AdminVehicleResponse = AdminVehicleResponse(
    id = id,
    plateNumber = plateNumber,
    normalizedPlate = normalizedPlate,
    category = category.name,
    categoryLabel = category.displayName,
    status = status.name,
    version = version,
    vehicleType = vehicleType,
    attributes = attributes,
    residentProfile = residentProfile?.let { AdminResidentProfileResponse(it.ownerName, it.identityCardNumber, it.contactPhone, it.remarks) },
    longTermProfile = longTermProfile?.let { AdminLongTermProfileResponse(it.organizationName, it.passHolder, it.passageDetails, it.remarks) },
)

private fun AdminUserRecord.toResponse(includeRealName: Boolean): AdminUserResponse = AdminUserResponse(
    id = id,
    username = username,
    role = role.name,
    status = status.name,
    version = version,
    createdAt = createdAt,
    updatedAt = updatedAt,
    avatarVersion = avatarVersion,
    hasAvatar = hasAvatar,
    realName = if (includeRealName) realName else null,
    scheduleAccessEnabled = scheduleAccessEnabled,
    updatePolicy = updatePolicy.name,
    otherLongTermAccessEnabled = otherLongTermAccessEnabled,
    residentRemarksAccessEnabled = residentRemarksAccessEnabled,
    wechatWorkOrderAccessEnabled = wechatWorkOrderAccessEnabled,
    douyinDockEnabled = douyinDockEnabled,
)

private fun AdminImportBatchSummary.toResponse(): AdminImportBatchSummaryResponse = AdminImportBatchSummaryResponse(
    id = id,
    sourceFileName = sourceFileName,
    status = status,
    totalRows = totalRows,
    validRows = validRows,
    duplicateRows = duplicateRows,
    errorRows = errorRows,
    version = version,
    createdAt = createdAt,
    publishedAt = publishedAt,
    rollbackAt = rollbackAt,
)

private fun AdminAuditEntry.toResponse(): AdminAuditEntryResponse = AdminAuditEntryResponse(
    id = id,
    actorUsername = actorUsername,
    actionType = actionType,
    targetType = targetType,
    targetId = targetId,
    resultStatus = resultStatus,
    createdAt = createdAt,
)

private fun AdminAuditSummary.toResponse(): AdminAuditSummaryResponse = AdminAuditSummaryResponse(
    total = total,
    successCount = successCount,
    abnormalCount = abnormalCount,
    activeActorCount = activeActorCount,
)

private fun AdminAuditActor.toResponse(): AdminAuditActorResponse = AdminAuditActorResponse(
    id = id,
    username = username,
)

@Serializable private data class AdminVehicleListResponse(val items: List<AdminVehicleListItemResponse>, val total: Int)
@Serializable private data class AdminDashboardSummaryResponse(
    val vehicleCount: Int,
    val userCount: Int,
    val importBatchCount: Int,
    val isPrimaryAdministrator: Boolean,
    val showSchedulePlanner: Boolean,
    val showWechatSync: Boolean,
    val canReadUsers: Boolean,
    val canReadAudit: Boolean,
    val updatedAt: String,
    val revision: Long,
)
@Serializable private data class AdminVehicleCreationCapabilitiesResponse(
    val creatableCategories: List<String>,
    val canChangeVehicleCategory: Boolean,
)
@Serializable private data class AdminVehicleListItemResponse(val id: Long, val plateNumber: String, val category: String, val categoryLabel: String, val status: String, val version: Int, val vehicleType: String?)
@Serializable private data class AdminVehicleResponse(val id: Long, val plateNumber: String, val normalizedPlate: String, val category: String, val categoryLabel: String, val status: String, val version: Int, val vehicleType: String?, val attributes: JsonObject, val residentProfile: AdminResidentProfileResponse?, val longTermProfile: AdminLongTermProfileResponse?)
@Serializable private data class AdminResidentProfileResponse(val ownerName: String, val identityCardNumber: String, val contactPhone: String?, val remarks: String?)
@Serializable private data class AdminLongTermProfileResponse(val organizationName: String?, val passHolder: String?, val passageDetails: String?, val remarks: String?)
@Serializable private data class AdminUserListResponse(val items: List<AdminUserResponse>)
@Serializable private data class AdminUserResponse(val id: Long, val username: String, val role: String, val status: String, val version: Int, val createdAt: String?, val updatedAt: String?, val avatarVersion: Long, val hasAvatar: Boolean, val realName: String?, val scheduleAccessEnabled: Boolean, val updatePolicy: String, val otherLongTermAccessEnabled: Boolean, val residentRemarksAccessEnabled: Boolean, val wechatWorkOrderAccessEnabled: Boolean, val douyinDockEnabled: Boolean)
@Serializable private data class AdminImportBatchListResponse(val items: List<AdminImportBatchSummaryResponse>)
@Serializable private data class AdminImportBatchSummaryResponse(val id: Long, val sourceFileName: String, val status: String, val totalRows: Int, val validRows: Int, val duplicateRows: Int, val errorRows: Int, val version: Int, val createdAt: String?, val publishedAt: String?, val rollbackAt: String?)
@Serializable private data class AdminAuditListResponse(
    val items: List<AdminAuditEntryResponse>,
    val total: Int,
    val summary: AdminAuditSummaryResponse,
    val actors: List<AdminAuditActorResponse>,
    val actionTypes: List<String>,
)
@Serializable private data class AdminAuditEntryResponse(val id: Long, val actorUsername: String?, val actionType: String, val targetType: String, val targetId: Long?, val resultStatus: String, val createdAt: String)
@Serializable private data class AdminAuditSummaryResponse(val total: Int, val successCount: Int, val abnormalCount: Int, val activeActorCount: Int)

private fun AdminVehicleCreationCapabilities.toResponse() = AdminVehicleCreationCapabilitiesResponse(
    creatableCategories = creatableCategories.map(VehicleCategory::name),
    canChangeVehicleCategory = canChangeVehicleCategory,
)
private fun AdminDashboardSummary.toResponse() = AdminDashboardSummaryResponse(
    vehicleCount = vehicleCount,
    userCount = userCount,
    importBatchCount = importBatchCount,
    isPrimaryAdministrator = isPrimaryAdministrator,
    showSchedulePlanner = showSchedulePlanner,
    showWechatSync = showWechatSync,
    canReadUsers = canReadUsers,
    canReadAudit = canReadAudit,
    updatedAt = updatedAt.toString(),
    revision = updatedAt.toEpochMilli(),
)
@Serializable private data class AdminAuditActorResponse(val id: Long, val username: String?)

private const val DEFAULT_PAGE_LIMIT = 100
private const val DEFAULT_AUDIT_PAGE_LIMIT = 50
