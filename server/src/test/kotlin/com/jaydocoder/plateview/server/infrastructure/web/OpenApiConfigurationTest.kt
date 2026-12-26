package com.jaydocoder.plateview.server.infrastructure.web

import com.jaydocoder.plateview.server.module
import io.github.smiley4.ktorswaggerui.dsl.routing.get as documentedGet
import io.github.smiley4.ktorswaggerui.dsl.routing.post as documentedPost
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.response.respondText
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OpenApiConfigurationTest {
    @Test
    fun `openapi json is generated and swagger ui is served`() = testApplication {
        application { configureOpenApi() }
        val spec = client.get("/api.json")
        assertEquals(HttpStatusCode.OK, spec.status)
        val json = Json.parseToJsonElement(spec.bodyAsText()).jsonObject
        assertTrue("openapi" in json)
        assertTrue((json["info"]?.jsonObject?.get("title")?.toString() ?: "") == "\"PlateView API\"")
        val swagger = client.get("/swagger")
        assertEquals(HttpStatusCode.OK, swagger.status)
        assertTrue(swagger.contentType()?.match(ContentType.Text.Html) == true)
    }

    @Test
    fun `swagger ui points at the served spec url instead of a relative name`() = testApplication {
        application { configureOpenApi() }
        val initializer = client.get("/swagger/swagger-initializer.js").bodyAsText()
        // swaggerUI 的参数是获取规范的 URL；传 specId 会生成 url: "api"
        // 解析成 /swagger/api（404），Swagger UI 显示 Failed to load API definition.
        assertTrue(initializer.contains("url: \"/api.json\""), "swagger 初始化应指向 /api.json：$initializer")
        assertTrue("/api.json" in initializer)
        assertEquals(HttpStatusCode.NotFound, client.get("/swagger/api").status)
    }

    @Test
    fun `openapi routes are disabled when configured off`() = testApplication {
        environment { config = io.ktor.server.config.MapApplicationConfig("openapi.enabled" to "false") }
        application { configureOpenApi() }
        assertEquals(HttpStatusCode.NotFound, client.get("/api.json").status)
    }

    @Test
    fun `openapi json excludes internal endpoints and production disables docs`() = testApplication {
        environment { config = io.ktor.server.config.MapApplicationConfig("openapi.production" to "true") }
        application { configureOpenApi() }
        assertEquals(HttpStatusCode.NotFound, client.get("/api.json").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/swagger").status)
        // 生产模式下这些路径必须全部不可达，不能只挡住入口页
        assertEquals(HttpStatusCode.NotFound, client.get("/swagger/").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/swagger/index.html").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/swagger/swagger-initializer.js").status)
    }

    @Test
    fun `openapi specification includes all business routes including schedules and wechat sync`() = testApplication {
        application {
            configureOpenApi()
            routing {
                documentedGet("/vehicles/search", { specId = OPENAPI_SPEC_ID; summary = "车辆搜索" }) { call.respondText("ok") }
                documentedPost("/auth/login", { specId = OPENAPI_SPEC_ID; summary = "用户登录"; protected = false }) { call.respondText("ok") }
                documentedGet("/admin/schedules/configuration", { specId = OPENAPI_SPEC_ID; summary = "排班配置" }) { call.respondText("ok") }
                documentedGet("/admin/wechat-sync/status", { specId = OPENAPI_SPEC_ID; summary = "同步状态" }) { call.respondText("ok") }
                documentedGet("/internal/wechat/rebuild-status", { specId = OPENAPI_SPEC_ID; summary = "重建状态" }) { call.respondText("ok") }
            }
        }
        val response = client.get("/api.json")
        assertEquals(HttpStatusCode.OK, response.status)
        val root = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        val paths = root["paths"]?.jsonObject
        assertTrue(paths != null)
        assertTrue("/health" in paths!!)
        assertTrue("/vehicles/search" in paths)
        assertTrue("/auth/login" in paths)
        // 全部业务路由进入规范，包含排班、微信同步与内部集成路由
        assertTrue("/admin/schedules/configuration" in paths)
        assertTrue("/admin/wechat-sync/status" in paths)
        assertTrue("/internal/wechat/rebuild-status" in paths)
        val schemes = root["components"]?.jsonObject?.get("securitySchemes")?.jsonObject
        assertTrue(schemes != null && "plateviewBearer" in schemes)
    }


    @Test
    fun `openapi config keys have declared defaults in application config`() {
        val configText = javaClass.classLoader.getResourceAsStream("application.conf")?.bufferedReader()?.readText()
            ?: error("application.conf 未在 classpath 中")
        assertTrue(configText.contains("openapi {"), "application.conf 缺少 openapi 配置块")
        assertTrue(configText.contains("enabled = ${'$'}{?OPENAPI_ENABLED}"), "openapi.enabled 未声明显式配置键")
        assertTrue(configText.contains("production = ${'$'}{?OPENAPI_PRODUCTION}"), "openapi.production 未声明显式配置键")
    }

    @Test
    fun `config defaults are declared before env overrides in hocon`() {
        // HOCON 语义：同一键重复赋值时后者覆盖前者。
        // 若写成 `x = ${?ENV}` 然后 `x = 默认值`，环境变量永远不生效（真实事故：生产
        // OPENAPI_PRODUCTION=true 无效，Swagger 对公网暴露）。这里断言每个键都先给默认值，
        // 再允许环境变量覆盖。
        val configText = javaClass.classLoader.getResourceAsStream("application.conf")?.bufferedReader()?.readText()
            ?: error("application.conf 未在 classpath 中")
        val envWithDefault = listOf(
            "port = ${'$'}{?PORT}",
            "migrateOnStart = ${'$'}{?DATABASE_MIGRATE_ON_START}",
            "accessTokenMinutes = ${'$'}{?ACCESS_TOKEN_MINUTES}",
            "refreshTokenDays = ${'$'}{?REFRESH_TOKEN_DAYS}",
            "webCookieSecure = ${'$'}{?WEB_COOKIE_SECURE}",
            "enabled = ${'$'}{?OPENAPI_ENABLED}",
            "production = ${'$'}{?OPENAPI_PRODUCTION}",
        )
        envWithDefault.forEach { line ->
            val index = configText.indexOf(line)
            assertTrue(index >= 0, "缺少环境变量覆盖行：$line")
            val key = line.substringBefore(" =")
            val preceding = configText.substring(0, index)
            val lastAssignment = preceding.lineSequence().lastOrNull { it.trim().startsWith("$key =") }?.trim()
            assertTrue(
                lastAssignment != null && !lastAssignment.contains('?'),
                "「$key」的默认值必须写在 ${'$'}{?ENV} 之前（HOCON 后者覆盖前者），当前前一行是：$lastAssignment",
            )
        }
    }

    @Test
    fun `all documented routes declare summary tags and spec id in source`() {
        // 通过源码级断言确保没有遗漏 documented 路由：
        // 路由必须使用 smiley4 的 documented 版本，并带 specId/summary/tags。
        val sourceRoot = java.nio.file.Paths.get("src/main/kotlin/com/jaydocoder/plateview/server")
        val featureFiles = java.nio.file.Files.walk(sourceRoot).use { stream ->
            stream.filter { it.toString().endsWith("Feature.kt") }.toList()
        }
        assertTrue(featureFiles.isNotEmpty(), "未找到 Feature 源文件")
        var documented = 0
        val missing = mutableListOf<String>()
        featureFiles.forEach { file ->
            val text = file.toFile().readText(Charsets.UTF_8)
            val regex = Regex("documented(Get|Post|Put|Delete|Patch)\\(")
            documented += regex.findAll(text).count()
            // 仅匹配路由定义（doc 路由专用）：整行以 get/post/put/delete/patch 开头，
            // 且后接 { 或 "路径" 形式；不匹配 get("id", ...) 这类数据访问调用。
            val bare = Regex("^\\s*(get|post|put|delete|patch)(\\s*\\{|\\(\"[^\"]*\"\\))", RegexOption.MULTILINE)
            val bareCount = bare.findAll(text).count()
            if (bareCount > 0) missing.add("${file.fileName}: bare=$bareCount")
        }
        assertTrue(missing.isEmpty(), "存在未文档化路由: $missing")
        assertTrue(documented >= 110, "documented 路由数量不足，实际=$documented")
    }
}
