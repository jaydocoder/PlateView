package com.jaydocoder.plateview.server.client

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.jaydocoder.plateview.server.auth.PostgresTestDatabase
import com.jaydocoder.plateview.server.module
import io.ktor.server.application.Application
import io.ktor.server.engine.applicationEnvironment
import io.ktor.server.engine.connector
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import java.net.HttpURLConnection
import java.net.URI
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class CatalogEventStreamNettyTest {
    @Test
    fun `真实 Netty 验证可见性 限流 失效和保活`() {
        val db = PostgresTestDatabase.start()
        Flyway.configure().dataSource(db.dataSource()).load().migrate()
        db.freshDatabase()
        fun sql(statement: String) = db.dataSource().connection.use { connection ->
            connection.createStatement().use { it.executeUpdate(statement) }
        }
        sql("INSERT INTO users (id, username, password_hash, role) VALUES (901, 'sse-restricted', 'test', 'USER'), (902, 'sse-visible', 'test', 'USER')")
        sql("INSERT INTO user_permission_overrides (user_id, permission_code, effect) VALUES (902, 'workorder.read', 'ALLOW')")
        sql("UPDATE client_runtime_policy SET vehicle_result_limit = 8, work_order_result_limit = 8")
        val secret = "isolated-catalog-netty-fixture-signing-secret"
        fun token(userId: Long, expiresIn: Long = 120) = JWT.create()
            .withIssuer("plateview").withAudience("plateview-mobile")
            .withClaim("userId", userId).withClaim("role", "USER").withClaim("authVersion", 0L)
            .withExpiresAt(Instant.now().plusSeconds(expiresIn)).sign(Algorithm.HMAC256(secret))
        val engine = embeddedServer(Netty, configure = {
            connector { host = "127.0.0.1"; port = 0 }
            connectionGroupSize = 1
            workerGroupSize = 2
            callGroupSize = 2
        }, environment = applicationEnvironment {
            config = MapApplicationConfig(
                "database.jdbcUrl" to db.jdbcUrl, "database.username" to db.username, "database.password" to db.password,
                "database.migrateOnStart" to "false", "auth.jwtSecret" to secret,
                "auth.initialAdminPassword" to "isolated-initial-password",
                "auth.accessTokenMinutes" to "60", "auth.refreshTokenDays" to "30",
                "catalog.listenerEnabled" to "true", "catalog.sseEnabled" to "true",
                "catalog.sseAccountLimit" to "1", "catalog.sseInstanceLimit" to "2",
            )
        }, module = Application::module).start()
        val base = "http://127.0.0.1:${runBlocking { engine.engine.resolvedConnectors().single().port }}"
        fun request(path: String, jwt: String? = null) = (URI.create(base + path).toURL().openConnection() as HttpURLConnection).apply {
            connectTimeout = 3_000
            readTimeout = 19_000
            jwt?.let { setRequestProperty("Authorization", "Bearer $it") }
        }
        fun reject(jwt: String?, expected: Int, suffix: String = "") {
            val response = request(CATALOG_EVENTS_PATH + suffix, jwt)
            try {
                assertEquals(expected, response.responseCode)
                assertNotNull(response.getHeaderField("X-Request-ID"))
                assertTrue(response.errorStream.bufferedReader().use { it.readText() }.contains("requestId"))
                if (expected == 429) assertEquals("15", response.getHeaderField("Retry-After"))
            } finally { response.disconnect() }
        }
        val restricted = request("$CATALOG_EVENTS_PATH?userId=902", token(901))
        val visible = request(CATALOG_EVENTS_PATH, token(902))
        try {
            reject(null, 401, "?access_token=${token(902)}")
            reject(token(902, -60), 401)
            assertEquals(200, restricted.responseCode)
            assertEquals(200, visible.responseCode)
            assertEquals("no-store, no-transform", visible.getHeaderField("Cache-Control"))
            assertTrue(visible.contentType.startsWith("text/event-stream"))
            val reader = visible.inputStream.bufferedReader()
            val restrictedReader = restricted.inputStream.bufferedReader()
            fun frame(input: java.io.BufferedReader): List<String> = buildList {
                while (true) {
                    val line = input.readLine() ?: break
                    if (line.isBlank()) break
                    add(line)
                }
            }.sorted()
            assertEquals(listOf("data: {}", "event: ready"), frame(reader))
            assertEquals(listOf("data: {}", "event: ready"), frame(restrictedReader))
            reject(token(902), 429)
            sql("UPDATE client_catalog_state SET work_order_revision = work_order_revision + 1")
            assertEquals(listOf("data: {}", "event: catalog-changed"), frame(reader))
            assertEquals(listOf(": keepalive"), frame(restrictedReader))
            assertEquals(listOf(": keepalive"), frame(reader))
            sql("UPDATE users SET auth_version = auth_version + 1 WHERE id = 902")
            sql("UPDATE client_catalog_state SET vehicle_revision = vehicle_revision + 1")
            assertEquals(listOf("data: {}", "event: catalog-changed"), frame(restrictedReader))
            assertNull(reader.readLine())
            reject(token(902), 401)
            val poll = request("/client/catalog-state", token(901))
            try { assertEquals(200, poll.responseCode) } finally { poll.disconnect() }
        } finally {
            visible.disconnect()
            restricted.disconnect()
            engine.stop(0, 3_000)
        }
    }
}
