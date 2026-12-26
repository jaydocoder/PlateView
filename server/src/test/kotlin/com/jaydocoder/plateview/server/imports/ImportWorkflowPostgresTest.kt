package com.jaydocoder.plateview.server.imports

import com.jaydocoder.plateview.server.auth.PostgresTestDatabase
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.io.ByteArrayOutputStream
import java.sql.DriverManager

@TestInstance(TestInstance.Lifecycle.PER_METHOD)
class ImportWorkflowPostgresTest {
    private lateinit var database: PostgresTestDatabase
    private lateinit var connection: java.sql.Connection
    private lateinit var service: ImportWorkflowService

    @BeforeEach
    fun startDatabaseAndMigrate() {
        database = PostgresTestDatabase.start()
        Flyway.configure().dataSource(database.jdbcUrl, database.username, database.password)
            .locations("classpath:db/migration").load().migrate()
        database.freshDatabase()
        connection = DriverManager.getConnection(database.jdbcUrl, database.username, database.password)
        service = ImportWorkflowService(database.dataSource())
    }

    @AfterEach
    fun closeDatabase() {
        runCatching { if (::connection.isInitialized) connection.close() }
        runCatching { if (::connection.isInitialized) connection.close() }
    }

    @Test
    fun `jOOQ 迁移后的导入预览、行查询、发布与回滚保持语义`() {
        val actorId = connection.prepareStatement("INSERT INTO users (username, password_hash, role) VALUES ('import-admin', 'hash', 'ADMIN') RETURNING id").use { statement ->
            statement.executeQuery().use { result -> result.next(); result.getLong(1) }
        }
        val file = workbook("村民车辆") { sheet ->
            writeRow(sheet, 0, "姓名", "身份证号", "车牌号")
            writeRow(sheet, 1, "测试甲", "12345678901234567X", "新A12345")
        }
        val preview = service.preview("村民车辆.xlsx", file, actorId)
        assertEquals("VALIDATED", preview.status)
        assertEquals(1, preview.rows.size)
        val rowId = preview.rows.single().id
        val detail = service.getRowDetail(preview.id, rowId)
        assertNotNull(detail.row.plateNumber)

        val published = service.publish(preview.id, actorId)
        assertEquals("PUBLISHED", published.status)
        assertEquals(1, connection.createStatement().use { statement ->
            statement.executeQuery("SELECT COUNT(*) FROM vehicles WHERE normalized_plate = '新A12345'").use { result -> result.next(); result.getInt(1) }
        })

        val rolledBack = service.rollback(preview.id, actorId)
        assertEquals("ROLLED_BACK", rolledBack.status)
        assertEquals(0, connection.createStatement().use { statement ->
            statement.executeQuery("SELECT COUNT(*) FROM vehicles WHERE normalized_plate = '新A12345'").use { result -> result.next(); result.getInt(1) }
        })
    }

    @Test
    fun `jOOQ 迁移后的导入更新和处置更新保持语义`() {
        val actorId = connection.prepareStatement("INSERT INTO users (username, password_hash, role) VALUES ('import-admin-2', 'hash', 'ADMIN') RETURNING id").use { statement ->
            statement.executeQuery().use { result -> result.next(); result.getLong(1) }
        }
        val file = workbook("驻景区单位") { sheet ->
            writeRow(sheet, 0, "单位名称", "车牌号", "车辆类型")
            writeRow(sheet, 1, "测试单位", "新B12345", "测试车辆")
        }
        val preview = service.preview("长期车辆.xlsx", file, actorId)
        assertTrue(preview.rows.isNotEmpty())
        val rowId = preview.rows.single().id
        val updated = service.updateResolutions(preview.id, listOf(ImportRowResolutionChange(rowId, ImportResolution.PUBLISH)), actorId)
        assertTrue(updated.rows.any { it.id == rowId })
        val detail = service.getRowDetail(preview.id, rowId)
        assertEquals("PUBLISH", detail.row.resolution)
    }

    private fun workbook(sheetName: String, block: (org.apache.poi.ss.usermodel.Sheet) -> Unit): ByteArray = XSSFWorkbook().use { workbook ->
        val sheet = workbook.createSheet(sheetName)
        block(sheet)
        ByteArrayOutputStream().use { output ->
            workbook.write(output)
            output.toByteArray()
        }
    }

    private fun writeRow(sheet: org.apache.poi.ss.usermodel.Sheet, rowIndex: Int, vararg values: String) {
        sheet.createRow(rowIndex).also { row ->
            values.forEachIndexed { index, value -> row.createCell(index).setCellValue(value) }
        }
    }
}
