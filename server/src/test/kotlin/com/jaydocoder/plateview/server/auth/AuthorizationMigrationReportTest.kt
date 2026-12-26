package com.jaydocoder.plateview.server.auth

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
class AuthorizationMigrationReportTest {
    @Test
    fun `report returns per user legacy and effective permission differences without modifying data`() {
        PostgresTestDatabase.shared().let { database ->
            Flyway.configure().dataSource(database.jdbcUrl, database.username, database.password)
                .locations("classpath:db/migration").load().migrate()
            database.freshDatabase()
            val dataSource = database.dataSource()
            val connection = dataSource.connection
            connection.use { it.createStatement().use { statement ->
                statement.executeUpdate("INSERT INTO users (username, password_hash, role, schedule_access_enabled) VALUES ('report-user', 'hash', 'USER', TRUE)")
                statement.executeUpdate("INSERT INTO users (username, password_hash, role, schedule_access_enabled) VALUES ('report-disabled', 'hash', 'USER', TRUE)")
                statement.executeUpdate("UPDATE users SET status = 'DISABLED' WHERE username = 'report-disabled'")
                statement.executeUpdate("INSERT INTO user_roles (user_id, role_code) SELECT id, 'USER' FROM users WHERE username = 'report-user'")
                statement.executeUpdate("INSERT INTO role_permissions (role_code, permission_code) VALUES ('USER', 'schedule.read')")
            } }
            val diffs = AuthorizationMigrationReport.compareLegacyAndNew(dataSource)
            assertTrue(diffs.any { it.permissionCode == PermissionCode.SCHEDULE_READ && !it.newAllowed })
            assertTrue(diffs.none { it.permissionCode == PermissionCode.SCHEDULE_READ && it.newAllowed })
        }
    }
}
