package com.jaydocoder.plateview.server.auth

import java.net.InetAddress
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant

/** Starts and removes a disposable postgres:17-alpine container with a loopback-only random host port. */
internal class PostgresTestDatabase private constructor(
    private val containerId: String,
    private val port: Int,
    val username: String,
    val password: String
) : AutoCloseable {
    val jdbcUrl: String = "jdbc:postgresql://127.0.0.1:$port/plateview_test"

    override fun close() {
        docker("rm", "--force", containerId)
    }
    fun dataSource(): javax.sql.DataSource = object : javax.sql.DataSource {
        override fun getConnection() = DriverManager.getConnection(jdbcUrl, username, password)
        override fun getConnection(user: String?, pass: String?) = DriverManager.getConnection(jdbcUrl, user, pass)
        override fun getLogWriter() = null
        override fun setLogWriter(out: java.io.PrintWriter?) = Unit
        override fun setLoginTimeout(seconds: Int) = Unit
        override fun getLoginTimeout() = 0
        override fun getParentLogger() = java.util.logging.Logger.getGlobal()
        override fun <T : Any?> unwrap(iface: Class<T>?): T = throw java.sql.SQLException("unsupported")
        override fun isWrapperFor(iface: Class<*>?) = false
    }
    companion object {
        fun start(): PostgresTestDatabase {
            val password = "test-${System.nanoTime()}-isolated"
            val containerId = docker(
                "run", "--detach", "--rm", "--publish", "127.0.0.1::5432",
                "--env", "POSTGRES_DB=plateview_test", "--env", "POSTGRES_USER=plateview_test",
                "--env", "POSTGRES_PASSWORD=$password", "postgres:17-alpine"
            ).trim().also { require(it.isNotBlank()) { "Docker did not return a container ID" } }
            try {
                val published = docker("port", containerId, "5432/tcp").trim().lineSequence().first()
                require(published.startsWith("127.0.0.1:")) { "PostgreSQL test port is not loopback-bound: $published" }
                val port = published.substringAfterLast(':').toInt()
                val database = PostgresTestDatabase(containerId, port, "plateview_test", password)
                val deadline = Instant.now().plus(Duration.ofSeconds(60))
                var lastFailure: Exception? = null
                while (Instant.now().isBefore(deadline)) {
                    try {
                        DriverManager.getConnection(database.jdbcUrl, database.username, database.password).use { return database }
                    } catch (failure: Exception) {
                        lastFailure = failure
                        Thread.sleep(500)
                    }
                }
                throw IllegalStateException("Temporary PostgreSQL 17 did not become ready", lastFailure)
            } catch (failure: Throwable) {
                cleanupAfterSetupFailure(containerId, failure)
                throw failure
            }
        }

        private fun cleanupAfterSetupFailure(containerId: String, setupFailure: Throwable) {
            var interrupted = setupFailure is InterruptedException
            try {
                repeat(2) { attempt ->
                    try {
                        docker("rm", "--force", containerId)
                        return
                    } catch (cleanupFailure: Throwable) {
                        interrupted = interrupted || cleanupFailure is InterruptedException
                        val detail = if (attempt == 0) "将重试" else "容器可能残留"
                        setupFailure.addSuppressed(IllegalStateException(
                            "第 ${attempt + 1} 次清理临时 PostgreSQL 容器 $containerId 失败（$detail）",
                            cleanupFailure
                        ))
                    }
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt()
            }
        }

        private fun docker(vararg arguments: String): String {
            val command = listOf("docker", "--host", "unix:///var/run/docker.sock") + arguments
            val process = ProcessBuilder(command).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            check(process.waitFor() == 0) { "Disposable PostgreSQL fixture command failed (${arguments.first()}): $output" }
            return output
        }
    }
}
