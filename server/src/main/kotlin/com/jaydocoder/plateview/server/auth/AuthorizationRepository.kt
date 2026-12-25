package com.jaydocoder.plateview.server.auth

import java.sql.Connection
import javax.sql.DataSource
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class AuthorizationSnapshot(
    val active: Boolean,
    val roleGrant: Boolean,
    val override: PermissionEffect?,
) {
    val allowed: Boolean
        get() = active && override != PermissionEffect.DENY && (roleGrant || override == PermissionEffect.ALLOW)
}

internal object AdminPrincipalMutationGuard {
    private const val LOCK_KEY = 0x504C415445564945L

    fun acquire(connection: Connection) {
        connection.prepareStatement("SELECT pg_advisory_xact_lock(?)").use { statement ->
            statement.setLong(1, LOCK_KEY)
            statement.execute()
        }
    }

    fun isMappedSuperAdmin(connection: Connection, userId: Long): Boolean = connection.prepareStatement(
        "SELECT 1 FROM user_roles WHERE user_id = ? AND role_code = 'SUPER_ADMIN'",
    ).use { statement ->
        statement.setLong(1, userId)
        statement.executeQuery().use { it.next() }
    }

    fun requireOtherEffectiveManager(connection: Connection, targetId: Long) {
        val found = connection.prepareStatement(
            """
            SELECT 1 FROM users u
            JOIN user_roles ur ON ur.user_id = u.id AND ur.role_code = 'SUPER_ADMIN'
            LEFT JOIN user_permission_overrides o ON o.user_id = u.id AND o.permission_code = ?
            WHERE u.status = 'ACTIVE' AND u.id <> ? AND o.effect IS DISTINCT FROM 'DENY'
              AND (o.effect = 'ALLOW' OR EXISTS (
                  SELECT 1 FROM user_roles r JOIN role_permissions p ON p.role_code = r.role_code
                  WHERE r.user_id = u.id AND p.permission_code = ?
              ))
            LIMIT 1
            """.trimIndent(),
        ).use { statement ->
            val code = PermissionCode.ADMIN_USERS_MANAGE.value
            statement.setString(1, code)
            statement.setLong(2, targetId)
            statement.setString(3, code)
            statement.executeQuery().use { it.next() }
        }
        if (!found) throw LastActiveSuperAdminException()
    }
}

internal class AuthorizationRepository(private val dataSource: DataSource) {
    fun snapshot(userId: Long, code: PermissionCode): AuthorizationSnapshot =
        dataSource.connection.use { snapshot(it, userId, code) }

    private fun snapshot(connection: Connection, userId: Long, code: PermissionCode): AuthorizationSnapshot =
        connection.prepareStatement(
            """
            SELECT u.status = 'ACTIVE' AS active,
                   EXISTS (SELECT 1 FROM user_roles ur JOIN role_permissions rp ON rp.role_code = ur.role_code
                           WHERE ur.user_id = u.id AND rp.permission_code = ?) AS role_grant,
                   (SELECT effect FROM user_permission_overrides o WHERE o.user_id = u.id AND o.permission_code = ?) AS effect
            FROM users u WHERE u.id = ?
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, code.value)
            statement.setString(2, code.value)
            statement.setLong(3, userId)
            statement.executeQuery().use { result ->
                if (!result.next()) AuthorizationSnapshot(false, false, null)
                else AuthorizationSnapshot(
                    active = result.getBoolean("active"),
                    roleGrant = result.getBoolean("role_grant"),
                    override = result.getString("effect")?.let(PermissionEffect::valueOf),
                )
            }
        }

    fun mutate(actorId: Long, targetId: Long, code: PermissionCode, effect: PermissionEffect?, requestId: String?) {
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                AdminPrincipalMutationGuard.acquire(connection)
                val manage = PermissionCode.ADMIN_USERS_MANAGE
                if (!AdminPrincipalMutationGuard.isMappedSuperAdmin(connection, actorId) || !snapshot(connection, actorId, manage).allowed) {
                    throw AuthorizationDeniedException(actorId, manage)
                }
                val targetExists = connection.prepareStatement("SELECT 1 FROM users WHERE id = ? FOR UPDATE").use { statement ->
                    statement.setLong(1, targetId)
                    statement.executeQuery().use { it.next() }
                }
                require(targetExists) { "目标账号不存在" }
                val before = snapshot(connection, targetId, code)
                val after = before.copy(override = effect)
                if (code == manage && before.allowed && !after.allowed && AdminPrincipalMutationGuard.isMappedSuperAdmin(connection, targetId)) {
                    AdminPrincipalMutationGuard.requireOtherEffectiveManager(connection, targetId)
                }
                saveOverride(connection, actorId, targetId, code, effect)
                connection.prepareStatement("UPDATE users SET auth_version = auth_version + 1 WHERE id = ?").use { statement ->
                    statement.setLong(1, targetId)
                    statement.executeUpdate()
                }
                val metadata = buildJsonObject {
                    put("permissionCode", code.value)
                    put("oldValue", before.override?.name ?: "NONE")
                    put("newValue", effect?.name ?: "NONE")
                }
                connection.prepareStatement(
                    """
                    INSERT INTO audit_logs(actor_id, action_type, target_type, target_id, result_status, request_id, metadata)
                    VALUES (?, 'USER_PERMISSION_OVERRIDE', 'USER', ?, 'SUCCESS', ?, CAST(? AS JSONB))
                    """.trimIndent(),
                ).use { statement ->
                    statement.setLong(1, actorId)
                    statement.setLong(2, targetId)
                    statement.setString(3, requestId)
                    statement.setString(4, metadata.toString())
                    statement.executeUpdate()
                }
                connection.commit()
            } catch (failure: Throwable) {
                connection.rollback()
                throw failure
            }
        }
    }

    private fun saveOverride(connection: Connection, actorId: Long, targetId: Long, code: PermissionCode, effect: PermissionEffect?) {
        val sql = if (effect == null) {
            "DELETE FROM user_permission_overrides WHERE user_id = ? AND permission_code = ?"
        } else {
            """
            INSERT INTO user_permission_overrides(user_id, permission_code, effect, changed_by) VALUES (?, ?, ?, ?)
            ON CONFLICT (user_id, permission_code) DO UPDATE SET effect = EXCLUDED.effect,
                changed_by = EXCLUDED.changed_by, changed_at = CURRENT_TIMESTAMP
            """.trimIndent()
        }
        connection.prepareStatement(sql).use { statement ->
            statement.setLong(1, targetId)
            statement.setString(2, code.value)
            if (effect != null) {
                statement.setString(3, effect.name)
                statement.setLong(4, actorId)
            }
            statement.executeUpdate()
        }
    }
}
