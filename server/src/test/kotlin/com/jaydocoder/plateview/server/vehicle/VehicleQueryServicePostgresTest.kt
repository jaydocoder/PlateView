package com.jaydocoder.plateview.server.vehicle

import com.jaydocoder.plateview.server.auth.PostgresTestDatabase
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.sql.Connection
import java.sql.DriverManager

@TestInstance(TestInstance.Lifecycle.PER_METHOD)
class VehicleQueryServicePostgresTest {
    private lateinit var database: PostgresTestDatabase
    private lateinit var connection: Connection
    private lateinit var service: VehicleQueryService

    @BeforeEach
    fun setUp() {
        database = PostgresTestDatabase.start()
        Flyway.configure().dataSource(database.jdbcUrl, database.username, database.password)
            .locations("classpath:db/migration").load().migrate()
        database.freshDatabase()
        connection = DriverManager.getConnection(database.jdbcUrl, database.username, database.password)
        service = VehicleQueryService(database.dataSource())
    }

    @AfterEach
    fun tearDown() {
        runCatching { if (::connection.isInitialized) connection.close() }
        runCatching { if (::connection.isInitialized) connection.close() }
    }

    @Test
    fun `搜索精确车牌目录与详情在 DSL 改写后保持排序与可见性语义`() {
        val actor = insertUser()
        val resident = insertVehicle("新A12345", "RESIDENT", "ACTIVE", actor, plateColor = "蓝色")
        val longTerm = insertVehicle("新B67890", "RESIDENT", "ACTIVE", actor, plateColor = "黄色")
        val otherLongTerm = insertVehicle("新C11111", "OTHER_LONG_TERM", "ACTIVE", actor)
        val blacklisted = insertVehicle("新D22222", "OTHER_LONG_TERM", "BLACKLISTED", actor)

        val noLongTermScope = VehicleAccessScope(otherLongTermAccessEnabled = false, residentRemarksAccessEnabled = false)
        val fullScope = VehicleAccessScope.fullAccess()

        // 关键词搜索：无长期车辆权限时看不到 OTHER_LONG_TERM，但黑名单仍可见
        val restricted = service.search("新", noLongTermScope, 50)
        assertEquals(listOf(resident, longTerm, blacklisted).sorted(), restricted.map { it.id }.sorted())
        assertTrue(restricted.none { it.id == otherLongTerm })
        val full = service.search("新", fullScope, 50)
        assertTrue(full.any { it.id == otherLongTerm })
        assertEquals(resident, full.first().id)

        // 精确车牌搜索
        val exact = service.search("新A12345", noLongTermScope, 50)
        assertEquals(1, exact.size)
        assertEquals("蓝色", exact.first().plateColor)
        assertEquals(resident, exact.first().id)
        assertTrue(exact.first().detailAccessible)

        // 详情：无长期车辆权限时 OTHER_LONG_TERM 查询为空，有权限时可见
        assertNotNull(service.findDetail(otherLongTerm, fullScope))
        assertNull(service.findDetail(otherLongTerm, noLongTermScope))
        val detail = service.findDetail(resident, noLongTermScope)!!
        assertEquals("新A12345", detail.plateNumber)
        assertEquals("蓝色", detail.attributes["plateColor"].toString().trim('"'))

        // 目录分页与总数
        val catalog = service.catalog(noLongTermScope, 50, 0)
        assertEquals(listOf(resident, longTerm, blacklisted), catalog.items.map { it.id })
        assertEquals(3, catalog.total)
        val catalogFull = service.catalog(fullScope, 50, 0)
        assertEquals(4, catalogFull.items.size)
        assertEquals(4, catalogFull.total)

        // 版本与全量目录页
        val version = service.catalogVersion(fullScope)
        val fullPage = service.fullCatalog(fullScope, version, 50, 0)
        assertEquals(4, fullPage.total)
        assertEquals(4, fullPage.items.size)
    }

    @Test
    fun `非村民车辆没有 resident_profile 时详情不应合成村民资料`() {
        val actor = insertUser()
        val vehicleId = insertVehicle("新H00001", "SCENIC_UNIT", "ACTIVE", actor)
        connection.prepareStatement(
            "INSERT INTO long_term_profiles (vehicle_id, organization_name, pass_holder, passage_details, remarks) VALUES (?, '景区单位', '测试持有人', '日常巡查', '制式车辆')",
        ).use { statement ->
            statement.setLong(1, vehicleId)
            statement.executeUpdate()
        }

        val detail = service.findDetail(vehicleId, VehicleAccessScope.fullAccess())!!
        assertEquals(VehicleCategory.SCENIC_UNIT, detail.category)
        assertNull(detail.residentProfile, "没有 resident_profiles 关联的景区单位车不应显示村民核验信息")
        assertNotNull(detail.longTermProfile)
    }

    @Test
    fun `精确和模糊搜索复用目录查询连接`() {
        val id = insertVehicle("新A12345", "RESIDENT", "ACTIVE", insertUser())
        val probe = com.jaydocoder.plateview.server.QueryProbe(database.dataSource())
        val measured = VehicleQueryService(probe)
        for (keyword in listOf("新A12345", "123", "新B99999")) {
            val (page, sample) = probe.measure { measured.searchPage(keyword, VehicleAccessScope(false, false)) }
            assertEquals(if (keyword == "新B99999") emptyList() else listOf(id), page.items.map { it.id })
            assertEquals(1, sample.borrows, "搜索和目录版本应共用一个连接")
        }
    }

    private fun insertUser(): Long =
        connection.prepareStatement(
            "INSERT INTO users (username, password_hash, role, status) VALUES ('vehicle-actor', 'hash', 'ADMIN', 'ACTIVE') RETURNING id",
        ).use { statement ->
            statement.executeQuery().use { rows -> rows.next(); rows.getLong(1) }
        }

    private fun insertVehicle(plate: String, category: String, status: String, actorId: Long, plateColor: String? = null): Long {
        val attributes = if (plateColor == null) "{}" else "{\"plateColor\":\"$plateColor\"}"
        return connection.prepareStatement(
            "INSERT INTO vehicles (plate_number, normalized_plate, category, status, attributes, created_by, updated_by) VALUES (?, ?, ?, ?, ?::JSONB, ?, ?) RETURNING id",
        ).use { statement ->
            statement.setString(1, plate)
            statement.setString(2, plate)
            statement.setString(3, category)
            statement.setString(4, status)
            statement.setString(5, attributes)
            statement.setLong(6, actorId)
            statement.setLong(7, actorId)
            statement.executeQuery().use { rows -> rows.next(); rows.getLong(1) }
        }
    }
}
