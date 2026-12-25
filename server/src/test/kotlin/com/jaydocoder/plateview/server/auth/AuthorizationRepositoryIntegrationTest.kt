package com.jaydocoder.plateview.server.auth

import com.jaydocoder.plateview.server.admin.AdminManagementService
import com.jaydocoder.plateview.server.admin.AdminRole
import com.jaydocoder.plateview.server.admin.AdminUserStatus
import com.jaydocoder.plateview.server.admin.AdminUserUpdateCommand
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
        connection = DriverManager.getConnection(database.jdbcUrl, database.username, database.password)
        authorization = AuthorizationService(database.dataSource())
        adminManagement = AdminManagementService(database.dataSource())
    }

    @AfterEach
    fun closeConnectionAndDatabase() {
        try {
            if (::connection.isInitialized) connection.close()
        } finally {
            if (::database.isInitialized) database.close()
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
}
