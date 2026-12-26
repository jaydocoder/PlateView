package com.jaydocoder.plateview.server.auth

import com.jaydocoder.plateview.server.admin.AdminManagementService
import com.jaydocoder.plateview.server.admin.AdminRole
import com.jaydocoder.plateview.server.admin.AdminUserStatus
import com.jaydocoder.plateview.server.admin.AdminUserUpdateCommand
import com.jaydocoder.plateview.server.vehicle.VehicleQueryService
import com.jaydocoder.plateview.server.vehicle.VehicleAccessScope
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import java.sql.Connection
import java.sql.DriverManager
import javax.sql.DataSource
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@TestInstance(TestInstance.Lifecycle.PER_METHOD)
class AuthorizationRepositoryIntegrationTest {
    private lateinit var database: PostgresTestDatabase
    private lateinit var connection: Connection
    private lateinit var authorization: AuthorizationService
    private lateinit var adminManagement: AdminManagementService

    @BeforeEach
    fun startDatabaseAndMigrate() {
        database = PostgresTestDatabase.start()
        Flyway.configure().dataSource(database.jdbcUrl, database.username, database.password)
            .locations("classpath:db/migration").load().migrate()
        database.freshDatabase()
        connection = DriverManager.getConnection(database.jdbcUrl, database.username, database.password)
        authorization = AuthorizationService(database.dataSource())
        adminManagement = AdminManagementService(database.dataSource())
    }

    @AfterEach
    fun closeConnectionAndDatabase() {
        try {
            if (::connection.isInitialized) connection.close()
        } finally {
            // 共享容器不再逐个用例销毁，改为每个用例前 freshDatabase() 清空数据
        }
    }

    @Test
    fun `schema and directory are created without assignments or grants and preserve legacy columns`() {
        val tables = connection.metaData.getTables(null, "public", "%", arrayOf("TABLE")).use { result ->
            buildSet { while (result.next()) add(result.getString("TABLE_NAME")) }
        }
        assertTrue(tables.containsAll(setOf("permissions", "roles", "role_permissions", "user_roles", "user_permission_overrides")))
        assertEquals(0, connection.queryLong("SELECT count(*) FROM role_permissions"))
        assertEquals(0, connection.queryLong("SELECT count(*) FROM user_roles"))
        assertEquals(0, connection.queryLong("SELECT count(*) FROM user_permission_overrides"))
        assertEquals(0, connection.queryLong("SELECT count(*) FROM audit_logs"))
        assertEquals(1, connection.queryLong("SELECT count(*) FROM pg_constraint WHERE conname = 'ck_users_role'"))
    }

    @Test
    fun `database rejects invalid effects duplicate overrides and multiple user roles`() {
        val userId = connection.insertTestUser("constraint-probe")
        connection.createStatement().use { it.executeUpdate("INSERT INTO user_roles (user_id, role_code) VALUES ($userId, 'USER')") }
        assertThrowsSql { connection.createStatement().use { it.executeUpdate("INSERT INTO user_roles (user_id, role_code) VALUES ($userId, 'ADMIN')") } }
        connection.createStatement().use { it.executeUpdate("INSERT INTO user_permission_overrides (user_id, permission_code, effect) VALUES ($userId, 'schedule.read', 'ALLOW')") }
        assertThrowsSql { connection.createStatement().use { it.executeUpdate("INSERT INTO user_permission_overrides (user_id, permission_code, effect) VALUES ($userId, 'schedule.read', 'DENY')") } }
        assertThrowsSql { connection.createStatement().use { it.executeUpdate("INSERT INTO user_permission_overrides (user_id, permission_code, effect) VALUES ($userId, 'schedule.manage', 'INVALID')") } }
    }

    @Test
    fun `rerunning Flyway does not duplicate the directory`() {
        val before = connection.queryLong("SELECT count(*) FROM permissions")
        Flyway.configure().dataSource(database.jdbcUrl, database.username, database.password).locations("classpath:db/migration").load().migrate()
        assertEquals(before, connection.queryLong("SELECT count(*) FROM permissions"))
        assertEquals(3, connection.queryLong("SELECT count(*) FROM roles"))
    }

    @Test
    fun `only explicitly assigned super admin changes overrides with version and atomic audit`() {
        val admin = connection.insertTestUser("ordinary-admin")
        val superAdmin = connection.insertTestUser("fixture-super-admin")
        val target = connection.insertTestUser("override-target")
        connection.assignRole(admin, "ADMIN")
        connection.assignRole(superAdmin, "SUPER_ADMIN")
        connection.grantPermission("SUPER_ADMIN", PermissionCode.ADMIN_USERS_MANAGE)
        assertEquals(GrantSource.NO_GRANT, authorization.decision(target, PermissionCode.SCHEDULE_READ).source)
        assertThrows<AuthorizationDeniedException> {
            authorization.setUserOverride(admin, target, PermissionCode.SCHEDULE_READ, PermissionEffect.ALLOW, "test-admin")
        }
        authorization.setUserOverride(superAdmin, target, PermissionCode.SCHEDULE_READ, PermissionEffect.ALLOW, "req-1")
        assertTrue(authorization.hasPermission(target, PermissionCode.SCHEDULE_READ))
        authorization.setUserOverride(superAdmin, target, PermissionCode.SCHEDULE_READ, PermissionEffect.DENY, "req-2")
        assertEquals(GrantSource.USER_DENY, authorization.decision(target, PermissionCode.SCHEDULE_READ).source)
        authorization.setUserOverride(superAdmin, target, PermissionCode.SCHEDULE_READ, null, "req-3")
        assertEquals(3, connection.queryLong("SELECT auth_version FROM users WHERE id=$target"))
        assertEquals(3, connection.queryLong("SELECT count(*) FROM audit_logs WHERE target_id=$target AND action_type='USER_PERMISSION_OVERRIDE' AND result_status='SUCCESS'"))
        assertEquals(setOf("req-1", "req-2", "req-3"), connection.queryStrings("SELECT request_id FROM audit_logs WHERE target_id=$target"))
        assertEquals(GrantSource.NO_GRANT, authorization.decision(target, PermissionCode.SCHEDULE_READ).source)
    }

    @Test
    fun `final active super admin cannot self revoke management permission`() {
        val superAdmin = connection.insertTestUser("only-super-admin")
        connection.assignRole(superAdmin, "SUPER_ADMIN")
        connection.grantPermission("SUPER_ADMIN", PermissionCode.ADMIN_USERS_MANAGE)
        assertThrows<LastActiveSuperAdminException> {
            authorization.setUserOverride(superAdmin, superAdmin, PermissionCode.ADMIN_USERS_MANAGE, PermissionEffect.DENY, "self-demote")
        }
        assertEquals(0, connection.queryLong("SELECT count(*) FROM user_permission_overrides WHERE user_id=$superAdmin"))
        assertEquals(0, connection.queryLong("SELECT auth_version FROM users WHERE id=$superAdmin"))
    }

    @Test
    fun `two active super admins concurrently self deny and exactly one remains effective`() {
        val (first, second) = twoSuperAdmins("first-super-admin", "second-super-admin")
        val outcomes = race(
            { authorization.setUserOverride(first, first, PermissionCode.ADMIN_USERS_MANAGE, PermissionEffect.DENY, "concurrent-$first") },
            { authorization.setUserOverride(second, second, PermissionCode.ADMIN_USERS_MANAGE, PermissionEffect.DENY, "concurrent-$second") },
        )
        assertEquals(1, outcomes.count { it })
        assertEquals(1, outcomes.count { !it })
        assertEquals(setOf(first, second), connection.queryStrings("SELECT user_id FROM user_roles WHERE role_code='SUPER_ADMIN'").map(String::toLong).toSet())
        assertEquals(1, listOf(first, second).count { authorization.hasPermission(it, PermissionCode.ADMIN_USERS_MANAGE) })
    }

    @Test
    fun `legacy status update cannot disable final effective super admin after another is denied`() {
        val (first, second) = twoSuperAdmins("legacy-last", "legacy-other")
        val legacyActor = connection.insertTestUser("legacy-actor")
        connection.createStatement().use { it.executeUpdate("UPDATE users SET role='ADMIN' WHERE id=$legacyActor") }
        authorization.setUserOverride(first, first, PermissionCode.ADMIN_USERS_MANAGE, PermissionEffect.DENY, "deny-first")
        assertThrows<LastActiveSuperAdminException> {
            adminManagement.updateUser(second, AdminUserUpdateCommand(AdminRole.ADMIN, AdminUserStatus.DISABLED), 0, legacyActor)
        }
        assertTrue(authorization.hasPermission(second, PermissionCode.ADMIN_USERS_MANAGE))
    }

    @Test
    fun `legacy demotion and self deny race preserves an effective super admin`() {
        val (first, second) = twoSuperAdmins("cross-race-first", "cross-race-second")
        val legacyActor = connection.insertTestUser("cross-race-actor")
        connection.createStatement().use { it.executeUpdate("UPDATE users SET role='ADMIN' WHERE id=$legacyActor") }
        val outcomes = race(
            { authorization.setUserOverride(first, first, PermissionCode.ADMIN_USERS_MANAGE, PermissionEffect.DENY, "cross-deny") },
            { adminManagement.updateUser(second, AdminUserUpdateCommand(AdminRole.ADMIN, AdminUserStatus.DISABLED), 0, legacyActor) },
        )
        assertEquals(1, outcomes.count { it })
        assertEquals(1, outcomes.count { !it })
    }

    @Test
    fun `last effective super admin cannot be demoted through legacy user update`() {
        val (first, second) = twoSuperAdmins("legacy-last", "legacy-other")
        val legacyActor = connection.insertTestUser("legacy-demote-actor")
        connection.createStatement().use { it.executeUpdate("UPDATE users SET role='ADMIN' WHERE id=$legacyActor") }
        authorization.setUserOverride(first, first, PermissionCode.ADMIN_USERS_MANAGE, PermissionEffect.DENY, "deny-first")
        assertThrows<LastActiveSuperAdminException> {
            adminManagement.updateUser(second, AdminUserUpdateCommand(AdminRole.USER, AdminUserStatus.ACTIVE), 0, legacyActor)
        }
        assertEquals(1, listOf(first, second).count { authorization.hasPermission(it, PermissionCode.ADMIN_USERS_MANAGE) })
        assertEquals(setOf("SUPER_ADMIN"), connection.queryStrings("SELECT role_code FROM user_roles WHERE user_id=$second"))
    }

    @Test
    fun `concurrent legacy role updates cannot remove both effective managers`() {
        val (first, second) = twoSuperAdmins("legacy-race-first", "legacy-race-second")
        val legacyActor = connection.insertTestUser("role-race-actor")
        connection.createStatement().use { it.executeUpdate("UPDATE users SET role='ADMIN' WHERE id=$legacyActor") }
        val outcomes = race(
            { adminManagement.updateUser(first, AdminUserUpdateCommand(AdminRole.ADMIN, AdminUserStatus.DISABLED), 0, legacyActor) },
            { adminManagement.updateUser(second, AdminUserUpdateCommand(AdminRole.ADMIN, AdminUserStatus.DISABLED), 0, legacyActor) },
        )
        assertEquals(1, outcomes.count { it })
        assertEquals(1, outcomes.count { !it })
        assertEquals(1, listOf(first, second).count { authorization.hasPermission(it, PermissionCode.ADMIN_USERS_MANAGE) })
    }

    @Test
    fun `deny unrelated permission preserves super admin role`() {
        val superAdmin = connection.insertTestUser("feature-deny-super-admin")
        connection.assignRole(superAdmin, "SUPER_ADMIN")
        connection.grantPermission("SUPER_ADMIN", PermissionCode.ADMIN_USERS_MANAGE)
        connection.grantPermission("SUPER_ADMIN", PermissionCode.SCHEDULE_READ)
        authorization.setUserOverride(superAdmin, superAdmin, PermissionCode.SCHEDULE_READ, PermissionEffect.DENY, "deny-schedule")
        assertEquals(GrantSource.USER_DENY, authorization.decision(superAdmin, PermissionCode.SCHEDULE_READ).source)
        assertEquals(setOf("SUPER_ADMIN"), connection.queryStrings("SELECT role_code FROM user_roles WHERE user_id=$superAdmin"))
        assertTrue(authorization.hasPermission(superAdmin, PermissionCode.ADMIN_USERS_MANAGE))
    }

    @Test
    fun `permission override invalidates prior refresh session by auth version`() {
        val admin = connection.insertTestUser("refresh-admin")
        val superAdmin = connection.insertTestUser("refresh-super-admin")
        val target = connection.insertTestUser("refresh-target")
        connection.assignRole(admin, "ADMIN")
        connection.assignRole(superAdmin, "SUPER_ADMIN")
        connection.grantPermission("SUPER_ADMIN", PermissionCode.ADMIN_USERS_MANAGE)
        connection.createStatement().use {
            it.executeUpdate("INSERT INTO refresh_sessions (user_id, token_hash, expires_at, auth_version) VALUES ($target, '${"a".repeat(64)}', CURRENT_TIMESTAMP + INTERVAL '1 day', 0)")
        }
        authorization.setUserOverride(superAdmin, target, PermissionCode.SCHEDULE_READ, PermissionEffect.ALLOW, "refresh-test")
        val active = connection.prepareStatement(
            "SELECT COUNT(*) FROM refresh_sessions s JOIN users u ON u.id = s.user_id WHERE s.user_id = ? AND s.revoked_at IS NULL AND s.expires_at > CURRENT_TIMESTAMP AND s.auth_version = u.auth_version",
        ).use { statement -> statement.setLong(1, target); statement.executeQuery().use { result -> result.next(); result.getLong(1) } }
        assertEquals(0, active)
        assertEquals(1, connection.queryLong("SELECT auth_version FROM users WHERE id = $target"))
    }

    private fun twoSuperAdmins(firstName: String, secondName: String): Pair<Long, Long> {
        val first = connection.insertTestUser(firstName)
        val second = connection.insertTestUser(secondName)
        connection.assignRole(first, "SUPER_ADMIN")
        connection.assignRole(second, "SUPER_ADMIN")
        connection.grantPermission("SUPER_ADMIN", PermissionCode.ADMIN_USERS_MANAGE)
        return first to second
    }

    private fun race(first: () -> Unit, second: () -> Unit): List<Boolean> {
        val barrier = CountDownLatch(2)
        val pool = Executors.newFixedThreadPool(2)
        return try {
            listOf(first, second).map { action -> pool.submit<Boolean> {
                barrier.countDown()
                check(barrier.await(10, TimeUnit.SECONDS)) { "等待并发测试线程启动超时" }
                try { action(); true } catch (_: LastActiveSuperAdminException) { false } catch (_: com.jaydocoder.plateview.server.admin.AdminConflictException) { false }
            } }.map { it.get(30, TimeUnit.SECONDS) }
        } finally { pool.shutdownNow() }
    }

    private fun Connection.queryLong(sql: String): Long = createStatement().use { statement -> statement.executeQuery(sql).use { result -> result.next(); result.getLong(1) } }
    private fun Connection.queryStrings(sql: String): Set<String> = createStatement().use { statement -> statement.executeQuery(sql).use { result -> buildSet { while (result.next()) add(result.getString(1)) } } }
    private fun Connection.insertTestUser(username: String): Long = prepareStatement("INSERT INTO users (username, password_hash, role) VALUES (?, 'integration-test-hash', 'USER') RETURNING id").use { statement -> statement.setString(1, username); statement.executeQuery().use { it.next(); it.getLong(1) } }
    private fun Connection.assignRole(userId: Long, role: String) = prepareStatement("INSERT INTO user_roles (user_id, role_code) VALUES (?, ?)").use { it.setLong(1, userId); it.setString(2, role); it.executeUpdate() }
    private fun assertThrowsSql(block: () -> Unit) { org.junit.jupiter.api.assertThrows<java.sql.SQLException> { block() } }
    private fun Connection.grantPermission(role: String, code: PermissionCode) = prepareStatement("INSERT INTO role_permissions (role_code, permission_code) VALUES (?, ?)").use { it.setString(1, role); it.setString(2, code.value); it.executeUpdate() }
    @Test
    fun `effective permissions reads role grants and user overrides in postgres`() {
        val userId = connection.insertTestUser("effective-permission-user")
        val adminId = connection.insertTestUser("effective-permission-admin")
        connection.assignRole(userId, "USER")
        connection.assignRole(adminId, "ADMIN")
        connection.grantPermission("USER", PermissionCode.SCHEDULE_READ)
        connection.createStatement().use {
            it.executeUpdate("INSERT INTO user_permission_overrides (user_id, permission_code, effect) VALUES ($userId, 'schedule.read', 'DENY')")
            it.executeUpdate("INSERT INTO user_permission_overrides (user_id, permission_code, effect) VALUES ($userId, 'workorder.read', 'ALLOW')")
        }
        assertEquals(setOf(PermissionCode.WORKORDER_READ), authorization.effectivePermissions(userId))
        assertTrue(authorization.effectivePermissions(adminId).isEmpty())
        assertTrue(authorization.effectivePermissions(adminId).isEmpty())

        val projected = adminManagement.listUsers(10, 0).first { it.id == userId }
        assertEquals(false, projected.scheduleAccessEnabled)
        assertEquals(true, projected.wechatWorkOrderAccessEnabled)
    }

    @Test
    fun `vehicle access scope derives from effective permissions not legacy columns`() {
        val user = connection.insertTestUser("vehicle-scope-user")
        connection.assignRole(user, "USER")
        connection.grantPermission("USER", PermissionCode.VEHICLE_LONG_TERM_READ)
        connection.createStatement().use { it.executeUpdate("UPDATE users SET other_long_term_access_enabled = FALSE WHERE id = $user") }
        val scope = VehicleQueryService(database.dataSource()).accessScope(user)
        assertEquals(true, scope.otherLongTermAccessEnabled)
        assertEquals(false, scope.residentRemarksAccessEnabled)
    }


    @Test
    fun `jooq effective permission query matches legacy jdbc projection on postgres`() {
        val userId = connection.insertTestUser("jooq-compare-user")
        val adminId = connection.insertTestUser("jooq-compare-admin")
        connection.assignRole(userId, "USER")
        connection.assignRole(adminId, "ADMIN")
        connection.grantPermission("USER", PermissionCode.SCHEDULE_READ)
        connection.grantPermission("USER", PermissionCode.WORKORDER_READ)
        connection.grantPermission("USER", PermissionCode.VEHICLE_LONG_TERM_READ)
        connection.createStatement().use {
            it.executeUpdate("INSERT INTO user_permission_overrides (user_id, permission_code, effect) VALUES ($userId, 'schedule.read', 'DENY')")
            it.executeUpdate("INSERT INTO user_permission_overrides (user_id, permission_code, effect) VALUES ($userId, 'admin.audit.read', 'ALLOW')")
        }
        val repository = AuthorizationRepository(database.dataSource())
        val jdbc = legacyEffectivePermissions(database.dataSource(), userId)
        val jooq = repository.effectivePermissions(userId)
        assertEquals(jdbc, jooq)
        assertEquals(setOf(PermissionCode.WORKORDER_READ, PermissionCode.VEHICLE_LONG_TERM_READ, PermissionCode.ADMIN_AUDIT_READ), jooq)
        assertEquals(emptySet<PermissionCode>(), repository.effectivePermissions(adminId))
    }

    private fun legacyEffectivePermissions(dataSource: DataSource, userId: Long): Set<PermissionCode> =
        dataSource.connection.use { connection ->
            val roleGrants = connection.prepareStatement(
                "SELECT DISTINCT rp.permission_code FROM users u JOIN user_roles ur ON ur.user_id = u.id JOIN role_permissions rp ON rp.role_code = ur.role_code WHERE u.id = ? AND u.status = 'ACTIVE'",
            ).use { statement ->
                statement.setLong(1, userId)
                statement.executeQuery().use { result -> buildSet { while (result.next()) PermissionCode.fromCode(result.getString(1))?.let(::add) } }
            }
            val overrides = connection.prepareStatement(
                "SELECT permission_code, effect FROM user_permission_overrides WHERE user_id = ?",
            ).use { statement ->
                statement.setLong(1, userId)
                statement.executeQuery().use { result -> buildMap { while (result.next()) PermissionCode.fromCode(result.getString(1))?.let { put(it, PermissionEffect.valueOf(result.getString(2))) } } }
            }
            PermissionCode.entries.filterTo(linkedSetOf()) { code ->
                when (overrides[code]) {
                    PermissionEffect.DENY -> false
                    PermissionEffect.ALLOW -> true
                    null -> code in roleGrants
                }
            }
        }

}
