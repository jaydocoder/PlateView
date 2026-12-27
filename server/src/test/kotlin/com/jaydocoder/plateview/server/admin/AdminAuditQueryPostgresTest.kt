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
    fun `账号高级开关直接改变有效权限而非只更新旧字段`() {
        val actor = seedAccountManager()
        val target = service.createUser(AdminUserCreateCommand("admin", "test-only-pass", AdminRole.USER, scheduleAccessEnabled = true), actor)
        val auth = com.jaydocoder.plateview.server.auth.AuthorizationService(database.dataSource())
        val codes = com.jaydocoder.plateview.server.auth.PermissionCode.entries.associateBy { it.value }
        val schedule = codes.getValue("schedule.read")
        val dataCodes = listOf("vehicle.long_term.read", "vehicle.resident_remarks.read", "workorder.read").map(codes::getValue)
        assertTrue(auth.hasPermission(target.id, schedule), "创建账号时启用排班必须生效")
        val enabled = AdminUserUpdateCommand(AdminRole.USER, AdminUserStatus.ACTIVE, scheduleAccessEnabled = true,
            updatePolicy = AdminUpdatePolicy.FORCED, otherLongTermAccessEnabled = true,
            residentRemarksAccessEnabled = true, wechatWorkOrderAccessEnabled = true)
        val updated = service.updateUser(target.id, enabled, target.version, actor)
        assertEquals(AdminUpdatePolicy.FORCED, updated.updatePolicy)
        assertTrue(dataCodes.all { auth.hasPermission(target.id, it) })
        val disabled = service.updateUser(target.id, enabled.copy(scheduleAccessEnabled = false,
            updatePolicy = AdminUpdatePolicy.OPTIONAL, otherLongTermAccessEnabled = false,
            residentRemarksAccessEnabled = false, wechatWorkOrderAccessEnabled = false), updated.version, actor)
        assertEquals(AdminUpdatePolicy.OPTIONAL, disabled.updatePolicy)
        assertTrue((dataCodes + schedule).none { auth.hasPermission(target.id, it) })
    }

    @Test
    fun `普通管理员不能通过账号服务授予角色`() {
        val actor = insertUser("admin")
        connection.prepareStatement("INSERT INTO user_roles (user_id, role_code) VALUES (?, 'ADMIN')").use {
            it.setLong(1, actor)
            it.executeUpdate()
        }
        org.junit.jupiter.api.Assertions.assertThrows(RuntimeException::class.java) {
            service.createUser(AdminUserCreateCommand("rejected-target", "test-only-pass", AdminRole.ADMIN), actor)
        }
        assertTrue(service.listUsers(50, 0).none { it.username == "rejected-target" })
    }

    @Test
    fun `超级管理员角色可分配和收回且不能移除最后一位有效管理者`() {
        val actor = seedAccountManager()
        val target = service.createUser(AdminUserCreateCommand("second-manager", "test-only-pass", AdminRole.USER), actor)
        val promoted = service.updateUser(target.id, AdminUserUpdateCommand(AdminRole.SUPER_ADMIN, AdminUserStatus.ACTIVE), target.version, actor)
        assertEquals(AdminRole.SUPER_ADMIN, promoted.role)
        assertTrue(service.isPrimaryAdministrator(target.id))
        val demoted = service.updateUser(target.id, AdminUserUpdateCommand(AdminRole.ADMIN, AdminUserStatus.ACTIVE), promoted.version, actor)
        assertEquals(AdminRole.ADMIN, demoted.role)
        assertTrue(!service.isPrimaryAdministrator(target.id))
        val original = service.listUsers(50, 0).single { it.id == actor }
        org.junit.jupiter.api.Assertions.assertThrows(RuntimeException::class.java) {
            service.updateUser(actor, AdminUserUpdateCommand(AdminRole.ADMIN, AdminUserStatus.DISABLED), original.version, actor)
        }
        assertTrue(service.isPrimaryAdministrator(actor))
    }

    @Test
    fun `清缓存指令递增账号版本并等待新回执`() {
        val actor = seedAccountManager()
        grantRolePermission("SUPER_ADMIN", "client_policy.manage")
        val target = insertUser("cache-reset-target")
        val clientPolicy = com.jaydocoder.plateview.server.client.ClientPolicyService(database.dataSource())
        fun acknowledge(revision: Long) = clientPolicy.acknowledge(target,
            com.jaydocoder.plateview.server.client.ClientPolicyAckRequest("local-test-client", revision, 0,
                "http://127.0.0.1:8080/", "http://127.0.0.1:8080/"))
        val initial = clientPolicy.runtimePolicy(target).cacheResetRevision
        acknowledge(initial)
        val requested = clientPolicy.requestCacheReset(actor, target)
        assertEquals(initial + 1, requested.revision)
        assertEquals("SENT", requested.status)
        assertEquals(requested.revision, clientPolicy.runtimePolicy(target).cacheResetRevision)
        acknowledge(requested.revision)
        val next = clientPolicy.requestCacheReset(actor, target)
        assertEquals(requested.revision + 1, next.revision)
        assertEquals("SENT", next.status)
    }

    @Test
    fun `新建管理员的高级设置默认关闭且覆盖角色授权`() {
        val actor = seedAccountManager()
        val permissions = listOf("schedule.read", "schedule.manage", "vehicle.long_term.read",
            "vehicle.resident_remarks.read", "workorder.read")
        permissions.forEach { grantRolePermission("ADMIN", it) }
        val created = service.createUser(AdminUserCreateCommand("default-off", "test-only-pass", AdminRole.ADMIN), actor)
        assertEquals(AdminRole.ADMIN, created.role)
        assertEquals(AdminUpdatePolicy.OPTIONAL, created.updatePolicy)
        assertTrue(!created.scheduleAccessEnabled && !created.otherLongTermAccessEnabled &&
            !created.residentRemarksAccessEnabled && !created.wechatWorkOrderAccessEnabled)
        val auth = com.jaydocoder.plateview.server.auth.AuthorizationService(database.dataSource())
        assertTrue(permissions.none { auth.hasPermission(created.id,
            requireNotNull(com.jaydocoder.plateview.server.auth.PermissionCode.fromCode(it))) && it != "schedule.manage" })
        val schedule = com.jaydocoder.plateview.server.schedule.ScheduleService(database.dataSource())
        assertTrue(!schedule.isScheduleEnabled(created.id))
    }

    private fun seedAccountManager(): Long {
        val actor = insertUser("account-manager")
        grantRolePermission("SUPER_ADMIN", "admin.users.manage")
        connection.prepareStatement("INSERT INTO user_roles (user_id, role_code) VALUES (?, 'SUPER_ADMIN')").use {
            it.setLong(1, actor)
            it.executeUpdate()
        }
        return actor
    }

    @Test
    fun `默认角色仅超级管理员有账号读取与审计读取能力`() {
        val admin = insertUser("regular-admin")
        val superAdmin = insertUser("super-admin")
        connection.prepareStatement("INSERT INTO role_permissions (role_code, permission_code) VALUES (?, ?)").use { statement ->
            listOf("ADMIN", "SUPER_ADMIN").forEach { role ->
                listOf("admin.users.read", "admin.users.manage", "admin.audit.read").forEach { permission ->
                    statement.setString(1, role)
                    statement.setString(2, permission)
                    statement.addBatch()
                }
            }
            statement.executeBatch()
        }
        connection.prepareStatement("INSERT INTO user_roles (user_id, role_code) VALUES (?, ?)").use { statement ->
            statement.setLong(1, admin); statement.setString(2, "ADMIN"); statement.addBatch()
            statement.setLong(1, superAdmin); statement.setString(2, "SUPER_ADMIN"); statement.addBatch()
            statement.executeBatch()
        }
        val migration = java.io.File("src/main/resources/db/migration/V57__restrict_admin_account_and_audit_access.sql").readText()
        connection.createStatement().use { it.execute(migration) }

        val authorization = com.jaydocoder.plateview.server.auth.AuthorizationService(database.dataSource())
        listOf(
            com.jaydocoder.plateview.server.auth.PermissionCode.ADMIN_USERS_READ,
            com.jaydocoder.plateview.server.auth.PermissionCode.ADMIN_USERS_MANAGE,
            com.jaydocoder.plateview.server.auth.PermissionCode.ADMIN_AUDIT_READ,
        ).forEach { code ->
            assertTrue(!authorization.hasPermission(admin, code))
            assertTrue(authorization.hasPermission(superAdmin, code))
        }
    }

    @Test
    fun `普通管理员概览不返回账号数量且不显示受限入口能力`() {
        val actor = insertUser("dashboard-regular-admin")
        grantRolePermission("ADMIN", "admin.dashboard.read")
        connection.prepareStatement("INSERT INTO user_roles (user_id, role_code) VALUES (?, 'ADMIN')").use {
            it.setLong(1, actor); it.executeUpdate()
        }

        val summary = service.dashboardSummary(actor)

        assertEquals(0, summary.userCount)
        assertTrue(!summary.canReadUsers)
        assertTrue(!summary.canReadAudit)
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
        assertEquals(0, summary.userCount)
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
