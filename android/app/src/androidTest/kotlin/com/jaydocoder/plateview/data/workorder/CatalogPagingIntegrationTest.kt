package com.jaydocoder.plateview.data.workorder

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.jaydocoder.plateview.data.network.DefaultClientRuntimePolicyProvider
import java.lang.reflect.Proxy
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import net.sqlcipher.database.SQLiteDatabase
import net.sqlcipher.database.SupportFactory
import org.junit.Assert.*
import org.junit.Test

class CatalogPagingIntegrationTest {
    @Test fun 失败重开重试切换和撤权均不暴露半套聊天() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        SQLiteDatabase.loadLibs(context)
        val name = "paging-${UUID.randomUUID()}.db"
        val key = UUID.randomUUID().toString()
        fun open() = Room.databaseBuilder(context, WorkOrderCacheDatabase::class.java, name)
            .openHelperFactory(SupportFactory(key.toByteArray())).allowMainThreadQueries().build()
        var db = open()
        var mode = "初始"
        lateinit var repo: RoomWorkOrderRepository
        fun message(id: Long) = WechatMessageDto(id, "GENERAL_MESSAGE", "sample$id", "sample", "2026-01-01T00:00:00Z", "test", "test", null, null, null, "test")
        val api = Proxy.newProxyInstance(WorkOrderApi::class.java.classLoader, arrayOf(WorkOrderApi::class.java)) { _, method, args ->
            when (method.name) {
                "messageChanges" -> {
                    val target = args[3] as Long
                    if (mode == "增量") WechatMessageChangesDto(target, target, 99, false, listOf(message(99)), listOf(CatalogTombstoneDto(1, "DELETE")))
                    else WechatMessageChangesDto(target, 0, 0, false, emptyList(), fullSyncRequired = true)
                }
                "fullMessageCatalog" -> {
                    val after = args[1] as Long
                    val target = args[2] as Long
                    assertEquals(200, args[3])
                    when {
                        mode == "初始" -> WechatMessageFullCatalogDto(target, listOf(message(90)), null, false)
                        after == 0L -> WechatMessageFullCatalogDto(target, listOf(message(1)), 1, true)
                        else -> {
                            assertEquals(1L, after)
                            runBlocking {
                                assertEquals(listOf(90L), repo.searchMessagesCached(7, "sample").map { it.id })
                                assertNull(db.dao().getMessage(7, 1))
                                assertEquals(1L, db.dao().state(7)?.messageCatalogVersion)
                                if (mode == "撤权") repo.clearMessages(7)
                            }
                            when (mode) {
                                "断网" -> error("合成断网")
                                "取消" -> throw CancellationException("合成取消")
                                "版本" -> WechatMessageFullCatalogDto(target + 1, emptyList(), null, false)
                                "游标" -> WechatMessageFullCatalogDto(target, listOf(message(2)), 1, true)
                                else -> WechatMessageFullCatalogDto(target, listOf(message(2)), null, false)
                            }
                        }
                    }
                }
                else -> error("意外的接口：${method.name}")
            }
        } as WorkOrderApi
        fun repository() = RoomWorkOrderRepository(api, db.dao(), WorkOrderSearchIndex(db), DefaultClientRuntimePolicyProvider, WechatAttachmentCacheRepository(context))
        suspend fun sync(v: Long) = repo.synchronize("fixture", 7, true, 0, v)
        try {
            repo = repository(); sync(1)
            for (fault in listOf("断网", "取消", "版本", "游标")) {
                mode = fault
                assertTrue(runCatching { sync(2) }.isFailure)
                assertEquals(listOf(90L), db.dao().searchMessages(7, "sample", 8).map { it.messageId })
                db.close(); db = open(); repo = repository()
            }
            mode = "成功"; sync(2)
            assertEquals(listOf(2L, 1L), repo.searchMessagesCached(7, "sample").map { it.id })
            mode = "增量"; sync(3)
            assertEquals(listOf(99L, 2L), repo.searchMessagesCached(7, "sample").map { it.id })
            repo.clearMessages(7); mode = "初始"; sync(1)
            mode = "撤权"; assertTrue(runCatching { sync(2) }.isFailure)
            assertEquals(0L, db.dao().state(7)?.messageCatalogVersion)
            db.openHelper.readableDatabase.query("SELECT count(*) FROM wechat_message_cache").use { it.moveToFirst(); assertEquals(0, it.getInt(0)) }
        } finally { db.close(); context.deleteDatabase(name) }
    }
}
