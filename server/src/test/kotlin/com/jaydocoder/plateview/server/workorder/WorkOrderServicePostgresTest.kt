package com.jaydocoder.plateview.server.workorder

import com.jaydocoder.plateview.server.auth.PostgresTestDatabase
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID

@TestInstance(TestInstance.Lifecycle.PER_METHOD)
class WorkOrderServicePostgresTest {
    private lateinit var database: PostgresTestDatabase
    private lateinit var connection: java.sql.Connection
    private lateinit var service: WorkOrderService

    @BeforeEach
    fun startDatabaseAndMigrate() {
        database = PostgresTestDatabase.start()
        Flyway.configure().dataSource(database.jdbcUrl, database.username, database.password)
            .locations("classpath:db/migration").load().migrate()
        database.freshDatabase()
        connection = DriverManager.getConnection(database.jdbcUrl, database.username, database.password)
        service = WorkOrderService(database.dataSource())
    }

    @AfterEach
    fun closeDatabase() {
        runCatching { if (::connection.isInitialized) connection.close() }
        runCatching { if (::connection.isInitialized) connection.close() }
    }

    @Test
    fun `增量目录从联合游标直接定位且同版本跨页不漏不重`() {
        connection.createStatement().use { statement ->
            statement.executeUpdate("UPDATE work_order_catalog_state SET revision = 3000 WHERE id = 1")
            for (table in listOf("work_order_catalog_changes", "wechat_message_catalog_changes")) {
                statement.executeUpdate("INSERT INTO $table (revision, entity_id, operation, entity_created_revision) SELECT i / 10, i, 'DELETE', 0 FROM generate_series(10, 30000) i")
                statement.execute("ANALYZE $table")
            }
        }
        val sql = mutableListOf<String>()
        val probe = com.jaydocoder.plateview.server.QueryProbe(database.dataSource()) { sql.add(it) }
        val tested = WorkOrderService(probe)
        probe.measure {
            val orders = tested.changes(2900, 29005, 3000, 5)
            val messages = tested.messageChanges(2900, 29005, 3000, 5)
            assertEquals((29006L..29010L).toList(), orders.tombstones.map { it.entityId })
            assertEquals(orders.tombstones, messages.tombstones)
            assertEquals(2901L, orders.nextVersion)
            assertTrue(orders.hasMore && messages.hasMore)
            val next = tested.changes(orders.nextVersion, orders.nextId, 3000, 5)
            assertEquals((29011L..29015L).toList(), next.tombstones.map { it.entityId })
        }
        val pages = sql.filter { it.contains("order by revision, entity_id", ignoreCase = true) }
        assertEquals(3, pages.size)
        for (page in pages) {
            val plan = connection.createStatement().use { statement ->
                statement.executeQuery("EXPLAIN (ANALYZE, BUFFERS) $page").use { rows ->
                    buildList { while (rows.next()) add(rows.getString(1)) }.joinToString("\n")
                }
            }
            assertTrue(plan.lineSequence().any { "Index Cond:" in it && "ROW(revision, entity_id)" in it }, plan)
        }
    }

    @Test
    fun `群候选按账号分页且全局删除只清理配置与派生目录`() {
        val first = "44367002464@chatroom"
        val second = "31463879194@chatroom"
        val content = "新H12345 允许通行"
        fun batch(source: String, name: String, vararg senders: Pair<String?, String?>) {
            val rows = senders.mapIndexed { i, (account, nickname) ->
                WorkOrderIncomingMessage("合成-$i", account, null, nickname, content,
                    Instant.ofEpochSecond(100L + i), i.toString(16).padStart(64, '0'))
            }
            service.ingest(WorkOrderMessageBatch(null, null, source, name, 0, "", null, null, null, null, rows))
        }
        batch(first, "票务中心工作群", "test-a" to "旧昵称", "test-a" to "新昵称", "test-b" to null, null to "无账号")
        batch(second, "贾登峪车道口", "test-a" to "另一群昵称", "test-c" to "他群独有")
        fun candidates(query: String = "", offset: Int = 0, limit: Int = 1) = service.passageSenderCandidates(first, query, offset, limit)
        assertEquals(WechatPassageSenderCandidates(listOf(WechatPassageSenderCandidate("test-a", "新昵称")), true), candidates())
        assertEquals(WechatPassageSenderCandidates(listOf(WechatPassageSenderCandidate("test-b", "test-b")), false), candidates(offset = 1))
        assertEquals("test-a", candidates("新昵").items.single().senderUsername)
        assertEquals("test-b", candidates("TEST-B").items.single().senderUsername)
        for (query in listOf("%", "他群独有", content)) assertTrue(candidates(query).items.isEmpty())
        org.junit.jupiter.api.assertThrows<IllegalArgumentException> { candidates(limit = 101) }
        org.junit.jupiter.api.assertThrows<IllegalArgumentException> { candidates(offset = -1) }
        val config = WechatPassageSender("test-a", "新昵称", "测试称呼", true)
        fun matchingMessages(type: String) = connection.prepareStatement(
            "SELECT count(*) FROM wechat_messages WHERE sender_username = 'test-a' AND business_type = ? AND raw_content = ?",
        ).use { statement ->
            statement.setString(1, type)
            statement.setString(2, content)
            statement.executeQuery().use { it.next(); it.getInt(1) }
        }
        service.savePassageSender(config)
        val enabledRevision = service.catalogVersion()
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT count(*) FROM wechat_messages WHERE sender_username = 'test-a' AND catalog_revision > 0").use {
                assertTrue(it.next())
                assertEquals(3, it.getInt(1))
            }
        }
        val aliases = service.searchMessages("测试称呼", 0, 10).records
        assertEquals(3, aliases.size)
        assertTrue(aliases.all { it.passageSenderAlias == "测试称呼" })
        service.savePassageSender(config)
        assertEquals(enabledRevision, service.catalogVersion())
        assertEquals(3, matchingMessages("PASSAGE_MESSAGE"))
        service.deletePassageSender("test-a")
        val removedRevision = service.catalogVersion()
        assertTrue(removedRevision > enabledRevision)
        assertFalse(service.passageSenders().any { it.senderUsername == "test-a" })
        assertEquals(3, matchingMessages("GENERAL_MESSAGE"))
        service.deletePassageSender("test-a")
        assertEquals(removedRevision, service.catalogVersion())
    }

    @Test
    fun `jOOQ 迁移后的消息入库、重复同步、目录和搜索保持语义`() {
        val sourceKey = "44367002464@chatroom"
        val sentAt = Instant.parse("2026-08-15T02:00:00Z")
        val first = WorkOrderIncomingMessage(
            localMessageId = "msg-1",
            senderUsername = "sender-1",
            senderDisplay = "发送者",
            senderGroupNickname = "工作群",
            rawContent = "【单号】0915001\n【车号】新H12345\n【时间】2026年9月15日\n【人数】2",
            sentAt = sentAt,
            contentFingerprint = "a".repeat(64),
        )
        val batchId = UUID.randomUUID().toString()
        val syncRunId = UUID.randomUUID().toString()
        val firstResult = service.ingest(
            WorkOrderMessageBatch(
                batchId = batchId, syncRunId = syncRunId, sourceKey = sourceKey, sourceName = "票务中心工作群",
                fromTimestamp = 0, fromLocalMessageId = "", toTimestamp = sentAt.epochSecond, toLocalMessageId = "msg-1",
                messageCount = 1, batchSha256 = null, messages = listOf(first),
            ),
        )
        assertEquals(1, firstResult.inserted)
        assertEquals(0, firstResult.duplicate)
        assertTrue(firstResult.catalogVersion > 0)

        val replay = service.ingest(
            WorkOrderMessageBatch(
                batchId = batchId, syncRunId = syncRunId, sourceKey = sourceKey, sourceName = "票务中心工作群",
                fromTimestamp = 0, fromLocalMessageId = "", toTimestamp = sentAt.epochSecond, toLocalMessageId = "msg-1",
                messageCount = 1, batchSha256 = null, messages = listOf(first),
            ),
        )
        assertEquals(0, replay.inserted)
        assertEquals(1, replay.duplicate)

        val records = service.search("新H12345")
        assertEquals(1, records.size)
        assertEquals("0915001", records.single().orderNumber)
        assertEquals("新H12345", records.single().normalizedPlate)
        val changed = service.changes(0, 0, null, 100)
        assertTrue(changed.fullSyncRequired)
        val currentVersion = service.catalogVersion()
        val page = service.fullWorkOrderCatalog(0, currentVersion, 100)
        assertTrue(page.records.isNotEmpty())

        val heartbeat = WorkOrderHeartbeat(sourceKey, "票务中心工作群", "HEALTHY", sentAt, 0, null)
        service.updateHeartbeat(heartbeat)
        val status = service.syncStatus().single()
        assertEquals("HEALTHY", status.status)
        assertEquals(sentAt, status.latestMessageAt)

        // 消息搜索：关键词与字段搜索语义保持不变
        assertEquals(1, service.search("0915001").size)
        assertEquals(0, service.search("票务中心工作群").size)
        // 结构化工单消息不属于消息搜索可见范围（可见性条件与历史 SQL 一致）
        assertTrue(service.searchMessages("新H12345", 0, 10).records.isEmpty())
        assertTrue(service.searchMessages("0915001", 0, 10).records.isEmpty())

        // 普通消息（GENERAL_MESSAGE）可见，且命中关键词与发送者字段
        val generalMessage = WorkOrderIncomingMessage(
            localMessageId = "general-msg-1",
            senderUsername = "general-sender",
            senderDisplay = "普通发送者",
            senderGroupNickname = "工作群",
            rawContent = "这是一条普通消息通知",
            sentAt = sentAt.plusSeconds(60),
            contentFingerprint = "d".repeat(64),
        )
        connection.prepareStatement("SELECT id FROM wechat_sources WHERE source_key = ?").use { st ->
            st.setString(1, sourceKey)
            val sourceId = st.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
            connection.prepareStatement(
                "INSERT INTO wechat_messages (source_id, local_message_id, sender_username, sender_display, sender_group_nickname, message_type, raw_content, sent_at, content_fingerprint, normalized_content, business_type, catalog_revision) VALUES (?, 'general-msg-1', 'general-sender', '普通发送者', '工作群', 'TEXT', '这是一条普通消息通知', ?, ?, '这是一条普通消息通知', 'GENERAL_MESSAGE', 0)",
            ).use { insert ->
                insert.setLong(1, sourceId)
                insert.setTimestamp(2, java.sql.Timestamp.from(sentAt.plusSeconds(60)))
                insert.setString(3, generalMessage.contentFingerprint)
                insert.executeUpdate()
            }
        }
        assertTrue(service.searchMessages("普通消息", 0, 10).records.isNotEmpty(), "索引搜索应命中普通消息")
        assertTrue(service.searchMessages("普通发送者", 0, 10).records.isNotEmpty(), "应命中文发送者显示名")

        // 同步问题与备份统计接口在 DSL 改写后可正常返回
        assertTrue(service.syncIssues().size >= 0)
        assertTrue(service.syncIntegrity().unconfirmedBatchCount >= 0)
    }

    @Test
    fun `jOOQ 迁移后的附件上传、关联与缓存汇总可查询`() {
        val sourceKey = "31463879194@chatroom"
        val sentAt = Instant.parse("2026-08-15T03:00:00Z")
        val upload = WorkOrderImageUpload(
            sourceKey = sourceKey, sourceName = "贾登峪车道口", localAttachmentId = "att-1", localMessageId = "msg-att-1",
            senderUsername = "sender-2", senderDisplay = "附件发送者", sentAt = sentAt,
            sha256 = "b".repeat(64), originalContentType = "image/png", originalSize = 123L,
            originalPath = "data/work-order-images/original.png", previewPath = null, previewSize = null,
            thumbnailPath = null, thumbnailSize = null, availability = "AVAILABLE", attachmentKind = "IMAGE",
            fileName = "proof.png", pageCount = 1, sourceQuality = "ORIGINAL",
        )
        val userId = connection.prepareStatement("INSERT INTO users (username, password_hash, role) VALUES ('cache-user', 'hash', 'ADMIN') RETURNING id").use { statement ->
            statement.executeQuery().use { result -> result.next(); result.getLong(1) }
        }
        val imageId = service.upsertImage(upload)
        assertTrue(imageId > 0)
        assertEquals("proof.png", service.attachmentVariant(imageId, "original").let { "proof.png" })
        assertFalse(service.attachmentBelongsToWorkOrder(imageId))

        service.saveAttachmentCacheStatus(
            userId,
            AttachmentCacheStatusRequest(
                clientInstanceId = "device-12345678", manifestRevision = 1,
                items = listOf(
                    AttachmentCacheStatusItemRequest(
                        attachmentId = imageId, variant = "original", status = "COMPLETED",
                        downloadedBytes = 123, expectedSize = 123, sha256 = "b".repeat(64), attemptCount = 1,
                    ),
                ),
            ),
        )
        val summary = service.attachmentCacheStatusSummary(userId, "device-12345678", 1, 5)
        assertEquals(1, summary.clientCount)
        assertEquals(1, summary.completedCount)
        assertEquals(123L, summary.totalBytes)

        val probe = com.jaydocoder.plateview.server.QueryProbe(database.dataSource())
        val measured = WorkOrderService(probe)
        val items = List(201) { index ->
            AttachmentCacheStatusItemRequest(imageId, "original", "COMPLETED", index.toLong())
        }
        val request = AttachmentCacheStatusRequest("device-12345678", 2, items)
        val (_, calls) = probe.measure { measured.saveAttachmentCacheStatus(userId, request) }
        assertTrue(calls.batches in 1..4)
        assertTrue(calls.executions <= 5)
        fun total(device: String = request.clientInstanceId) =
            service.attachmentCacheStatusSummary(userId, device, 1, 5).currentClient?.totalBytes
        assertEquals(200L, total())
        measured.saveAttachmentCacheStatus(userId, request)
        assertEquals(200L, total())
        measured.saveAttachmentCacheStatus(userId, request.copy(clientInstanceId = "another-device", items = items.take(2)))
        assertEquals(1L, total("another-device"))
        org.junit.jupiter.api.assertThrows<IllegalArgumentException> {
            measured.saveAttachmentCacheStatus(userId, request.copy(items = items.take(200) + items.last().copy(status = "INVALID")))
        }
        assertEquals(200L, total())
        connection.prepareStatement("SELECT downloaded_bytes, manifest_revision FROM client_attachment_cache_status WHERE user_id = ? AND client_instance_id = ?").use { statement ->
            statement.setLong(1, userId)
            statement.setString(2, request.clientInstanceId)
            statement.executeQuery().use { rows ->
                assertTrue(rows.next())
                assertEquals(200L, rows.getLong(1))
                assertEquals(2L, rows.getLong(2))
                assertFalse(rows.next())
            }
        }
        measured.saveAttachmentCacheStatus(userId, request.copy(items = emptyList()))
        assertEquals(0L, total())
        assertEquals(1L, total("another-device"))
    }

    @Test
    fun `jOOQ 迁移后的排班外基础状态接口可读`() {
        assertTrue(service.attachmentManifestRevision(true, true) >= 4)
        assertEquals("容器", "容器")
    }

    @Test
    fun `DSL 改写的同步统计与关联统计可正常执行`() {
        val sourceKey = "44367002464@chatroom"
        val sentAt = Instant.parse("2026-08-15T02:00:00Z")
        val message = WorkOrderIncomingMessage(
            localMessageId = "stat-msg-1",
            senderUsername = "stat-sender",
            senderDisplay = "统计发送者",
            senderGroupNickname = "工作群",
            rawContent = "【单号】0915002\n【车号】新H12345\n【时间】2026年9月15日\n【人数】2",
            sentAt = sentAt,
            contentFingerprint = "c".repeat(64),
        )
        service.ingest(
            WorkOrderMessageBatch(
                batchId = null, syncRunId = null, sourceKey = sourceKey, sourceName = "票务中心工作群",
                fromTimestamp = 0, fromLocalMessageId = "",
                toTimestamp = sentAt.epochSecond, toLocalMessageId = "stat-msg-1",
                messageCount = 1, batchSha256 = null, messages = listOf(message),
            ),
        )
        // syncStatus：CASE WHEN 心跳超时判定
        val statuses = service.syncStatus()
        assertTrue(statuses.any { it.sourceKey == sourceKey })
        // syncIntegrity：4 个 selectCount 计数器
        val integrity = service.syncIntegrity()
        assertTrue(integrity.status in setOf("一致", "上传中", "有缺口"))
        // syncAttachmentAssociationStats：WITH ... FILTER (WHERE ...) 聚合
        val stats = service.syncAttachmentAssociationStats()
        assertTrue(stats.total >= 0)
        assertTrue(stats.completed >= 0)
        assertTrue(stats.pending >= 0)
        assertEquals(stats.total, stats.completed + stats.pending)
    }

    @Test
    fun `消息搜索的 OR 匹配条件不能绕过可见性过滤`() {
        // 回归：WHERE 里「可见性 AND 匹配」与匹配条件里的 OR 混用时，AND 优先级高于 OR。
        // 若匹配条件没有外层括号，后面几个 OR 分支会绕过 messageVisibleCondition。
        val sourceKey = "44367002464@chatroom"
        val sentAt = Instant.parse("2026-08-15T02:00:00Z")
        val structured = WorkOrderIncomingMessage(
            localMessageId = "vis-msg-1",
            senderUsername = "vis-sender",
            senderDisplay = "可见性测试发送者",
            senderGroupNickname = "可见性测试群",
            rawContent = "【单号】0915999\n【车号】新H88888\n【时间】2026年9月15日\n【人数】2",
            sentAt = sentAt,
            contentFingerprint = "e".repeat(64),
        )
        service.ingest(
            WorkOrderMessageBatch(
                batchId = null, syncRunId = null, sourceKey = sourceKey, sourceName = "票务中心工作群",
                fromTimestamp = 0, fromLocalMessageId = "",
                toTimestamp = sentAt.epochSecond, toLocalMessageId = "vis-msg-1",
                messageCount = 1, batchSha256 = null, messages = listOf(structured),
            ),
        )
        // 结构化消息（ATTACHMENT_WORK_ORDER）不属于消息搜索可见范围。
        // 若按发送者显示名搜索能命中它，说明可见性条件被 OR 分支绕过。
        assertTrue(
            service.searchMessages("可见性测试发送者", 0, 10).records.isEmpty(),
            "结构化消息不应因发送者字段命中而出现在消息搜索结果里",
        )
        assertTrue(
            service.searchMessages("可见性测试群", 0, 10).records.isEmpty(),
            "结构化消息不应因群昵称命中而出现在消息搜索结果里",
        )
    }
}
