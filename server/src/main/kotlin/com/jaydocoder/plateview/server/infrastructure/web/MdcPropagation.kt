package com.jaydocoder.plateview.server.infrastructure.web

import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import kotlinx.coroutines.withContext

internal fun Application.configureMdcPropagation() {
    intercept(ApplicationCallPipeline.Plugins) {
        val element = context.mdcContextElement()
        withContext(element) {
            proceed()
        }
    }
}

internal fun ApplicationCall.mdcContextElement(): MdcContextElement {
    val context = ensureRequestContext()
    return MdcContextElement(
        mapOf("requestId" to context.requestId, "traceId" to context.traceId),
    )
}
