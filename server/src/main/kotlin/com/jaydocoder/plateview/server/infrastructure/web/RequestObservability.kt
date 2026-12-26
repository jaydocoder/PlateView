package com.jaydocoder.plateview.server.infrastructure.web

import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.calllogging.processingTimeMillis
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import org.slf4j.MDC
import org.slf4j.event.Level

internal fun Application.configureRequestObservability() {
    install(CallLogging) {
        logger = this@configureRequestObservability.environment.log
        level = Level.INFO
        disableDefaultColors()
        format { call ->
            try {
                val context = call.requestContext()
                call.requestMdc()
                val method = call.request.httpMethod.value
                val path = call.request.path()
                val status = call.response.status()?.value ?: 0
                val elapsed = call.processingTimeMillis()
                MDC.put("requestId", context.requestId)
                MDC.put("traceId", context.traceId)
                MDC.put("method", method)
                MDC.put("path", path)
                MDC.put("status", status.toString())
                call.principalUserIdOrNull()?.let { MDC.put("userId", it.toString()) }
                "事件=request_completed 请求标识=${context.requestId} 追踪标识=${context.traceId} " +
                    "方法=$method 路径=$path 状态=$status 耗时毫秒=$elapsed 错误码=${call.errorCodeOrNull() ?: "none"}"
            } finally {
                call.clearRequestMdc()
            }
        }
    }
}
