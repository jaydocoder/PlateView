package com.jaydocoder.plateview.data.workorder

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.jaydocoder.plateview.data.cache.VehicleCachePassphrase
import kotlinx.coroutines.runBlocking
import net.sqlcipher.database.SQLiteDatabase
import net.sqlcipher.database.SupportFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.Rule
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorkOrderCacheDatabaseTest {
    @get:Rule
    val migrationHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        WorkOrderCacheDatabase::class.java,
    )

    private lateinit var database: WorkOrderCacheDatabase

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        SQLiteDatabase.loadLibs(context)
        database = Room.inMemoryDatabaseBuilder(context, WorkOrderCacheDatabase::class.java)
            .openHelperFactory(SupportFactory(VehicleCachePassphrase(context).getOrCreate()))
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun 搜索候选按业务单号日期和序号倒序排列() = runBlocking {
        database.dao().upsert(
            listOf(
                entity(1, "0915029", "2026-09-20T03:00:00Z"),
                entity(2, "0916002", "2026-09-18T03:00:00Z"),
                entity(3, "0916024", "2026-09-17T03:00:00Z"),
                entity(4, "格式异常", "2026-09-21T03:00:00Z"),
            ),
        )

        val result = database.dao().search(7, "测试", 20)

        assertEquals(listOf("0916024", "0916002", "0915029", "格式异常"), result.map { it.orderNumber })
    }

    @Test
    fun 相同单号按来源和年份隔离且当前年份优先() = runBlocking {
        database.dao().upsert(
            listOf(
                entity(1, "0924035", "2025-09-24T03:00:00Z", orderYear = 2025, sourceKey = "source-a"),
                entity(2, "0924035", "2026-09-24T03:00:00Z", orderYear = 2026, sourceKey = "source-a"),
                entity(3, "0924035", "2026-09-24T04:00:00Z", orderYear = 2026, sourceKey = "source-b"),
            ),
        )

        val result = database.dao().search(7, "0924035", 20)

        assertEquals(listOf(3L, 2L, 1L), result.map { it.recordId })
    }

    @Test
    fun 附件任务优先领取前台请求并隔离账号() = runBlocking {
        database.dao().upsertAttachmentTasks(
            listOf(
                attachmentTask(userId = 7, attachmentId = 1, priority = 100, foreground = false),
                attachmentTask(userId = 7, attachmentId = 2, priority = 1_000, foreground = true),
                attachmentTask(userId = 8, attachmentId = 3, priority = 2_000, foreground = true),
            ),
        )

        val ready = database.dao().readyAttachmentTasks(7, now = 2_000, limit = 2)

        assertEquals(listOf(2L, 1L), ready.map { it.attachmentId })
        assertNull(database.dao().attachmentTask(7, 3, "original", "sha-3", "ORIGINAL"))
    }

    @Test
    fun 附件任务从版本四迁移后保留进度并补齐调度字段() {
        migrationHelper.createDatabase("work-order-migration-test", 4).apply {
            execSQL(
                "INSERT INTO wechat_attachment_download_tasks(userId, attachmentId, variant, sha256, expectedSize, downloadedBytes, localPath, status, attemptCount, nextRetryAt, lastErrorCode, manifestRevision, updatedAt) VALUES (7, 91, 'original', 'abc', 1024, 512, NULL, 'RETRY_WAIT', 2, 3000, '网络中断', 5, 2000)",
            )
            close()
        }

        migrationHelper.runMigrationsAndValidate(
            "work-order-migration-test",
            5,
            true,
            WORK_ORDER_CACHE_MIGRATION_4_5,
        ).use { migrated ->
            migrated.query("SELECT kind, sourceQuality, priority, foregroundRequested, createdAt, downloadedBytes FROM wechat_attachment_download_tasks WHERE attachmentId = 91").use { cursor ->
                assertEquals(true, cursor.moveToFirst())
                assertEquals("IMAGE", cursor.getString(0))
                assertEquals("UNKNOWN", cursor.getString(1))
                assertEquals(100, cursor.getInt(2))
                assertEquals(0, cursor.getInt(3))
                assertEquals(2000L, cursor.getLong(4))
                assertEquals(512L, cursor.getLong(5))
            }
        }
    }

    @Test
    fun 车单缓存从版本六迁移后按北京时间回填年份并保留来源() {
        migrationHelper.createDatabase("work-order-migration-6-7", 6).apply {
            execSQL(
                "INSERT INTO work_order_cache(userId, recordId, orderNumber, rawPlate, status, sourceName, location, rawValidTime, sentAt, searchableText, catalogRevision, cachedAt, lastValidatedAt, detailJson) VALUES (7, 35, '1231035', '新H26927', 'ACTIVE', '测试群', '喀纳斯', '12月31日', '2025-12-31T16:30:00Z', '1231035', 8, 1, 1, '{}')",
            )
            close()
        }

        migrationHelper.runMigrationsAndValidate(
            "work-order-migration-6-7",
            7,
            true,
            WORK_ORDER_CACHE_MIGRATION_6_7,
        ).use { migrated ->
            migrated.query("SELECT orderYear, sourceKey, orderNumber FROM work_order_cache WHERE recordId = 35").use { cursor ->
                assertEquals(true, cursor.moveToFirst())
                assertEquals(2026, cursor.getInt(0))
                assertEquals("测试群", cursor.getString(1))
                assertEquals("1231035", cursor.getString(2))
            }
        }
    }

    @Test
    fun 版本八迁移后回填摘要分组键并保留最新记录标记() {
        migrationHelper.createDatabase("work-order-migration-8-9", 8).apply {
            execSQL(
                "INSERT INTO work_order_cache(userId, recordId, orderNumber, rawPlate, status, sourceName, location, rawValidTime, sentAt, searchableText, catalogRevision, cachedAt, lastValidatedAt, detailJson, orderYear, sourceKey) VALUES (7, 51, '0924001', '新H27274', 'ACTIVE', '测试群', '禾木', '9.24', '2026-09-24T03:00:00Z', '0924001', 8, 1, 1, '{}', 2026, 'source-a')",
            )
            execSQL(
                "INSERT INTO work_order_cache(userId, recordId, orderNumber, rawPlate, status, sourceName, location, rawValidTime, sentAt, searchableText, catalogRevision, cachedAt, lastValidatedAt, detailJson, orderYear, sourceKey) VALUES (7, 52, '0924001', '新H27274', 'ACTIVE', '测试群', '禾木', '9.24', '2026-09-24T04:00:00Z', '0924001', 9, 1, 1, '{}', 2026, 'source-a')",
            )
            close()
        }

        migrationHelper.runMigrationsAndValidate(
            "work-order-migration-8-9",
            9,
            true,
            WORK_ORDER_CACHE_MIGRATION_8_9,
        ).use { migrated ->
            migrated.query("SELECT latestGroupKey, displaySummary, isLatest FROM work_order_cache ORDER BY recordId").use { cursor ->
                assertEquals(true, cursor.moveToFirst())
                assertEquals("7|source-a|2026|0924001", cursor.getString(0))
                assertEquals("0924001 · 新H27274 · 测试群", cursor.getString(1))
                assertEquals(0, cursor.getInt(2))
                assertEquals(true, cursor.moveToNext())
                assertEquals(1, cursor.getInt(2))
            }
        }
    }

    @Test
    fun 九到十迁移修复无单号旧缓存并通过Room结构校验() {
        migrationHelper.createDatabase("work-order-migration-9-10", 9).apply {
            execSQL("INSERT INTO work_order_cache(userId, recordId, orderNumber, rawPlate, status, sourceName, sentAt, searchableText, catalogRevision, cachedAt, lastValidatedAt, detailJson, orderYear, sourceKey, normalizedPlate, rawContent, isLatest, latestGroupKey, displaySummary) VALUES (7, 61, NULL, '新H00061', 'ACTIVE', '测试群', '2026-09-24T03:00:00Z', 'A', 1, 1, 1, '{}', 2026, 'source-a', '新H00061', '', 0, '7|source-a|2026|', '61')")
            execSQL("INSERT INTO work_order_cache(userId, recordId, orderNumber, rawPlate, status, sourceName, sentAt, searchableText, catalogRevision, cachedAt, lastValidatedAt, detailJson, orderYear, sourceKey, normalizedPlate, rawContent, isLatest, latestGroupKey, displaySummary) VALUES (7, 62, '   ', '新H00062', 'ACTIVE', '测试群', '2026-09-24T04:00:00Z', 'B', 2, 1, 1, '{}', 2026, 'source-a', '新H00062', '', 0, '7|source-a|2026|   ', '62')")
            execSQL("INSERT INTO work_order_cache(userId, recordId, orderNumber, rawPlate, status, sourceName, sentAt, searchableText, catalogRevision, cachedAt, lastValidatedAt, detailJson, orderYear, sourceKey, normalizedPlate, rawContent, isLatest, latestGroupKey, displaySummary) VALUES (7, 63, '0924001', '新H00063', 'ACTIVE', '测试群', '2026-09-24T03:00:00Z', 'C', 3, 1, 1, '{}', 2026, 'source-a', '新H00063', '', 0, '7|source-a|2026|0924001', '63')")
            execSQL("INSERT INTO work_order_cache(userId, recordId, orderNumber, rawPlate, status, sourceName, sentAt, searchableText, catalogRevision, cachedAt, lastValidatedAt, detailJson, orderYear, sourceKey, normalizedPlate, rawContent, isLatest, latestGroupKey, displaySummary) VALUES (7, 64, '0924001', '新H00064', 'ACTIVE', '测试群', '2026-09-24T04:00:00Z', 'D', 4, 1, 1, '{}', 2026, 'source-a', '新H00064', '', 1, '7|source-a|2026|0924001', '64')")
            close()
        }
        migrationHelper.runMigrationsAndValidate("work-order-migration-9-10", 10, true, WORK_ORDER_CACHE_MIGRATION_9_10).use { migrated ->
            migrated.query("SELECT recordId, latestGroupKey, isLatest FROM work_order_cache ORDER BY recordId").use { cursor ->
                val rows = mutableListOf<Triple<Long, String, Int>>()
                while (cursor.moveToNext()) rows.add(Triple(cursor.getLong(0), cursor.getString(1), cursor.getInt(2)))
                assertEquals(listOf(61L, 62L, 63L, 64L), rows.map { it.first })
                assertEquals("record|7|61", rows[0].second)
                assertEquals(1, rows[0].third)
                assertEquals("record|7|62", rows[1].second)
                assertEquals(1, rows[1].third)
                assertEquals(0, rows[2].third)
                assertEquals(1, rows[3].third)
            }
        }
    }

    @Test
    fun 精确单号在截取结果前优先于前缀和正文() = runBlocking {
        val index = WorkOrderSearchIndex(database)
        index.ensureReady()
        database.dao().upsert(listOf(
            entity(91, "01234", "2026-01-01T00:00:00Z"),
            entity(92, "0123456", "2026-02-01T00:00:00Z"),
            entity(93, "99999", "2026-03-01T00:00:00Z").copy(searchableText = "备注01234"),
        ))
        repeat(2) {
            assertEquals(listOf(91L), index.searchWorkOrders(7, "01234", 1).map { it.id })
            assertEquals(listOf(91L, 92L, 93L), index.searchWorkOrders(7, "01234", 3).map { it.id })
            index.forceFtsUnavailableForTest()
        }
    }

    @Test
    fun FTS索引搜索车单和聊天摘要且只返回最新车单() = runBlocking {
        val index = WorkOrderSearchIndex(database)
        index.ensureReady()
        database.dao().upsert(
            listOf(
                entity(62, "0924001", "2026-09-24T04:00:00Z"),
                entity(61, "0924001", "2026-09-24T03:00:00Z"),
            ),
        )
        database.dao().upsertMessages(listOf(messageEntity(7, 71)))

        val orders = index.searchWorkOrders(7, "测试0", 20)
        val messages = index.searchMessages(7, "测试消", 20)

        assertEquals(listOf(62L), orders.map { it.id })
        assertEquals(listOf(71L), messages.map { it.id })
    }

    @Test
    fun FTS不可用时回退到兼容查询仍可搜索() = runBlocking {
        val index = WorkOrderSearchIndex(database)
        index.forceFtsUnavailableForTest()
        database.dao().upsertMessages(listOf(messageEntity(7, 81)))

        val messages = index.searchMessages(7, "测试消息", 20)

        assertEquals(listOf(81L), messages.map { it.id })
    }

    @Test
    fun 目录事务同时应用更新墓碑并推进版本() = runBlocking {
        val dao = database.dao()
        dao.upsert(listOf(entity(1, "0924001", "2026-09-24T03:00:00Z")))
        dao.upsertMessages(listOf(messageEntity(7, 11)))

        dao.applyCatalogSync(
            records = listOf(entity(2, "0924002", "2026-09-24T04:00:00Z")),
            messages = listOf(messageEntity(7, 12)),
            removedRecordIds = listOf(1),
            removedMessageIds = listOf(11),
            replaceWorkOrders = false,
            replaceMessages = false,
            state = WorkOrderCatalogStateEntity(7, 20, 21, 1_000),
        )

        assertNull(dao.get(7, 1))
        assertEquals(2L, dao.get(7, 2)?.recordId)
        assertNull(dao.getMessage(7, 11))
        assertEquals(12L, dao.getMessage(7, 12)?.messageId)
        assertEquals(20L, dao.state(7)?.catalogVersion)
        assertEquals(21L, dao.state(7)?.messageCatalogVersion)
    }

    @Test
    fun 全量重建只替换指定账号对应目录() = runBlocking {
        val dao = database.dao()
        dao.upsert(listOf(entity(1, "旧车单", "2026-09-24T03:00:00Z"), entity(9, "其他账号", "2026-09-24T03:00:00Z", userId = 8)))
        dao.upsertMessages(listOf(messageEntity(7, 11), messageEntity(8, 19)))

        dao.applyCatalogSync(
            records = listOf(entity(2, "新车单", "2026-09-24T04:00:00Z")),
            messages = listOf(messageEntity(7, 12)),
            removedRecordIds = emptyList(),
            removedMessageIds = emptyList(),
            replaceWorkOrders = true,
            replaceMessages = true,
            state = WorkOrderCatalogStateEntity(7, 30, 31, 2_000),
        )

        assertNull(dao.get(7, 1))
        assertEquals(2L, dao.get(7, 2)?.recordId)
        assertEquals(9L, dao.get(8, 9)?.recordId)
        assertNull(dao.getMessage(7, 11))
        assertEquals(19L, dao.getMessage(8, 19)?.messageId)
    }

    @Test
    fun 权限撤销独立清理对应目录并将其版本归零() = runBlocking {
        val dao = database.dao()
        dao.upsert(listOf(entity(1, "0924001", "2026-09-24T03:00:00Z")))
        dao.upsertMessages(listOf(messageEntity(7, 11)))
        dao.updateState(WorkOrderCatalogStateEntity(7, 20, 21, 1_000))

        dao.revokeWorkOrders(7)

        assertNull(dao.get(7, 1))
        assertEquals(11L, dao.getMessage(7, 11)?.messageId)
        assertEquals(0L, dao.state(7)?.catalogVersion)
        assertEquals(21L, dao.state(7)?.messageCatalogVersion)

        dao.revokeMessages(7)

        assertNull(dao.getMessage(7, 11))
        assertEquals(0L, dao.state(7)?.messageCatalogVersion)
        assertEquals(0L, dao.state(7)?.checkedAtEpochMillis)
    }

    @Test
    fun 暂存页不能从详情或搜索读到且两个目录独立切换() = runBlocking {
        val dao = database.dao()
        val index = WorkOrderSearchIndex(database).also { it.ensureReady() }
        val old = entity(1, "0915029", "2026-09-20T03:00:00Z").copy(searchableText = "旧集old", latestGroupKey = "group")
        dao.upsert(listOf(old, old.copy(generation = 1, searchableText = "新集new")))
        val msg = messageEntity(7, 2).copy(searchableText = "旧集old")
        dao.upsertMessages(listOf(msg, msg.copy(generation = 1, searchableText = "新集new")))
        assertEquals("旧集old", dao.get(7, 1)?.searchableText)
        assertEquals(1, index.searchWorkOrders(7, "old", 8).size)
        assertEquals(0, index.searchWorkOrders(7, "新", 8).size)
        assertEquals(0, index.searchMessages(7, "new", 8).size)
        dao.updateState(WorkOrderCatalogStateEntity(7, 1, 0, 0, orderGeneration = 1))
        assertEquals(1, index.searchWorkOrders(7, "new", 8).size)
        assertEquals(0, dao.search(7, "旧", 8).size)
        assertEquals("旧集old", dao.getMessage(7, 2)?.searchableText)
        assertEquals(1, dao.searchMessages(7, "旧", 8).size)
    }

    @Test
    fun 十到十一迁移保留两个目录及附件() {
        val name = "work-order-migration-10-11"
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        context.deleteDatabase(name)
        migrationHelper.createDatabase(name, 10).use { db ->
            db.execSQL("INSERT INTO work_order_catalog_state VALUES(7,11,22,33)")
            for (table in listOf("work_order_cache", "wechat_message_cache", "wechat_attachment_download_tasks")) {
                val values = db.query("PRAGMA table_info($table)").use { c -> buildList { while (c.moveToNext()) add(if (c.getString(2) == "INTEGER") "7" else "'fixture'") } }
                db.execSQL("INSERT INTO $table VALUES(${values.joinToString()})")
            }
        }
        migrationHelper.runMigrationsAndValidate(name, 11, true, WORK_ORDER_CACHE_MIGRATION_10_11).use { db ->
            for (query in listOf("SELECT count(*) FROM work_order_catalog_state WHERE orderGeneration=0 AND messageGeneration=0 AND catalogVersion=11 AND messageCatalogVersion=22", "SELECT count(*) FROM work_order_cache WHERE generation=0 AND recordId=7", "SELECT count(*) FROM wechat_message_cache WHERE generation=0 AND messageId=7", "SELECT count(*) FROM wechat_attachment_download_tasks WHERE downloadedBytes=7")) {
                db.query(query).use { c -> c.moveToFirst(); assertEquals(1, c.getInt(0)) }
            }
        }
    }

    @Test
    fun 多页车单增量删除和更新同代发布() = runBlocking {
        val dao = database.dao()
        WorkOrderSearchIndex(database).ensureReady()
        val a = entity(1, "0915029", "2026-09-20T03:00:00Z")
        val b = a.copy(recordId = 2, orderNumber = "2", latestGroupKey = "2")
        dao.upsert(listOf(a, b, a.copy(userId = 8)))
        val state = WorkOrderCatalogStateEntity(7, 4, 9, 0)
        dao.updateState(state)
        syncCatalogSnapshot(4, 6, 0, changes = { version, _ ->
            if (version == 4L) CatalogDelta(6, 5, 1, true, false, listOf(b.copy(recordId = 3, latestGroupKey = "3")), listOf(1))
            else {
                assertEquals(4L, dao.state(7)?.catalogVersion)
                assertEquals(1L, dao.get(7, 1)?.recordId)
                assertNull(dao.get(7, 3))
                CatalogDelta(6, 6, 2, false, false, listOf(b.copy(searchableText = "更新")), emptyList())
            }
        }, full = { error("不应退回全量") }, idOf = WorkOrderCacheEntity::recordId,
            discardOthers = { dao.discardOtherOrders(7, it) }, cloneActive = { dao.cloneOrders(7, 0, it) },
        ) { gen, rows, ids, publish -> dao.orderPage(7, gen, rows.map { it.copy(generation = gen) }, ids, if (publish) state.copy(orderGeneration = gen, catalogVersion = 6) else null) }
        assertNull(dao.get(7, 1)); assertEquals(3L, dao.get(7, 3)?.recordId)
        assertEquals("更新", dao.get(7, 2)?.searchableText)
        assertEquals(6L, dao.state(7)?.catalogVersion); assertEquals(9L, dao.state(7)?.messageCatalogVersion)
        assertEquals(1L, dao.get(8, 1)?.recordId)
    }

    @Test
    fun 全文候选窗口包含交错代次但最终只返回本账号活动记录() = runBlocking {
        val dao = database.dao()
        val index = WorkOrderSearchIndex(database).also { it.ensureReady() }
        assertEquals(true, index.ftsAvailable)
        for ((id, user, gen) in listOf(Triple(1L, 7L, 0L), Triple(2L, 7L, 1L), Triple(3L, 8L, 0L), Triple(4L, 7L, 0L))) {
            dao.upsert(listOf(entity(id, "工单$id", "2026-01-01").copy(userId = user, generation = gen, searchableText = "共同关键词")))
            dao.upsertMessages(listOf(messageEntity(user, id).copy(generation = gen, searchableText = "共同关键词")))
        }
        suspend fun checkBoth(expected: List<Long>) {
            assertEquals(expected, index.searchWorkOrders(7, "共同关键词", 8).map { it.id })
            assertEquals(expected, index.searchMessages(7, "共同关键词", 8).map { it.id })
        }
        checkBoth(listOf(4L, 1L))
        dao.updateState(WorkOrderCatalogStateEntity(7, 2, 2, 0, 1, 1))
        checkBoth(listOf(2L))
        dao.updateState(WorkOrderCatalogStateEntity(7, 3, 3, 0, 2, 2))
        checkBoth(emptyList())
    }

    @Test fun 旧目录升级只标记已有版本并保留活动代() {
        val name = "work-order-migration-11-12"
        migrationHelper.createDatabase(name, 11).use { db ->
            db.execSQL("INSERT INTO work_order_catalog_state VALUES(7,179113,0,1,4,2)")
            db.execSQL("INSERT INTO work_order_catalog_state VALUES(8,0,179113,1,0,5)")
        }
        migrationHelper.runMigrationsAndValidate(name, 12, true, WORK_ORDER_CACHE_MIGRATION_11_12).use { db ->
            db.query("SELECT orderNeedsRebuild,messageNeedsRebuild,orderGeneration,messageGeneration FROM work_order_catalog_state ORDER BY userId").use { c ->
                c.moveToFirst(); assertEquals(listOf(1,0,4,2), (0..3).map(c::getInt))
                c.moveToNext(); assertEquals(listOf(0,1,0,5), (0..3).map(c::getInt))
            }
        }
    }

    @Test fun 带运行时搜索索引的旧库可无损升级() {
        val name = "work-order-runtime-indices-12-13"
        migrationHelper.createDatabase(name, 12).use { db ->
            db.execSQL("CREATE INDEX work_order_cache_row_window ON work_order_cache(userId, generation)")
            db.execSQL("CREATE INDEX wechat_message_cache_row_window ON wechat_message_cache(userId, generation)")
            db.execSQL("CREATE INDEX work_order_latest_generation_group ON work_order_cache(userId, generation, latestGroupKey, sentAt, recordId)")
            db.execSQL("INSERT INTO work_order_catalog_state VALUES(7,10,20,1,4,5,0,0)")
            db.execSQL("INSERT INTO work_order_cache(userId,recordId,status,sourceName,sentAt,searchableText,catalogRevision,cachedAt,lastValidatedAt,detailJson,orderYear,sourceKey,rawContent,isLatest,latestGroupKey,displaySummary,generation) VALUES(7,9,'ACTIVE','fixture','','fixture',10,0,0,'{}',2026,'fixture','',1,'fixture','',4)")
        }
        migrationHelper.runMigrationsAndValidate(name, 13, false, WORK_ORDER_CACHE_MIGRATION_12_13).use { db ->
            db.query("SELECT recordId, generation, passageSenderAlias FROM work_order_cache").use { c ->
                assertEquals(true, c.moveToFirst()); assertEquals(9L, c.getLong(0)); assertEquals(4L, c.getLong(1)); assertEquals(true, c.isNull(2))
            }
            db.query("SELECT catalogVersion, messageCatalogVersion, orderNeedsRebuild, messageNeedsRebuild FROM work_order_catalog_state WHERE userId=7").use { c ->
                assertEquals(true, c.moveToFirst()); assertEquals(listOf(10,20,1,1), (0..3).map(c::getInt))
            }
        }
    }

    private fun attachmentTask(userId: Long, attachmentId: Long, priority: Int, foreground: Boolean) =
        WechatAttachmentDownloadTaskEntity(
            userId = userId,
            attachmentId = attachmentId,
            kind = "IMAGE",
            fileName = "$attachmentId.jpg",
            variant = "original",
            sha256 = "sha-$attachmentId",
            sourceQuality = "ORIGINAL",
            expectedSize = 128,
            downloadedBytes = 0,
            localPath = null,
            status = "DISCOVERED",
            priority = priority,
            foregroundRequested = foreground,
            attemptCount = 0,
            nextRetryAt = null,
            lastErrorCode = null,
            manifestRevision = 1,
            createdAt = 1_000,
            updatedAt = 1_000,
        )

    private fun entity(
        id: Long,
        orderNumber: String,
        sentAt: String,
        userId: Long = 7,
        orderYear: Int = 2026,
        sourceKey: String = "source-a",
    ) = WorkOrderCacheEntity(
        userId = userId,
        recordId = id,
        orderNumber = orderNumber,
        rawPlate = "新H27274",
        status = "ACTIVE",
        sourceName = "2026车单子接收群",
        location = "禾木",
        rawValidTime = "9.20-9.23",
        sentAt = sentAt,
        searchableText = "测试$orderNumber",
        catalogRevision = id,
        cachedAt = id,
        lastValidatedAt = id,
        detailJson = "{}",
        orderYear = orderYear,
        sourceKey = sourceKey,
        latestGroupKey = listOf(userId, sourceKey, orderYear, orderNumber).joinToString("|"),
    )

    private fun messageEntity(userId: Long, messageId: Long) = WechatMessageCacheEntity(
        userId = userId,
        messageId = messageId,
        businessType = "GENERAL_MESSAGE",
        displayName = "测试发送者",
        sourceName = "测试群",
        sentAt = "2026-09-24T03:00:00Z",
        searchableText = "测试消息$messageId",
        catalogRevision = messageId,
        cachedAt = messageId,
        lastValidatedAt = messageId,
        detailJson = "{}",
    )
}
