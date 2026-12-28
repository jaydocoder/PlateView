package com.jaydocoder.plateview.feature.consistency

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ForegroundCatalogMonitorTest {
    @Test fun `十分钟内无变化也按开始时间检查且取消后停止`() = runTest {
        val times = mutableListOf<Long>()
        val job = launch {
            runForegroundChecks(Channel(Channel.CONFLATED), { currentTime }, { 15_000L }) {
                times += currentTime
                delay(3_000)
                null
            }
        }
        advanceTimeBy(600_000)
        job.cancel()
        advanceTimeBy(60_000)
        assertEquals(List(40) { it * 15_000L }, times)
    }

    @Test fun `检查中多次提醒只补一次且不推迟下一轮`() = runTest {
        val wake = Channel<Unit>(Channel.CONFLATED)
        val times = mutableListOf<Long>()
        val job = launch {
            runForegroundChecks(wake, { currentTime }, { 12_000L }) {
                times += currentTime
                delay(1_000)
                null
            }
        }
        advanceTimeBy(500)
        repeat(50) { wake.trySend(Unit) }
        advanceTimeBy(12_000)
        job.cancel()
        assertEquals(listOf(0L, 1_000L, 12_000L), times)
    }

    @Test fun `限流期间的提醒不能绕过服务端等待时间`() = runTest {
        val wake = Channel<Unit>(Channel.CONFLATED)
        var calls = 0
        val job = launch { runForegroundChecks(wake, { currentTime }, { 10_000L }) { calls++; 30_000L } }
        advanceTimeBy(1_000)
        wake.trySend(Unit)
        advanceTimeBy(29_000)
        assertEquals(1, calls)
        runCurrent()
        assertEquals(2, calls)
        job.cancel()
    }
}
