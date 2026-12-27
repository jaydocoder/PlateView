package com.jaydocoder.plateview.server.auth

import com.jaydocoder.plateview.server.infrastructure.database.JooqConfiguration
import org.jooq.impl.DSL
import org.jooq.impl.DSL.field
import org.jooq.impl.DSL.table
import java.sql.Connection
import javax.sql.DataSource
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val MANAGE_LOCK_KEY = 0x504C415445564945L

private const val SUPER_ADMIN_ROLE = "SUPER_ADMIN"
private const val ACTIVE_STATUS = "ACTIVE"
private const val EFFECT_ALLOW = "ALLOW"
private const val EFFECT_DENY = "DENY"

internal data class AuthorizationSnapshot(
    val active: Boolean,
    val roleGrant: Boolean,
    val override: PermissionEffect?,
) {
    val allowed: Boolean
        get() = active && override != PermissionEffect.DENY && (roleGrant || override == PermissionEffect.ALLOW)
}

internal object AdminPrincipalMutationGuard {

    fun acquire(connection: Connection) {
        JooqConfiguration.dsl(connection).select(field("pg_advisory_xact_lock({0})", MANAGE_LOCK_KEY)).fetch()
    }

    fun isMappedSuperAdmin(connection: Connection, userId: Long): Boolean =
        JooqConfiguration.dsl(connection).selectOne()
            .from(table("user_roles"))
            .where(field("user_id", Long::class.java).eq(userId))
            .and(field("role_code", String::class.java).eq(SUPER_ADMIN_ROLE))
            .fetchAny() != null

    fun requireOtherEffectiveManager(connection: Connection, targetId: Long) {
        val code = PermissionCode.ADMIN_USERS_MANAGE.value
        val users = table("users").`as`("u")
        val userRoles = table("user_roles").`as`("ur")
        val overrides = table("user_permission_overrides").`as`("o")
        val grantRoles = table("user_roles").`as`("r")
        val rolePermissions = table("role_permissions").`as`("p")
        val overrideEffect = field("o.effect", String::class.java)
        val grantExists = DSL.exists(
            DSL.selectOne()
                .from(grantRoles)
                .join(rolePermissions).on(field("p.role_code", String::class.java).eq(field("r.role_code", String::class.java)))
                .where(field("r.user_id", Long::class.java).eq(field("u.id", Long::class.java)))
                .and(field("p.permission_code", String::class.java).eq(code)),
        )
        val found = JooqConfiguration.dsl(connection).selectOne()
            .from(users)
            .join(userRoles).on(
                field("ur.user_id", Long::class.java).eq(field("u.id", Long::class.java))
                    .and(field("ur.role_code", String::class.java).eq(SUPER_ADMIN_ROLE)),
            )
            .leftJoin(overrides).on(
                field("o.user_id", Long::class.java).eq(field("u.id", Long::class.java))
                    .and(field("o.permission_code", String::class.java).eq(code)),
            )
            .where(field("u.status", String::class.java).eq(ACTIVE_STATUS))
            .and(field("u.id", Long::class.java).ne(targetId))
            .and(overrideEffect.isDistinctFrom(EFFECT_DENY))
            .and(overrideEffect.eq(EFFECT_ALLOW).or(grantExists))
            .limit(1)
            .fetchAny() != null
        if (!found) throw LastActiveSuperAdminException()
    }
}

internal class AuthorizationRepository(private val dataSource: DataSource) {
    fun snapshot(userId: Long, code: PermissionCode): AuthorizationSnapshot =
        dataSource.connection.use { snapshot(it, userId, code) }

    private fun snapshot(connection: Connection, userId: Long, code: PermissionCode): AuthorizationSnapshot {
        val dsl = JooqConfiguration.dsl(connection)
        val active = field(
            "u.status = {0}",
            Boolean::class.java,
            ACTIVE_STATUS,
        )
        val roleGrant = DSL.exists(
            DSL.selectOne()
                .from(table("user_roles").`as`("ur"))
                .join(table("role_permissions").`as`("rp"))
                .on(field("rp.role_code", String::class.java).eq(field("ur.role_code", String::class.java)))
                .where(field("ur.user_id", Long::class.java).eq(field("u.id", Long::class.java)))
                .and(field("rp.permission_code", String::class.java).eq(code.value)),
        )
        val effect = DSL.select(field("o.effect", String::class.java))
            .from(table("user_permission_overrides").`as`("o"))
            .where(field("o.user_id", Long::class.java).eq(field("u.id", Long::class.java)))
            .and(field("o.permission_code", String::class.java).eq(code.value))
            .limit(1)
            .asField<String>("effect")
        val result = dsl.select(active.`as`("active"), roleGrant.`as`("role_grant"), effect)
            .from(table("users").`as`("u"))
            .where(field("u.id", Long::class.java).eq(userId))
            .fetchOne() ?: return AuthorizationSnapshot(false, false, null)
        return AuthorizationSnapshot(
            active = result.get("active", Boolean::class.java) ?: false,
            roleGrant = result.get("role_grant", Boolean::class.java) ?: false,
            override = result.get("effect", String::class.java)?.let(PermissionEffect::valueOf),
        )
    }

    fun effectivePermissions(connection: Connection, userId: Long): Set<PermissionCode> {
        val dsl = JooqConfiguration.dsl(connection)
        val users = table("users").`as`("u")
        val userRoles = table("user_roles").`as`("ur")
        val rolePermissions = table("role_permissions").`as`("rp")
        if (!dsl.fetchExists(dsl.selectOne().from(users)
                .where(field("u.id", Long::class.java).eq(userId))
                .and(field("u.status", String::class.java).eq(ACTIVE_STATUS)))) return emptySet()
        val roleGrants = dsl.select(field("rp.permission_code", String::class.java))
            .from(users)
            .join(userRoles).on(field("ur.user_id", Long::class.java).eq(field("u.id", Long::class.java)))
            .join(rolePermissions).on(field("rp.role_code", String::class.java).eq(field("ur.role_code", String::class.java)))
            .where(field("u.id", Long::class.java).eq(userId))
            .and(field("u.status", String::class.java).eq(ACTIVE_STATUS))
            .fetch(0, String::class.java)
            .mapNotNull(PermissionCode::fromCode)
            .toSet()
        val overrides = dsl.select(
                field("o.permission_code", String::class.java),
                field("o.effect", String::class.java),
            )
            .from(table("user_permission_overrides").`as`("o"))
            .where(field("o.user_id", Long::class.java).eq(userId))
            .fetch()
            .mapNotNull { record ->
                val code = record.get(0, String::class.java)?.let(PermissionCode::fromCode) ?: return@mapNotNull null
                val effect = record.get(1, String::class.java)?.let(PermissionEffect::valueOf) ?: return@mapNotNull null
                code to effect
            }.toMap()
        return PermissionCode.entries.filterTo(linkedSetOf()) { code ->
            when (overrides[code]) {
                PermissionEffect.DENY -> false
                PermissionEffect.ALLOW -> true
                null -> code in roleGrants
            }
        }
    }

    fun effectivePermissions(userId: Long): Set<PermissionCode> =
        dataSource.connection.use { connection -> effectivePermissions(connection, userId) }

    fun mutate(actorId: Long, targetId: Long, code: PermissionCode, effect: PermissionEffect?, requestId: String?) {
        JooqConfiguration.transaction(dataSource) { connection ->
            val dsl = JooqConfiguration.dsl(connection)
                dsl.select(field("pg_advisory_xact_lock({0})", MANAGE_LOCK_KEY)).fetch()
                val manage = PermissionCode.ADMIN_USERS_MANAGE
                if (!AdminPrincipalMutationGuard.isMappedSuperAdmin(connection, actorId) || !snapshot(connection, actorId, manage).allowed) {
                    throw AuthorizationDeniedException(actorId, manage)
                }
                val targetExists = dsl.selectOne().from(table("users"))
                    .where(field("id", Long::class.java).eq(targetId)).fetchAny() != null
                require(targetExists) { "目标账号不存在" }
                val before = snapshot(connection, targetId, code)
                val after = before.copy(override = effect)
                if (code == manage && before.allowed && !after.allowed && AdminPrincipalMutationGuard.isMappedSuperAdmin(connection, targetId)) {
                    AdminPrincipalMutationGuard.requireOtherEffectiveManager(connection, targetId)
                }
                if (effect == null) {
                    dsl.deleteFrom(table("user_permission_overrides"))
                        .where(field("user_id", Long::class.java).eq(targetId))
                        .and(field("permission_code", String::class.java).eq(code.value))
                        .execute()
                } else {
                    upsertOverride(connection, actorId, targetId, code, effect)
                }
                dsl.update(table("users"))
                    .set(field("auth_version", Int::class.java), field("auth_version", Int::class.java).plus(1))
                    .where(field("id", Long::class.java).eq(targetId))
                    .execute()
                val metadata = buildJsonObject {
                    put("permissionCode", code.value)
                    put("oldValue", before.override?.name ?: "NONE")
                    put("newValue", effect?.name ?: "NONE")
                }
                dsl.insertInto(table("audit_logs"))
                    .set(field("actor_id", Long::class.java), actorId)
                    .set(field("action_type", String::class.java), "USER_PERMISSION_OVERRIDE")
                    .set(field("target_type", String::class.java), "USER")
                    .set(field("target_id", Long::class.java), targetId)
                    .set(field("result_status", String::class.java), "SUCCESS")
                    .set(field("request_id", String::class.java), requestId)
                    .set(field("metadata", org.jooq.JSONB::class.java), org.jooq.JSONB.valueOf(metadata.toString()))
                    .execute()
        }
    }

    fun upsertOverride(connection: Connection, actorId: Long, targetId: Long, code: PermissionCode, effect: PermissionEffect) {
        val user = field("user_id", Long::class.java)
        val permission = field("permission_code", String::class.java)
        val effectField = field("effect", String::class.java)
        val changedBy = field("changed_by", Long::class.java)
        JooqConfiguration.dsl(connection).insertInto(table("user_permission_overrides"))
            .set(user, targetId).set(permission, code.value).set(effectField, effect.name).set(changedBy, actorId)
            .onConflict(user, permission).doUpdate().set(effectField, effect.name).set(changedBy, actorId)
            .set(field("changed_at", java.sql.Timestamp::class.java), DSL.currentTimestamp())
            .execute()
    }
}
