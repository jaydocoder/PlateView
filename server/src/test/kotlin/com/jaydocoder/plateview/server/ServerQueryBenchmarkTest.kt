package com.jaydocoder.plateview.server

import com.jaydocoder.plateview.server.auth.PostgresTestDatabase
import com.jaydocoder.plateview.server.vehicle.VehicleAccessScope
import com.jaydocoder.plateview.server.vehicle.VehicleQueryService
import com.jaydocoder.plateview.server.workorder.AttachmentCacheStatusItemRequest
import com.jaydocoder.plateview.server.workorder.AttachmentCacheStatusRequest
import com.jaydocoder.plateview.server.workorder.WorkOrderMessageBatch
import com.jaydocoder.plateview.server.workorder.WorkOrderIncomingMessage
import com.jaydocoder.plateview.server.workorder.WorkOrderService
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.lang.management.ManagementFactory
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.ceil

@EnabledIfEnvironmentVariable(named = "PLATEVIEW_QUERY_BENCH", matches = "1")
class ServerQueryBenchmarkTest {
    private data class Result(val total: Long, val jdbc: QueryProbe.Sample, val rows: Int, val failed: Boolean)

    @Test
    fun `测量合成数据上的服务层查询与附件状态写入`() {
        val db = PostgresTestDatabase.shared()
        Flyway.configure().dataSource(db.dataSource()).locations("classpath:db/migration").load().migrate()
        val output = java.io.File("build/reports/server-query-benchmark.tsv")
        output.parentFile.mkdirs()
        output.writeText("# 提交=${System.getenv("PLATEVIEW_QUERY_BENCH_REVISION")} 夹具=v1 固定种子=0.42 热身=8 每轮=40 轮次=3\n")
        output.appendText("scale\tthreads\tscenario\tn\tfailures\tp50_ms\tp95_ms\tp99_ms\tjdbc_p50_ms\tjdbc_p95_ms\tjdbc_p99_ms\tborrow_wait_p95_ms\tborrow_max\texecutions_max\tbatch_max\trows_max\trequests_per_second\tcpu_ms\theap_mib\n")
        val focused = System.getenv("PLATEVIEW_QUERY_BENCH_FOCUS") == "1"
        output.appendText("# 仅复测车辆与附件=$focused\n")
        for (scale in if (focused) listOf(10) else listOf(1, 10)) {
            db.freshDatabase()
            seed(db, scale)
            HikariDataSource(HikariConfig().apply {
                jdbcUrl = db.jdbcUrl
                username = db.username
                password = db.password
                maximumPoolSize = 8
                minimumIdle = 8
                connectionTimeout = 5_000
                addDataSourceProperty("socketTimeout", "10")
            }).use { pool ->
                val probe = QueryProbe(pool)
                val vehicle = VehicleQueryService(probe)
                val orders = WorkOrderService(probe)
                val full = VehicleAccessScope.fullAccess()
                val restricted = VehicleAccessScope(false, false)
                val cases = linkedMapOf<String, (Int) -> Int>(
                    "vehicle-exact" to { vehicle.search("新A00001", full).size },
                    "vehicle-short" to { vehicle.search("新", restricted).size },
                    "vehicle-fragment" to { vehicle.search("001", full).size },
                    "vehicle-miss" to { vehicle.search("ZZZZZZZZ", full).size },
                    "order-exact" to { orders.search("0815001").size },
                    "order-keyword" to { orders.search("合成车单").size },
                    "chat-text" to { orders.searchMessages("低频正文").records.size },
                    "chat-alias" to { orders.searchMessages("验收别名").records.size },
                    "chat-group" to { orders.searchMessages("合成群名").records.size },
                    "chat-file" to { orders.searchMessages("附件标记").records.size },
                    "chat-short" to { orders.searchMessages("聊天").records.size },
                    "chat-deep" to { orders.searchMessages("合成", offset = 500 * scale).records.size },
                    "chat-miss" to { orders.searchMessages("ZZZZZZZZ").records.size },
                )
                for (size in listOf(1, 50, 200)) {
                    val items = (1..size).map { AttachmentCacheStatusItemRequest(it.toLong(), "original", "COMPLETED", 100) }
                    cases["cache-$size"] = { worker ->
                        orders.saveAttachmentCacheStatus(1, AttachmentCacheStatusRequest("bench-$worker", 1, items)); 0
                    }
                }
                val background = Executors.newSingleThreadScheduledExecutor()
                val ingestFailures = java.util.concurrent.atomic.AtomicInteger()
                val ingestSuccesses = java.util.concurrent.atomic.AtomicInteger()
                background.scheduleWithFixedDelay({
                    val id = ingestSuccesses.get() + ingestFailures.get()
                    try {
                        orders.ingest(WorkOrderMessageBatch(null, null, "31463879194@chatroom", "贾登峪车道口", 0,
                            "", null, null, null, null, listOf(WorkOrderIncomingMessage("mixed-$id", null, null, null,
                                "并发夹具", Instant.parse("2026-08-15T02:00:00Z"), id.toString(16).padStart(64, '0')))))
                        ingestSuccesses.incrementAndGet()
                    } catch (failure: Exception) {
                        if (ingestFailures.getAndIncrement() == 0) System.err.println("采集夹具失败：${failure.javaClass.simpleName}")
                    }
                }, 0, 120, TimeUnit.MILLISECONDS)
                try {
                    val selected = if (focused) cases.filterKeys { it.startsWith("vehicle-") || it.startsWith("cache-") } else cases
                    for (threads in listOf(1, 4, 8)) for ((name, call) in selected) {
                        val metrics = runCase(probe, threads, call)
                        output.appendText("$scale\t$threads\t$name\t$metrics\n")
                    }
                } finally {
                    background.shutdown()
                    check(background.awaitTermination(15, TimeUnit.SECONDS))
                }
                output.appendText("# 数据档=$scale 采集成功=${ingestSuccesses.get()} 采集失败=${ingestFailures.get()}\n")
                check(ingestSuccesses.get() > 0) { "未收到合成采集写入" }
            }
        }
    }

    private fun runCase(probe: QueryProbe, threads: Int, call: (Int) -> Int): String {
        val executor = Executors.newFixedThreadPool(threads)
        val os = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean
        fun collect(n: Int): List<Result> = executor.invokeAll((0 until threads).map { worker -> java.util.concurrent.Callable {
            (worker until n step threads).map {
                val start = System.nanoTime()
                try {
                    val (rows, jdbc) = probe.measure { call(worker) }
                    Result(System.nanoTime() - start, jdbc, rows, false)
                } catch (_: Exception) {
                    Result(System.nanoTime() - start, QueryProbe.Sample(), 0, true)
                }
            }
        } }, 120, TimeUnit.SECONDS).flatMap { job -> job.get() }
        try {
            collect(8)
            val cpu = os.processCpuTime
            val start = System.nanoTime()
            val samples = (1..3).flatMap { collect(40) }
            val seconds = (System.nanoTime() - start) / 1e9
            val heap = ManagementFactory.getMemoryMXBean().heapMemoryUsage.used / 1048576
            fun ms(p: Double, field: (Result) -> Long): String {
                val values = samples.map(field).sorted()
                return fmt(values[ceil(values.size * p).toInt() - 1] / 1e6)
            }
            return listOf(samples.size, samples.count { it.failed }, ms(.5) { it.total }, ms(.95) { it.total },
                ms(.99) { it.total }, ms(.5) { it.jdbc.sqlNs }, ms(.95) { it.jdbc.sqlNs }, ms(.99) { it.jdbc.sqlNs },
                ms(.95) { it.jdbc.waitNs }, samples.maxOf { it.jdbc.borrows }, samples.maxOf { it.jdbc.executions },
                samples.maxOf { it.jdbc.batches }, samples.maxOf { it.rows }, fmt(samples.count { !it.failed } / seconds),
                fmt((os.processCpuTime - cpu) / 1e6), heap).joinToString("\t")
        } finally { executor.shutdownNow() }
    }

    @Test
    fun `采样真实热点查询的执行计划`() {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getenv("PLATEVIEW_QUERY_EXPLAIN") == "1")
        val db = PostgresTestDatabase.shared()
        Flyway.configure().dataSource(db.dataSource()).locations("classpath:db/migration").load().migrate()
        val output = java.io.File("build/reports/server-query-plans.tsv")
        output.parentFile.mkdirs()
        output.writeText("scale\tcase\tstatement\tnode\testimated_rows\tactual_rows\tloops\tactual_ms\tshared_hits\tshared_reads\ttemp_reads\ttemp_writes\tsort_method\tindex\tremoved_by_filter\n")
        for (scale in listOf(1, 10)) {
            db.freshDatabase()
            seed(db, scale)
            val captured = mutableListOf<String>()
            val probe = QueryProbe(db.dataSource()) { captured.add(it) }
            val vehicle = VehicleQueryService(probe)
            val orders = WorkOrderService(probe)
            val cases = mapOf<String, () -> Unit>(
                "vehicle-short" to { vehicle.search("新", VehicleAccessScope(false, false)); Unit },
                "vehicle-exact" to { vehicle.search("新A00001", VehicleAccessScope.fullAccess()); Unit },
                "order-exact" to { orders.search("0815001"); Unit },
                "attachment-detail" to { orders.messageDetail(1); Unit },
                "chat-text" to { orders.searchMessages("低频正文"); Unit },
                "chat-alias" to { orders.searchMessages("验收别名"); Unit },
                "chat-group" to { orders.searchMessages("合成群名"); Unit },
                "chat-file" to { orders.searchMessages("附件标记"); Unit },
                "chat-short" to { orders.searchMessages("聊天"); Unit },
                "chat-deep" to { orders.searchMessages("合成", offset = 500 * scale); Unit },
                "cache-upsert-summary" to { orders.saveAttachmentCacheStatus(1, AttachmentCacheStatusRequest(
                    "explain-device", 1, listOf(AttachmentCacheStatusItemRequest(1, "original", "COMPLETED", 100)),
                )); Unit },
            )
            for ((name, call) in cases) {
                captured.clear()
                probe.measure(call)
                check(captured.isNotEmpty())
                db.dataSource().connection.use { c ->
                    c.autoCommit = false
                    try {
                        c.createStatement().use { s ->
                            s.execute("SET LOCAL statement_timeout = '15s'")
                            val needle = mapOf("chat-text" to "低频正文", "chat-alias" to "验收别名", "chat-group" to "合成群名",
                                "chat-file" to "附件标记", "chat-short" to "聊天", "chat-deep" to "合成")[name]
                            if (needle != null) {
                                val original = captured.first()
                                val order = original.lastIndexOf(" order by ", ignoreCase = true)
                                check(order > 0)
                                val match = "'%$needle%'"
                                val candidate = original.substring(0, order) + """ AND m.id IN (
                                    SELECT id FROM wechat_messages WHERE normalized_content LIKE $match
                                    UNION SELECT id FROM wechat_messages WHERE upper(coalesce(sender_display, '')) LIKE $match
                                    UNION SELECT id FROM wechat_messages WHERE upper(coalesce(sender_group_nickname, '')) LIKE $match
                                    UNION SELECT wm.id FROM wechat_messages wm JOIN wechat_passage_senders ps
                                        ON ps.sender_username=wm.sender_username AND ps.enabled WHERE upper(coalesce(ps.display_alias,'')) LIKE $match
                                    UNION SELECT wm.id FROM wechat_messages wm JOIN wechat_sources ws ON ws.id=wm.source_id WHERE upper(ws.display_name) LIKE $match
                                    UNION SELECT linked_message_id FROM work_order_images WHERE linked_message_id IS NOT NULL AND upper(coalesce(file_name,'')) LIKE $match
                                )""" + original.substring(order)
                                fun rows(sql: String) = s.executeQuery(sql).use { result ->
                                    buildList { while (result.next()) add((1..result.metaData.columnCount).map { result.getString(it) }) }
                                }
                                val expected = rows(original)
                                check(expected.isNotEmpty()) { "聊天采样未命中合成数据：$name" }
                                check(expected == rows(candidate)) { "候选改写结果或排序不同：$name" }
                                // 保留原始可见性和排名，先验证增加候选约束的收益。
                                captured.add(candidate)
                            }
                            captured.forEachIndexed { index, sql ->
                                val raw = s.executeQuery("EXPLAIN (ANALYZE, BUFFERS, SETTINGS, FORMAT JSON) $sql").use {
                                    check(it.next()); it.getString(1)
                                }
                                val plan = (kotlinx.serialization.json.Json.parseToJsonElement(raw) as kotlinx.serialization.json.JsonArray)
                                    .first() as kotlinx.serialization.json.JsonObject
                                fun write(node: kotlinx.serialization.json.JsonObject) {
                                    val fields = listOf("Node Type", "Plan Rows", "Actual Rows", "Actual Loops", "Actual Total Time",
                                        "Shared Hit Blocks", "Shared Read Blocks", "Temp Read Blocks", "Temp Written Blocks", "Sort Method",
                                        "Index Name", "Rows Removed by Filter")
                                    output.appendText("$scale\t$name\t$index\t" + fields.joinToString("\t") {
                                        (node[it] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: "-"
                                    } + "\n")
                                    (node["Plans"] as? kotlinx.serialization.json.JsonArray)?.forEach { write(it as kotlinx.serialization.json.JsonObject) }
                                }
                                write(plan.getValue("Plan") as kotlinx.serialization.json.JsonObject)
                            }
                        }
                    } finally { c.rollback() }
                }
            }
        }
    }

    private fun fmt(value: Double) = String.format(java.util.Locale.ROOT, "%.3f", value)

    internal fun seed(db: PostgresTestDatabase, scale: Int) {
        db.dataSource().connection.use { c -> c.createStatement().use { s ->
            s.execute("SELECT setseed(0.42)")
            s.execute("INSERT INTO users(username,password_hash,role) VALUES ('bench-user','fixture-only','USER')")
            s.execute("INSERT INTO wechat_sources(source_key,display_name) VALUES ('44367002464@chatroom','合成群名')")
            s.execute("""INSERT INTO vehicles(plate_number,normalized_plate,category,status) SELECT
                '新A'||lpad(n::text,5,'0'), '新A'||lpad(n::text,5,'0'),
                CASE WHEN n%5=0 THEN 'OTHER_LONG_TERM' ELSE 'RESIDENT' END, 'ACTIVE' FROM generate_series(1,${1323 * scale}) n""")
            s.execute("""INSERT INTO wechat_messages(source_id,local_message_id,sender_username,raw_content,normalized_content,sent_at,content_fingerprint)
                SELECT 1,'bench-'||n,CASE WHEN n%70=0 THEN 'bench-sender' ELSE 'fixture' END,
                '合成聊天','合成聊天'|| CASE WHEN n%67=0 THEN '低频正文' ELSE '' END || trunc(random()*999)::text,
                timestamptz '2026-08-15 02:00:00+00' + n * interval '1 second', lpad(to_hex(n),64,'0')
                FROM generate_series(1,${8837 * scale}) n""")
            s.execute("INSERT INTO wechat_passage_senders(sender_username,display_alias,enabled) VALUES ('bench-sender','验收别名',true)")
            s.execute("""INSERT INTO work_order_records(message_id,order_number,order_year,is_canonical,parse_quality,searchable_text,catalog_revision)
                SELECT n,'0815'||lpad(((n-1)%999+1)::text,3,'0'),2026,n<=999,'COMPLETE','合成车单'||n,0 FROM generate_series(1,${2629 * scale}) n""")
            s.execute("""INSERT INTO work_order_images(source_id,local_attachment_id,sent_at,file_name,linked_message_id)
                SELECT 1,'image-'||n,timestamptz '2026-08-15 02:00:00+00','附件标记'||n,n FROM generate_series(1,${1030 * scale}) n""")
            s.execute("ANALYZE")
        } }
    }
}
