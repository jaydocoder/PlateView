package com.jaydocoder.plateview.server.auth

import javax.sql.DataSource

class AuthorizationService(private val dataSource: DataSource) {
    private val repository = AuthorizationRepository(dataSource)

    fun hasPermission(userId: Long, code: PermissionCode): Boolean = decision(userId, code).allowed
    internal fun hasPermission(connection: java.sql.Connection, userId: Long, code: PermissionCode): Boolean =
        decide(userId, code, repository.snapshot(connection, userId, code)).allowed
    fun requirePermission(userId: Long, code: PermissionCode) { if (!hasPermission(userId, code)) throw AuthorizationDeniedException(userId, code) }
    fun decision(userId: Long, code: PermissionCode): PermissionDecision = decide(userId, code, repository.snapshot(userId, code))
    fun setUserOverride(actorId: Long, targetUserId: Long, code: PermissionCode, effect: PermissionEffect?, requestId: String? = null) = repository.mutate(actorId, targetUserId, code, effect, requestId)
    fun effectivePermissions(userId: Long): Set<PermissionCode> = repository.effectivePermissions(userId)

    companion object {
        fun decide(
            userId: Long,
            code: PermissionCode?,
            active: Boolean,
            userAllow: Boolean,
            roleGrant: Boolean,
            effect: PermissionEffect? = if (userAllow) PermissionEffect.ALLOW else null,
        ): PermissionDecision {
            val resolved = code ?: PermissionCode.SCHEDULE_READ
            if (code == null || !active) return PermissionDecision(userId, resolved, false, GrantSource.DISABLED)
            return when (effect) {
                PermissionEffect.DENY -> PermissionDecision(userId, code, false, GrantSource.USER_DENY)
                PermissionEffect.ALLOW -> PermissionDecision(userId, code, true, GrantSource.USER_ALLOW)
                null -> if (roleGrant) PermissionDecision(userId, code, true, GrantSource.ROLE) else PermissionDecision(userId, code, false, GrantSource.NO_GRANT)
            }
        }

        fun effectivePermissions(
            userId: Long,
            active: Boolean,
            roleGrants: Set<PermissionCode>,
            overrides: Map<PermissionCode, PermissionEffect>,
        ): Set<PermissionCode> {
            if (!active) return emptySet()
            return PermissionCode.entries.filterTo(linkedSetOf()) { code ->
                when (overrides[code]) {
                    PermissionEffect.DENY -> false
                    PermissionEffect.ALLOW -> true
                    null -> code in roleGrants
                }
            }
        }

        private fun decide(userId: Long, code: PermissionCode, snapshot: AuthorizationSnapshot): PermissionDecision {
            if (!snapshot.active) return PermissionDecision(userId, code, false, GrantSource.DISABLED)
            return when (snapshot.override) {
                PermissionEffect.DENY -> PermissionDecision(userId, code, false, GrantSource.USER_DENY)
                PermissionEffect.ALLOW -> PermissionDecision(userId, code, true, GrantSource.USER_ALLOW)
                null -> if (snapshot.roleGrant) PermissionDecision(userId, code, true, GrantSource.ROLE) else PermissionDecision(userId, code, false, GrantSource.NO_GRANT)
            }
        }
    }
}
