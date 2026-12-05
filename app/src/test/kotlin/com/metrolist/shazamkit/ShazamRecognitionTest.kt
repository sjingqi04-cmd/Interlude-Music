package com.metrolist.shazamkit

import com.metrolist.music.recognition.MusicRecognitionService
import com.metrolist.music.recognition.VibraSignature
import com.metrolist.shazamkit.models.RecognitionResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.net.ssl.SSLException
import kotlin.math.PI
import kotlin.math.sin

class ShazamRecognitionTest {
    @Test
    fun `classifyFailure distinguishes transient network failures from terminal no match`() {
        assertEquals(ShazamNetworkException.Kind.TIMEOUT, Shazam.classifyFailure(SocketTimeoutException("read timed out")))
        assertEquals(ShazamNetworkException.Kind.TIMEOUT, Shazam.classifyFailure(InterruptedIOException("timeout")))
        assertEquals(ShazamNetworkException.Kind.NETWORK, Shazam.classifyFailure(UnknownHostException("amp.shazam.com")))
        assertEquals(ShazamNetworkException.Kind.NETWORK, Shazam.classifyFailure(ConnectException("refused")))
        assertEquals(ShazamNetworkException.Kind.NETWORK, Shazam.classifyFailure(SSLException("handshake failed")))
        assertEquals(ShazamNetworkException.Kind.RATE_LIMITED, Shazam.classifyFailure(RuntimeException("Too many requests (429)")))
        assertEquals(null, Shazam.classifyFailure(ShazamNoMatchException()))
        assertEquals(null, Shazam.classifyFailure(ShazamEmptyFingerprintException()))
    }

    @Test
    fun `executeWithRetry retries transient timeout, triggers doh degradation and succeeds`() =
        runBlocking {
            var attempts = 0
            var degradedCalls = 0
            val recordedDelays = mutableListOf<Long>()
            val expected =
                RecognitionResult(
                    trackId = "12345",
                    title = "MEMORIES!",
                    artist = "347aidan",
                    album = null,
                    coverArtUrl = null,
                    coverArtHqUrl = null,
                    genre = null,
                    releaseDate = null,
                    label = null,
                    lyrics = null,
                    shazamUrl = null,
                    appleMusicUrl = null,
                    spotifyUrl = null,
                    isrc = null,
                )

            val actual =
                Shazam.executeWithRetry(
                    maxAttempts = 3,
                    onRetryTransientFailure = { degradedCalls++ },
                    delayFn = { recordedDelays.add(it) },
                ) { attempt ->
                    attempts++
                    if (attempt < 2) {
                        throw SocketTimeoutException("Socket timeout has expired")
                    }
                    expected
                }

            assertEquals(expected, actual)
            assertEquals(3, attempts)
            assertEquals(2, degradedCalls)
            assertEquals(listOf(1000L, 2000L), recordedDelays)
        }

    @Test
    fun `executeWithRetry aborts immediately on ShazamNoMatchException without retrying`() =
        runBlocking {
            var attempts = 0
            var degradedCalls = 0

            assertThrows(ShazamNoMatchException::class.java) {
                runBlocking {
                    Shazam.executeWithRetry(
                        maxAttempts = 3,
                        onRetryTransientFailure = { degradedCalls++ },
                        delayFn = {},
                    ) {
                        attempts++
                        throw ShazamNoMatchException()
                    }
                }
            }

            assertEquals(1, attempts)
            assertEquals(0, degradedCalls)
        }

    @Test
    fun `executeWithRetry wraps exhausted timeouts into ShazamNetworkException TIMEOUT`() {
        var attempts = 0
        val ex =
            assertThrows(ShazamNetworkException::class.java) {
                runBlocking {
                    Shazam.executeWithRetry(
                        maxAttempts = 3,
                        delayFn = {},
                    ) {
                        attempts++
                        throw SocketTimeoutException("timeout")
                    }
                }
            }

        assertEquals(ShazamNetworkException.Kind.TIMEOUT, ex.kind)
        assertEquals(3, attempts)
    }

    @Test
    fun `MusicRecognitionService classifies error categories cleanly`() {
        assertEquals(
            MusicRecognitionService.RecognitionFailureCategory.NO_MATCH,
            MusicRecognitionService.classifyFailureCategory(ShazamNoMatchException()),
        )
        assertEquals(
            MusicRecognitionService.RecognitionFailureCategory.INSUFFICIENT_AUDIO,
            MusicRecognitionService.classifyFailureCategory(ShazamEmptyFingerprintException()),
        )
        assertEquals(
            MusicRecognitionService.RecognitionFailureCategory.TIMEOUT,
            MusicRecognitionService.classifyFailureCategory(SocketTimeoutException("read timed out")),
        )
        assertEquals(
            MusicRecognitionService.RecognitionFailureCategory.NETWORK,
            MusicRecognitionService.classifyFailureCategory(UnknownHostException("amp.shazam.com")),
        )
        assertEquals(
            MusicRecognitionService.RecognitionFailureCategory.NETWORK,
            MusicRecognitionService.classifyFailureCategory(
                ShazamNetworkException(ShazamNetworkException.Kind.SERVER, "HTTP 503"),
            ),
        )
    }

    @Test
    fun `VibraSignature rejects silent audio with ShazamEmptyFingerprintException`() {
        // 2 秒全零静音采样 (16kHz 16-bit mono)
        val silentPcm = ByteArray(16_000 * 2 * 2)
        assertThrows(ShazamEmptyFingerprintException::class.java) {
            VibraSignature.fromI16(silentPcm)
        }
    }

    @Test
    fun `VibraSignature generates valid shazam signature from rich multi-tone pcm`() {
        // 生成 4 秒多频谐波+时变调制音频，模拟真实音乐频谱峰值
        val sampleCount = 16_000 * 4
        val buf = ByteBuffer.allocate(sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until sampleCount) {
            val t = i / 16_000.0
            val f1 = if (((t * 2).toInt() % 2) == 0) 440.0 else 587.33
            val f2 = if (((t * 3).toInt() % 2) == 0) 880.0 else 1174.66
            val sample = (0.4 * sin(2.0 * PI * f1 * t) + 0.35 * sin(2.0 * PI * f2 * t) + 0.2 * sin(2.0 * PI * 2100.0 * t)) * 22000.0
            buf.putShort(sample.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
        }

        val uri = VibraSignature.fromI16(buf.array())
        assertTrue(uri.startsWith("data:audio/vnd.shazam.sig;base64,"))
        val base64Part = uri.removePrefix("data:audio/vnd.shazam.sig;base64,")
        assertTrue(base64Part.length > 80)
    }
}
