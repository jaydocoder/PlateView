package com.jaydocoder.plateview.data.workorder

import android.util.Log
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.jaydocoder.plateview.data.network.DefaultClientRuntimePolicyProvider
import java.lang.reflect.Proxy
import java.security.SecureRandom
import java.util.UUID
import kotlin.math.ceil
import kotlinx.coroutines.runBlocking
import net.sqlcipher.database.SQLiteDatabase
import net.sqlcipher.database.SupportFactory
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 显式指定 stageTwoPerf=true 才在测试 APK 私有目录生成磁盘基准库。 */
class StageTwoSearchPerformanceTest {
    @Test fun 本地加密目录性能() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("stageTwoPerf") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "perf-${UUID.randomUUID()}.db"
        SQLiteDatabase.loadLibs(context)
        val db = Room.databaseBuilder(context, WorkOrderCacheDatabase::class.java, name)
            .openHelperFactory(SupportFactory(ByteArray(32).also { SecureRandom().nextBytes(it) }))
            .allowMainThreadQueries().build()
        try {
            val fts = WorkOrderSearchIndex(db).also { it.ensureReady() }
            assertTrue(fts.ftsAvailable)
            val sql = db.openHelper.writableDatabase
            fun numbers(n: Int) = "WITH RECURSIVE ids(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM ids WHERE i<$n) "
            sql.execSQL(numbers(100_000) + """INSERT INTO work_order_cache(userId,recordId,orderNumber,status,sourceName,sentAt,searchableText,catalogRevision,cachedAt,lastValidatedAt,detailJson,orderYear,sourceKey,rawContent,isLatest,latestGroupKey,displaySummary)
                SELECT 7,i,printf('%07d',i),'ACTIVE','合成群','2026-01-01',printf('%07d',i)||CASE WHEN i=100000 THEN '备注0000001' ELSE '合成车单' END,1,1,1,'{}',2026,'perf','合成车单',1,'perf|'||i,'合成车单' FROM ids""")
            sql.execSQL(numbers(500_000) + """INSERT INTO wechat_message_cache(userId,messageId,businessType,displayName,sourceName,sentAt,searchableText,catalogRevision,cachedAt,lastValidatedAt,detailJson,rawContent,matchedSnippet,sourceKey,plateNumbers,displaySummary)
                SELECT 7,i,'GENERAL_MESSAGE','合成人员','合成群','2026-01-01',CASE WHEN i%1000=0 THEN '专项保障' ELSE '一般通行' END||i,1,1,1,'{}','合成消息','','perf','','合成消息' FROM ids""")
            db.dao().updateState(WorkOrderCatalogStateEntity(7,1,1,1))
            val offline = Proxy.newProxyInstance(WorkOrderApi::class.java.classLoader, arrayOf(WorkOrderApi::class.java)) { _, _, _ -> error("不应联网") } as WorkOrderApi
            fun repo(index: WorkOrderSearchIndex) = RoomWorkOrderRepository(offline,db.dao(),index,DefaultClientRuntimePolicyProvider,WechatAttachmentCacheRepository(context))
            val fallback = WorkOrderSearchIndex(db).also { it.forceFtsUnavailableForTest() }
            suspend fun oldOrders() = sql.query("SELECT recordId FROM work_order_search_fts JOIN work_order_cache c ON c.rowid=work_order_search_fts.rowid WHERE userId=7 AND isLatest=1 AND work_order_search_fts MATCH ? ORDER BY orderYear DESC,sentAt DESC,recordId DESC LIMIT 1", arrayOf("\"0000001\"" )).use { assertTrue(it.moveToFirst()); it.getLong(0) }
            assertEquals(100000L, oldOrders())
            suspend fun bench(label: String, expected: List<Long>, expectedHit: Boolean, query: suspend () -> List<Long>) {
                val samples = mutableListOf<Long>()
                repeat(32) { i ->
                    val start = System.nanoTime(); val result = query(); val us = (System.nanoTime()-start)/1000
                    assertEquals(expected,result)
                    assertEquals(expectedHit, LocalSearchMetricsRecorder.snapshot().last().cacheHit)
                    if(i==0) Log.i("PVSearchPerf", "$label firstUs=$us") else samples.add(us)
                }
                val sorted=samples.sorted(); fun percentile(q:Double)=sorted[ceil(sorted.size*q).toInt()-1]
                Log.i("PVSearchPerf", "$label n=${sorted.size} p50us=${percentile(.5)} p95us=${percentile(.95)} maxus=${sorted.last()} rawUs=${samples.joinToString(",")}")
            }
            val orders=listOf(1L); val chats=(500000L downTo 493000L step 1000).toList()
            val cached=repo(fts)
            bench("order_fts",orders,false){repo(fts).searchCached(7,"0000001",1).map{it.id}}
            bench("message_fts",chats,false){repo(fts).searchMessagesCached(7,"专项保障",8).map{it.id}}
            cached.searchCached(7,"0000001",1); cached.searchMessagesCached(7,"专项保障",8)
            bench("order_hit",orders,true){cached.searchCached(7,"0000001",1).map{it.id}}
            bench("message_hit",chats,true){cached.searchMessagesCached(7,"专项保障",8).map{it.id}}
            bench("order_fallback",orders,false){repo(fallback).searchCached(7,"0000001",1).map{it.id}}
            bench("message_fallback",chats,false){repo(fallback).searchMessagesCached(7,"专项保障",8).map{it.id}}
        } finally {
            db.close(); assertTrue(context.deleteDatabase(name))
        }
    }
}
