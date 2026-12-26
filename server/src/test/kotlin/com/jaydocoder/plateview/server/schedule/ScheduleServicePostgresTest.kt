package com.jaydocoder.plateview.server.schedule

import com.jaydocoder.plateview.server.auth.PostgresTestDatabase
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.sql.DriverManager
import java.time.LocalDate

@TestInstance(TestInstance.Lifecycle.PER_METHOD)
class ScheduleServicePostgresTest {
    private lateinit var database: PostgresTestDatabase
    private lateinit var connection: java.sql.Connection
    private lateinit var service: ScheduleService

    @BeforeEach
    fun startDatabaseAndMigrate() {
        database = PostgresTestDatabase.start()
        Flyway.configure().dataSource(database.jdbcUrl, database.username, database.password)
            .locations("classpath:db/migration").load().migrate()
        database.freshDatabase()
        connection = DriverManager.getConnection(database.jdbcUrl, database.username, database.password)
        service = ScheduleService(database.dataSource())
    }

    @AfterEach
    fun closeDatabase() {
        runCatching { if (::connection.isInitialized) connection.close() }
        runCatching { if (::connection.isInitialized) connection.close() }
    }

    @Test
    fun `jOOQ 迁移后的排班配置、模板、应用和查询保持语义`() {
        val adminId = connection.prepareStatement("INSERT INTO users (username, password_hash, role, real_name) VALUES ('schedule-admin', 'hash', 'ADMIN', '排班管理员') RETURNING id").use { statement ->
            statement.executeQuery().use { result -> result.next(); result.getLong(1) }
        }
        val memberId = connection.prepareStatement("INSERT INTO users (username, password_hash, role, real_name) VALUES ('schedule-member', 'hash', 'ADMIN', '排班成员') RETURNING id").use { statement ->
            statement.executeQuery().use { result -> result.next(); result.getLong(1) }
        }
        connection.createStatement().use {
            it.executeUpdate("INSERT INTO user_roles(user_id, role_code) VALUES ($adminId, 'SUPER_ADMIN')")
            it.executeUpdate("INSERT INTO role_permissions(role_code, permission_code) VALUES ('SUPER_ADMIN', 'schedule.manage') ON CONFLICT DO NOTHING")
            it.executeUpdate("INSERT INTO role_permissions(role_code, permission_code) VALUES ('SUPER_ADMIN', 'schedule.read') ON CONFLICT DO NOTHING")
            it.executeUpdate("INSERT INTO user_roles(user_id, role_code) VALUES ($memberId, 'USER')")
            it.executeUpdate("INSERT INTO role_permissions(role_code, permission_code) VALUES ('USER', 'schedule.read') ON CONFLICT DO NOTHING")
        }

        val configuration = service.updateConfiguration(adminId, ScheduleConfigurationCommand(cycleDays = 2, participantIds = listOf(adminId, memberId)))
        assertEquals(2, configuration.cycleDays)
        assertTrue(configuration.candidates.any { it.id == memberId })

        val assignments = (1..2).flatMap { day ->
            ShiftType.entries.map { type -> ScheduleAssignmentCommand(day, type, listOf(memberId)) }
        }
        val template = service.createTemplate(adminId, ScheduleTemplateCommand("测试排班", 2, listOf(memberId), assignments))
        assertEquals(1, template.versionNumber)
        val templates = service.templates(adminId)
        assertTrue(templates.any { it.id == template.id && it.participantIds == listOf(memberId) })

        val applied = service.applyTemplate(template.id, LocalDate.of(2026, 8, 1), null, adminId)
        assertTrue(applied.versionNumber >= 1)
        val calendar = service.participants(adminId)
        assertTrue(calendar.any { it.id == memberId })
    }
}
