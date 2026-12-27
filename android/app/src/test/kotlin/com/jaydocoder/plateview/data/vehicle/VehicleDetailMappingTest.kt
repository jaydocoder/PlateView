package com.jaydocoder.plateview.data.vehicle

import com.google.gson.JsonObject
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Test

class VehicleDetailMappingTest {
    @Test
    fun `non resident category never exposes resident profile`() {
        val dto = VehicleDetailDto(
            id = 1L,
            plateNumber = "新H45266",
            normalizedPlate = "新H45266",
            category = "SCENIC_ENTERPRISE",
            categoryLabel = "驻景区企业车辆",
            vehicleType = null,
            status = "ACTIVE",
            attributes = JsonObject(),
            residentProfile = ResidentProfileDto("姓名", "身份证", "电话", "备注"),
            longTermProfile = LongTermProfileDto("景区企业", "持有人", "通行区域", "备注"),
        )

        val detail = dto.toDomain()

        assertNull(detail.residentProfile)
        assertNotNull(detail.longTermProfile)
    }

    @Test
    fun `resident category keeps resident profile`() {
        val dto = VehicleDetailDto(
            id = 2L,
            plateNumber = "新H00001",
            normalizedPlate = "新H00001",
            category = "RESIDENT",
            categoryLabel = "村民车辆",
            vehicleType = null,
            status = "ACTIVE",
            attributes = JsonObject(),
            residentProfile = ResidentProfileDto("姓名", "身份证", null, null),
            longTermProfile = LongTermProfileDto("错误单位", "错误持有人", "错误区域", "错误备注"),
        )

        val detail = dto.toDomain()
        assertNotNull(detail.residentProfile)
        assertNull(detail.longTermProfile)
    }
}
