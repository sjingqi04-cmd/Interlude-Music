package com.metrolist.music.playback

import com.metrolist.innertubex.extraction.ContentHints
import com.metrolist.music.constants.AudioQuality
import com.metrolist.music.db.entities.FormatEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class StreamPrebufferCoordinatorTest {
    private fun fakePayload(
        mediaId: String,
        contentLength: Long = 3_000_000L,
    ): ResolvedStreamPayload =
        ResolvedStreamPayload(
            streamUrl = "https://example.com/audio/$mediaId",
            streamHeaders = mapOf("X-Test" to mediaId),
            streamClient = "WEB_REMIX",
            streamExpiresInSeconds = 3600,
            requireBoundedRange = false,
            rangeChunkSizeBytes = 0L,
            useRangeChunks = false,
            formatEntity =
                FormatEntity(
                    id = mediaId,
                    itag = 251,
                    mimeType = "audio/webm",
                    codecs = "opus",
                    bitrate = 128_000,
                    sampleRate = 48_000,
                    contentLength = contentLength,
                    loudnessDb = -4.2,
                    perceptualLoudnessDb = null,
                    playbackUrl = null,
                ),
        )

    private fun buildCoordinator(
        urlCache: StreamUrlCache = StreamUrlCache(),
        cachedBytesByMedia: ConcurrentHashMap<String, Long> = ConcurrentHashMap(),
        localIds: Set<String> = emptySet(),
        networkAvailable: AtomicBoolean = AtomicBoolean(true),
        networkMetered: AtomicBoolean = AtomicBoolean(false),
        resolveCalls: AtomicInteger = AtomicInteger(0),
        diskWrites: CopyOnWriteArrayList<Pair<String, Long>> = CopyOnWriteArrayList(),
        invalidateDuringResolveId: String? = null,
        resolveDelayMs: Long = 0L,
    ): StreamPrebufferCoordinator =
        StreamPrebufferCoordinator(
            ioDispatcher = Dispatchers.Default,
            isLocalSongChecker = { it in localIds },
            loadStoredFormat = { null },
            saveFormat = {},
            loadSongHints = { ContentHints() },
            resolveStream = { mediaId, _, _ ->
                resolveCalls.incrementAndGet()
                if (resolveDelayMs > 0L) delay(resolveDelayMs)
                if (mediaId == invalidateDuringResolveId) {
                    urlCache.invalidate(mediaId)
                }
                fakePayload(mediaId)
            },
            isRegionCached = { mediaId, bytes ->
                (cachedBytesByMedia[mediaId] ?: 0L) >= bytes
            },
            prebufferRegionToDisk = { mediaId, _, targetBytes, _ ->
                diskWrites += mediaId to targetBytes
                cachedBytesByMedia[mediaId] = targetBytes
            },
            isNetworkAvailable = { networkAvailable.get() },
            isNetworkMetered = { networkMetered.get() },
            songUrlCache = urlCache,
        )

    @Test
    fun `queue prebuffer resolves metadata and writes first 512KB frame to disk`() =
        runBlocking {
            val cachedBytes = ConcurrentHashMap<String, Long>()
            val diskWrites = CopyOnWriteArrayList<Pair<String, Long>>()
            val resolveCalls = AtomicInteger(0)
            val coordinator =
                buildCoordinator(
                    cachedBytesByMedia = cachedBytes,
                    resolveCalls = resolveCalls,
                    diskWrites = diskWrites,
                )

            val jobs =
                coordinator.prebufferUpcoming(
                    candidates = listOf(PrebufferCandidate("s1"), PrebufferCandidate("s2")),
                    audioQuality = AudioQuality.AUTO,
                    enableSongCache = true,
                )
            jobs.joinAll()

            assertEquals(2, resolveCalls.get())
            assertEquals(2, diskWrites.size)
            assertTrue(diskWrites.contains("s1" to StreamPrebufferCoordinator.DEFAULT_QUEUE_PREBUFFER_BYTES))
            assertTrue(diskWrites.contains("s2" to StreamPrebufferCoordinator.DEFAULT_QUEUE_PREBUFFER_BYTES))
            assertNotNull(coordinator.songUrlCache["s1"])
            assertNotNull(coordinator.formatEntityCache["s2"])
            coordinator.release()
        }

    @Test
    fun `disk write skips when song cache disabled or primary player buffering`() =
        runBlocking {
            val diskWrites = CopyOnWriteArrayList<Pair<String, Long>>()
            val coordinator = buildCoordinator(diskWrites = diskWrites)

            coordinator.setPrimaryBuffering(true)
            coordinator
                .prebufferUpcoming(
                    candidates = listOf(PrebufferCandidate("s1")),
                    audioQuality = AudioQuality.AUTO,
                    enableSongCache = true,
                ).joinAll()
            assertTrue(diskWrites.isEmpty())
            assertNotNull(coordinator.songUrlCache["s1"])

            coordinator.setPrimaryBuffering(false)
            coordinator
                .prebufferUpcoming(
                    candidates = listOf(PrebufferCandidate("s2")),
                    audioQuality = AudioQuality.AUTO,
                    enableSongCache = false,
                ).joinAll()
            assertTrue(diskWrites.isEmpty())
            assertNotNull(coordinator.songUrlCache["s2"])
            coordinator.release()
        }

    @Test
    fun `idle preheat writes 256KB on unmetered wifi and downgrades on metered network`() =
        runBlocking {
            val metered = AtomicBoolean(false)
            val diskWrites = CopyOnWriteArrayList<Pair<String, Long>>()
            val resolveCalls = AtomicInteger(0)
            val coordinator =
                buildCoordinator(
                    networkMetered = metered,
                    resolveCalls = resolveCalls,
                    diskWrites = diskWrites,
                )

            coordinator
                .preheatIdleCandidates(
                    candidates = listOf(PrebufferCandidate("h1"), PrebufferCandidate("h2"), PrebufferCandidate("h3")),
                    audioQuality = AudioQuality.AUTO,
                    enableSongCache = true,
                ).joinAll()
            assertEquals(3, resolveCalls.get())
            assertEquals(3, diskWrites.size)
            assertTrue(diskWrites.all { it.second == StreamPrebufferCoordinator.DEFAULT_IDLE_PREBUFFER_BYTES })

            metered.set(true)
            diskWrites.clear()
            resolveCalls.set(0)
            coordinator
                .preheatIdleCandidates(
                    candidates = listOf(PrebufferCandidate("m1"), PrebufferCandidate("m2"), PrebufferCandidate("m3")),
                    audioQuality = AudioQuality.AUTO,
                    enableSongCache = true,
                ).joinAll()
            assertEquals(1, resolveCalls.get())
            assertTrue(diskWrites.isEmpty())
            assertNotNull(coordinator.songUrlCache["m1"])
            assertNull(coordinator.songUrlCache["m2"])
            coordinator.release()
        }

    @Test
    fun `generation mismatch during resolve aborts stale cache and disk write`() =
        runBlocking {
            val diskWrites = CopyOnWriteArrayList<Pair<String, Long>>()
            val coordinator =
                buildCoordinator(
                    diskWrites = diskWrites,
                    invalidateDuringResolveId = "stale-song",
                )

            coordinator
                .prebufferUpcoming(
                    candidates = listOf(PrebufferCandidate("stale-song")),
                    audioQuality = AudioQuality.AUTO,
                    enableSongCache = true,
                ).joinAll()

            assertNull(coordinator.songUrlCache["stale-song"])
            assertTrue(diskWrites.isEmpty())
            coordinator.release()
        }

    @Test
    fun `already fully cached track and local track skip resolution cleanly`() =
        runBlocking {
            val cachedBytes = ConcurrentHashMap(mapOf("cached-track" to 5_000_000L))
            val resolveCalls = AtomicInteger(0)
            val diskWrites = CopyOnWriteArrayList<Pair<String, Long>>()
            val coordinator =
                StreamPrebufferCoordinator(
                    ioDispatcher = Dispatchers.Default,
                    isLocalSongChecker = { it == "local-track" },
                    loadStoredFormat = { id ->
                        if (id == "cached-track") fakePayload(id, contentLength = 2_000_000L).formatEntity else null
                    },
                    saveFormat = {},
                    loadSongHints = { ContentHints() },
                    resolveStream = { id, _, _ ->
                        resolveCalls.incrementAndGet()
                        fakePayload(id)
                    },
                    isRegionCached = { id, bytes -> (cachedBytes[id] ?: 0L) >= bytes },
                    prebufferRegionToDisk = { id, _, bytes, _ -> diskWrites += id to bytes },
                    isNetworkAvailable = { true },
                    isNetworkMetered = { false },
                )

            coordinator
                .prebufferUpcoming(
                    candidates = listOf(PrebufferCandidate("local-track"), PrebufferCandidate("cached-track")),
                    audioQuality = AudioQuality.AUTO,
                    enableSongCache = true,
                ).joinAll()

            assertEquals(0, resolveCalls.get())
            assertFalse(diskWrites.isNotEmpty())
            coordinator.release()
        }
}
