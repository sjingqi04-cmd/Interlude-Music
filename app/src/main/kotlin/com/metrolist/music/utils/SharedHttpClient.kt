/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.utils

import com.metrolist.innertube.YouTube
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 全局共享的 OkHttp 客户端与连接池管理中心。
 * 播放流、下载、Automix 预分析以及 PoToken 认证共用同一底层连接池与 Dispatcher，
 * 避免切歌、预加载或重建播放器时反复经历 TCP + TLS 握手。
 */
object SharedHttpClient {
    private const val DNS_TTL_MS = 90_000L
    private const val PREFER_DOH_TTL_MS = 300_000L

    private data class DnsCacheEntry(
        val addresses: List<InetAddress>,
        val expiresAtMs: Long,
    )

    private val dohJson =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

    /** 专用于 IP 直连 DoH 查询的轻量客户端：不经过 ResilientDns，彻底避免 DNS 解析递归死锁。 */
    private val dohBootstrapClient: OkHttpClient by lazy {
        OkHttpClient
            .Builder()
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .writeTimeout(3, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    /**
     * 具备内存缓存、污染地址识别及 DoH 自动兜底的可测试 DNS 解析器。
     * - 常规优先命中 90s 内存缓存或系统 DNS（保留 VPN/Fake-IP 代理透明性）；
     * - 当系统 DNS 异常、对公网域名返回明显黑洞/回环污染 IP、或上层标记域名退化时，自动通过纯 IP DoH 获取干净公网解析。
     */
    internal class ResilientDns(
        private val systemLookup: (String) -> List<InetAddress> = { host -> Dns.SYSTEM.lookup(host) },
        private val dohLookup: (String) -> List<InetAddress> = { host -> resolveViaAliyunDoh(host) },
        private val clockMs: () -> Long = { System.currentTimeMillis() },
    ) : Dns {
        private val cache = ConcurrentHashMap<String, DnsCacheEntry>()
        private val degradedUntilMs = ConcurrentHashMap<String, Long>()

        override fun lookup(hostname: String): List<InetAddress> {
            val normalizedHost = hostname.trim().lowercase()
            if (isIpLiteral(normalizedHost) || normalizedHost == "localhost") {
                return systemLookup(hostname)
            }

            val now = clockMs()
            val cached = cache[normalizedHost]
            val preferDoh = (degradedUntilMs[normalizedHost] ?: 0L) > now

            if (!preferDoh && cached != null && now < cached.expiresAtMs && cached.addresses.isNotEmpty()) {
                return cached.addresses
            }

            if (preferDoh) {
                if (cached != null && now < cached.expiresAtMs && cached.addresses.isNotEmpty()) {
                    return cached.addresses
                }
                val dohResolved = runCatching { dohLookup(normalizedHost) }.getOrNull()?.filterValidPublicIps()
                if (!dohResolved.isNullOrEmpty()) {
                    cache[normalizedHost] = DnsCacheEntry(dohResolved, now + DNS_TTL_MS)
                    return dohResolved
                }
            }

            var systemFailure: Throwable? = null
            val systemResolved =
                try {
                    systemLookup(hostname)
                } catch (e: Throwable) {
                    systemFailure = e
                    null
                }

            val usableSystem = systemResolved?.filterValidPublicIps()
            if (!usableSystem.isNullOrEmpty()) {
                cache[normalizedHost] = DnsCacheEntry(usableSystem, now + DNS_TTL_MS)
                return usableSystem
            }

            // 系统 DNS 失败或返回黑洞/回环污染 IP 时，尝试 DoH 兜底解析真实公网 IP
            val dohFallback = runCatching { dohLookup(normalizedHost) }.getOrNull()?.filterValidPublicIps()
            if (!dohFallback.isNullOrEmpty()) {
                cache[normalizedHost] = DnsCacheEntry(dohFallback, now + DNS_TTL_MS)
                return dohFallback
            }

            if (cached != null && cached.addresses.isNotEmpty()) {
                return cached.addresses
            }

            if (systemFailure is UnknownHostException) throw systemFailure
            throw UnknownHostException("Unable to resolve host: $hostname").apply {
                if (systemFailure != null) initCause(systemFailure)
            }
        }

        /** 清除目标域名旧解析缓存，并在指定时间内优先使用干净 DoH 解析。 */
        fun markHostDegraded(
            hostname: String,
            preferDohDurationMs: Long = PREFER_DOH_TTL_MS,
        ) {
            val key = hostname.trim().lowercase()
            cache.remove(key)
            degradedUntilMs[key] = clockMs() + preferDohDurationMs
        }

        fun clearAll() {
            cache.clear()
            degradedUntilMs.clear()
        }
    }

    internal val resilientDns = ResilientDns()

    private fun isIpLiteral(host: String): Boolean {
        if (host.contains(':')) return true
        val parts = host.split('.')
        return parts.size == 4 && parts.all {
            val octet = it.toIntOrNull()
            octet != null && octet in 0..255
        }
    }

    private fun List<InetAddress>.filterValidPublicIps(): List<InetAddress> =
        filter { addr ->
            !addr.isAnyLocalAddress &&
                !addr.isLoopbackAddress &&
                !addr.isMulticastAddress
        }

    internal fun parseDohAnswerIps(jsonText: String): List<InetAddress> {
        val root = runCatching { dohJson.parseToJsonElement(jsonText).jsonObject }.getOrNull() ?: return emptyList()
        val answers = root["Answer"]?.jsonArray ?: return emptyList()
        val results = ArrayList<InetAddress>(answers.size)
        for (item in answers) {
            val obj = runCatching { item.jsonObject }.getOrNull() ?: continue
            val type = obj["type"]?.jsonPrimitive?.intOrNull ?: continue
            // 仅采信 DNS A 记录 (type=1) 中的 IPv4 地址
            if (type != 1) continue
            val ip = obj["data"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (!isIpLiteral(ip)) continue
            runCatching { InetAddress.getByName(ip) }.getOrNull()?.let { addr ->
                if (!addr.isAnyLocalAddress && !addr.isLoopbackAddress && !addr.isMulticastAddress) {
                    results.add(addr)
                }
            }
        }
        return results
    }

    private fun resolveViaAliyunDoh(hostname: String): List<InetAddress> {
        val endpoints = listOf("https://223.5.5.5/resolve", "https://223.6.6.6/resolve")
        for (baseUrl in endpoints) {
            val url =
                baseUrl
                    .toHttpUrlOrNull()
                    ?.newBuilder()
                    ?.addQueryParameter("name", hostname)
                    ?.addQueryParameter("type", "A")
                    ?.build() ?: continue
            val request =
                Request
                    .Builder()
                    .url(url)
                    .header("Accept", "application/dns-json")
                    .build()
            val body =
                runCatching {
                    dohBootstrapClient.newCall(request).execute().use { resp ->
                        if (resp.isSuccessful) resp.body.string() else null
                    }
                }.getOrNull() ?: continue
            val ips = parseDohAnswerIps(body)
            if (ips.isNotEmpty()) return ips
        }
        return emptyList()
    }

    private val sharedConnectionPool = ConnectionPool(24, 5, TimeUnit.MINUTES)
    private val sharedDispatcher =
        Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 16
        }
    private val connectionsPrewarmed = AtomicBoolean(false)

    /** 共享内核客户端：启用内存 DNS 缓存 + DoH 容灾、HTTP/2 复用与扩展连接池。 */
    val baseClient: OkHttpClient =
        OkHttpClient
            .Builder()
            .dns(resilientDns)
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectionPool(sharedConnectionPool)
            .dispatcher(sharedDispatcher)
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()

    /** 异步预热指定 URL 对应域名的 DNS 解析与 TCP/TLS/HTTP2 连接，不阻塞调用方。 */
    fun prewarmHost(
        url: String,
        client: OkHttpClient = streamClient(),
    ) {
        val request = Request.Builder().url(url).head().build()
        client.newCall(request).enqueue(
            object : Callback {
                override fun onResponse(call: Call, response: Response) {
                    response.close()
                }

                override fun onFailure(call: Call, e: IOException) {
                    // 预握手失败不影响正常请求流程
                }
            },
        )
    }

    /** 通知指定域名直连可能受阻，清除旧缓存并切换至清洁 DoH 解析以备重试。 */
    fun markHostDegraded(hostname: String) {
        resilientDns.markHostDegraded(hostname)
    }

    /** 并行发起轻量 HEAD 预握手，提前建立 API、网页、封面与识曲域名 TLS/HTTP2 连接。 */
    fun prewarmConnections(force: Boolean = false) {
        if (!force && !connectionsPrewarmed.compareAndSet(false, true)) return
        val client = streamClient()
        val urls =
            listOf(
                "https://youtubei.googleapis.com/generate_204",
                "https://music.youtube.com/generate_204",
                "https://i.ytimg.com/generate_204",
                "https://amp.shazam.com/",
            )
        urls.forEach { url -> prewarmHost(url, client) }
    }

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
