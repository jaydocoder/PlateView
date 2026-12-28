package com.jaydocoder.plateview.server.client

import io.ktor.server.application.Application
import io.ktor.server.application.log
import java.sql.Connection
import java.sql.DriverManager
import java.util.Properties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.postgresql.PGConnection
import org.slf4j.Logger

internal fun Application.startCatalogListener(service: CatalogStateService, signals: MutableStateFlow<Long>) {
    val config = environment.config
    if (config.propertyOrNull("catalog.listenerEnabled")?.getString()?.toBooleanStrictOrNull() != true) return
    val url = config.propertyOrNull("catalog.listenerJdbcUrl")?.getString()?.takeIf(String::isNotBlank)
        ?: config.property("database.jdbcUrl").getString()
    val properties = Properties().apply {
        setProperty("user", config.property("database.username").getString())
        setProperty("password", config.property("database.password").getString())
        setProperty("connectTimeout", "3")
        setProperty("loginTimeout", "5")
        setProperty("socketTimeout", "5")
        setProperty("ApplicationName", "plateview-catalog-listener")
    }
    launchCatalogListener({ DriverManager.getConnection(url, properties) }, service, signals, log)
}

internal fun CoroutineScope.launchCatalogListener(
    connect: () -> Connection,
    service: CatalogStateService,
    signals: MutableStateFlow<Long>,
    log: Logger,
) = launch(Dispatchers.IO) {
    fun reconcile() {
        service.invalidate()
        service.currentSnapshot()
        signals.update { it + 1 }
    }
    var retryMillis = 1_000L
    var reconnects = 0L
    while (isActive) {
        try {
            connect().use { connection ->
                // 专用会话；先提交 LISTEN，再读取初始或断线后的状态。
                connection.autoCommit = true
                connection.createStatement().use { it.execute("LISTEN plateview_catalog_changed") }
                val pg = connection.unwrap(PGConnection::class.java)
                reconcile()
                log.info("目录监听已连接，重连次数={}", reconnects)
                retryMillis = 1_000L
                var nextQueueSample = System.nanoTime()
                while (isActive) {
                    if (System.nanoTime() >= nextQueueSample) {
                        connection.createStatement().use { statement ->
                            statement.executeQuery("SELECT pg_notification_queue_usage()").use { result ->
                                result.next()
                                val usage = result.getDouble(1)
                                if (usage >= 0.1) log.warn("目录通知队列使用率={}", usage)
                                else log.debug("目录通知队列使用率={}", usage)
                            }
                        }
                        nextQueueSample = System.nanoTime() + 60_000_000_000L
                    }
                    if (pg.getNotifications(500).isNullOrEmpty()) continue
                    // 自第一条起最多合并 300ms；持续写入不推迟窗口。
                    val deadline = System.nanoTime() + 300_000_000L
                    while (isActive) {
                        val remaining = (deadline - System.nanoTime()) / 1_000_000L
                        if (remaining <= 0) break
                        pg.getNotifications(remaining.toInt())
                    }
                    if (isActive) reconcile()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (!isActive) break
            log.warn("目录监听断开，将重连；类型={}", failure.javaClass.simpleName)
            delay(retryMillis)
            retryMillis = (retryMillis * 2).coerceAtMost(15_000L)
            reconnects++
        }
    }
}
