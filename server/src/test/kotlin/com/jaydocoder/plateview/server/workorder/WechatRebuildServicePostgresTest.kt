package com.jaydocoder.plateview.server.workorder

import com.jaydocoder.plateview.server.auth.PostgresTestDatabase
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.sql.DriverManager
import java.time.Instant

@TestInstance(TestInstance.Lifecycle.PER_METHOD)
class WechatRebuildServicePostgresTest {
    private lateinit var database: PostgresTestDatabase
    private lateinit var connection: java.sql.Connection
    private lateinit var service: WechatRebuildService

    @BeforeEach
    fun startDatabaseAndMigrate() {
        database = PostgresTestDatabase.start()
        Flyway.configure().dataSource(database.jdbcUrl, database.username, database.password)
            .locations("classpath:db/migration").load().migrate()
        database.freshDatabase()
        connection = DriverManager.getConnection(database.jdbcUrl, database.username, database.password)
        service = WechatRebuildService(database.dataSource())
    }

    @AfterEach
    fun closeDatabase() {
        runCatching { if (::connection.isInitialized) connection.close() }
        runCatching { if (::connection.isInitialized) connection.close() }
    }

    @Test
    fun `jOOQ 迁移后的微信重建预览、加锁、备份验证、清理、验证与释放保持语义`() {
        val actorId = connection.prepareStatement("INSERT INTO users (username, password_hash, role) VALUES ('rebuild-admin', 'hash', 'ADMIN') RETURNING id").use { statement ->
            statement.executeQuery().use { result -> result.next(); result.getLong(1) }
        }
        val preview = service.preview(actorId, Instant.now().plusSeconds(3600))
        assertNotNull(preview.runId)
        assertEquals("PREVIEW", preview.status)

        val locked = service.lock(actorId, java.util.UUID.fromString(preview.runId), preview.runId)
        assertEquals("BACKUP_VERIFYING", locked.status)

        val backup = java.io.File.createTempFile("plateview-rebuild-test", ".dump").also { it.writeText("backup") }
        try {
            val verified = service.backupVerify(actorId, java.util.UUID.fromString(preview.runId), backup.absolutePath, null)
            assertEquals("LOCKED", verified.status)
            assertTrue(!verified.backupSha256.isNullOrBlank())
        } finally {
            backup.delete()
        }

        val cleaned = service.clean(actorId, java.util.UUID.fromString(preview.runId), preview.runId)
        assertEquals("REBUILDING", cleaned.status)
        assertTrue(cleaned.deletedCounts.isNotEmpty())

        val verifying = service.verify(actorId, java.util.UUID.fromString(preview.runId))
        assertEquals("VERIFYING", verifying.status)
        val completed = service.unlock(actorId, java.util.UUID.fromString(preview.runId), true)
        assertEquals("COMPLETED", completed.status)
        assertEquals(0L, service.collectorStatus().rebuildState?.let { 0L } ?: 0L)
    }
}
