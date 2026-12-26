package com.jaydocoder.plateview.server.infrastructure

import com.jaydocoder.plateview.server.auth.AuthorizationService
import com.jaydocoder.plateview.server.auth.PostgresTestDatabase
import com.jaydocoder.plateview.server.client.CatalogStateService
import com.jaydocoder.plateview.server.client.ClientPolicyService
import com.jaydocoder.plateview.server.client.ClientPolicyUpdateRequest
import com.jaydocoder.plateview.server.client.WechatSyncHealthService
import com.jaydocoder.plateview.server.schedule.ScheduleService
import com.jaydocoder.plateview.server.vehicle.VehicleQueryService
import com.jaydocoder.plateview.server.vehicle.VehicleAccessScope
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_METHOD)
class FoundationServicesPostgresTest {
    private lateinit var database: PostgresTestDatabase
    private lateinit var connection: java.sql.Connection

    @BeforeEach
    fun startDatabaseAndMigrate() {
        database = PostgresTestDatabase.start()
        Flyway.configure().dataSource(database.jdbcUrl, database.username, database.password)
            .locations("classpath:db/migration").load().migrate()
        database.freshDatabase()
        connection = DriverManager.getConnection(database.jdbcUrl, database.username, database.password)
    }

    @AfterEach
    fun closeDatabase() {
        runCatching { if (::connection.isInitialized) connection.close() }
        runCatching { if (::connection.isInitialized) connection.close() }
    }

    @Test
    fun `jOOQ 迁移后的基础服务链路可读取策略、统计、目录和健康状态`() {
        val adminId = connection.prepareStatement("INSERT INTO users (username, password_hash, role, real_name) VALUES ('policy-admin', 'hash', 'ADMIN', '管理员') RETURNING id").use { statement ->
            statement.executeQuery().use { result -> result.next(); result.getLong(1) }
        }
        connection.createStatement().use {
            it.executeUpdate("INSERT INTO user_roles(user_id, role_code) VALUES ($adminId, 'SUPER_ADMIN')")
            it.executeUpdate("INSERT INTO role_permissions(role_code, permission_code) VALUES ('SUPER_ADMIN', 'client_policy.manage') ON CONFLICT DO NOTHING")
        }
        val policy = ClientPolicyService(database.dataSource())
        val updated = policy.updateLimits(adminId, com.jaydocoder.plateview.server.client.ClientPolicyLimitsUpdateRequest(10, 10, 10))
        assertEquals(10, updated.vehicleResultLimit)

        val catalog = CatalogStateService(database.dataSource())
        assertNotNull(catalog.state(adminId))

        val status = WechatSyncHealthService(database.dataSource()).health(true)
        assertNotNull(status)
        assertEquals("OFFLINE", status!!.state)
    }
}
