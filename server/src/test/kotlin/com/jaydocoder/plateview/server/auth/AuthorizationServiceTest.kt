package com.jaydocoder.plateview.server.auth

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AuthorizationServiceTest {
    @Test
    fun `disabled user always denies despite grants`() {
        val decision = AuthorizationService.decide(7, PermissionCode.SCHEDULE_READ, false, true, true)
        assertEquals(GrantSource.DISABLED, decision.source)
        assertFalse(decision.allowed)
    }

    @Test
    fun `unknown codes fail closed`() {
        assertEquals(null, PermissionCode.fromCode("unknown.permission"))
        assertFalse(AuthorizationService.decide(7, null, true, false, true).allowed)
    }

    @Test
    fun `no grant denies`() {
        assertEquals(GrantSource.NO_GRANT, AuthorizationService.decide(7, PermissionCode.SCHEDULE_READ, true, false, false).source)
    }

    @Test
    fun `role grant allows absent override`() {
        val decision = AuthorizationService.decide(7, PermissionCode.SCHEDULE_READ, true, false, true)
        assertTrue(decision.allowed)
        assertEquals(GrantSource.ROLE, decision.source)
    }

    @Test
    fun `user allow and deny override role and deny wins`() {
        assertEquals(GrantSource.USER_ALLOW, AuthorizationService.decide(7, PermissionCode.SCHEDULE_READ, true, true, false).source)
        assertEquals(GrantSource.USER_DENY, AuthorizationService.decide(7, PermissionCode.SCHEDULE_READ, true, true, true, PermissionEffect.DENY).source)
        assertFalse(AuthorizationService.decide(7, PermissionCode.SCHEDULE_READ, true, true, true, PermissionEffect.DENY).allowed)
    }
}

    @Test
    fun `effective permissions resolves role allow and deny deterministically`() {
        val permissions = AuthorizationService.effectivePermissions(
            userId = 7,
            active = true,
            roleGrants = setOf(PermissionCode.ADMIN_DASHBOARD_READ, PermissionCode.SCHEDULE_READ),
            overrides = mapOf(
                PermissionCode.ADMIN_DASHBOARD_READ to PermissionEffect.DENY,
                PermissionCode.WORKORDER_READ to PermissionEffect.ALLOW,
            ),
        )
        assertEquals(
            setOf(PermissionCode.SCHEDULE_READ, PermissionCode.WORKORDER_READ),
            permissions,
        )
    }

    @Test
    fun `effective permissions is empty for disabled user`() {
        val permissions = AuthorizationService.effectivePermissions(
            userId = 7,
            active = false,
            roleGrants = PermissionCode.entries.toSet(),
            overrides = emptyMap(),
        )
        assertTrue(permissions.isEmpty())
    }
