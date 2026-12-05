/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.playback

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.core.content.getSystemService
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.metrolist.innertubex.extraction.ContentHints
import com.metrolist.music.constants.AudioQuality
import com.metrolist.music.db.MusicDatabase
import com.metrolist.music.db.entities.FormatEntity
import com.metrolist.music.di.DownloadCache
import com.metrolist.music.di.PlayerCache
import com.metrolist.music.utils.InnerTubeXPlayer
import com.metrolist.music.utils.SharedHttpClient
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext

/** 预缓冲候选项描述，避免在无队列上下文时额外查询完整列表。 */
data class PrebufferCandidate(
    val mediaId: String,
    val isExplicit: Boolean? = null,
    val isUploaded: Boolean? = null,
)

/** 解析成功后的最小流信息视图，用于解耦底层提取与协调调度单元测试。 */
internal data class ResolvedStreamPayload(
    val streamUrl: String,
    val streamHeaders: Map<String, String>,
    val streamClient: String,
    val streamExpiresInSeconds: Int,
    val requireBoundedRange: Boolean,
    val rangeChunkSizeBytes: Long,
    val useRangeChunks: Boolean,
    val formatEntity: FormatEntity?,
)

/**
 * 协调队列与首页推荐歌曲的两级预热与首帧磁盘预缓冲：
 * 1) 先预解析播放 URL 与音轨元数据存入内存热点池与数据库；
 * 2) 若启用了歌曲缓存且主播放器未处于缓冲抢占状态，则把前 256KB-512KB 首帧预写入 [PlayerCache]；
 * 3) 当主播放器开始加载或网络变为计量连接时自动避让或降级，兼顾零延迟体感与流量安全。
 */
@Singleton
class StreamPrebufferCoordinator internal constructor(
    private val ioDispatcher: CoroutineDispatcher,
    private val isLocalSongChecker: suspend (String) -> Boolean,
    private val loadStoredFormat: suspend (String) -> FormatEntity?,
    private val saveFormat: suspend (FormatEntity) -> Unit,
    private val loadSongHints: suspend (String) -> ContentHints,
    private val resolveStream: suspend (
        mediaId: String,
        audioQuality: AudioQuality,
        contentHints: ContentHints,
    ) -> ResolvedStreamPayload?,
    private val isRegionCached: (mediaId: String, bytes: Long) -> Boolean,
    private val prebufferRegionToDisk: suspend (
        mediaId: String,
        stream: CachedStreamUrl,
        targetBytes: Long,
        shouldAbort: () -> Boolean,
    ) -> Unit,
    private val isNetworkAvailable: () -> Boolean,
    private val isNetworkMetered: () -> Boolean,
    internal val songUrlCache: StreamUrlCache = StreamUrlCache(),
    val formatEntityCache: ConcurrentHashMap<String, FormatEntity> = ConcurrentHashMap(),
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        database: MusicDatabase,
        @PlayerCache playerCache: Cache,
        @DownloadCache downloadCache: Cache,
    ) : this(
        ioDispatcher = Dispatchers.IO,
        isLocalSongChecker = { mediaId ->
            database.songEntity(mediaId)?.isLocal == true
        },
        loadStoredFormat = { mediaId ->
            database.format(mediaId).firstOrNull()
        },
        saveFormat = { entity ->
            runCatching {
                database.query { upsert(entity) }
            }
            Unit
        },
        loadSongHints = { mediaId ->
            val song = database.songEntity(mediaId)
            ContentHints(
                isExplicit = song?.explicit,
                isUploaded = song?.isUploaded,
            )
        },
        resolveStream = { mediaId, audioQuality, contentHints ->
            val connectivityManager = context.getSystemService<ConnectivityManager>()
            if (connectivityManager == null) {
                null
            } else {
                InnerTubeXPlayer
                    .playerResponseForPlayback(
                        videoId = mediaId,
                        audioQuality = audioQuality,
                        connectivityManager = connectivityManager,
                        contentHints = contentHints,
                    ).getOrNull()
                    ?.let { data ->
                        val format = data.format
                        val entity =
                            FormatEntity(
                                id = mediaId,
                                itag = format.itag,
                                mimeType = format.mimeType.substringBefore(";").trim(),
                                codecs = format.mimeType.substringAfter("codecs=", "").removeSurrounding("\"").trim(),
                                bitrate = format.bitrate,
                                sampleRate = format.audioSampleRate,
                                contentLength = format.contentLength ?: 0L,
                                loudnessDb = data.audioConfig?.loudnessDb,
                                perceptualLoudnessDb = data.audioConfig?.perceptualLoudnessDb,
                                playbackUrl = data.playbackTracking?.videostatsPlaybackUrl?.baseUrl,
                            )
                        ResolvedStreamPayload(
                            streamUrl = data.streamUrl,
                            streamHeaders = data.streamHeaders,
                            streamClient = data.streamClient,
                            streamExpiresInSeconds = data.streamExpiresInSeconds,
                            requireBoundedRange = data.requireBoundedRange,
                            rangeChunkSizeBytes = data.rangeChunkSizeBytes,
                            useRangeChunks = data.useRangeChunks,
                            formatEntity = entity,
                        )
                    }
            }
        },
        isRegionCached = { mediaId, bytes ->
            val target = bytes.coerceAtLeast(1L)
            downloadCache.isCached(mediaId, 0L, target) || playerCache.isCached(mediaId, 0L, target)
        },
        prebufferRegionToDisk = { mediaId, stream, targetBytes, shouldAbort ->
            writePrebufferBytes(
                context = context,
                playerCache = playerCache,
                mediaId = mediaId,
                stream = stream,
                targetBytes = targetBytes,
                shouldAbort = shouldAbort,
            )
        },
        isNetworkAvailable = {
            val cm = context.getSystemService<ConnectivityManager>()
            val active = cm?.activeNetwork
            val caps = active?.let { cm.getNetworkCapabilities(it) }
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        },
        isNetworkMetered = {
            val cm = context.getSystemService<ConnectivityManager>()
            cm?.isActiveNetworkMetered == true
        },
    )

    companion object {
        private const val TAG = "StreamPrebuffer"
        const val DEFAULT_QUEUE_PREBUFFER_BYTES = 512L * 1024L
        const val DEFAULT_IDLE_PREBUFFER_BYTES = 256L * 1024L
        private const val PRIMARY_BUFFERING_BACKOFF_MS = 350L
        private const val MAX_IDLE_URL_PREFETCH_ON_METERED = 1
    }

    private val supervisorJob = SupervisorJob()
    private val scope = CoroutineScope(supervisorJob + ioDispatcher)

    // 解析与写入分开限流：允许 3 路并发轻量元数据解析（与队列前瞻 3 首对齐，避免第 3 首
    // 排队等待），最多 2 路磁盘预下载避免抢占前景带宽
    private val streamResolveSemaphore = Semaphore(3)
    private val diskPrebufferSemaphore = Semaphore(2)

    private val queueInFlightJobs = ConcurrentHashMap<String, Job>()
    private val idleInFlightJobs = ConcurrentHashMap<String, Job>()
    private val primaryBuffering = AtomicBoolean(false)

    /** 更新主播放器当前是否处于缓冲期，供后台首帧写盘实时退避让路。 */
    fun setPrimaryBuffering(buffering: Boolean) {
        primaryBuffering.set(buffering)
    }

    /** 主动使某首曲目的流 URL、格式及进行中预缓冲全部失效。 */
    fun invalidateMedia(mediaId: String) {
        queueInFlightJobs.remove(mediaId)?.cancel()
        idleInFlightJobs.remove(mediaId)?.cancel()
        songUrlCache.invalidate(mediaId)
        formatEntityCache.remove(mediaId)
    }

    /** 清空全部已调度后台任务并释放作用域，服务销毁时调用。 */
    fun release() {
        queueInFlightJobs.clear()
        idleInFlightJobs.clear()
        supervisorJob.cancelChildren()
    }

    /**
     * 高优先级预热即将播放的队列歌曲：
     * - 最多同时覆盖前数首即将切换的曲目；
     * - 取消不再属于本轮近期列表的旧预缓冲任务；
     * - 将可用流地址、格式元数据和前 [prebufferBytes]（默认 512KB）首帧音频写入持久化缓存。
     */
    fun prebufferUpcoming(
        candidates: List<PrebufferCandidate>,
        audioQuality: AudioQuality,
        enableSongCache: Boolean,
        prebufferBytes: Long = DEFAULT_QUEUE_PREBUFFER_BYTES,
    ): List<Job> {
        if (candidates.isEmpty() || !isNetworkAvailable()) return emptyList()

        val activeIds = candidates.mapTo(HashSet(candidates.size)) { it.mediaId }
        // 清理已划出前瞻窗口的旧队列任务（同时保留仍在新窗口内的正在执行任务）
        queueInFlightJobs.entries.removeIf { (id, job) ->
            if (id !in activeIds) {
                job.cancel()
                true
            } else {
                false
            }
        }

        val launched = ArrayList<Job>(candidates.size)
        for (candidate in candidates) {
            val existing = queueInFlightJobs[candidate.mediaId]
            if (existing?.isActive == true) {
                launched += existing
                continue
            }
            // 同曲目提升为高优队列任务时，取消低优闲置任务
            idleInFlightJobs.remove(candidate.mediaId)?.cancel()

            val job =
                scope.launch {
                    runPrebufferPipeline(
                        candidate = candidate,
                        audioQuality = audioQuality,
                        enableSongCache = enableSongCache,
                        allowDiskPrebuffer = enableSongCache,
                        prebufferBytes = prebufferBytes,
                        yieldWhenPrimaryBuffering = true,
                    )
                }
            queueInFlightJobs[candidate.mediaId] = job
            job.invokeOnCompletion {
                queueInFlightJobs.remove(candidate.mediaId, job)
            }
            launched += job
        }
        return launched
    }

    /**
     * 低优先级预热首页展示歌曲（如「猜你喜欢」/「快速精选」前列）：
     * - 非计量网络（Wi-Fi 等）下预解析前 3 首流并写入 [prebufferBytes]（默认 256KB）首帧；
     * - 计量网络（移动流量）下最多仅预解析第 1 首流 URL，不消耗音轨字节流量。
     */
    fun preheatIdleCandidates(
        candidates: List<PrebufferCandidate>,
        audioQuality: AudioQuality,
        enableSongCache: Boolean,
        prebufferBytes: Long = DEFAULT_IDLE_PREBUFFER_BYTES,
    ): List<Job> {
        if (candidates.isEmpty() || !isNetworkAvailable()) return emptyList()
        if (primaryBuffering.get()) return emptyList()

        val metered = isNetworkMetered()
        val effectiveCandidates =
            if (metered) {
                candidates.take(MAX_IDLE_URL_PREFETCH_ON_METERED)
            } else {
                candidates
            }
        val allowDiskPrebuffer = enableSongCache && !metered

        val launched = ArrayList<Job>(effectiveCandidates.size)
        for (candidate in effectiveCandidates) {
            if (queueInFlightJobs[candidate.mediaId]?.isActive == true) continue
            val existingIdle = idleInFlightJobs[candidate.mediaId]
            if (existingIdle?.isActive == true) {
                launched += existingIdle
                continue
            }

            val job =
                scope.launch {
                    // 若刚切歌正在起播缓冲，主动让出初期网络与磁盘带宽
                    if (primaryBuffering.get()) {
                        delay(PRIMARY_BUFFERING_BACKOFF_MS)
                        if (primaryBuffering.get()) return@launch
                    }
                    runPrebufferPipeline(
                        candidate = candidate,
                        audioQuality = audioQuality,
                        enableSongCache = enableSongCache,
                        allowDiskPrebuffer = allowDiskPrebuffer,
                        prebufferBytes = prebufferBytes,
                        yieldWhenPrimaryBuffering = true,
                    )
                }
            idleInFlightJobs[candidate.mediaId] = job
            job.invokeOnCompletion {
                idleInFlightJobs.remove(candidate.mediaId, job)
            }
            launched += job
        }
        return launched
    }

    private suspend fun runPrebufferPipeline(
        candidate: PrebufferCandidate,
        audioQuality: AudioQuality,
        enableSongCache: Boolean,
        allowDiskPrebuffer: Boolean,
        prebufferBytes: Long,
        yieldWhenPrimaryBuffering: Boolean,
    ) {
        val mediaId = candidate.mediaId
        if (isLocalSongChecker(mediaId)) return

        val existingFormat = formatEntityCache[mediaId] ?: loadStoredFormat(mediaId)?.also { formatEntityCache[mediaId] = it }
        val knownLength = existingFormat?.contentLength?.takeIf { it > 0L }

        if (knownLength != null && isRegionCached(mediaId, knownLength)) {
            return
        }

        val targetHeadBytes = knownLength?.coerceAtMost(prebufferBytes)?.coerceAtLeast(1L) ?: prebufferBytes
        val headAlreadyCached = !allowDiskPrebuffer || isRegionCached(mediaId, targetHeadBytes)
        var resolvedStream = songUrlCache[mediaId]

        // 若内存流 URL 已经热命中且无需（或已经完成）首帧写盘，直接退出
        if (resolvedStream != null && headAlreadyCached) {
            return
        }

        if (resolvedStream == null) {
            resolvedStream =
                resolveAndCacheStream(
                    candidate = candidate,
                    audioQuality = audioQuality,
                    existingFormat = existingFormat,
                ) ?: return
        }

        val latestLength =
            (formatEntityCache[mediaId]?.contentLength ?: knownLength)?.takeIf { it > 0L }
        val finalTargetBytes = latestLength?.coerceAtMost(prebufferBytes)?.coerceAtLeast(1L) ?: prebufferBytes

        if (!allowDiskPrebuffer || !enableSongCache) return
        if (isRegionCached(mediaId, finalTargetBytes)) return
        if (yieldWhenPrimaryBuffering && primaryBuffering.get()) return

        try {
            diskPrebufferSemaphore.withPermit {
                if (!coroutineContext.isActive) return@withPermit
                if (yieldWhenPrimaryBuffering && primaryBuffering.get()) return@withPermit
                if (isRegionCached(mediaId, finalTargetBytes)) return@withPermit

                val latestStream = songUrlCache[mediaId] ?: resolvedStream
                val generationBeforeWrite = songUrlCache.generation(mediaId)
                prebufferRegionToDisk(
                    mediaId,
                    latestStream,
                    finalTargetBytes,
                ) {
                    (yieldWhenPrimaryBuffering && primaryBuffering.get()) ||
                        songUrlCache.generation(mediaId) != generationBeforeWrite
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Timber.tag(TAG).d(t, "Skipped or aborted disk prebuffer for mediaId=%s", mediaId)
        }
    }

    private suspend fun resolveAndCacheStream(
        candidate: PrebufferCandidate,
        audioQuality: AudioQuality,
        existingFormat: FormatEntity?,
    ): CachedStreamUrl? {
        val mediaId = candidate.mediaId
        return try {
            streamResolveSemaphore.withPermit {
                songUrlCache[mediaId]?.let { return@withPermit it }
                val cacheGeneration = songUrlCache.generation(mediaId)
                val hints =
                    if (candidate.isExplicit != null || candidate.isUploaded != null) {
                        ContentHints(
                            isExplicit = candidate.isExplicit,
                            isUploaded = candidate.isUploaded,
                        )
                    } else {
                        loadSongHints(mediaId)
                    }
                val payload = resolveStream(mediaId, audioQuality, hints) ?: return@withPermit null
                val inserted =
                    songUrlCache.put(
                        mediaId = mediaId,
                        url = payload.streamUrl,
                        requestHeaders = payload.streamHeaders,
                        clientName = payload.streamClient,
                        expiresInSeconds = payload.streamExpiresInSeconds,
                        requireBoundedRange = payload.requireBoundedRange,
                        rangeChunkSizeBytes = payload.rangeChunkSizeBytes,
                        useRangeChunks = payload.useRangeChunks,
                        expectedGeneration = cacheGeneration,
                    )
                if (!inserted) return@withPermit null

                payload.formatEntity?.let { formatEntity ->
                    val merged =
                        if (existingFormat != null && formatEntity.contentLength <= 0L) {
                            formatEntity.copy(contentLength = existingFormat.contentLength)
                        } else {
                            formatEntity
                        }
                    formatEntityCache[mediaId] = merged
                    saveFormat(merged)
                }

                songUrlCache[mediaId] ?: CachedStreamUrl(
                    url = payload.streamUrl,
                    requestHeaders = payload.streamHeaders,
                    clientName = payload.streamClient,
                    requireBoundedRange = payload.requireBoundedRange,
                    rangeChunkSizeBytes = payload.rangeChunkSizeBytes,
                    useRangeChunks = payload.useRangeChunks,
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Timber.tag(TAG).d(t, "Stream resolve prefetch failed for mediaId=%s", mediaId)
            null
        }
    }
}

private suspend fun writePrebufferBytes(
    context: Context,
    playerCache: Cache,
    mediaId: String,
    stream: CachedStreamUrl,
    targetBytes: Long,
    shouldAbort: () -> Boolean,
) {
    if (targetBytes <= 0L) return
    withContext(Dispatchers.IO) {
        val upstreamFactory =
            DefaultDataSource.Factory(
                context,
                OkHttpDataSource.Factory { request -> SharedHttpClient.streamClient().newCall(request) },
            )
        val cacheDataSource =
            CacheDataSource
                .Factory()
                .setCache(playerCache)
                .setUpstreamDataSourceFactory(upstreamFactory)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                .createDataSource()

        val dataSpec =
            DataSpec
                .Builder()
                .setUri(Uri.EMPTY)
                .setKey(mediaId)
                .setPosition(0L)
                .setLength(targetBytes)
                .build()
                .withResolvedStream(stream)

        var writer: CacheWriter? = null
        val progressListener =
            CacheWriter.ProgressListener { _, _, _ ->
                if (!coroutineContext.isActive || shouldAbort()) {
                    writer?.cancel()
                }
            }
        writer = CacheWriter(cacheDataSource, dataSpec, ByteArray(64 * 1024), progressListener)
        writer.cache()
    }
}
