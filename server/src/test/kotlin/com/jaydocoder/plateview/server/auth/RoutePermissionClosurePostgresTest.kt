package com.jaydocoder.plateview.server.auth

import com.jaydocoder.plateview.server.vehicle.VehicleQueryService
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.sql.Connection
import java.sql.DriverManager

/**
 * 验证导入与车辆查询的权限闭环：路由层已改用精确权限点，
 * 这里证明有效权限计算结果与旧布尔列解耦，并支持 ALLOW/DENY 覆盖。
 */
@TestInstance(TestInstance.Lifecycle.PER_METHOD)
class RoutePermissionClosurePostgresTest {
    private lateinit var database: PostgresTestDatabase
    private lateinit var connection: Connection

    @BeforeEach
    fun setUp() {
        database = PostgresTestDatabase.start()
        Flyway.configure().dataSource(database.jdbcUrl, database.username, database.password)
            .locations("classpath:db/migration").load().migrate()
        database.freshDatabase()
        connection = DriverManager.getConnection(database.jdbcUrl, database.username, database.password)
    }

    @AfterEach
    fun tearDown() {
        runCatching { if (::connection.isInitialized) connection.close() }
        runCatching { if (::connection.isInitialized) connection.close() }
    }

    @Test
    fun `admin imports manage permission is required and can be granted then denied`() {
        val user = insertUser("import-operator")
        assignRole(user, "ADMIN")
        grantRolePermission("ADMIN", PermissionCode.ADMIN_IMPORTS_MANAGE)
        val authorization = AuthorizationService(database.dataSource())
        assertTrue(authorization.hasPermission(user, PermissionCode.ADMIN_IMPORTS_MANAGE))

        // 用户级 DENY 优先
        connection.prepareStatement(
            "INSERT INTO user_permission_overrides (user_id, permission_code, effect) VALUES (?, ?, 'DENY')",
        ).use { it.setLong(1, user); it.setString(2, PermissionCode.ADMIN_IMPORTS_MANAGE.value); it.executeUpdate() }
        assertFalse(authorization.hasPermission(user, PermissionCode.ADMIN_IMPORTS_MANAGE))
        assertFalse(PermissionCode.ADMIN_IMPORTS_MANAGE in authorization.effectivePermissions(user))
    }

    @Test
    fun `dashboard read alone does not grant import management`() {
        val user = insertUser("dashboard-only")
        assignRole(user, "ADMIN")
        grantRolePermission("ADMIN", PermissionCode.ADMIN_DASHBOARD_READ)
        val authorization = AuthorizationService(database.dataSource())
        assertTrue(authorization.hasPermission(user, PermissionCode.ADMIN_DASHBOARD_READ))
        assertFalse(authorization.hasPermission(user, PermissionCode.ADMIN_IMPORTS_MANAGE))
    }

    @Test
    fun `vehicle long term and resident remarks permissions are independent and drive access scope`() {
        val user = insertUser("vehicle-scope")
        assignRole(user, "USER")
        grantRolePermission("USER", PermissionCode.VEHICLE_LONG_TERM_READ)
        val service = VehicleQueryService(database.dataSource())
        val scope = service.accessScope(user)
        assertTrue(scope.otherLongTermAccessEnabled)
        assertFalse(scope.residentRemarksAccessEnabled)

        // 旧列置为 FALSE 也不影响生效结果：权限来自新授权模型
        connection.createStatement().use {
            it.executeUpdate("UPDATE users SET other_long_term_access_enabled = FALSE WHERE id = $user")
        }
        assertTrue(service.accessScope(user).otherLongTermAccessEnabled)

        // 增加居民备注权限后，两种权限都生效
        grantRolePermission("USER", PermissionCode.VEHICLE_RESIDENT_REMARKS_READ)
        assertTrue(service.accessScope(user).residentRemarksAccessEnabled)
    }

    private fun insertUser(username: String): Long =
        connection.prepareStatement(
            "INSERT INTO users (username, password_hash, role) VALUES (?, 'integration-test-hash', 'USER') RETURNING id",
        ).use { statement ->
            statement.setString(1, username)
            statement.executeQuery().use { result -> result.next(); result.getLong(1) }
        }

    private fun assignRole(userId: Long, role: String) {
        connection.prepareStatement("INSERT INTO user_roles (user_id, role_code) VALUES (?, ?)").use {
            it.setLong(1, userId); it.setString(2, role); it.executeUpdate()
        }
    }

    private fun grantRolePermission(role: String, code: PermissionCode) {
        connection.prepareStatement(
            "INSERT INTO role_permissions (role_code, permission_code) VALUES (?, ?) ON CONFLICT DO NOTHING",
        ).use { it.setString(1, role); it.setString(2, code.value); it.executeUpdate() }
    }
}
