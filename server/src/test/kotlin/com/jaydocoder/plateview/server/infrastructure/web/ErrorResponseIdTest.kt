package com.jaydocoder.plateview.server.infrastructure.web

import com.jaydocoder.plateview.server.auth.PostgresTestDatabase
import com.jaydocoder.plateview.server.module
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.request.bearerAuth
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** 所有错误响应都必须带 requestId，客户端才能报障定位。 */
class ErrorResponseIdTest {
    private fun testApp(block: suspend (io.ktor.client.HttpClient) -> Unit) = testApplication {
        val database = PostgresTestDatabase.shared()
        Flyway.configure().dataSource(database.jdbcUrl, database.username, database.password)
            .locations("classpath:db/migration").load().migrate()
        database.freshDatabase()
        environment {
            config = io.ktor.server.config.MapApplicationConfig(
                "openapi.enabled" to "false",
                "openapi.production" to "true",
                "database.jdbcUrl" to database.jdbcUrl,
                "database.username" to database.username,
                "database.password" to database.password,
                "database.migrateOnStart" to "false",
                "auth.jwtSecret" to "test-secret-key-for-error-id-check-0123456789",
                "auth.initialAdminPassword" to "initial-admin-password",
                "auth.initialAdminUsername" to "rbac-owner",
                "auth.accessTokenMinutes" to "60",
                "auth.refreshTokenDays" to "30",
                "auth.webCookieSecure" to "false",
            )
        }
        application { module() }
        block(client)
    }

    @Test
    fun `自选用户名的初始超级管理员登录返回真实角色并可读取账号`() = testApp { client ->
        val login = client.post("/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"username":"rbac-owner","password":"initial-admin-password"}""")
        }
        assertEquals(HttpStatusCode.OK, login.status)
        val body = Json.parseToJsonElement(login.bodyAsText()).jsonObject
        assertEquals("SUPER_ADMIN", body.getValue("user").jsonObject.getValue("role").jsonPrimitive.content)
        val token = body.getValue("accessToken").jsonPrimitive.content
        assertEquals(HttpStatusCode.OK, client.get("/admin/users") { bearerAuth(token) }.status)
    }

    @Test
    fun `unknown route returns json error with request id`() = testApp { client ->
        val response = client.get("/definitely-not-a-route")
        assertEquals(HttpStatusCode.NotFound, response.status)
        val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals("NOT_FOUND", body["code"]?.jsonPrimitive?.content)
        val requestId = body["requestId"]?.jsonPrimitive?.content
        assertTrue(!requestId.isNullOrBlank(), "404 响应必须带 requestId")
        assertEquals(response.headers["X-Request-ID"], requestId ?: "")
    }

    @Test
    fun `method not allowed returns json error with request id`() = testApp { client ->
        // /auth/login 只接受 POST
        val response = client.get("/auth/login")
        assertEquals(HttpStatusCode.MethodNotAllowed, response.status)
        val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals("METHOD_NOT_ALLOWED", body["code"]?.jsonPrimitive?.content)
        val requestId = body["requestId"]?.jsonPrimitive?.content
        assertTrue(!requestId.isNullOrBlank(), "405 响应必须带 requestId")
    }
}
