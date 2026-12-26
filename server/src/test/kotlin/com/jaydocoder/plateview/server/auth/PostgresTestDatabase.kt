package com.jaydocoder.plateview.server.auth

import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 为整个测试 JVM 提供唯一的临时 PostgreSQL 17 容器。
 *
 * 设计目标（避免测试磁盘暴涨与重复启停）：
 * - 每个测试进程只启动一次容器，进程退出时由 JVM 关闭钩子统一 `docker rm --force`；
 * - PGDATA 挂载 tmpfs，Docker 不会再为它创建匿名卷，容器删除即释放；
 * - 容器带 `plateview.test-fixture=true` 标签，便于识别与回收；
 * - [freshDatabase] 在每个测试用例前清空业务数据，保证用例之间互不影响。
 *
 * 等价于原来的“每个测试方法起一个新容器”，但启动次数从每次测试一次降为每进程一次。
 */
internal class PostgresTestDatabase private constructor(
    private val containerId: String,
    private val port: Int,
    val username: String,
    val password: String,
) : AutoCloseable {
    val jdbcUrl: String = "jdbc:postgresql://127.0.0.1:$port/plateview_test"

    /**
     * 兼容旧用例的 close()：共享容器不能在单个测试后删除，这里只做空操作。
     */
    override fun close() = Unit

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

    /**
     * 清空所有业务表数据并重置自增与序列，然后重新执行 Flyway 种子迁移数据。
     * 每个测试用例开始前调用，等价于原来“全新容器 + Flyway 迁移”的干净状态。
     */
    fun freshDatabase() {
        DriverManager.getConnection(jdbcUrl, username, password).use { connection ->
            connection.autoCommit = false
            try {
                val tables = connection.prepareStatement(
                    "SELECT tablename FROM pg_tables WHERE schemaname = 'public' AND tablename <> 'flyway_schema_history'",
                ).use { statement ->
                    statement.executeQuery().use { result ->
                        buildList { while (result.next()) add(result.getString(1)) }
                    }
                }
                if (tables.isNotEmpty()) {
                    connection.createStatement().use { statement ->
                        statement.execute("TRUNCATE TABLE ${tables.joinToString(", ")} RESTART IDENTITY CASCADE")
                    }
                }
                // 清空后重新播种 V1 等基础字典（permissions、roles 等），
                // 相当于新容器上刚跑完 Flyway 的状态。
                seedBaseData(connection)
                val sequences = connection.prepareStatement(
                    "SELECT sequencename FROM pg_sequences WHERE schemaname = 'public'",
                ).use { statement ->
                    statement.executeQuery().use { result ->
                        buildList { while (result.next()) add(result.getString(1)) }
                    }
                }
                sequences.forEach { name ->
                    // 测试隔离下把序列重置到起点；request_id_range_seq 需要从 1 重新开始。
                    connection.createStatement().use { statement ->
                        statement.execute("ALTER SEQUENCE ${quote(name)} RESTART WITH 1")
                    }
                }
                connection.commit()
            } catch (failure: Throwable) {
                runCatching { connection.rollback() }
                throw failure
            }
        }
    }

    companion object {
        private const val VOLUME_LABEL = "plateview.test-fixture=true"
        private val started = AtomicBoolean(false)
        private val shutdownRegistered = AtomicBoolean(false)

        @Volatile
        private var shared: PostgresTestDatabase? = null

        /**
         * 返回当前测试进程共享的临时 PostgreSQL；首次调用时启动容器并注册关闭钩子。
         */
        fun shared(): PostgresTestDatabase {
            shared?.let { return it }
            synchronized(this) {
                shared?.let { return it }
                val database = launch()
                shared = database
                if (shutdownRegistered.compareAndSet(false, true)) {
                    Runtime.getRuntime().addShutdownHook(Thread { database.destroy() })
                }
                return database
            }
        }

        /**
         * 兼容旧签名：返回共享容器实例，不会为每个用例重复启动容器。
         */
        fun start(): PostgresTestDatabase = shared()

        private fun launch(): PostgresTestDatabase {
            val password = "test-${System.nanoTime()}-isolated"
            val containerId = docker(
                "run", "--detach", "--rm", "--publish", "127.0.0.1::5432",
                // 数据目录挂载 tmpfs：Docker 不再为 PGDATA 创建匿名卷，
                // 容器删除后数据随之释放，避免测试运行残留大量无用卷。
                "--tmpfs", "/var/lib/postgresql/data",
                "--label", VOLUME_LABEL,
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
                        destroyContainer(containerId)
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

        private fun destroyContainer(containerId: String) {
            runCatching { docker("rm", "--force", containerId) }
            runCatching {
                // 1) 本仓库测试命名空间下的历史匿名卷（带 label）
                val namespaced = docker("volume", "ls", "--filter", "label=$VOLUME_LABEL", "-q")
                namespaced.lineSequence().map { it.trim() }.filter { it.isNotBlank() }
                    .forEach { name -> runCatching { docker("volume", "rm", "--force", name) } }
                // 2) 兜底：回收当前无主匿名卷，避免容器已被外部删除时泄漏
                val dangling = docker("volume", "ls", "--filter", "dangling=true", "-q")
                dangling.lineSequence().map { it.trim() }.filter { it.isNotBlank() }
                    .forEach { name -> runCatching { docker("volume", "rm", "--force", name) } }
            }
        }

        private fun quote(identifier: String): String = "\"${identifier.replace("\"", "\"\"")}\""

        private fun seedBaseData(connection: java.sql.Connection) {
            connection.createStatement().use { statement ->
                statement.execute("INSERT INTO permissions (code, description, category) VALUES " + PERMISSIONS.joinToString(",") { "('${it.first}', '${it.second}', '${it.third}')" })
                statement.execute("INSERT INTO roles (code, is_system_role) VALUES ('USER', TRUE), ('ADMIN', TRUE), ('SUPER_ADMIN', TRUE)")
                // 与迁移一致的单行状态表初始行（TRUNCATE 会一并清掉）
                statement.execute("INSERT INTO vehicle_catalog_state (id, revision) VALUES (1, 0)")
                statement.execute("INSERT INTO work_order_catalog_state (id, revision) VALUES (1, 0)")
                statement.execute("INSERT INTO work_order_attachment_manifest_state (id, revision) VALUES (1, 1)")
                statement.execute("INSERT INTO client_runtime_policy (id) VALUES (1)")
                statement.execute("INSERT INTO schedule_configuration (id, cycle_days) VALUES (1, 9)")
                statement.execute("INSERT INTO client_catalog_state (id, vehicle_revision, work_order_revision, wechat_message_revision, attachment_manifest_revision) VALUES (1, 0, 0, 0, 1)")
            }
        }

        /** 与 V54 迁移一致的基础权限字典 */
        private val PERMISSIONS = listOf(
            Triple("admin.dashboard.read", "读取管理员工作台概览", "ADMIN"),
            Triple("admin.vehicles.read", "读取管理端车辆", "ADMIN"),
            Triple("admin.vehicles.write", "维护管理端车辆", "ADMIN"),
            Triple("admin.imports.manage", "管理导入批次", "ADMIN"),
            Triple("admin.audit.read", "读取管理审计记录", "ADMIN"),
            Triple("admin.users.read", "读取账号信息", "ADMIN"),
            Triple("admin.users.manage", "管理账号及授权", "ADMIN"),
            Triple("schedule.read", "读取排班", "SCHEDULE"),
            Triple("schedule.manage", "管理排班配置", "SCHEDULE"),
            Triple("workorder.read", "读取工单", "WORKORDER"),
            Triple("workorder.rebuild", "执行工单重构及维护", "WORKORDER"),
            Triple("vehicle.long_term.read", "读取长期车辆数据", "VEHICLE"),
            Triple("vehicle.resident_remarks.read", "读取居民备注", "VEHICLE"),
            Triple("statistics.read_all", "读取全员统计", "STATISTICS"),
            Triple("client_policy.manage", "管理客户端运行策略", "CLIENT"),
        )

        private fun docker(vararg arguments: String): String {
            val command = listOf("docker", "--host", "unix:///var/run/docker.sock") + arguments
            val process = ProcessBuilder(command).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            check(process.waitFor() == 0) { "Disposable PostgreSQL fixture command failed (${arguments.first()}): $output" }
            return output
        }
    }

    private fun destroy() {
        runCatching { destroyContainer(containerId) }
    }
}
