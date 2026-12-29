package com.jaydocoder.plateview.server

import com.jaydocoder.plateview.server.auth.PostgresTestDatabase
import com.jaydocoder.plateview.server.workorder.UploadTimingProbe
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.engine.applicationEnvironment
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.http.content.staticFiles
import io.ktor.server.netty.Netty
import io.ktor.server.routing.routing
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.mindrot.jbcrypt.BCrypt

@EnabledIfEnvironmentVariable(named = "PLATEVIEW_HTTP_FIXTURE", matches = ".+")
class ServerHttpPerformanceFixtureTest {
    @Test
    fun `启动只监听回环的真实性能验收服务`() {
        val control = File(requireNotNull(System.getenv("PLATEVIEW_HTTP_FIXTURE")))
        val web = File("../web/dist").absoluteFile
        check(web.resolve("index.html").isFile)
        val db = PostgresTestDatabase.shared()
        Flyway.configure().dataSource(db.dataSource()).locations("classpath:db/migration").load().migrate()
        db.freshDatabase()
        ServerQueryBenchmarkTest().seed(db, 1)
        val password = UUID.randomUUID().toString()
        db.dataSource().connection.use { c ->
            c.prepareStatement("UPDATE users SET password_hash=? WHERE id=1").use {
                it.setString(1, BCrypt.hashpw(password, BCrypt.gensalt()))
                check(it.executeUpdate() == 1)
            }
            c.createStatement().use {
                it.execute("INSERT INTO user_roles(user_id,role_code) VALUES (1,'USER')")
                it.execute("INSERT INTO user_permission_overrides(user_id,permission_code,effect) VALUES (1,'workorder.read','ALLOW')")
            }
        }
        val env = applicationEnvironment {
            config = MapApplicationConfig(
                "database.jdbcUrl" to db.jdbcUrl, "database.username" to db.username,
                "database.password" to db.password, "database.migrateOnStart" to "false",
                "auth.jwtSecret" to UUID.randomUUID().toString(), "auth.initialAdminPassword" to password,
                "auth.accessTokenMinutes" to "60", "auth.refreshTokenDays" to "1", "auth.webCookieSecure" to "false",
                "openapi.enabled" to "false",
            )
        }
        val uploadReport = control.resolve("upload.tsv")
        val service = embeddedServer(Netty, environment = env, configure = {
            connector { host = "127.0.0.1"; port = 0 }
        }) {
            attributes.put(UploadTimingProbe) { receive, save, database ->
                synchronized(uploadReport) { uploadReport.appendText("$receive\t$save\t$database\n") }
            }
            module()
            routing { staticFiles("/web", web) }
        }.start(wait = false)
        try {
            control.resolve("port").writeText(runBlocking { service.engine.resolvedConnectors().single().port }.toString())
            control.resolve("password").writeText(password)
            check(control.resolve("ready").createNewFile())
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MINUTES.toNanos(10)
            while (!control.resolve("stop").exists() && System.nanoTime() < deadline) Thread.sleep(100)
            check(control.resolve("stop").exists()) { "验收服务等待超时" }
        } finally { service.stop(100, 1000) }
    }
}
