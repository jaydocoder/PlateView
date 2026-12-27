package com.jaydocoder.plateview.data.workorder

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class SearchResultCacheTest {
    @Test
    fun 撤权和全清均丢弃首次在途查询且删除期间不得读盘() = runTest {
        for (all in listOf(false, true)) {
            val cache = EpochSearchResultCache<Int>(24)
            val started = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val old = async {
                cache.search(7, "a", 8, { 1L }) {
                    started.complete(Unit)
                    finish.await()
                    listOf(1)
                }
            }
            started.await()
            cache.invalidate(if (all) null else 7L) {
                assertEquals(emptyList<Int>(), cache.search(7, "a", 8, { error("不应读版本") }) { error("不应读盘") })
                finish.complete(Unit)
                assertEquals(emptyList<Int>(), old.await())
            }
            assertEquals(listOf(2), cache.search(7, "a", 8, { 1L }) { listOf(2) })
        }
    }

    @Test
    fun 按账号和目录失效不驱逐其他范围() = runTest {
        val orders = EpochSearchResultCache<Int>(24)
        val messages = EpochSearchResultCache<Int>(24)
        orders.search(7, "a", 8, { 1L }) { listOf(1) }
        orders.search(8, "a", 8, { 1L }) { listOf(2) }
        messages.search(7, "a", 8, { 1L }) { listOf(3) }
        orders.invalidate(7) {}
        assertEquals(listOf(2), orders.search(8, "a", 8, { 1L }) { error("不应失效") })
        assertEquals(listOf(3), messages.search(7, "a", 8, { 1L }) { error("不应失效") })
        assertEquals(listOf(4), orders.search(7, "a", 8, { 2L }) { listOf(4) })
    }
}
