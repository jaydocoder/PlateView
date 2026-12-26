package com.jaydocoder.plateview.server.infrastructure.web

import com.jaydocoder.plateview.server.auth.PostgresTestDatabase
import com.jaydocoder.plateview.server.module
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.testing.testApplication
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 契约漂移门禁：断言 `docs/08-API契约.yaml` 记录的路由/方法与当前服务端 OpenAPI 实际输出一致。
 *
 * - 设置环境变量 `PLATEVIEW_OPENAPI_OUT=/path/api.json` 时，本测试会把真实输出写入该文件，
 *   供 `infra/openapi-contract.sh` 转换为 YAML 后落盘到 `docs/08-API契约.yaml`；
 * - 未设置时，只做一致性校验：以运行时 `/api.json` 为准，逐条比较 path 与方法集合。
 */
class OpenApiContractDriftTest {
    @Test
    fun `docs 契约与运行时 OpenAPI 输出保持一致`() = testApplication {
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
                "auth.jwtSecret" to "test-secret-key-for-openapi-drift-check-0123456789",
                "auth.initialAdminPassword" to "initial-admin-password",
                "auth.accessTokenMinutes" to "60",
                "auth.refreshTokenDays" to "30",
                "auth.webCookieSecure" to "false",
            )
        }
        application { module() }

        val body = client.get("/api.json").bodyAsText()
        val runtime = Json.parseToJsonElement(body).jsonObject
        val runtimeRoutes = routesOf(runtime)

        System.getenv("PLATEVIEW_OPENAPI_OUT")?.takeIf { it.isNotBlank() }?.let { target ->
            val file = File(target)
            file.parentFile?.mkdirs()
            file.writeText(body)
            println("OPENAPI_DUMP_WRITTEN=$target routes=${runtimeRoutes.size}")
            return@testApplication
        }

        val contractFile = File("../docs/08-API契约.yaml")
        if (!contractFile.isFile) {
            println("跳过契约漂移校验：未找到 ${contractFile.absolutePath}")
            return@testApplication
        }
        val contractRoutes = routesOfContract(contractFile.readText())
        val missingInContract = (runtimeRoutes - contractRoutes).sorted()
        val staleInContract = (contractRoutes - runtimeRoutes).sorted()
        println("RUNTIME_ROUTES=" + runtimeRoutes.size + " CONTRACT_ROUTES=" + contractRoutes.size)
        println("MISSING_IN_CONTRACT=" + missingInContract)
        println("STALE_IN_CONTRACT=" + staleInContract)
        assertTrue(
            missingInContract.isEmpty() && staleInContract.isEmpty(),
            "docs/08-API契约.yaml 与运行时 OpenAPI 输出不一致，请执行 bash infra/openapi-contract.sh 重新生成。" +
                " 运行时新增=${missingInContract}，契约多余=${staleInContract}",
        )
        assertEquals(runtimeRoutes, contractRoutes, "契约路由集合应与运行时输出完全一致")
    }

    private fun routesOf(root: JsonObject): Set<String> =
        root["paths"]!!.jsonObject.flatMap { (path, node) ->
            node.jsonObject.keys.filter { it in HTTP_METHODS }.map { method -> "${method.lowercase()} $path" }
        }.toSet()

    /**
     * 从 YAML 契约文本中提取 `method path` 集合：
     * 顶层 `paths:` 之后、缩进两格的行是路径键，缩进四格的 `get:`/`post:` 等是方法键。
     */
    private fun routesOfContract(yaml: String): Set<String> {
        val routes = mutableSetOf<String>()
        var inPaths = false
        var currentPath: String? = null
        yaml.lineSequence().forEach { line ->
            if (!inPaths) {
                if (line.startsWith("paths:")) inPaths = true
                return@forEach
            }
            if (line.isNotBlank() && !line.startsWith(" ") && !line.startsWith("#")) {
                // 进入下一个顶层字段
                inPaths = false
                currentPath = null
                return@forEach
            }
            val trimmed = line.trimStart()
            val indent = line.length - trimmed.length
            if (trimmed.startsWith("#") || trimmed.isEmpty()) return@forEach
            when {
                indent == 2 && trimmed.endsWith(":") -> currentPath = trimmed.removeSuffix(":").trim('\'', '"')
                indent == 4 && currentPath != null -> {
                    val method = trimmed.removeSuffix(":").trim().lowercase()
                    if (method in HTTP_METHODS) routes += "$method $currentPath"
                }
            }
        }
        return routes
    }

    private companion object {
        val HTTP_METHODS = setOf("get", "post", "put", "delete", "patch")
    }
}
