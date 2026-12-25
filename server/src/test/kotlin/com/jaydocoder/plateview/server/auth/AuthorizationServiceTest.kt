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
