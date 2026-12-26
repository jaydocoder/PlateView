package com.jaydocoder.plateview.server.infrastructure.web

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.sql.SQLException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class RequestIdRangeAllocatorTest {
    @Test
    fun `in-process allocator is atomic across concurrent callers and refills after block exhaustion`() {
        var blockStart = 0L
        val allocator = RequestIdRangeAllocator(blockSize = 2) {
            blockStart += 2
            blockStart..(blockStart + 1)
        }
        val start = CountDownLatch(8)
        val pool = Executors.newFixedThreadPool(8)
        val ids = try {
            (1..16).map {
                pool.submit<Long> {
                    start.countDown()
                    check(start.await(10, TimeUnit.SECONDS))
                    allocator.nextId()
                }
            }.map { it.get(10, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(16, ids.toSet().size)
        assertTrue(ids.all { it > 0 })
    }

    @Test
    fun `allocator fails closed when a fresh block cannot be obtained`() {
        val allocator = RequestIdRangeAllocator(blockSize = 2) {
            throw SQLException("database unavailable")
        }
        assertThrows(SQLException::class.java) { allocator.nextId() }
        assertThrows(SQLException::class.java) { allocator.nextId() }
    }

    @Test
    fun `allocator rejects invalid or overlapping database ranges`() {
        assertThrows(IllegalArgumentException::class.java) {
            RequestIdRangeAllocator(blockSize = 2) { 5L..4L }.nextId()
        }
        var calls = 0
        val allocator = RequestIdRangeAllocator(blockSize = 2) {
            calls++
            if (calls == 1) 10L..11L else 11L..12L
        }
        assertEquals(10L, allocator.nextId())
        assertEquals(11L, allocator.nextId())
        assertThrows(IllegalArgumentException::class.java) { allocator.nextId() }
    }

    @Test
    fun `trace context accepts valid w3c traceparent and generates random trace id otherwise`() {
        val valid = "00-0123456789abcdef0123456789abcdef-0123456789abcdef-01"
        assertEquals("0123456789abcdef0123456789abcdef", TraceContext.fromTraceparent(valid)!!.first)
        assertEquals(null, TraceContext.fromTraceparent("00-00000000000000000000000000000000-0123456789abcdef-01"))
        val generated = TraceContext.generateTraceId()
        assertEquals(32, generated.length)
        assertTrue(generated.matches(Regex("[0-9a-f]{32}")))
        assertTrue(generated != "00000000000000000000000000000000")
    }
}
