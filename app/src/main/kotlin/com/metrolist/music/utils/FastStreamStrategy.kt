/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.utils

import com.metrolist.innertubex.extraction.strategy.ClientFallbackStrategy
import com.metrolist.innertubex.extraction.strategy.ClientHealthMonitor
import com.metrolist.innertubex.extraction.strategy.ClientSelectionRequest
import com.metrolist.innertubex.extraction.strategy.ClientSelectionResult
import com.metrolist.innertubex.extraction.strategy.ContentAwareFallbackStrategy
import com.metrolist.innertubex.extraction.strategy.JavaScriptRequirement
import com.metrolist.innertubex.extraction.strategy.PlaybackClientCatalog
import com.metrolist.innertubex.extraction.strategy.PoTokenRequirement
import com.metrolist.innertubex.extraction.strategy.SelectedClient
import com.metrolist.innertubex.models.YouTubeClient
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * 客户端健康度与实时响应延迟评估器：
 * 动态统计各客户端的成功耗时（EMA）与近期连续失败次数，
 * 让客户端选择在当前网络环境下优先走最快、最稳的路线。
 */
internal class AdaptiveClientHealthTracker(
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private data class Stats(
        val emaLatencyMs: Double,
        val consecutiveFailures: Int,
        val lastFailureMs: Long,
    )

    private val statsByClient = ConcurrentHashMap<String, Stats>()

    /** 记录某个客户端成功解析流的耗时（毫秒），提升其后续优选分。 */
    fun recordSuccess(
        clientName: String,
        latencyMs: Long,
    ) {
        val clampedLatency = latencyMs.coerceIn(50L, 10_000L).toDouble()
        statsByClient.compute(clientName) { _, old ->
            val nextEma =
                if (old == null || old.emaLatencyMs <= 0.0) {
                    clampedLatency
                } else {
                    old.emaLatencyMs * 0.65 + clampedLatency * 0.35
                }
            Stats(
                emaLatencyMs = nextEma,
                consecutiveFailures = 0,
                lastFailureMs = old?.lastFailureMs ?: 0L,
            )
        }
    }

    /** 记录某个客户端连接或流失败，在惩罚窗口内降低其排序权重。 */
    fun recordFailure(clientName: String) {
        val now = nowMs()
        statsByClient.compute(clientName) { _, old ->
            Stats(
                emaLatencyMs = old?.emaLatencyMs ?: 0.0,
                consecutiveFailures = ((old?.consecutiveFailures ?: 0) + 1).coerceAtMost(8),
                lastFailureMs = now,
            )
        }
    }

    /** 清理全部动态统计状态（例如切换网络或代理后）。 */
    fun clear() {
        statsByClient.clear()
    }

    /**
     * 计算客户端的动态排序加减分：
     * - 延迟极快（< 600ms）给予明显正分；
     * - 近期 3 分钟内连续失败则显著减分，避免连续撞死锁/被封线路。
     */
    fun scoreAdjustment(clientName: String): Int {
        val stats = statsByClient[clientName] ?: return 0
        val now = nowMs()
        var delta = 0
        if (stats.emaLatencyMs > 0.0) {
            delta +=
                when {
                    stats.emaLatencyMs < 450.0 -> 350
                    stats.emaLatencyMs < 900.0 -> 200
                    stats.emaLatencyMs < 1_800.0 -> 50
                    stats.emaLatencyMs > 4_000.0 -> -200
                    else -> 0
                }
        }
        if (stats.consecutiveFailures > 0 && now - stats.lastFailureMs in 0L..FAILURE_DECAY_WINDOW_MS) {
            delta -= stats.consecutiveFailures * 450
        }
        return delta
    }

    companion object {
        private const val FAILURE_DECAY_WINDOW_MS = 3 * 60 * 1000L
    }
}

/**
 * 极速直连优先客户端策略：
 * 在完整保留 [ContentAwareFallbackStrategy] 内容合规性校验的前提下，
 * 在普通音轨快路径（非视频/非明确受限/无需强登录高音质）时：
 * 1. 优先尝试无需 WebView PoToken 与 JS 解密（或已在本地就绪）且不走 512KB 分块探测的快速直连客户端；
 * 2. 结合 [AdaptiveClientHealthTracker] 的实时测速动态提权，避免首请求撞上必须等待 5~8 秒 PoToken/HTML/QuickJS 的路径。
 */
internal class FastClientFallbackStrategy(
    private val healthTracker: AdaptiveClientHealthTracker,
    private val hasPrewarmedCipherCache: () -> Boolean = { false },
    private val delegate: ContentAwareFallbackStrategy =
        ContentAwareFallbackStrategy(ClientHealthMonitor.NONE, PlaybackClientCatalog),
) : ClientFallbackStrategy {
    override fun resolveClients(hints: com.metrolist.innertubex.extraction.ContentHints): List<YouTubeClient> =
        selectClients(ClientSelectionRequest(hints = hints, authenticated = false)).candidates.map { it.client }

    override fun selectClients(request: ClientSelectionRequest): ClientSelectionResult {
        val base = delegate.selectClients(request)
        if (!request.hints.playbackClientOverrideId.isNullOrBlank()) {
            return base
        }

        val hints = request.hints
        val requiresAuthSpecialist =
            (hints.premium && request.authenticated) ||
                hints.isUploaded == true ||
                hints.isAgeRestricted == true ||
                hints.wantVideo

        val cipherReady = request.javaScriptRuntimeAvailable || hasPrewarmedCipherCache()

        val rescored =
            base.candidates
                .map { candidate ->
                    val boost = computeSpeedBoost(candidate, request, requiresAuthSpecialist, cipherReady)
                    val newScore = candidate.score + boost
                    if (boost == 0) {
                        candidate
                    } else {
                        candidate.copy(
                            score = newScore,
                            reasons = candidate.reasons + "fast-strategy($boost)",
                        )
                    }
                }.sortedByDescending { it.score }

        return base.copy(candidates = rescored)
    }

    private fun computeSpeedBoost(
        candidate: SelectedClient,
        request: ClientSelectionRequest,
        requiresAuthSpecialist: Boolean,
        cipherReady: Boolean,
    ): Int {
        val manifest = candidate.manifest
        val client = candidate.client
        var boost = healthTracker.scoreAdjustment(client.clientName)

        // 若是无需强登录专有音轨的常规点播，优先无 PoToken 且无需先抓 Watch HTML / JS 的直连客户端
        if (!requiresAuthSpecialist && hintsAllowsFastDirect(request)) {
            val noPoTokenRequired =
                manifest?.poTokens?.player?.requirement != PoTokenRequirement.REQUIRED &&
                    manifest?.poTokens?.gvs?.requirement != PoTokenRequirement.REQUIRED &&
                    !client.requirePoToken &&
                    !client.useWebPoTokens
            val noJsRequired =
                manifest?.request?.signatureCipher != JavaScriptRequirement.REQUIRED &&
                    manifest?.request?.nTransform != JavaScriptRequirement.REQUIRED &&
                    !client.useSignatureTimestamp

            if (noPoTokenRequired && noJsRequired && !client.useSabr) {
                // 让真正 1-RTT 即可直出的零依赖客户端（如 VISIONOS_0_1）优先于需走 PoToken/JS 的 WEB_REMIX(1024)
                boost += 1_200
            } else if (!cipherReady && (manifest?.request?.signatureCipher == JavaScriptRequirement.REQUIRED || client.useSignatureTimestamp)) {
                // JS 解密代码与签名时间戳尚未预热时，不让冷启动的 JS 客户端卡死在第一个位置
                boost -= 500
            }

            if (client.useWebPoTokens && request.hints.isExplicit != true) {
                // 非 Explicit 曲目无需等待冷启动 WebView BotGuard（最多 8 秒）
                boost -= 650
            }
        }
        return boost
    }

    private fun hintsAllowsFastDirect(request: ClientSelectionRequest): Boolean =
        request.hints.isLive != true &&
            request.hints.isKidsContent != true &&
            request.hints.sabrFirst != true
}

/**
 * QuickJS 预处理 Player 脚本的磁盘持久化缓存：
 * 对接 YouTubeCipherService.setPreprocessedPlayerCache，避免每次冷启动重新拉取数 MB 的 base.js 并耗时预处理。
 */
internal class PreprocessedPlayerDiskCache(
    private val cacheDir: File,
    private val maxEntries: Int = 6,
) {
    fun read(playerUrl: String): String? =
        runCatching {
            val file = fileForUrl(playerUrl)
            if (!file.isFile) return@runCatching null
            file.setLastModified(System.currentTimeMillis())
            file.readText(Charsets.UTF_8).takeIf { it.isNotBlank() }
        }.getOrNull()

    fun write(
        playerUrl: String,
        preprocessedCode: String?,
    ) {
        if (preprocessedCode.isNullOrBlank()) {
            evict(playerUrl)
            return
        }
        runCatching {
            if (!cacheDir.exists()) {
                cacheDir.mkdirs()
            }
            val file = fileForUrl(playerUrl)
            val tmpFile = File(cacheDir, "${file.name}.tmp")
            tmpFile.writeText(preprocessedCode, Charsets.UTF_8)
            if (file.exists()) {
                file.delete()
            }
            tmpFile.renameTo(file)
            trimIfNeeded()
        }
    }

    fun hasAnyCachedPlayer(): Boolean =
        runCatching {
            cacheDir.isDirectory &&
                cacheDir.listFiles()?.any { it.isFile && it.name.endsWith(".js") && it.length() > 0L } == true
        }.getOrDefault(false)

    fun evict(playerUrl: String) {
        runCatching {
            fileForUrl(playerUrl).delete()
        }
    }

    private fun trimIfNeeded() {
        val files =
            cacheDir
                .listFiles { file -> file.isFile && file.name.endsWith(".js") }
                ?.sortedByDescending { it.lastModified() }
                ?: return
        if (files.size > maxEntries) {
            files.drop(maxEntries).forEach { it.delete() }
        }
    }

    private fun fileForUrl(playerUrl: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(playerUrl.toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }.take(32)
        return File(cacheDir, "$hex.js")
    }
}
