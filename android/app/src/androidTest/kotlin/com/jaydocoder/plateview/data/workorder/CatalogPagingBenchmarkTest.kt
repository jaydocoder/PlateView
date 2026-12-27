package com.jaydocoder.plateview.data.workorder

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.jaydocoder.plateview.data.network.DefaultClientRuntimePolicyProvider
import java.lang.reflect.Proxy
import java.util.UUID
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import net.sqlcipher.database.SQLiteDatabase
import net.sqlcipher.database.SupportFactory
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 新旧 APK 共用同一个测试入口；只创建随机命名、随机口令的独立加密库。 */
class CatalogPagingBenchmarkTest {
    @Test fun orders() = benchmark(true)
    @Test fun messages() = benchmark(false)

    private fun benchmark(orders: Boolean) = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("pagingPerf") == "true")
        val context = ApplicationProvider.getApplicationContext<Context>()
        SQLiteDatabase.loadLibs(context)
        val name = "paging-perf-${UUID.randomUUID()}.db"
        val db = Room.databaseBuilder(context, WorkOrderCacheDatabase::class.java, name)
            .openHelperFactory(SupportFactory(UUID.randomUUID().toString().toByteArray())).allowMainThreadQueries().build()
        val n = if (orders) 100_000 else 500_000
        val date = "2026-01-01T00:00:00Z"
        var revision = 1L
        fun order(id: Long) = WorkOrderDto(id, "$id", 2026, null, null, null, null, null, null, null, null, null, "ACTIVE", "OK", revision, "fixture$id", date, "test", "test", null, null, null)
        fun msg(id: Long) = WechatMessageDto(id, "GENERAL_MESSAGE", "fixture$id", "fixture", date, "test", "test", null, null, null, "test", catalogRevision = revision)
        val index = WorkOrderSearchIndex(db)
        val ids = mutableListOf<Long>()
        fun bytes() = listOf("", "-wal", "-shm", "-journal").sumOf { context.getDatabasePath(name + it).length() }
        val api = Proxy.newProxyInstance(WorkOrderApi::class.java.classLoader, arrayOf(WorkOrderApi::class.java)) { _, m, a ->
            when (m.name) {
                "catalogVersion" -> WorkOrderCatalogVersionDto(revision)
                "changes" -> WorkOrderChangesDto(revision, 0, 0, false, emptyList(), fullSyncRequired = true)
                "messageChanges" -> if (orders) WechatMessageChangesDto(0,0,0,false, emptyList()) else WechatMessageChangesDto(revision,0,0,false,emptyList(),fullSyncRequired = true)
                "fullWorkOrderCatalog", "fullMessageCatalog" -> {
                    val cursor = a[1] as Long
                    val count = if (revision == 1L) 1L else n.toLong()
                    val stop = minOf(cursor + 200, count)
                    val next = stop.takeIf { it < count }
                    if (revision == 2L && cursor % 4000L == 0L) {
                        val t = SystemClock.elapsedRealtimeNanos()
                        val found = if (orders) index.searchWorkOrders(7,"fixture1",8).map { it.id } else index.searchMessages(7,"fixture1",8).map { it.id }
                        ids.add(SystemClock.elapsedRealtimeNanos() - t)
                        assertEquals(listOf(1L), found)
                    }
                    if (orders) WorkOrderFullCatalogDto(revision, (cursor+1..stop).map(::order), next, next != null)
                    else WechatMessageFullCatalogDto(revision, (cursor+1..stop).map(::msg), next, next != null)
                }
                else -> error("意外接口：${m.name}")
            }
        } as WorkOrderApi
        val repo = RoomWorkOrderRepository(api, db.dao(), index, DefaultClientRuntimePolicyProvider, WechatAttachmentCacheRepository(context))
        suspend fun sync() = repo.synchronize("fixture",7,true,if (orders) revision else 0,if (orders) 0 else revision)
        try {
            sync(); revision = 2
            val before = bytes()
            val runtime = Runtime.getRuntime()
            var peak = 0L
            val monitor = thread { try { while (true) { peak = maxOf(peak, runtime.totalMemory()-runtime.freeMemory()); Thread.sleep(25) } } catch (_: InterruptedException) {} }
            val start = SystemClock.elapsedRealtime()
            try { sync() } finally { monitor.interrupt(); monitor.join() }
            val elapsed = SystemClock.elapsedRealtime()-start
            val rows = if (orders) index.searchWorkOrders(7,"fixture$n",8).map { it.id } else index.searchMessages(7,"fixture$n",8).map { it.id }
            assertEquals(listOf(n.toLong()),rows)
            val result = "n=$n elapsedMs=$elapsed sampledHeapMiB=${peak/1048576.0} dbGrowthMiB=${(bytes()-before)/1048576.0} samples=${ids.size} queryP95Ms=${ids.sorted()[kotlin.math.ceil(ids.size*.95).toInt()-1]/1e6}"
            Log.i("CatalogPagingPerf", result)
            InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply { putString("stream", "\n$result\n") })
            Unit
        } finally { db.close(); context.deleteDatabase(name) }
    }
}
