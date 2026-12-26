package com.jaydocoder.plateview.server.infrastructure.web

import com.jaydocoder.plateview.server.imports.ImportBatchNotFoundException
import com.jaydocoder.plateview.server.imports.ImportFileInvalidException
import com.jaydocoder.plateview.server.imports.ImportWorkflowConflictException
import com.jaydocoder.plateview.server.admin.AdminConflictException
import com.jaydocoder.plateview.server.admin.AdminPermissionException
import com.jaydocoder.plateview.server.admin.AdminResourceNotFoundException
import com.jaydocoder.plateview.server.admin.AdminValidationException
import com.jaydocoder.plateview.server.vehicle.VehicleNotFoundException
import com.jaydocoder.plateview.server.vehicle.VehicleSearchKeywordException
import com.jaydocoder.plateview.server.vehicle.VehicleCatalogVersionConflictException
import com.jaydocoder.plateview.server.auth.AuthorizationDeniedException
import com.jaydocoder.plateview.server.auth.LastActiveSuperAdminException
import com.jaydocoder.plateview.server.auth.UnknownPermissionException
import com.jaydocoder.plateview.server.auth.ProfileConflictException
import com.jaydocoder.plateview.server.schedule.ScheduleNotFoundException
import com.jaydocoder.plateview.server.schedule.SchedulePermissionException
import com.jaydocoder.plateview.server.workorder.WorkOrderNotFoundException
import com.jaydocoder.plateview.server.workorder.WorkOrderPermissionException
import com.jaydocoder.plateview.server.workorder.WorkOrderCatalogVersionConflictException
import com.jaydocoder.plateview.server.workorder.CollectorAuthenticationException
import com.jaydocoder.plateview.server.workorder.WechatRebuildLockedException
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.application
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respond
import io.ktor.util.AttributeKey
import kotlinx.serialization.Serializable

internal fun Application.configureErrorHandling() {
    install(StatusPages) {
        exception<VehicleCatalogVersionConflictException> { call, cause ->
            call.respondApiError(
                status = HttpStatusCode.Conflict,
                message = ApiErrorResponse(
                    code = "VEHICLE_CATALOG_VERSION_CONFLICT",
                    message = cause.message ?: "车辆目录已更新，请重新同步",
                    requestId = call.requestContext().requestId,
                ),
            )
        }
        exception<WorkOrderCatalogVersionConflictException> { call, cause ->
            call.respondApiError(
                status = HttpStatusCode.Conflict,
                message = ApiErrorResponse(
                    code = "WORK_ORDER_CATALOG_VERSION_CONFLICT",
                    message = cause.message ?: "微信目录已更新，请重新同步",
                    requestId = call.requestContext().requestId,
                ),
            )
        }
        exception<VehicleSearchKeywordException> { call, cause ->
            call.respondApiError(
                status = HttpStatusCode.BadRequest,
                message = ApiErrorResponse(
                    code = "SEARCH_KEYWORD_TOO_SHORT",
                    message = cause.message ?: "请至少输入4个有效车牌字符",
                    requestId = call.requestContext().requestId,
                ),
            )
        }

        exception<VehicleNotFoundException> { call, _ ->
            call.respondApiError(
                status = HttpStatusCode.NotFound,
                message = ApiErrorResponse(
                    code = "VEHICLE_NOT_FOUND",
                    message = "车辆不存在或已停用",
                    requestId = call.requestContext().requestId,
                ),
            )
        }

        exception<ImportFileInvalidException> { call, cause ->
            call.respondApiError(
                status = HttpStatusCode.BadRequest,
                message = ApiErrorResponse(
                    code = "IMPORT_FILE_INVALID",
                    message = cause.message ?: "Excel文件格式无效",
                    requestId = call.requestContext().requestId,
                ),
            )
        }

        exception<ImportBatchNotFoundException> { call, _ ->
            call.respondApiError(
                status = HttpStatusCode.NotFound,
                message = ApiErrorResponse(
                    code = "IMPORT_BATCH_NOT_FOUND",
                    message = "导入批次不存在",
                    requestId = call.requestContext().requestId,
                ),
            )
        }

        exception<ImportWorkflowConflictException> { call, cause ->
            call.respondApiError(
                status = HttpStatusCode.Conflict,
                message = ApiErrorResponse(
                    code = cause.errorCode,
                    message = cause.message ?: "导入批次状态冲突",
                    requestId = call.requestContext().requestId,
                ),
            )
        }

        exception<AuthorizationDeniedException> { call, cause ->
            call.respondApiError(
                status = HttpStatusCode.Forbidden,
                message = ApiErrorResponse("AUTHORIZATION_DENIED", cause.message ?: "没有权限", call.requestContext().requestId),
            )
        }

        exception<LastActiveSuperAdminException> { call, cause ->
            call.respondApiError(
                status = HttpStatusCode.Conflict,
                message = ApiErrorResponse("LAST_ACTIVE_SUPER_ADMIN", cause.message ?: "不能移除最后一个有效的主管理员", call.requestContext().requestId),
            )
        }

        exception<UnknownPermissionException> { call, cause ->
            call.respondApiError(
                status = HttpStatusCode.BadRequest,
                message = ApiErrorResponse("UNKNOWN_PERMISSION", cause.message ?: "未知权限代码", call.requestContext().requestId),
            )
        }

        exception<AdminResourceNotFoundException> { call, cause ->
            call.respondApiError(
                status = HttpStatusCode.NotFound,
                message = ApiErrorResponse("ADMIN_RESOURCE_NOT_FOUND", cause.message ?: "管理资源不存在", call.requestContext().requestId),
            )
        }

        exception<AdminPermissionException> { call, cause ->
            call.respondApiError(
                status = HttpStatusCode.Forbidden,
                message = ApiErrorResponse("ADMIN_PERMISSION_DENIED", cause.message ?: "没有此管理权限", call.requestContext().requestId),
            )
        }

        exception<AdminValidationException> { call, cause ->
            call.respondApiError(
                status = HttpStatusCode.BadRequest,
                message = ApiErrorResponse("ADMIN_VALIDATION_FAILED", cause.message ?: "管理请求无效", call.requestContext().requestId),
            )
        }

        exception<AdminConflictException> { call, cause ->
            call.respondApiError(
                status = HttpStatusCode.Conflict,
                message = ApiErrorResponse("ADMIN_CONFLICT", cause.message ?: "数据已被其他管理员修改", call.requestContext().requestId),
            )
        }

        exception<ProfileConflictException> { call, cause ->
            call.respondApiError(
                status = HttpStatusCode.Conflict,
                message = ApiErrorResponse("PROFILE_CONFLICT", cause.message ?: "账号资料冲突", call.requestContext().requestId),
            )
        }

        exception<ScheduleNotFoundException> { call, cause ->
            call.respondApiError(HttpStatusCode.NotFound, ApiErrorResponse("SCHEDULE_NOT_FOUND", cause.message ?: "排班模板不存在", call.requestContext().requestId))
        }

        exception<SchedulePermissionException> { call, cause ->
            call.respondApiError(HttpStatusCode.Forbidden, ApiErrorResponse("SCHEDULE_PERMISSION_DENIED", cause.message ?: "没有排班权限", call.requestContext().requestId))
        }

        exception<WorkOrderPermissionException> { call, cause ->
            call.respondApiError(HttpStatusCode.Forbidden, ApiErrorResponse("WORK_ORDER_PERMISSION_DENIED", cause.message ?: "没有微信车单访问权限", call.requestContext().requestId))
        }

        exception<WorkOrderNotFoundException> { call, cause ->
            call.respondApiError(HttpStatusCode.NotFound, ApiErrorResponse("WORK_ORDER_NOT_FOUND", cause.message ?: "微信车单不存在", call.requestContext().requestId))
        }

        exception<CollectorAuthenticationException> { call, cause ->
            call.respondApiError(HttpStatusCode.Unauthorized, ApiErrorResponse("COLLECTOR_UNAUTHENTICATED", cause.message ?: "微信采集凭据无效", call.requestContext().requestId))
        }

        exception<WechatRebuildLockedException> { call, cause ->
            call.respondApiError(
                status = HttpStatusCode.ServiceUnavailable,
                message = ApiErrorResponse("WECHAT_REBUILD_IN_PROGRESS", cause.message ?: "微信数据正在重建，暂时无法上传", call.requestContext().requestId),
            )
        }

        exception<IllegalArgumentException> { call, cause ->
            call.respondApiError(
                status = HttpStatusCode.BadRequest,
                message = ApiErrorResponse(
                    code = "INVALID_REQUEST",
                    message = cause.message ?: "请求参数无效",
                    requestId = call.requestContext().requestId,
                ),
            )
        }

        exception<Throwable> { call, cause ->
            call.application.environment.log.error("请求处理失败，请求标识=${call.requestContext().requestId}", cause)
            call.reportUnexpectedFailure(cause)
            call.respondApiError(
                status = HttpStatusCode.InternalServerError,
                message = ApiErrorResponse(
                    code = "INTERNAL_ERROR",
                    message = "服务暂时不可用，请稍后重试",
                    requestId = call.requestContext().requestId,
                ),
            )
        }

        // 未匹配路由（404）与不支持的方法（405）由 Ktor 默认返回空响应体，
        // 客户端拿不到 requestId，无法报障定位。这里统一补成和业务错误一致的 JSON 响应。
        status(HttpStatusCode.NotFound) { call, status ->
            call.respondApiError(
                status = status,
                message = ApiErrorResponse(
                    code = "NOT_FOUND",
                    message = "接口不存在",
                    requestId = call.requestContext().requestId,
                ),
            )
        }

        status(HttpStatusCode.MethodNotAllowed) { call, status ->
            call.respondApiError(
                status = status,
                message = ApiErrorResponse(
                    code = "METHOD_NOT_ALLOWED",
                    message = "请求方法不被允许",
                    requestId = call.requestContext().requestId,
                ),
            )
        }
    }
}

internal val ErrorCodeAttributeKey = AttributeKey<String>("plateview.error-code")

internal suspend fun io.ktor.server.application.ApplicationCall.respondApiError(
    status: HttpStatusCode,
    message: ApiErrorResponse,
) {
    attributes.put(ErrorCodeAttributeKey, message.code)
    respond(status, message)
}

internal fun io.ktor.server.application.ApplicationCall.errorCodeOrNull(): String? =
    attributes.getOrNull(ErrorCodeAttributeKey)

@Serializable
internal data class ApiErrorResponse(
    val code: String,
    val message: String,
    val requestId: String?,
)
