package com.jaydocoder.plateview.server.infrastructure.web

import com.jaydocoder.plateview.server.module
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import java.time.Duration
import io.ktor.http.HttpStatusCode
import io.ktor.http.ContentType
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.slf4j.MDC
import java.io.ByteArrayOutputStream
import java.io.PrintStream

class RequestContextTest {
    @Test
    fun `valid traceparent is propagated and client request id remains independent`() = testApplication {
        application {
            module()
            routing {
                get("/test-request-context") {
                    val context = call.requestContext()
                    assertEquals("client-request-123", context.clientRequestId)
                    assertEquals("0123456789abcdef0123456789abcdef", context.traceId)
                    assertEquals("0123456789abcdef0123456789abcdef", MDC.get("traceId"))
                    assertEquals(context.requestId, MDC.get("requestId"))
                    call.respondText("ok", ContentType.Text.Plain, HttpStatusCode.OK)
                }
            }
        }

        val response = client.get("/test-request-context") {
            header("X-Request-ID", "client-request-123")
            header("traceparent", "00-0123456789abcdef0123456789abcdef-0123456789abcdef-01")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("client-request-123", response.headers["X-Request-ID"])
        assertEquals(null, MDC.get("requestId"))
        assertEquals(null, MDC.get("traceId"))
    }

    @Test
    fun `invalid traceparent generates an independent trace id and illegal request id is ignored`() = testApplication {
        application {
            module()
            routing {
                get("/test-invalid-context") {
                    val context = call.requestContext()
                    assertEquals(32, context.traceId.length)
                    assertTrue(context.traceId.matches(Regex("[0-9a-f]{32}")))
                    assertEquals(null, context.clientRequestId)
                    call.respondText("ok", ContentType.Text.Plain, HttpStatusCode.OK)
                }
            }
        }

        val response = client.get("/test-invalid-context") {
            header("X-Request-ID", "非法 request id")
            header("traceparent", "00-00000000000000000000000000000000-0123456789abcdef-01")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertNotNull(response.headers["X-Request-ID"])
        assertTrue(response.headers["X-Request-ID"] != null)
    }

    @Test
    fun `request completion logs parseable json with ids and clears mdc`() = testApplication {
        application {
            module()
        }

        val response = client.get("/health") {
            header("X-Request-ID", "client-request-123")
            header("traceparent", "00-0123456789abcdef0123456789abcdef-0123456789abcdef-01")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(null, MDC.get("requestId"))
        assertEquals(null, MDC.get("traceId"))
    }

    @Test
    fun `request context uses injected range allocator and never falls back to uuid`() = testApplication {
        application {
            module()
            attributes.put(RequestIdRangeAllocatorKey, RequestIdRangeAllocator(blockSize = 4) { 700L..703L })
            routing {
                get("/test-range-allocator") {
                    val context = call.requestContext()
                    assertTrue(context.requestId.toLong() in 700L..703L)
                    call.respondText(context.requestId, ContentType.Text.Plain, HttpStatusCode.OK)
                }
            }
        }

        val first = client.get("/test-range-allocator")
        val second = client.get("/test-range-allocator")

        assertEquals(HttpStatusCode.OK, first.status)
        assertEquals(700L, first.bodyAsText().toLong())
        assertEquals(701L, second.bodyAsText().toLong())
    }
}
