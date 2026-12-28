package com.jaydocoder.plateview.data.network

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CatalogEventClientTest {
    @Test
    fun `只接受目录事件且心跳不触发检查`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
                .setBody(": keepalive\n\nevent: ready\ndata: {}\n\nevent: ignored\ndata: {}\n\nevent: catalog-changed\ndata: {}\n\n"))
            var checks = 0
            val retry = withTimeout(5_000) {
                CatalogEventClient().listen(server.url("/prefix/").toString(), "fixture") { checks++ }
            }
            assertNull(retry)
            assertEquals(2, checks)
            val request = server.takeRequest()
            assertEquals("/prefix/client/catalog-events", request.path)
            assertEquals("Bearer fixture", request.getHeader("Authorization"))
        }
    }

    @Test
    fun `旧服务和限流返回各自的重连等待时间`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "25"))
            val client = CatalogEventClient()
            withTimeout(5_000) {
                assertEquals(1_800_000L, client.listen(server.url("/").toString(), "fixture") { error("不应触发") })
                assertEquals(25_000L, client.listen(server.url("/").toString(), "fixture") { error("不应触发") })
            }
        }
    }
}
