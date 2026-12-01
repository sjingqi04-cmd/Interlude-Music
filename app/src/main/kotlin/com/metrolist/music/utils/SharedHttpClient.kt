/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.utils

import com.metrolist.innertube.YouTube
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.net.Proxy
import java.util.concurrent.TimeUnit

/**
 * 全局共享的 OkHttp 客户端与连接池管理中心。
 * 播放流、下载、Automix 预分析以及 PoToken 认证共用同一底层连接池与 Dispatcher，
 * 避免切歌、预加载或重建播放器时反复经历 TCP + TLS 握手。
 */
object SharedHttpClient {
    private val sharedConnectionPool = ConnectionPool(16, 5, TimeUnit.MINUTES)
    private val sharedDispatcher =
        Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 16
        }

    /** 共享内核客户端：所有派生客户端复用同一连接池与调度器。 */
    val baseClient: OkHttpClient =
        OkHttpClient
            .Builder()
            .connectionPool(sharedConnectionPool)
            .dispatcher(sharedDispatcher)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()

    private data class ProxySignature(
        val proxy: Proxy?,
        val proxyAuth: String?,
    )

    @Volatile
    private var cachedSignature: ProxySignature? = null

    @Volatile
    private var cachedStreamClient: OkHttpClient? = null

    private val lock = Any()

    /**
     * 获取当前代理配置对应的共享流媒体 OkHttpClient。
     * 通过 newBuilder() 派生以保持对全局 ConnectionPool 和 Dispatcher 的复用。
     */
    fun streamClient(
        proxy: Proxy? = YouTube.proxy,
        proxyAuth: String? = YouTube.proxyAuth,
    ): OkHttpClient {
        val signature = ProxySignature(proxy, proxyAuth)
        val current = cachedStreamClient
        if (current != null && cachedSignature == signature) {
            return current
        }
        return synchronized(lock) {
            val latest = cachedStreamClient
            if (latest != null && cachedSignature == signature) {
                latest
            } else {
                buildClient(proxy, proxyAuth).also { client ->
                    cachedStreamClient = client
                    cachedSignature = signature
                }
            }
        }
    }

    internal fun buildClient(
        proxy: Proxy?,
        proxyAuth: String?,
    ): OkHttpClient =
        baseClient
            .newBuilder()
            .proxy(proxy)
            .apply {
                if (proxy != null && !proxyAuth.isNullOrBlank()) {
                    proxyAuthenticator { _, response ->
                        response.request
                            .newBuilder()
                            .header("Proxy-Authorization", proxyAuth)
                            .build()
                    }
                }
            }.build()
}
