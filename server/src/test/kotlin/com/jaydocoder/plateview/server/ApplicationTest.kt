package com.jaydocoder.plateview.server

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ApplicationTest {
    @Test
    fun `健康检查返回服务就绪`() = testApplication {
        application {
            module()
        }

        val response = client.get("/health")

        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.bodyAsText().contains("ok"))
    }

    @Test
    fun `无效请求返回带请求标识的统一错误`() = testApplication {
        application {
            module()
            routing {
                get("/test-invalid-request") {
                    throw IllegalArgumentException("测试参数无效")
                }
            }
        }

        val response = client.get("/test-invalid-request")

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertTrue(response.bodyAsText().contains("INVALID_REQUEST"))
        assertTrue(response.headers.contains("X-Request-ID"))
    }

    @Test
    fun `客户端请求标识会原样回传到统一错误响应`() = testApplication {
        application {
            module()
            routing {
                get("/test-request-id") {
                    throw IllegalArgumentException("测试参数无效")
                }
            }
        }

        val response = client.get("/test-request-id") {
            header("X-Request-ID", "client-request-123")
        }

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals("client-request-123", response.headers["X-Request-ID"])
        assertTrue(response.bodyAsText().contains("client-request-123"))
    }

    @Test
    fun `非法客户端请求标识不会被回传且会生成服务端标识`() = testApplication {
        application {
            module()
            routing {
                get("/test-invalid-request-id") {
                    throw IllegalArgumentException("测试参数无效")
                }
            }
        }

        val invalidRequestId = "client request id"
        val response = client.get("/test-invalid-request-id") {
            header("X-Request-ID", invalidRequestId)
        }
        val serverRequestId = response.headers["X-Request-ID"]

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertTrue(serverRequestId != null)
        assertTrue(serverRequestId != invalidRequestId)
        assertTrue(serverRequestId.matches(Regex("[0-9a-fA-F-]{36}")))
        assertTrue(response.bodyAsText().contains(serverRequestId))
    }

    @Test
    fun `未处理异常返回统一内部错误和请求标识`() = testApplication {
        application {
            module()
            routing {
                get("/test-unexpected-error") {
                    error("内部测试异常")
                }
            }
        }

        val response = client.get("/test-unexpected-error") {
            header("X-Request-ID", "server-error-123")
        }

        assertEquals(HttpStatusCode.InternalServerError, response.status)
        assertEquals("server-error-123", response.headers["X-Request-ID"])
        assertTrue(response.bodyAsText().contains("INTERNAL_ERROR"))
        assertTrue(response.bodyAsText().contains("server-error-123"))
    }
    @Test
    fun `授权拒绝返回统一403与请求标识`() = testApplication {
        application {
            module()
            routing {
                get("/test-authorization-denied") {
                    throw com.jaydocoder.plateview.server.auth.AuthorizationDeniedException(
                        userId = 7,
                        code = com.jaydocoder.plateview.server.auth.PermissionCode.ADMIN_USERS_MANAGE,
                    )
                }
            }
        }

        val response = client.get("/test-authorization-denied") {
            header("X-Request-ID", "authorization-denied-123")
        }

        assertEquals(HttpStatusCode.Forbidden, response.status)
        assertTrue(response.bodyAsText().contains("AUTHORIZATION_DENIED"))
        assertTrue(response.bodyAsText().contains("authorization-denied-123"))
    }
}
