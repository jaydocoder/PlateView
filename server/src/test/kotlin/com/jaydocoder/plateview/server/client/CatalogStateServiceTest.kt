package com.jaydocoder.plateview.server.client

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

class CatalogStateServiceTest {
    @Test
    fun `账号版本变化会生成不同的策略版本以触发缓存失效`() {
        assertEquals(false, combinePolicyRevision(5, 1) == combinePolicyRevision(5, 2))
        assertEquals(false, combinePolicyRevision(5, 1) == combinePolicyRevision(6, 1))
    }

    @Test
    fun `无微信权限账号不会获得微信目录修订号`() {
        val response = CatalogRevisionSnapshot(
            vehicleRevision = 11,
            workOrderRevision = 12,
            wechatMessageRevision = 13,
            attachmentManifestRevision = 14,
            loadedAtMillis = 0,
        ).visibleTo(
            visibility = CatalogVisibility(
                vehicleBits = 0,
                policyRevision = 5,
                vehicleAllowed = true,
                wechatAccessEnabled = false,
                workOrderAllowedByPolicy = true,
                messageAllowedByPolicy = true,
            ),
            serverTime = Instant.parse("2026-09-24T08:00:00Z"),
        )

        assertEquals(44, response.vehicleRevision)
        assertEquals(-1, response.workOrderRevision)
        assertEquals(-1, response.wechatMessageRevision)
        assertEquals(-1, response.attachmentManifestRevision)
    }

    @Test
    fun `有微信权限时仍按两类结果上限分别发布目录修订号`() {
        val response = CatalogRevisionSnapshot(
            vehicleRevision = 11,
            workOrderRevision = 12,
            wechatMessageRevision = 13,
            attachmentManifestRevision = 14,
            loadedAtMillis = 0,
        ).visibleTo(
            visibility = CatalogVisibility(
                vehicleBits = 0,
                policyRevision = 5,
                vehicleAllowed = true,
                wechatAccessEnabled = true,
                workOrderAllowedByPolicy = true,
                messageAllowedByPolicy = false,
            ),
            serverTime = Instant.parse("2026-09-24T08:00:00Z"),
        )

        assertEquals(12, response.workOrderRevision)
        assertEquals(-1, response.wechatMessageRevision)
        assertEquals(58, response.attachmentManifestRevision)
    }

    @Test
    fun `重建代次随目录状态返回`() {
        val response = CatalogRevisionSnapshot(
            vehicleRevision = 1,
            workOrderRevision = 2,
            wechatMessageRevision = 3,
            attachmentManifestRevision = 4,
            rebuildGeneration = 7,
            loadedAtMillis = 0,
        ).visibleTo(
            visibility = CatalogVisibility(0, 1, true, true, true, true),
            serverTime = Instant.parse("2026-09-24T08:00:00Z"),
        )

        assertEquals(7, response.rebuildGeneration)
    }
}

    @Test
    fun `catalog visibility derives permissions from effective permission set`() {
        val visibility = CatalogVisibility.fromPermissions(
            permissions = setOf(
                com.jaydocoder.plateview.server.auth.PermissionCode.VEHICLE_LONG_TERM_READ,
                com.jaydocoder.plateview.server.auth.PermissionCode.WORKORDER_READ,
            ),
            policyRevision = 7,
            vehicleAllowedByPolicy = true,
            workOrderAllowedByPolicy = true,
            messageAllowedByPolicy = true,
        )
        assertEquals(2L, visibility.vehicleBits)
        assertEquals(true, visibility.wechatAccessEnabled)
    }
