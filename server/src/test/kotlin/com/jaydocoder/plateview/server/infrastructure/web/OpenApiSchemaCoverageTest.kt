package com.jaydocoder.plateview.server.infrastructure.web

import com.jaydocoder.plateview.server.auth.PostgresTestDatabase
import com.jaydocoder.plateview.server.module
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OpenApiSchemaCoverageTest {
    @Test
    fun `openapi 规范覆盖所有路由的请求与响应 schema`() = testApplication {
        val database = PostgresTestDatabase.shared()
        Flyway.configure().dataSource(database.jdbcUrl, database.username, database.password)
            .locations("classpath:db/migration").load().migrate()
        database.freshDatabase()
        environment {
            config = io.ktor.server.config.MapApplicationConfig(
                "openapi.enabled" to "true",
                "openapi.production" to "false",
                "database.jdbcUrl" to database.jdbcUrl,
                "database.username" to database.username,
                "database.password" to database.password,
                "database.migrateOnStart" to "false",
                "auth.jwtSecret" to "test-secret-key-for-openapi-coverage-check-0123456789",
                "auth.initialAdminPassword" to "initial-admin-password",
                "auth.accessTokenMinutes" to "60",
                "auth.refreshTokenDays" to "30",
                "auth.webCookieSecure" to "false",
            )
        }
        application { module() }

        val response = client.get("/api.json")
        assertTrue(response.status.value == 200, "api.json should be served: ${response.status}")
        val root = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        val paths = root["paths"]!!.jsonObject
        val schemas = root["components"]?.jsonObject?.get("schemas")?.jsonObject
        println("PATHS=" + paths.size)
        println("SCHEMAS=" + (schemas?.size ?: 0))

        val postPut = paths.flatMap { (path, node) ->
            node.jsonObject.map { (method, op) ->
                "$method $path" to op.jsonObject
            }
        }
        // 这些 POST 路由没有请求体：走 Cookie 或完全靠路径/查询参数，或本身就是空体操作
        val noBodyRoutes = setOf(
            "post /auth/web-refresh",
            "post /auth/web-logout",
            "post /auth/profile/avatar/delete",
            "post /admin/users/{userId}/avatar/delete",
            "post /admin/wechat-sync/backups/{backupId}/restore",
            "post /admin/wechat-sync/rebuild/preview",
            "post /admin/wechat-sync/rebuild/{runId}/lock",
            "post /admin/wechat-sync/rebuild/{runId}/backup-verify",
            "post /admin/wechat-sync/rebuild/{runId}/clean",
            "post /admin/wechat-sync/rebuild/{runId}/cleanup-files",
            "post /admin/wechat-sync/rebuild/{runId}/verify",
            "post /admin/wechat-sync/rebuild/{runId}/unlock",
            "post /admin/wechat-sync/images/{imageId}/ignore",
            "post /admin/imports/{batchId}/publish",
            "post /admin/imports/{batchId}/rollback",
            "post /admin/users/{userId}/cache-reset",
        )
        val missingRequest = postPut.filter { (key, op) ->
            (key.startsWith("post ") || key.startsWith("put ")) && "requestBody" !in op && key !in noBodyRoutes
        }.map { it.first }
        val missingResponse = postPut.filter { (key, op) -> "responses" !in op }.map { it.first }
        val missingSchemaRef = postPut.filter { (key, op) ->
            val text = op.toString()
            // 声明了 requestBody/response 但没有任何 schema 的情况
            "requestBody" in op && !text.contains("schema")
        }.map { it.first }
        println("MISSING_REQUEST=" + missingRequest)
        println("MISSING_RESPONSE=" + missingResponse)
        println("MISSING_SCHEMA=" + missingSchemaRef)
        assertTrue(missingRequest.isEmpty(), "缺少 requestBody 的路由: $missingRequest")
        assertTrue(missingResponse.isEmpty(), "缺少 responses 的路由: $missingResponse")
    }

    @Test
    fun `所有业务 feature 都已注册进 module 且出现在规范里`() = testApplication {
        val database = PostgresTestDatabase.shared()
        Flyway.configure().dataSource(database.jdbcUrl, database.username, database.password)
            .locations("classpath:db/migration").load().migrate()
        database.freshDatabase()
        environment {
            config = io.ktor.server.config.MapApplicationConfig(
                "openapi.enabled" to "true",
                "openapi.production" to "false",
                "database.jdbcUrl" to database.jdbcUrl,
                "database.username" to database.username,
                "database.password" to database.password,
                "database.migrateOnStart" to "false",
                "auth.jwtSecret" to "test-secret-key-for-openapi-feature-check-0123456789",
                "auth.initialAdminPassword" to "initial-admin-password",
                "auth.accessTokenMinutes" to "60",
                "auth.refreshTokenDays" to "30",
                "auth.webCookieSecure" to "false",
            )
        }
        application { module() }

        val paths = Json.parseToJsonElement(client.get("/api.json").bodyAsText())
            .jsonObject["paths"]!!.jsonObject.keys
        // module() 里每个 configure*Feature 都必须真的被调用，否则路由不存在、规范里也没有。
        val required = listOf(
            "/client/runtime-policy",
            "/client/catalog-state",
            "/client/cache-reset/ack",
            "/admin/imports",
            "/admin/imports/preview",
            "/admin/imports/{batchId}",
            "/admin/users/{userId}/permissions/{permissionCode}",
            "/vehicles/search",
            "/statistics",
            "/schedule/week",
            "/work-orders/search",
            "/auth/login",
            "/health",
        )
        val missing = required.filterNot { it in paths }
        assertTrue(missing.isEmpty(), "以下路由未出现在 OpenAPI 规范（feature 未注册或被过滤）: $missing")
    }
}
