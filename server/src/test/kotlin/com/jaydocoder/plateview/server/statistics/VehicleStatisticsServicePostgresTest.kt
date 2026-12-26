package com.jaydocoder.plateview.server.statistics

import com.jaydocoder.plateview.server.auth.PostgresTestDatabase
import java.sql.Timestamp
import java.time.Instant
import org.flywaydb.core.Flyway
import javax.sql.DataSource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class VehicleStatisticsServicePostgresTest {
    @Test
    fun `统计汇总趋势分类热门车牌与历史分页在 DSL 改写后可正常查询`() {
        PostgresTestDatabase.shared().let { database ->
            val dataSource = database.dataSource()
            Flyway.configure().dataSource(database.jdbcUrl, database.username, database.password)
                .locations("classpath:db/migration").load().migrate()
            database.freshDatabase()
            val actorId = insertUser(dataSource, "stat-actor")
            val vehicleA = insertVehicle(dataSource, "新A12345", actorId)
            val vehicleB = insertVehicle(dataSource, "新B67890", actorId)
            insertEvent(dataSource, actorId, vehicleA, "RESIDENT", Instant.now())
            insertEvent(dataSource, actorId, vehicleA, "RESIDENT", Instant.now().minusSeconds(60))
            insertEvent(dataSource, actorId, vehicleB, "LONG_TERM", Instant.now().minusSeconds(120))

            val service = VehicleStatisticsService(dataSource)
            val filter = StatisticsFilter(range = StatisticsRange.TODAY, category = null, actorId = actorId)
            val response = service.query(filter)

            assertEquals(3L, response.summary.totalQueries)
            assertEquals(2L, response.summary.distinctPlates)
            assertEquals(1L, response.summary.activeUsers)
            assertEquals(listOf("RESIDENT" to 2L, "LONG_TERM" to 1L), response.categories.map { it.category to it.queryCount })
            assertEquals(listOf("新A12345" to 2L, "新B67890" to 1L), response.topPlates.map { it.plateNumber to it.queryCount })
            assertTrue(response.trend.isNotEmpty())

            val categoryFilter = StatisticsFilter(range = StatisticsRange.TODAY, category = "RESIDENT", actorId = actorId)
            assertEquals(2L, service.query(categoryFilter).summary.totalQueries)

            val allScope = StatisticsFilter(range = StatisticsRange.ALL_TIME, category = null, actorId = null)
            assertEquals(3L, service.query(allScope).summary.totalQueries)

            val page = StatisticsHistoryPage(query = "新a", limit = 10, offset = 0)
            val history = service.queryHistory(StatisticsFilter(range = StatisticsRange.ALL_TIME, category = null, actorId = actorId), page)
            assertEquals(2, history.total)
            assertEquals(2, history.items.size)
            assertEquals("新A12345", history.items.first().plateNumber)
            assertTrue(history.items.first().occurredAtEpochMillis > 0)
        }
    }

    private fun insertUser(dataSource: DataSource, username: String): Long =
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "INSERT INTO users(username, password_hash, role, status) VALUES (?, 'hash', 'ADMIN', 'ACTIVE') RETURNING id",
            ).use { statement ->
                statement.setString(1, username)
                statement.executeQuery().use { rows -> rows.next(); rows.getLong(1) }
            }
        }

    private fun insertVehicle(dataSource: DataSource, plate: String, actorId: Long): Long =
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "INSERT INTO vehicles(plate_number, normalized_plate, category, status, attributes, created_by, updated_by) VALUES (?, ?, 'RESIDENT', 'ACTIVE', ?::JSONB, ?, ?) RETURNING id",
            ).use { statement ->
                statement.setString(1, plate)
                statement.setString(2, plate.uppercase())
                statement.setString(3, Json.encodeToString(JsonObject.serializer(), JsonObject(emptyMap())))
                statement.setLong(4, actorId)
                statement.setLong(5, actorId)
                statement.executeQuery().use { rows -> rows.next(); rows.getLong(1) }
            }
        }

    private fun insertEvent(dataSource: DataSource, actorId: Long, vehicleId: Long, category: String, at: Instant) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "INSERT INTO vehicle_query_events(actor_id, vehicle_id, category, queried_at) VALUES (?, ?, ?, ?)",
            ).use { statement ->
                statement.setLong(1, actorId)
                statement.setLong(2, vehicleId)
                statement.setString(3, category)
                statement.setTimestamp(4, Timestamp.from(at))
                statement.executeUpdate()
            }
        }
    }
}
