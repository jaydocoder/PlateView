package com.jaydocoder.plateview.server.infrastructure.web

import com.jaydocoder.plateview.server.HealthResponse
import io.github.smiley4.ktorswaggerui.SwaggerUI
import io.github.smiley4.ktorswaggerui.dsl.config.PluginConfigDsl
import io.github.smiley4.ktorswaggerui.dsl.routing.get as documentedGet
import io.github.smiley4.ktorswaggerui.routing.openApiSpec
import io.github.smiley4.ktorswaggerui.routing.swaggerUI
import io.github.smiley4.ktorswaggerui.data.AuthScheme
import io.github.smiley4.ktorswaggerui.data.AuthType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.response.respond
import io.ktor.server.routing.route
import io.ktor.server.routing.routing

private const val BEARER_SECURITY_SCHEME = "plateviewBearer"

/**
 * OpenAPI 路径过滤：
 *
 * 只排除文档自身的路由（`/swagger`、`/api.json`），其余业务路由全部进入规范，
 * 包括 `admin/schedules`、`admin/wechat-sync`、`internal/wechat`，保证文档能看到所有接口。
 */
private fun isOpenApiPathIncluded(method: HttpMethod, path: List<String>): Boolean {
    val joined = path.joinToString("/")
    if (joined.startsWith("swagger") || joined.startsWith("api.json")) return false
    return true
}

internal const val OPENAPI_SPEC_ID = "api"

internal fun Application.configureOpenApi() {
    if (environment.config.propertyOrNull("openapi.enabled")?.getString()?.toBooleanStrictOrNull() == false) return
    val production = environment.config.propertyOrNull("openapi.production")?.getString()?.toBooleanStrictOrNull() == true
    val specId = OPENAPI_SPEC_ID
    install(SwaggerUI) {
        spec(specId) {
            info {
                title = "PlateView API"
                version = "1.0"
                description = "PlateView 车辆核验系统服务端 API：车辆查询、导入、排班、统计、微信工单、客户端策略与 RBAC 权限管理。除登录/刷新等公开接口外，均需 Authorization: Bearer <JWT>。统一错误响应见 ApiErrorResponse；请求标识通过 X-Request-ID 响应头回传。"
            }
            server {
                url = "/"
                description = "Current server"
            }
            security {
                securityScheme(BEARER_SECURITY_SCHEME) {
                    type = AuthType.HTTP
                    scheme = AuthScheme.BEARER
                    bearerFormat = "JWT"
                    description = "PlateView access token"
                }
                defaultSecuritySchemeNames(BEARER_SECURITY_SCHEME)
                defaultUnauthorizedResponse {
                    description = "未认证或登录状态已失效"
                }
            }
            schemas {
                schema<ApiErrorResponse>("ApiErrorResponse")
            }
            pathFilter = { method, path -> isOpenApiPathIncluded(method, path) }
        }
    }
    routing {
        if (!production) {
            route("/api.json") { openApiSpec(specId) }
            // swaggerUI 的参数是「获取 OpenAPI 规范的 URL」，不是 specId；
            // 传 specId 会生成相对路径 "api"（解析为 /swagger/api，404），
            // 必须传实际路由路径。
            route("/swagger") { swaggerUI("/api.json") }
        }
        documentedGet("/health", {
            this.specId = specId
            summary = "Health check"
            description = "Service readiness endpoint"
            response {
                code(HttpStatusCode.OK) { description = "Service health status" }
                code(HttpStatusCode.InternalServerError) { description = "服务异常" }
            }
        }) { call.respond(HttpStatusCode.OK, HealthResponse(status = "ok")) }
    }
}
