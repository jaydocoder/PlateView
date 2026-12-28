package com.jaydocoder.plateview.data.network

import com.jaydocoder.plateview.BuildConfig
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import java.util.concurrent.TimeUnit

@Singleton
class CatalogEventClient @Inject constructor() {
    private val factory = EventSources.createFactory(OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .addInterceptor(RequestIdInterceptor())
        .build())

    internal suspend fun listen(baseUrl: String, token: String, onChange: () -> Unit): Long? {
        val base = baseUrl.toHttpUrlOrNull() ?: return 1_800_000L
        if (!base.isHttps && !(BuildConfig.DEBUG && base.host in setOf("127.0.0.1", "localhost", "10.0.2.2"))) {
            return 1_800_000L
        }
        val url = base.newBuilder().encodedPath(base.encodedPath.trimEnd('/') + "/client/catalog-events")
            .query(null).fragment(null).build()
        val request = Request.Builder().url(url).header("Authorization", "Bearer $token")
            .header("Accept", "text/event-stream").build()
        return suspendCancellableCoroutine { continuation ->
            val source = factory.newEventSource(request, object : EventSourceListener() {
                override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                    if (continuation.isActive && (type == "ready" || type == "catalog-changed")) onChange()
                }

                override fun onClosed(eventSource: EventSource) { continuation.resume(null) }

                override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                    if (response?.code == 401 || response?.code == 403) onChange()
                    continuation.resume(when (response?.code) {
                        200, 401, 403, 404, 405 -> 1_800_000L
                        else -> catalogRetryAfterMillis(response?.header("Retry-After"))
                    })
                }
            })
            continuation.invokeOnCancellation { source.cancel() }
        }
    }
}

internal fun catalogRetryAfterMillis(value: String?, now: Long = System.currentTimeMillis()): Long? {
    val text = value?.trim() ?: return null
    return text.toLongOrNull()?.takeIf { it >= 0 }?.coerceAtMost(Long.MAX_VALUE / 1_000)?.times(1_000)
        ?: runCatching {
            (java.time.ZonedDateTime.parse(text, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
                .toInstant().toEpochMilli() - now).coerceAtLeast(0)
        }.getOrNull()
}
