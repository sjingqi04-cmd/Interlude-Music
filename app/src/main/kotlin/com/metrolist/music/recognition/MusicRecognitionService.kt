/**
 * Music Recognition Feature
 *
 * This feature is based on the original MusicRecognizer project by Aleksey Saenko.
 * Original project: https://github.com/aleksey-saenko/MusicRecognizer
 *
 * Special thanks to Aleksey Saenko for the music recognition implementation.
 */

package com.metrolist.music.recognition

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Build
import android.os.SystemClock
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.metrolist.music.R
import com.metrolist.shazamkit.Shazam
import com.metrolist.shazamkit.ShazamEmptyFingerprintException
import com.metrolist.shazamkit.ShazamNetworkException
import com.metrolist.shazamkit.ShazamNoMatchException
import com.metrolist.shazamkit.models.RecognitionResult
import com.metrolist.shazamkit.models.RecognitionStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLException

/**
 * Service for recognizing music using audio fingerprinting.
 * Records audio from the microphone, generates a Shazam-compatible fingerprint,
 * and sends it to the Shazam API for recognition.
 */
object MusicRecognitionService {

    internal enum class RecognitionFailureCategory {
        NO_MATCH,
        INSUFFICIENT_AUDIO,
        TIMEOUT,
        NETWORK,
        UNKNOWN,
    }

    // Recording parameters
    private const val RECORDING_SAMPLE_RATE = 44100
    private const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
    private const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
    // 单次识曲采用 5.5s 快速首探 + 12s 全窗高精度兜底：正常清晰音源约 6s 即出歌，弱音/噪音场景自动补采至 12s
    private const val EARLY_PROBE_DURATION_MS = 5500L
    private const val RECORDING_DURATION_MS = 12000L
    private const val EARLY_PROBE_GRACE_MS = 2500L
    private const val TAG = "MusicRecognitionService"

    // Continuous listening: try the last few seconds of audio again and again until a match.
    private const val CONTINUOUS_MIN_WINDOW_MS = 5000L
    private const val CONTINUOUS_MAX_WINDOW_MS = 12000L
    private const val CONTINUOUS_ATTEMPT_INTERVAL_MS = 3000L
    private const val CONTINUOUS_TIMEOUT_MS = 45000L
    private const val CONTINUOUS_MAX_CONSECUTIVE_ERRORS = 3
    private const val BYTES_PER_MS = RECORDING_SAMPLE_RATE * 2 / 1000.0

    private val _recognitionStatus = MutableStateFlow<RecognitionStatus>(RecognitionStatus.Ready)
    val recognitionStatus: StateFlow<RecognitionStatus> = _recognitionStatus.asStateFlow()

    private val _audioLevel = MutableStateFlow(0f)

    /** Live microphone loudness in 0..1 while listening, used to animate the listening screen. */
    val audioLevel: StateFlow<Float> = _audioLevel.asStateFlow()

    /**
     * Set to true by the widget service after it has already persisted the result to the
     * database, so that [RecognitionScreen] skips the duplicate insert.
     * Reset to false by [reset].
     */
    var resultSavedExternally: Boolean = false

    /**
     * True while the floating recognizer owns the session. The full screen must then leave the
     * status alone: it is composed behind the overlay and would otherwise reset or auto-play a
     * result the user has not acted on yet.
     */
    @Volatile
    var overlayActive: Boolean = false

    @Volatile
    private var recordingStartElapsedMs: Long = 0L

    @Volatile
    private var playbackPending = false

    // Bumped by reset() so a running continuous session notices it was cancelled and stops.
    @Volatile
    private var runToken = 0

    /**
     * Returns true once per successful recognition, so the screen starts the synced playback
     * only a single time even if it is recomposed or recreated.
     */
    fun takePendingPlayback(): Boolean {
        val pending = playbackPending
        playbackPending = false
        return pending
    }

    fun hasRecordPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Start the music recognition process.
     * Records audio, generates fingerprint, and queries Shazam API.
     *
     * With [continuous] the microphone stays open and the latest audio is re-tried every few
     * seconds, finishing at the first match instead of after one fixed recording.
     */
    @SuppressLint("MissingPermission")
    suspend fun recognize(
        context: Context,
        continuous: Boolean = false,
        source: RecognitionSource = RecognitionSource.MICROPHONE,
        projection: MediaProjection? = null,
    ): RecognitionStatus = withContext(Dispatchers.IO) {
        if (!hasRecordPermission(context)) {
            Timber.tag(TAG).w("Microphone permission not granted, aborting recognition")
            return@withContext RecognitionStatus.Error(context.getString(R.string.recognition_error_permission))
        }
        if (source == RecognitionSource.PLAYBACK) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                return@withContext RecognitionStatus.Error(
                    context.getString(R.string.recognition_error_playback_unsupported),
                )
            }
            if (projection == null) {
                return@withContext RecognitionStatus.Error(
                    context.getString(R.string.recognition_error_no_projection),
                )
            }
        }

        val token = ++runToken
        _recognitionStatus.value = RecognitionStatus.Listening
        Timber.tag(TAG).d("Starting music recognition (continuous=%s, source=%s)", continuous, source)

        // 在打开录音采集瞬间同步预热 Shazam DNS/TLS/HTTP2 连接，节省后续请求握手时间
        runCatching { Shazam.prewarmConnection() }

        try {
            if (continuous) {
                return@withContext recognizeContinuously(context, source, projection, token)
            }

            return@withContext recognizeProgressive(context, source, projection, token)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            if (token != runToken) return@withContext _recognitionStatus.value
            Timber.tag(TAG).e(e, "Recognition failed with exception")
            val mapped = mapFailureToStatus(context, e)
            _recognitionStatus.value = mapped
            mapped
        }
    }

    private fun publishSuccess(
        result: RecognitionResult,
        sampleStartElapsedMs: Long,
    ) {
        playbackPending = true
        _recognitionStatus.value =
            RecognitionStatus.Success(result.copy(sampleStartElapsedMs = sampleStartElapsedMs))
    }

    internal fun classifyFailureCategory(error: Throwable?): RecognitionFailureCategory {
        var current = error
        while (current != null) {
            when (current) {
                is ShazamNoMatchException -> return RecognitionFailureCategory.NO_MATCH
                is ShazamEmptyFingerprintException -> return RecognitionFailureCategory.INSUFFICIENT_AUDIO
                is ShazamNetworkException ->
                    return when (current.kind) {
                        ShazamNetworkException.Kind.TIMEOUT -> RecognitionFailureCategory.TIMEOUT
                        ShazamNetworkException.Kind.NETWORK,
                        ShazamNetworkException.Kind.SERVER,
                        ShazamNetworkException.Kind.RATE_LIMITED,
                        -> RecognitionFailureCategory.NETWORK
                    }
                is SocketTimeoutException,
                is InterruptedIOException,
                -> return RecognitionFailureCategory.TIMEOUT
                is UnknownHostException,
                is ConnectException,
                is SSLException,
                is IOException,
                -> return RecognitionFailureCategory.NETWORK
            }
            val msg = current.message.orEmpty()
            val className = current::class.java.simpleName
            if (className.contains("Timeout", ignoreCase = true) ||
                msg.contains("timeout", ignoreCase = true)
            ) {
                return RecognitionFailureCategory.TIMEOUT
            }
            if (msg.contains("No match", ignoreCase = true)) {
                return RecognitionFailureCategory.NO_MATCH
            }
            if (msg.contains("429") ||
                msg.contains("Too many requests", ignoreCase = true) ||
                msg.contains("unavailable", ignoreCase = true)
            ) {
                return RecognitionFailureCategory.NETWORK
            }
            current = current.cause
        }
        return RecognitionFailureCategory.UNKNOWN
    }

    internal fun mapFailureToStatus(
        context: Context,
        error: Throwable?,
    ): RecognitionStatus =
        when (classifyFailureCategory(error)) {
            RecognitionFailureCategory.NO_MATCH ->
                RecognitionStatus.NoMatch(context.getString(R.string.recognition_no_match_detail))
            RecognitionFailureCategory.INSUFFICIENT_AUDIO ->
                RecognitionStatus.Error(context.getString(R.string.recognition_error_insufficient_audio))
            RecognitionFailureCategory.TIMEOUT ->
                RecognitionStatus.Error(context.getString(R.string.recognition_error_timeout))
            RecognitionFailureCategory.NETWORK ->
                RecognitionStatus.Error(context.getString(R.string.recognition_error_network))
            RecognitionFailureCategory.UNKNOWN ->
                RecognitionStatus.Error(context.getString(R.string.recognition_notification_failed))
        }

    /** Turns raw 44.1 kHz mono PCM into a fingerprint and asks Shazam what it is. */
    private suspend fun identify(
        audioData: ByteArray,
        maxRetries: Int = 3,
    ): Result<RecognitionResult> {
        return try {
            // Convert to mono if needed and resample to 16kHz
            Timber.tag(TAG).d("Resampling audio from %dHz to %dHz", RECORDING_SAMPLE_RATE, VibraSignature.REQUIRED_SAMPLE_RATE)
            val decodedAudio = DecodedAudio(
                data = audioData,
                channelCount = 1,
                sampleRate = RECORDING_SAMPLE_RATE,
                pcmEncoding = AUDIO_FORMAT
            )

            val resampledAudio = AudioResampler.resample(
                decodedAudio,
                VibraSignature.REQUIRED_SAMPLE_RATE
            ).getOrElse { error ->
                Timber.tag(TAG).e(error, "Audio resampling failed")
                return Result.failure(Exception("Failed to resample audio: ${error.message}"))
            }
            Timber.tag(TAG).d("Resampled audio: %d bytes, %d channels, %dHz", resampledAudio.data.size, resampledAudio.channelCount, resampledAudio.sampleRate)

            // Verify format
            require(
                resampledAudio.channelCount == 1 &&
                resampledAudio.sampleRate == VibraSignature.REQUIRED_SAMPLE_RATE &&
                resampledAudio.pcmEncoding == AudioFormat.ENCODING_PCM_16BIT &&
                ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN &&
                resampledAudio.data.isNotEmpty() &&
                resampledAudio.data.size % 2 == 0
            ) { "Invalid audio format for fingerprint generation" }

            // Generate fingerprint using pure Kotlin Vibra port
            val signature = try {
                VibraSignature.fromI16(resampledAudio.data)
            } catch (empty: ShazamEmptyFingerprintException) {
                return Result.failure(empty)
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Fingerprint generation failed")
                return Result.failure(Exception("Failed to generate fingerprint: ${e.message}", e))
            }

            // Send to Shazam API
            val sampleDurationMs = (resampledAudio.data.size / 2) * 1000L / VibraSignature.REQUIRED_SAMPLE_RATE
            Timber.tag(TAG).d("Fingerprint generated, sampleDurationMs=%d", sampleDurationMs)

            Shazam.recognize(signature, sampleDurationMs, maxRetries = maxRetries)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * 渐进式单次识别：先录至 5.5 秒并发起一次无阻塞快速探针；若直接命中则立刻结束录音返回结果，
     * 否则继续录满 12 秒再执行带 DoH 容灾与重试的完整样本识别。
     */
    @SuppressLint("MissingPermission")
    private suspend fun recognizeProgressive(
        context: Context,
        source: RecognitionSource,
        projection: MediaProjection?,
        token: Int,
    ): RecognitionStatus = coroutineScope {
        val bufferSize = safeAudioBufferSize()
        val audioRecord = createAudioRecord(source, projection, bufferSize)
        if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
            audioRecord.release()
            throw IllegalStateException("AudioRecord failed to initialize")
        }

        val estimatedCapacity = (RECORDING_DURATION_MS * BYTES_PER_MS).toInt().coerceAtLeast(bufferSize)
        val outputStream = ByteArrayOutputStream(estimatedCapacity)
        val buffer = ByteArray(bufferSize)
        var heardAudio = false
        var earlyJob: Job? = null
        val earlyResultRef = AtomicReference<Result<RecognitionResult>?>(null)
        var emptyReads = 0

        try {
            audioRecord.startRecording()
            val startElapsedMs = SystemClock.elapsedRealtime()
            recordingStartElapsedMs = startElapsedMs
            Timber.tag(TAG).d("AudioRecord started (progressive max %dms)", RECORDING_DURATION_MS)

            while (isActive && token == runToken) {
                val elapsedMs = SystemClock.elapsedRealtime() - startElapsedMs
                if (elapsedMs >= RECORDING_DURATION_MS) break

                val bytesRead = audioRecord.read(buffer, 0, bufferSize)
                if (bytesRead <= 0) {
                    if (++emptyReads >= 5) delay(10L)
                    continue
                }
                emptyReads = 0
                outputStream.write(buffer, 0, bytesRead)
                if (publishLevel(buffer, bytesRead) >= SILENCE_RMS_THRESHOLD) heardAudio = true

                val earlyDone = earlyResultRef.get()
                if (earlyDone?.isSuccess == true) {
                    break
                }

                if (earlyJob == null &&
                    SystemClock.elapsedRealtime() - startElapsedMs >= EARLY_PROBE_DURATION_MS &&
                    heardAudio
                ) {
                    val snapshot = outputStream.toByteArray()
                    if (!isSilentPcm(snapshot, snapshot.size)) {
                        earlyJob = launch { earlyResultRef.set(identify(snapshot, maxRetries = 1)) }
                    }
                }
            }
        } finally {
            runCatching { audioRecord.stop() }
            audioRecord.release()
            _audioLevel.value = 0f
        }

        ensureActive()
        if (token != runToken) return@coroutineScope _recognitionStatus.value

        val immediateHit = earlyResultRef.get()?.getOrNull()
        if (immediateHit != null) {
            Timber.tag(TAG).i("Progressive recognition early hit: '%s' by %s", immediateHit.title, immediateHit.artist)
            publishSuccess(immediateHit, recordingStartElapsedMs)
            return@coroutineScope _recognitionStatus.value
        }

        val fullAudio = outputStream.toByteArray()
        Timber.tag(TAG).d("Audio recording complete: %d bytes collected, heardAudio=%s", fullAudio.size, heardAudio)

        if (fullAudio.isEmpty() || !heardAudio || isSilentPcm(fullAudio, fullAudio.size)) {
            earlyJob?.cancel()
            val silentMsg =
                context.getString(
                    if (source == RecognitionSource.PLAYBACK) {
                        R.string.recognition_error_silent_capture
                    } else {
                        R.string.recognition_error_insufficient_audio
                    },
                )
            _recognitionStatus.value = RecognitionStatus.Error(silentMsg)
            return@coroutineScope _recognitionStatus.value
        }

        _recognitionStatus.value = RecognitionStatus.Processing

        if (earlyJob != null && earlyJob.isActive) {
            withTimeoutOrNull(EARLY_PROBE_GRACE_MS) { earlyJob.join() }
            val delayedHit = earlyResultRef.get()?.getOrNull()
            if (delayedHit != null) {
                if (token != runToken) return@coroutineScope _recognitionStatus.value
                publishSuccess(delayedHit, recordingStartElapsedMs)
                return@coroutineScope _recognitionStatus.value
            }
            if (earlyJob.isActive) {
                earlyJob.cancel()
            }
        }

        identify(fullAudio, maxRetries = 3).fold(
            onSuccess = { recognitionResult ->
                if (token != runToken) return@coroutineScope _recognitionStatus.value
                Timber.tag(TAG).i(
                    "Recognition successful: '%s' by %s (matchOffsetMs=%s)",
                    recognitionResult.title,
                    recognitionResult.artist,
                    recognitionResult.matchOffsetMs,
                )
                publishSuccess(recognitionResult, recordingStartElapsedMs)
            },
            onFailure = { error ->
                if (token != runToken) return@coroutineScope _recognitionStatus.value
                Timber.tag(TAG).w(error, "Recognition API returned failure: %s", error.message)
                _recognitionStatus.value = mapFailureToStatus(context, error)
            },
        )

        _recognitionStatus.value
    }

    /**
     * Keeps the microphone open and, once enough audio is buffered, re-tries the most recent
     * window every few seconds (one request at a time) until Shazam finds a match.
     * Each attempt remembers when its own window started so synced playback stays accurate.
     */
    private fun safeAudioBufferSize(): Int {
        val minSize = AudioRecord.getMinBufferSize(RECORDING_SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
        return (minSize.takeIf { it > 0 } ?: (RECORDING_SAMPLE_RATE * 2 / 4)).coerceAtLeast(4096)
    }

    @SuppressLint("MissingPermission")
    private suspend fun recognizeContinuously(
        context: Context,
        source: RecognitionSource,
        projection: MediaProjection?,
        token: Int,
    ): RecognitionStatus = coroutineScope {
        val bufferSize = safeAudioBufferSize()
        val audioRecord = createAudioRecord(source, projection, bufferSize)
        if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
            audioRecord.release()
            throw IllegalStateException("AudioRecord failed to initialize")
        }

        val ring = ByteArray((CONTINUOUS_MAX_WINDOW_MS * BYTES_PER_MS).toInt() and 1.inv())
        var writePos = 0
        var totalBytes = 0L
        val readBuffer = ByteArray(bufferSize)

        val attemptRunning = AtomicBoolean(false)
        val consecutiveErrors = AtomicInteger(0)
        val lastError = AtomicReference<Throwable?>(null)
        val winner = AtomicReference<RecognitionResult?>(null)
        val winnerStartElapsedMs = AtomicLong(0L)

        var recordStartElapsedMs = 0L
        var lastAttemptAtMs = 0L
        var heardAudio = false

        try {
            audioRecord.startRecording()
            recordStartElapsedMs = SystemClock.elapsedRealtime()
            Timber.tag(TAG).d("Continuous listening started")

            while (isActive &&
                token == runToken &&
                winner.get() == null &&
                consecutiveErrors.get() < CONTINUOUS_MAX_CONSECUTIVE_ERRORS
            ) {
                val bytesRead = audioRecord.read(readBuffer, 0, bufferSize)
                if (bytesRead <= 0) continue
                if (publishLevel(readBuffer, bytesRead) >= SILENCE_RMS_THRESHOLD) heardAudio = true

                var offset = 0
                while (offset < bytesRead) {
                    val chunk = minOf(bytesRead - offset, ring.size - writePos)
                    System.arraycopy(readBuffer, offset, ring, writePos, chunk)
                    writePos = (writePos + chunk) % ring.size
                    offset += chunk
                }
                totalBytes += bytesRead

                val elapsedMs = SystemClock.elapsedRealtime() - recordStartElapsedMs
                if (elapsedMs >= CONTINUOUS_TIMEOUT_MS) break

                val bufferedMs = (minOf(totalBytes, ring.size.toLong()) / BYTES_PER_MS).toLong()
                val attemptDue = elapsedMs - lastAttemptAtMs >= CONTINUOUS_ATTEMPT_INTERVAL_MS
                if (bufferedMs >= CONTINUOUS_MIN_WINDOW_MS && attemptDue && attemptRunning.compareAndSet(false, true)) {
                    lastAttemptAtMs = elapsedMs

                    val windowBytes = minOf(totalBytes, ring.size.toLong()).toInt() and 1.inv()
                    val window = ByteArray(windowBytes)
                    val start = ((writePos - windowBytes) % ring.size + ring.size) % ring.size
                    val firstPart = minOf(windowBytes, ring.size - start)
                    System.arraycopy(ring, start, window, 0, firstPart)
                    System.arraycopy(ring, 0, window, firstPart, windowBytes - firstPart)

                    val windowStartAudioMs = ((totalBytes - windowBytes) / BYTES_PER_MS).toLong()
                    val windowStartElapsedMs = recordStartElapsedMs + windowStartAudioMs

                    launch {
                        try {
                            identify(window, maxRetries = 2).fold(
                                onSuccess = { found ->
                                    consecutiveErrors.set(0)
                                    if (token == runToken && winner.compareAndSet(null, found)) {
                                        winnerStartElapsedMs.set(windowStartElapsedMs)
                                    }
                                },
                                onFailure = { error ->
                                    val category = classifyFailureCategory(error)
                                    if (category == RecognitionFailureCategory.NO_MATCH ||
                                        category == RecognitionFailureCategory.INSUFFICIENT_AUDIO
                                    ) {
                                        consecutiveErrors.set(0)
                                    } else {
                                        lastError.set(error)
                                        consecutiveErrors.incrementAndGet()
                                    }
                                },
                            )
                        } finally {
                            attemptRunning.set(false)
                        }
                    }
                }
            }
        } finally {
            runCatching { audioRecord.stop() }
            audioRecord.release()
            _audioLevel.value = 0f
            this.coroutineContext.cancelChildren()
        }

        ensureActive()

        val found = winner.get()
        when {
            token != runToken -> _recognitionStatus.value
            found != null -> {
                Timber.tag(TAG).i(
                    "Continuous recognition successful: '%s' by %s (matchOffsetMs=%s)",
                    found.title,
                    found.artist,
                    found.matchOffsetMs,
                )
                publishSuccess(found, winnerStartElapsedMs.get())
                _recognitionStatus.value
            }
            consecutiveErrors.get() >= CONTINUOUS_MAX_CONSECUTIVE_ERRORS -> {
                val mapped = mapFailureToStatus(context, lastError.get())
                _recognitionStatus.value = mapped
                mapped
            }
            source == RecognitionSource.PLAYBACK && !heardAudio -> {
                _recognitionStatus.value =
                    RecognitionStatus.Error(context.getString(R.string.recognition_error_silent_capture))
                _recognitionStatus.value
            }
            !heardAudio -> {
                _recognitionStatus.value =
                    RecognitionStatus.Error(context.getString(R.string.recognition_error_insufficient_audio))
                _recognitionStatus.value
            }
            else -> {
                _recognitionStatus.value =
                    RecognitionStatus.NoMatch(context.getString(R.string.recognition_no_match_detail))
                _recognitionStatus.value
            }
        }
    }

    private fun publishLevel(
        buffer: ByteArray,
        bytesRead: Int,
    ): Double {
        val rms = rmsLevel(buffer, bytesRead)
        if (bytesRead / 2 > 0) {
            _audioLevel.value = (rms * 8.0).coerceIn(0.0, 1.0).toFloat()
        }
        return rms
    }

    // recognize() rejects PLAYBACK below Q and without a projection before reaching here.
    @SuppressLint("NewApi")
    private fun createAudioRecord(
        source: RecognitionSource,
        projection: MediaProjection?,
        bufferSize: Int,
    ): AudioRecord =
        when (source) {
            RecognitionSource.MICROPHONE -> AudioRecord(
                MediaRecorder.AudioSource.MIC,
                RECORDING_SAMPLE_RATE,
                CHANNEL_CONFIG,
                AUDIO_FORMAT,
                bufferSize,
            )

            RecognitionSource.PLAYBACK -> createPlaybackCaptureRecord(
                requireNotNull(projection),
                bufferSize,
            )
        }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun createPlaybackCaptureRecord(
        projection: MediaProjection,
        bufferSize: Int,
    ): AudioRecord {
        val config =
            AudioPlaybackCaptureConfiguration
                .Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .build()
        return AudioRecord
            .Builder()
            .setAudioFormat(
                AudioFormat
                    .Builder()
                    .setEncoding(AUDIO_FORMAT)
                    .setSampleRate(RECORDING_SAMPLE_RATE)
                    .setChannelMask(CHANNEL_CONFIG)
                    .build(),
            ).setBufferSizeInBytes(bufferSize)
            .setAudioPlaybackCaptureConfig(config)
            .build()
    }

    fun reset() {
        Timber.tag(TAG).d("Recognition state reset")
        runToken++
        _recognitionStatus.value = RecognitionStatus.Ready
        _audioLevel.value = 0f
        resultSavedExternally = false
        playbackPending = false
    }
}
