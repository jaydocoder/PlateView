package com.jaydocoder.plateview.server.client

import com.jaydocoder.plateview.server.auth.PostgresTestDatabase
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.slf4j.LoggerFactory
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.postgresql.PGConnection

class CatalogNotificationPostgresTest {
    @Test
    fun `V57 升级 V58 保留现有目录版本并启用通知`() {
        val db = PostgresTestDatabase.start()
        val name = "catalog_upgrade_" + java.util.UUID.randomUUID().toString().replace("-", "")
        db.dataSource().connection.use { connection ->
            connection.createStatement().use { it.execute("CREATE DATABASE $name") }
        }
        val source = org.postgresql.ds.PGSimpleDataSource().apply {
            setURL(db.jdbcUrl.substringBeforeLast('/') + "/" + name)
            user = db.username
            password = db.password
        }
        Flyway.configure().dataSource(source).target("57").load().migrate()
        source.connection.use { connection ->
            connection.createStatement().use { it.executeUpdate("UPDATE client_catalog_state SET vehicle_revision = 42") }
        }
        Flyway.configure().dataSource(source).load().migrate()
        assertEquals(42L, CatalogStateService(source).currentSnapshot().vehicleRevision)
        source.connection.use { watcher ->
            watcher.createStatement().use { it.execute("LISTEN plateview_catalog_changed") }
            source.connection.use { writer ->
                writer.createStatement().use { it.executeUpdate("UPDATE client_catalog_state SET vehicle_revision = 43") }
            }
            val notification = watcher.unwrap(PGConnection::class.java).getNotifications(1_500).single()
            assertEquals("plateview_catalog_changed", notification.name)
            assertEquals(43L, CatalogStateService(source).currentSnapshot().vehicleRevision)
        }
    }

    @Test
    fun `仅提交后通知且同事务合并并可单独停发`() {
        val db = PostgresTestDatabase.start()
        Flyway.configure().dataSource(db.dataSource()).load().migrate()
        db.dataSource().connection.use { watcher ->
            watcher.createStatement().execute("LISTEN plateview_catalog_changed")
            val pg = watcher.unwrap(PGConnection::class.java)
            db.dataSource().connection.use { writer ->
                writer.autoCommit = false
                val sql = writer.createStatement()
                val change = "UPDATE client_catalog_state SET vehicle_revision = vehicle_revision + 1"
                sql.execute(change)
                assertTrue(pg.getNotifications(350).isNullOrEmpty())
                writer.rollback()
                sql.execute("UPDATE client_catalog_state SET vehicle_revision = vehicle_revision")
                writer.commit()
                assertTrue(pg.getNotifications(100).isNullOrEmpty())
                repeat(10) { sql.execute(change) }
                writer.commit()
                assertEquals("", pg.getNotifications(1500).single().parameter)
                sql.execute("ALTER TABLE client_catalog_state DISABLE TRIGGER notify_client_catalog_change")
                sql.execute(change)
                writer.commit()
                try {
                    assertTrue(pg.getNotifications(100).isNullOrEmpty())
                } finally {
                    sql.execute("ALTER TABLE client_catalog_state ENABLE TRIGGER notify_client_catalog_change")
                    writer.commit()
                }
            }
        }
    }

    @Test
    fun `两实例缓存失效以及漏通知后的轮询和重连对账`() = runBlocking {
        val db = PostgresTestDatabase.start()
        val source = db.dataSource()
        Flyway.configure().dataSource(source).load().migrate()
        val a = CatalogStateService(source)
        var time = 0L
        val b = CatalogStateService(source, clockMillis = { time })
        val signalA = MutableStateFlow(0L)
        val signalB = MutableStateFlow(0L)
        val log = LoggerFactory.getLogger(javaClass)
        val listenerA = launchCatalogListener({ source.connection }, a, signalA, log)
        var listenerB = launchCatalogListener({ source.connection }, b, signalB, log)
        suspend fun await(signal: MutableStateFlow<Long>, after: Long) = withTimeout(3_000) { signal.first { it > after } }
        fun commit() = source.connection.use { connection ->
            connection.createStatement().use { it.executeUpdate("UPDATE client_catalog_state SET vehicle_revision = vehicle_revision + 1") }
        }
        try {
            val beforeA = await(signalA, 0)
            val beforeB = await(signalB, 0)
            val revision = a.currentSnapshot().vehicleRevision
            assertEquals(revision, b.currentSnapshot().vehicleRevision)
            commit()
            await(signalA, beforeA)
            await(signalB, beforeB)
            assertEquals(revision + 1, a.currentSnapshot().vehicleRevision)
            assertEquals(revision + 1, b.currentSnapshot().vehicleRevision)
            listenerB.cancelAndJoin()
            commit()
            assertEquals(revision + 1, b.currentSnapshot().vehicleRevision)
            time += 5_001
            assertEquals(revision + 2, b.currentSnapshot().vehicleRevision)
            commit()
            val stopped = signalB.value
            listenerB = launchCatalogListener({ source.connection }, b, signalB, log)
            await(signalB, stopped)
            assertEquals(revision + 3, b.currentSnapshot().vehicleRevision)
        } finally {
            listenerA.cancelAndJoin()
            listenerB.cancelAndJoin()
        }
    }
}
