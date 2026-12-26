package com.jaydocoder.plateview.server.admin

import com.jaydocoder.plateview.server.auth.PostgresTestDatabase
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Timestamp
import java.time.Instant

@TestInstance(TestInstance.Lifecycle.PER_METHOD)
class AdminAuditQueryPostgresTest {
    private lateinit var database: PostgresTestDatabase
    private lateinit var connection: Connection
    private lateinit var service: AdminManagementService

    @BeforeEach
    fun setUp() {
        database = PostgresTestDatabase.start()
        Flyway.configure().dataSource(database.jdbcUrl, database.username, database.password)
            .locations("classpath:db/migration").load().migrate()
        database.freshDatabase()
        connection = DriverManager.getConnection(database.jdbcUrl, database.username, database.password)
        service = AdminManagementService(database.dataSource())
    }

    @AfterEach
    fun tearDown() {
        runCatching { if (::connection.isInitialized) connection.close() }
        runCatching { if (::connection.isInitialized) connection.close() }
    }

    @Test
    fun `审计查询过滤聚合与关键词在 DSL 改写后保持语义`() {
        val actor = insertUser("audit-actor")
        insertAudit(actor, "IMPORT_PUBLISH", "IMPORT_BATCH", 12L, "SUCCESS")
        insertAudit(actor, "VEHICLE_UPDATE", "VEHICLE", 34L, "DENIED")
        insertAudit(null, "LOGIN", "SESSION", null, "FAILURE")

        val all = service.listAuditEntries(AdminAuditFilter(range = AdminAuditRange.ALL), 50, 0)
        assertEquals(3, all.summary.total)
        assertEquals(1, all.summary.successCount)
        assertEquals(2, all.summary.abnormalCount)
        assertEquals(1, all.summary.activeActorCount)
        assertEquals(listOf("IMPORT_PUBLISH", "LOGIN", "VEHICLE_UPDATE"), all.actionTypes)
        assertEquals(1, all.actors.size)
        assertEquals(actor, all.actors.first().id)
        assertEquals("audit-actor", all.actors.first().username)
        assertEquals(3, all.items.size)

        val success = service.listAuditEntries(AdminAuditFilter(range = AdminAuditRange.ALL, result = AdminAuditResult.SUCCESS), 50, 0)
        assertEquals(1, success.summary.total)
        assertEquals("IMPORT_PUBLISH", success.items.first().actionType)

        val abnormal = service.listAuditEntries(AdminAuditFilter(range = AdminAuditRange.ALL, result = AdminAuditResult.ABNORMAL), 50, 0)
        assertEquals(2, abnormal.summary.total)

        val byActor = service.listAuditEntries(AdminAuditFilter(range = AdminAuditRange.ALL, actorId = actor), 50, 0)
        assertEquals(2, byActor.summary.total)

        val byAction = service.listAuditEntries(AdminAuditFilter(range = AdminAuditRange.ALL, actionType = "IMPORT_PUBLISH"), 50, 0)
        assertEquals(1, byAction.summary.total)

        val byKeyword = service.listAuditEntries(AdminAuditFilter(range = AdminAuditRange.ALL, keyword = "audit-act"), 50, 0)
        assertEquals(2, byKeyword.summary.total)

        val byActionKeyword = service.listAuditEntries(AdminAuditFilter(range = AdminAuditRange.ALL, keyword = "PUBLISH"), 50, 0)
        assertEquals(1, byActionKeyword.summary.total)

        val byTargetId = service.listAuditEntries(AdminAuditFilter(range = AdminAuditRange.ALL, keyword = "34"), 50, 0)
        assertEquals(1, byTargetId.summary.total)

        // 被转义的通配符按字面量匹配，不会退化成全表匹配
        val byWildcard = service.listAuditEntries(AdminAuditFilter(range = AdminAuditRange.ALL, keyword = "%"), 50, 0)
        assertEquals(0, byWildcard.summary.total)
        val byBackslash = service.listAuditEntries(AdminAuditFilter(range = AdminAuditRange.ALL, keyword = "\\"), 50, 0)
        assertEquals(0, byBackslash.summary.total)

        val recent = service.listAuditEntries(AdminAuditFilter(range = AdminAuditRange.DAY), 50, 0)
        assertEquals(3, recent.summary.total)
        assertEquals(3, service.listAuditEntries(AdminAuditFilter(range = AdminAuditRange.THIRTY_DAYS), 50, 0).summary.total)
        assertEquals(3, service.listAuditEntries(AdminAuditFilter(range = AdminAuditRange.WEEK), 50, 0).summary.total)
    }

    @Test
    fun `管理概览统计在 DSL 改写后按访问范围过滤车辆`() {
        val actor = insertUser("dashboard-actor")
        insertVehicle("新A11111", "RESIDENT", "ACTIVE", actor)
        insertVehicle("新B22222", "OTHER_LONG_TERM", "ACTIVE", actor)
        grantRolePermission("USER", "admin.dashboard.read")
        connection.prepareStatement("INSERT INTO user_roles (user_id, role_code) VALUES (?, 'USER')").use {
            it.setLong(1, actor); it.executeUpdate()
        }

        val summary = service.dashboardSummary(actor)
        assertEquals(1, summary.vehicleCount)
        assertEquals(1, summary.userCount)
        assertEquals(0, summary.importBatchCount)
        assertTrue(!summary.isPrimaryAdministrator)
    }

    private fun insertUser(username: String): Long =
        connection.prepareStatement(
            "INSERT INTO users (username, password_hash, role, status) VALUES (?, 'integration-test-hash', 'ADMIN', 'ACTIVE') RETURNING id",
        ).use { statement ->
            statement.setString(1, username)
            statement.executeQuery().use { result -> result.next(); result.getLong(1) }
        }

    private fun grantRolePermission(role: String, code: String) {
        connection.prepareStatement(
            "INSERT INTO role_permissions (role_code, permission_code) VALUES (?, ?) ON CONFLICT DO NOTHING",
        ).use { it.setString(1, role); it.setString(2, code); it.executeUpdate() }
    }

    private fun insertAudit(actorId: Long?, actionType: String, targetType: String, targetId: Long?, status: String) {
        connection.prepareStatement(
            "INSERT INTO audit_logs (actor_id, action_type, target_type, target_id, result_status, request_id, created_at) VALUES (?, ?, ?, ?, ?, 'req', ?)",
        ).use { statement ->
            if (actorId == null) statement.setNull(1, java.sql.Types.BIGINT) else statement.setLong(1, actorId)
            statement.setString(2, actionType)
            statement.setString(3, targetType)
            if (targetId == null) statement.setNull(4, java.sql.Types.BIGINT) else statement.setLong(4, targetId)
            statement.setString(5, status)
            statement.setTimestamp(6, Timestamp.from(Instant.now()))
            statement.executeUpdate()
        }
    }

    private fun insertVehicle(plate: String, category: String, status: String, actorId: Long) {
        connection.prepareStatement(
            "INSERT INTO vehicles (plate_number, normalized_plate, category, status, attributes, created_by, updated_by) VALUES (?, ?, ?, ?, '{}'::JSONB, ?, ?)",
        ).use { statement ->
            statement.setString(1, plate)
            statement.setString(2, plate)
            statement.setString(3, category)
            statement.setString(4, status)
            statement.setLong(5, actorId)
            statement.setLong(6, actorId)
            statement.executeUpdate()
        }
    }
}
