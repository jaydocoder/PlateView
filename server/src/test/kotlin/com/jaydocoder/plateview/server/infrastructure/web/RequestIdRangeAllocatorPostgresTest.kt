package com.jaydocoder.plateview.server.infrastructure.web

import com.jaydocoder.plateview.server.auth.PostgresTestDatabase
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.sql.Connection
import java.sql.DriverManager

@TestInstance(TestInstance.Lifecycle.PER_METHOD)
class RequestIdRangeAllocatorPostgresTest {
    private lateinit var database: PostgresTestDatabase
    private lateinit var connection: Connection

    @BeforeEach
    fun setUp() {
        database = PostgresTestDatabase.start()
        Flyway.configure().dataSource(database.jdbcUrl, database.username, database.password)
            .locations("classpath:db/migration").load().migrate()
        database.freshDatabase()
        connection = DriverManager.getConnection(database.jdbcUrl, database.username, database.password)
    }

    @AfterEach
    fun tearDown() {
        try {
            connection?.close()
        } finally {
            database?.close()
        }
    }

    @Test
    fun `independent allocators receive non-overlapping blocks and restart does not reuse issued ids`() {
        val allocatorA = allocator()
        val allocatorB = allocator()
        val a = listOf(allocatorA.nextId(), allocatorA.nextId())
        val b = listOf(allocatorB.nextId(), allocatorB.nextId())
        assertTrue(a.intersect(b.toSet()).isEmpty())
        val afterRestart = allocator().nextId()
        assertTrue(afterRestart > maxOf(a.max(), b.max()))
    }

    @Test
    fun `migration provides the request id sequence used by production allocator`() {
        connection.prepareStatement("SELECT nextval('request_id_range_seq')").use { statement ->
            statement.executeQuery().use { result ->
                assertTrue(result.next())
                assertTrue(result.getLong(1) >= 1L)
            }
        }
    }

    private fun allocator(): RequestIdRangeAllocator = RequestIdRangeAllocator(blockSize = 2) {
        connection.prepareStatement(
            "SELECT nextval('request_id_range_seq'), nextval('request_id_range_seq')",
        ).use { statement ->
            statement.executeQuery().use { result ->
                result.next()
                val first = result.getLong(1)
                val last = result.getLong(2)
                first..last
            }
        }
    }
}
