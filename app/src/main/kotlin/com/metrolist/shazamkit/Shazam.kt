package com.metrolist.shazamkit

import com.metrolist.innertube.YouTube
import com.metrolist.music.utils.SharedHttpClient
import com.metrolist.shazamkit.models.RecognitionResult
import com.metrolist.shazamkit.models.ShazamRequestJson
import com.metrolist.shazamkit.models.ShazamResponseJson
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import timber.log.Timber
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.Proxy
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.random.Random

class ShazamNoMatchException(
    message: String = "No match found",
) : Exception(message)

class ShazamEmptyFingerprintException(
    message: String = "No audible audio peaks extracted",
) : Exception(message)

class ShazamNetworkException(
    val kind: Kind,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    enum class Kind {
        TIMEOUT,
        NETWORK,
        SERVER,
        RATE_LIMITED,
    }
}

object Shazam {
    private const val TAG = "ShazamApi"
    private const val SHAZAM_HOST = "amp.shazam.com"
    private const val SHAZAM_BASE_URL = "https://$SHAZAM_HOST/discovery/v5/en/US/android/-/tag"
    private const val SHAZAM_PREWARM_URL = "https://$SHAZAM_HOST/"
    private const val MIN_REQUEST_INTERVAL_MS = 500L
    private const val DEFAULT_MAX_RETRIES = 3
    private const val INITIAL_RETRY_DELAY_MS = 1000L
    private const val CACHE_DURATION_MS = 300000L

    private var lastRequestTime = 0L
    private val requestMutex = Mutex()
    private val resultCache = ConcurrentHashMap<String, CachedResult>()

    private data class ClientSignature(
        val proxy: Proxy?,
        val proxyAuth: String?,
    )

    private val clientLock = Any()

    @Volatile
    private var cachedSignature: ClientSignature? = null

    @Volatile
    private var cachedKtorClient: HttpClient? = null

    @Volatile
    private var cachedOkHttpClient: OkHttpClient? = null

    private fun ensureClients(): Pair<HttpClient, OkHttpClient> {
        val signature = ClientSignature(YouTube.proxy, YouTube.proxyAuth)
        val existingKtor = cachedKtorClient
        val existingOkHttp = cachedOkHttpClient
        if (existingKtor != null && existingOkHttp != null && cachedSignature == signature) {
            return existingKtor to existingOkHttp
        }
        return synchronized(clientLock) {
            val latestKtor = cachedKtorClient
            val latestOkHttp = cachedOkHttpClient
            if (latestKtor != null && latestOkHttp != null && cachedSignature == signature) {
                latestKtor to latestOkHttp
            } else {
                // 复用 SharedHttpClient 的连接池、HTTP/2 与 DoH 容灾解析器，同时放宽识曲读取/连接超时并跟随应用代理
                val shazamOkHttp =
                    SharedHttpClient
                        .streamClient(signature.proxy, signature.proxyAuth)
                        .newBuilder()
                        .connectTimeout(15, TimeUnit.SECONDS)
                        .readTimeout(25, TimeUnit.SECONDS)
                        .writeTimeout(20, TimeUnit.SECONDS)
                        .callTimeout(45, TimeUnit.SECONDS)
                        .build()
                val ktorClient =
                    HttpClient(OkHttp) {
                        engine {
                            preconfigured = shazamOkHttp
                        }
                        install(ContentNegotiation) {
                            json(
                                Json {
                                    isLenient = true
                                    ignoreUnknownKeys = true
                                    encodeDefaults = true
                                },
                            )
                        }
                        expectSuccess = false

                        install(HttpTimeout) {
                            connectTimeoutMillis = 15_000
                            socketTimeoutMillis = 25_000
                            requestTimeoutMillis = 40_000
                        }
                    }
                cachedOkHttpClient = shazamOkHttp
                cachedKtorClient = ktorClient
                cachedSignature = signature
                ktorClient to shazamOkHttp
            }
        }
    }

    /** 在录音启动瞬间预热 Shazam 域名 DNS 与 TLS/HTTP2 会话，消除上传识别时的冷握手等待。 */
    fun prewarmConnection() {
        val (_, okHttpClient) = ensureClients()
        SharedHttpClient.prewarmHost(SHAZAM_PREWARM_URL, okHttpClient)
    }

    private val userAgents =
        listOf(
            "Dalvik/2.1.0 (Linux; U; Android 5.0.2; VS980 4G Build/LRX22G)",
            "Dalvik/1.6.0 (Linux; U; Android 4.4.2; SM-T210 Build/KOT49H)",
            "Dalvik/2.1.0 (Linux; U; Android 5.1.1; SM-P905V Build/LMY47X)",
            "Dalvik/2.1.0 (Linux; U; Android 6.0.1; SM-G920F Build/MMB29K)",
            "Dalvik/2.1.0 (Linux; U; Android 5.0; SM-G900F Build/LRX21T)",
        )

    private val timezones =
        listOf(
            "Europe/Paris",
            "Europe/London",
            "America/New_York",
            "America/Los_Angeles",
            "Asia/Tokyo",
            "Asia/Dubai",
        )

    suspend fun recognize(
        signature: String,
        sampleDurationMs: Long,
        maxRetries: Int = DEFAULT_MAX_RETRIES,
    ): Result<RecognitionResult> {
        val cacheKey = generateCacheKey(signature)
        getCachedResult(cacheKey)?.let { return Result.success(it) }

        return try {
            Result.success(
                requestMutex.withLock {
                    getCachedResult(cacheKey)
                        ?: executeRequest(signature, sampleDurationMs, maxRetries).also {
                            cacheResult(cacheKey, it)
                        }
                },
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (exception: Exception) {
            Result.failure(exception)
        }
    }

    fun clearCache() = resultCache.clear()

    private suspend fun executeRequest(
        signature: String,
        sampleDurationMs: Long,
        maxRetries: Int,
    ): RecognitionResult =
        executeWithRetry(
            maxAttempts = maxRetries.coerceAtLeast(1),
            onRetryTransientFailure = { SharedHttpClient.markHostDegraded(SHAZAM_HOST) },
        ) {
            enforceRateLimit()
            performRecognition(signature, sampleDurationMs)
        }

    internal suspend fun executeWithRetry(
        maxAttempts: Int = DEFAULT_MAX_RETRIES,
        onRetryTransientFailure: () -> Unit = {},
        delayFn: suspend (Long) -> Unit = { delay(it) },
        block: suspend (attempt: Int) -> RecognitionResult,
    ): RecognitionResult {
        var lastException: Exception? = null

        for (attempt in 0 until maxAttempts) {
            try {
                return block(attempt).also {
                    Timber.tag(TAG).d("Request succeeded on attempt %d", attempt + 1)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (noMatch: ShazamNoMatchException) {
                throw noMatch
            } catch (e: Exception) {
                lastException = e
                val retryKind = classifyFailure(e)
                Timber.tag(TAG).w(
                    e,
                    "Request failed on attempt %d/%d (kind=%s): %s",
                    attempt + 1,
                    maxAttempts,
                    retryKind,
                    e.message,
                )

                if (retryKind != null && attempt < maxAttempts - 1) {
                    if (retryKind == ShazamNetworkException.Kind.TIMEOUT ||
                        retryKind == ShazamNetworkException.Kind.NETWORK
                    ) {
                        onRetryTransientFailure()
                    }
                    val delayTime = calculateBackoffDelay(attempt)
                    Timber.tag(TAG).d("Retrying recognition in %dms (attempt %d/%d)", delayTime, attempt + 2, maxAttempts)
                    delayFn(delayTime)
                    continue
                }

                if (retryKind != null && e !is ShazamNetworkException) {
                    throw ShazamNetworkException(retryKind, e.message ?: "Network failure", e)
                }
                throw e
            }
        }

        val finalError = lastException ?: ShazamNetworkException(ShazamNetworkException.Kind.NETWORK, "Recognition failed")
        val finalKind = classifyFailure(finalError)
        if (finalKind != null && finalError !is ShazamNetworkException) {
            throw ShazamNetworkException(finalKind, finalError.message ?: "Network failure", finalError)
        }
        throw finalError
    }

    internal fun classifyFailure(error: Throwable): ShazamNetworkException.Kind? {
        var current: Throwable? = error
        while (current != null) {
            when (current) {
                is ShazamNoMatchException,
                is ShazamEmptyFingerprintException,
                -> return null
                is ShazamNetworkException -> return current.kind
                is HttpRequestTimeoutException,
                is ConnectTimeoutException,
                is SocketTimeoutException,
                is java.net.SocketTimeoutException,
                is InterruptedIOException,
                -> return ShazamNetworkException.Kind.TIMEOUT
                is UnknownHostException,
                is ConnectException,
                is SSLException,
                is IOException,
                -> return ShazamNetworkException.Kind.NETWORK
            }
            val msg = current.message.orEmpty()
            if (msg.contains("429") || msg.contains("Too many requests", ignoreCase = true)) {
                return ShazamNetworkException.Kind.RATE_LIMITED
            }
            if (msg.contains("timeout", ignoreCase = true)) {
                return ShazamNetworkException.Kind.TIMEOUT
            }
            current = current.cause
        }
        return null
    }

    /**
     * Perform actual recognition request
     */
    private suspend fun performRecognition(
        signature: String,
        sampleDurationMs: Long,
    ): RecognitionResult {
        val timestamp = System.currentTimeMillis() / 1000
        val uuid1 = UUID.randomUUID().toString().uppercase()
        val uuid2 = UUID.randomUUID().toString()

        val request =
            ShazamRequestJson(
                geolocation =
                    ShazamRequestJson.Geolocation(
                        altitude = Random.nextDouble() * 400 + 100,
                        latitude = Random.nextDouble() * 180 - 90,
                        longitude = Random.nextDouble() * 360 - 180,
                    ),
                signature =
                    ShazamRequestJson.Signature(
                        samplems = sampleDurationMs,
                        timestamp = timestamp,
                        uri = signature,
                    ),
                timestamp = timestamp,
                timezone = timezones.random(),
            )

        val (ktorClient, _) = ensureClients()
        Timber.tag(TAG).d("Sending recognition request to Shazam API (sampleDurationMs=%d)", sampleDurationMs)
        val response =
            ktorClient.post("$SHAZAM_BASE_URL/$uuid1/$uuid2") {
                parameter("sync", "true")
                parameter("webv3", "true")
                parameter("sampling", "true")
                parameter("connected", "")
                parameter("shazamapiversion", "v3")
                parameter("sharehub", "true")
                parameter("video", "v3")
                header("User-Agent", userAgents.random())
                header("Content-Language", "en_US")
                contentType(ContentType.Application.Json)
                setBody(request)
            }

        if (!response.status.isSuccess()) {
            val statusCode = response.status.value
            Timber.tag(TAG).w("Shazam API returned HTTP %d", statusCode)
            when (statusCode) {
                429 -> throw ShazamNetworkException(ShazamNetworkException.Kind.RATE_LIMITED, "Too many requests")
                404 -> throw ShazamNoMatchException()
                in 500..599 -> throw ShazamNetworkException(ShazamNetworkException.Kind.SERVER, "HTTP $statusCode")
                else -> throw IllegalStateException("Recognition failed (HTTP $statusCode)")
            }
        }

        val shazamResponse = response.body<ShazamResponseJson>()
        Timber.tag(TAG).d("Shazam API response received, hasTrack=%s", shazamResponse.track != null)
        return shazamResponse.toRecognitionResult()
            ?: throw ShazamNoMatchException()
    }

    /**
     * Enforce minimum time between requests
     */
    private suspend fun enforceRateLimit() {
        val currentTime = System.currentTimeMillis()
        val timeSinceLastRequest = currentTime - lastRequestTime

        if (timeSinceLastRequest < MIN_REQUEST_INTERVAL_MS) {
            val delayTime = MIN_REQUEST_INTERVAL_MS - timeSinceLastRequest
            delay(delayTime)
        }

        lastRequestTime = System.currentTimeMillis()
    }

    /**
     * Calculate delay using Exponential Backoff
     */
    private fun calculateBackoffDelay(attempt: Int): Long = INITIAL_RETRY_DELAY_MS * (1 shl attempt)

    /**
     * Generate cache key
     */
    private fun generateCacheKey(signature: String): String = signature.hashCode().toString()

    /**
     * Get result from cache
     */
    private fun getCachedResult(key: String): RecognitionResult? {
        val cached = resultCache[key] ?: return null
        val currentTime = System.currentTimeMillis()

        if (currentTime - cached.timestamp > CACHE_DURATION_MS) {
            resultCache.remove(key)
            return null
        }

        return cached.result
    }

    /**
     * Cache result
     */
    private fun cacheResult(
        key: String,
        result: RecognitionResult,
    ) {
        resultCache[key] =
            CachedResult(
                timestamp = System.currentTimeMillis(),
                result = result,
            )
        Timber.tag(TAG).d("Result cached for key=%s (cache size=%d)", key, resultCache.size)

        cleanupCache()
    }

    /**
     * Cleanup expired cache entries
     */
    private fun cleanupCache() {
        if (resultCache.size < 100) return
        Timber.tag(TAG).d("Cache cleanup: %d entries, pruning expired", resultCache.size)

        val currentTime = System.currentTimeMillis()
        val iterator = resultCache.entries.iterator()

        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (currentTime - entry.value.timestamp > CACHE_DURATION_MS) {
                iterator.remove()
            }
        }
    }

    /**
     * Convert Shazam response to internal model
     */
    private fun ShazamResponseJson.toRecognitionResult(): RecognitionResult? {
        val track = this.track ?: return null

        val songSection = track.sections?.find { it?.type == "SONG" }
        val metadata = songSection?.metadata
        val album = metadata?.find { it?.title == "Album" }?.text
        val label = metadata?.find { it?.title == "Label" }?.text
        val releaseDate = metadata?.find { it?.title == "Released" }?.text

        val lyricsSection = track.sections?.find { it?.type == "LYRICS" }
        val lyrics = lyricsSection?.text

        val appleAction =
            track.hub
                ?.options
                ?.firstOrNull {
                    it?.providername?.contains("apple", ignoreCase = true) == true
                }?.actions
                ?.firstOrNull()

        val spotifyProvider =
            track.hub?.providers?.find {
                it?.caption?.contains("spotify", ignoreCase = true) == true
            }

        val youtubeAction =
            track.hub
                ?.options
                ?.find {
                    it?.type?.contains("video", ignoreCase = true) == true
                }?.actions
                ?.firstOrNull()

        val youtubeVideoId =
            youtubeAction?.uri?.let { uri ->
                uri.substringAfterLast("v=", "").takeIf { it.isNotEmpty() }
                    ?: uri.substringAfterLast("/", "").takeIf { it.isNotEmpty() && it.length == 11 }
            }

        return RecognitionResult(
            trackId = track.key ?: tagid ?: "",
            title = track.title ?: "",
            artist = track.subtitle ?: "",
            album = album,
            coverArtUrl = track.images?.coverart,
            coverArtHqUrl = track.images?.coverarthq,
            genre = track.genres?.primary,
            releaseDate = releaseDate,
            label = label,
            lyrics = lyrics,
            shazamUrl = track.url,
            appleMusicUrl = appleAction?.uri,
            spotifyUrl = spotifyProvider?.actions?.firstOrNull()?.uri,
            isrc = track.isrc,
            youtubeVideoId = youtubeVideoId,
            matchOffsetMs = matches?.firstOrNull()?.offset?.let { (it * 1000).toLong() },
        )
    }

    private data class CachedResult(
        val timestamp: Long,
        val result: RecognitionResult,
    )
}
