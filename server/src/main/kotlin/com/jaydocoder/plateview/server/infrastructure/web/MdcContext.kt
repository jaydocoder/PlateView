package com.jaydocoder.plateview.server.infrastructure.web

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ThreadContextElement
import org.slf4j.MDC

/**
 * 把 MDC 快照绑定到协程上下文，使协程在 `Dispatchers.IO` 等线程池切换后仍能输出
 * 同一条请求的 `requestId` / `traceId` 等字段。
 *
 * 背景：Ktor 的请求处理协程会在线程池之间迁移，SLF4J 的 MDC 是线程局部变量，
 * 迁移后原线程的 MDC 不会跟随；`launch(Dispatchers.IO)` 派生的子协程同理。
 * 这里用 Kotlin 协程的 [ThreadContextElement] 把快照在协程恢复时写入当前线程，
 * 并在切换/结束时恢复原值，避免字段串号。
 *
 * 实现要点：
 * - 只捕获白名单字段（[MDC_KEYS]），不复制整张 MDC，防止把无关线程局部值带进后台协程；
 * - [restoreThreadContext] / [updateThreadContext] 返回先前值，协程挂起后恢复，
 *   多个协程交错执行时不会互相污染；
 * - 与 [MDC.put] 的兼容：没有上下文元素的后台线程仍可显式使用 [withMdc]。
 */
internal class MdcContextElement(private val snapshot: Map<String, String>) :
    ThreadContextElement<Map<String, String?>>, AbstractCoroutineContextElement(Key) {

    companion object Key : CoroutineContext.Key<MdcContextElement>

    override fun updateThreadContext(context: CoroutineContext): Map<String, String?> {
        val previous = MDC_KEYS.associateWith { MDC.get(it) }
        snapshot.forEach { (key, value) -> MDC.put(key, value) }
        MDC_KEYS.filterNot { it in snapshot }.forEach(MDC::remove)
        return previous
    }

    override fun restoreThreadContext(context: CoroutineContext, oldState: Map<String, String?>) {
        oldState.forEach { (key, value) ->
            if (value == null) MDC.remove(key) else MDC.put(key, value)
        }
    }

    internal fun snapshot(): Map<String, String> = snapshot
}

/** MDC 中被观测链路使用的字段白名单。 */
internal val MDC_KEYS: List<String> = listOf("requestId", "traceId", "method", "path", "status", "userId")

/** 采集当前线程的 MDC 白名单快照。 */
internal fun captureMdc(): Map<String, String> =
    MDC_KEYS.mapNotNull { key -> MDC.get(key)?.let { key to it } }.toMap()

/**
 * 在当前线程临时写入一组 MDC 字段执行 [block]，结束后恢复原值。
 *
 * 用于没有协程上下文可继承的后台任务（定时任务、线程池提交的 Runnable 等）。
 */
internal inline fun <T> withMdc(snapshot: Map<String, String>, block: () -> T): T {
    if (snapshot.isEmpty()) return block()
    val previous = MDC_KEYS.associateWith { MDC.get(it) }
    snapshot.forEach { (key, value) -> MDC.put(key, value) }
    try {
        return block()
    } finally {
        previous.forEach { (key, value) ->
            if (value == null) MDC.remove(key) else MDC.put(key, value)
        }
    }
}
