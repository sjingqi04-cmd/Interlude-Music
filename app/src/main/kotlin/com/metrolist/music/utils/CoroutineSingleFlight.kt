/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.utils

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import java.util.concurrent.ConcurrentHashMap

/**
 * 通用单飞（Single-Flight）请求去重器：
 * 当同一键在未完成时被多个协程同时请求，仅执行一次异步任务并共享结果。
 */
internal class CoroutineSingleFlight<K : Any, V>(
    private val scope: CoroutineScope,
) {
    private val inFlight = ConcurrentHashMap<K, Deferred<V>>()

    /** 返回当前是否已有进行中的请求，便于调试与状态观测。 */
    fun isInFlight(key: K): Boolean = inFlight.containsKey(key)

    suspend fun run(
        key: K,
        block: suspend () -> V,
    ): V {
        inFlight[key]?.let { return it.await() }

        val deferred = scope.async { block() }
        val existing = inFlight.putIfAbsent(key, deferred)
        if (existing != null) {
            deferred.cancel()
            return existing.await()
        }
        deferred.invokeOnCompletion { inFlight.remove(key, deferred) }
        return deferred.await()
    }
}
