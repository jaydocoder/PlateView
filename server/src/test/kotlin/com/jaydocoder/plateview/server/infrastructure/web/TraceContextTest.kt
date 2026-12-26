package com.jaydocoder.plateview.server.infrastructure.web

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class TraceContextTest {
    @Test
    fun `accepts valid w3c traceparent and rejects invalid formats`() {
        val valid = TraceContext.fromTraceparent("00-0123456789abcdef0123456789abcdef-0123456789abcdef-01")
        assertNotNull(valid)
        assertEquals("0123456789abcdef0123456789abcdef", valid!!.first)
        assertEquals("0123456789abcdef", valid.second)
        assertEquals(null, TraceContext.fromTraceparent("00-0123456789abcdef0123456789abcdef-0123456789abcdef-zz"))
        assertEquals(null, TraceContext.fromTraceparent("00-short-0123456789abcdef-01"))
        assertEquals(null, TraceContext.fromTraceparent(null))
    }

    @Test
    fun `generated trace id is a non-zero 128 bit lowercase hex value`() {
        val traceId = TraceContext.generateTraceId()
        assertEquals(32, traceId.length)
        assertTrue(traceId.matches(Regex("[0-9a-f]{32}")))
        assertTrue(traceId != "0".repeat(32))
        assertTrue(UUID.randomUUID().toString().isNotEmpty())
    }
}
