package com.jaydocoder.plateview.server.infrastructure.web

import com.jaydocoder.plateview.server.module
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.slf4j.MDC

/**
 * 验证 MDC 在协程切换线程时仍然可用：
 * - `withContext(Dispatchers.IO)` 内能读到 requestId / traceId；
 * - 同一协程里 `async(Dispatchers.IO)` 派生的子协程也能读到；
 * - 请求结束后线程上没有残留字段，不污染其他请求。
 */
class MdcPropagationTest {
    @Test
    fun `mdc survives coroutine thread switches inside a request`() = testApplication {
        application {
            module()
            routing {
                get("/test-mdc-propagation") {
                    // withContext(Dispatchers.IO) 是当前协程作用域的子协程，继承 MDC 元素
                    val onIo = withContext(Dispatchers.IO) { captureMdc() }
                    assertEquals("client-request-123", onIo["requestId"])
                    assertEquals("0123456789abcdef0123456789abcdef", onIo["traceId"])

                    // async(Dispatchers.IO) 在 RoutingContext 的 scope 上启动，不继承元素，
                    // 需要显式带上 call.mdcContextElement()（业务代码 WorkOrderFeature 已这样处理）
                    val childOnIo = async(Dispatchers.IO + call.mdcContextElement()) {
                        delay(1)
                        captureMdc()
                    }.await()
                    assertEquals("client-request-123", childOnIo["requestId"])
                    assertEquals("0123456789abcdef0123456789abcdef", childOnIo["traceId"])

                    call.respondText("ok", ContentType.Text.Plain, HttpStatusCode.OK)
                }
            }
        }

        val response = client.get("/test-mdc-propagation") {
            header("X-Request-ID", "client-request-123")
            header("traceparent", "00-0123456789abcdef0123456789abcdef-0123456789abcdef-01")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertNull(MDC.get("requestId"))
        assertNull(MDC.get("traceId"))
    }

    @Test
    fun `interleaved requests do not leak mdc between coroutines`() = testApplication {
        application {
            module()
            routing {
                get("/test-mdc-interleaved") {
                    val first = async(Dispatchers.IO) {
                        delay(5)
                        captureMdc()
                    }
                    val second = async(Dispatchers.IO) {
                        delay(1)
                        captureMdc()
                    }
                    assertEquals(first.await()["requestId"], second.await()["requestId"])
                    call.respondText("ok", ContentType.Text.Plain, HttpStatusCode.OK)
                }
            }
        }

        val response = client.get("/test-mdc-interleaved") {
            header("X-Request-ID", "interleaved-1")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        // 另一个请求不应看到上一个请求的 id
        val secondResponse = client.get("/test-mdc-interleaved") {
            header("X-Request-ID", "interleaved-2")
        }
        assertEquals(HttpStatusCode.OK, secondResponse.status)
        assertNull(MDC.get("requestId"))
    }

    @Test
    fun `withMdc applies snapshot for blocking background work and restores afterwards`() {
        val snapshot = mapOf("requestId" to "bg-1", "traceId" to "0123456789abcdef0123456789abcdef")
        val seen = runBlocking { withContext(Dispatchers.IO) { captureMdc() } }
        assertTrue(seen.isEmpty(), "后台线程不应带上一请求的 MDC")

        withMdc(snapshot) {
            assertEquals("bg-1", MDC.get("requestId"))
            assertEquals("0123456789abcdef0123456789abcdef", MDC.get("traceId"))
        }
        assertNull(MDC.get("requestId"))
    }
}
