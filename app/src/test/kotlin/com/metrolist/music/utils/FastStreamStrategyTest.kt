package com.metrolist.music.utils

import com.metrolist.innertubex.extraction.ContentHints
import com.metrolist.innertubex.extraction.strategy.ClientSelectionRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class FastStreamStrategyTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun tracker_boostsFastClientAndPenalizesFailures() {
        var now = 1_000_000L
        val tracker = AdaptiveClientHealthTracker(nowMs = { now })

        tracker.recordSuccess("VISIONOS", latencyMs = 220L)
        assertTrue(tracker.scoreAdjustment("VISIONOS") > 0)

        tracker.recordFailure("WEB_REMIX")
        tracker.recordFailure("WEB_REMIX")
        val penalized = tracker.scoreAdjustment("WEB_REMIX")
        assertTrue("连续失败应显著降低权重，实际为 $penalized", penalized < -500)

        // 超过 3 分钟衰减窗口后惩罚释放
        now += 4 * 60 * 1000L
        assertTrue(tracker.scoreAdjustment("WEB_REMIX") >= 0)

        tracker.clear()
        assertEquals(0, tracker.scoreAdjustment("VISIONOS"))
    }

    @Test
    fun strategy_prioritizesDirectNoPoTokenClientOnStandardPlayback() {
        val tracker = AdaptiveClientHealthTracker()
        val strategy = FastClientFallbackStrategy(healthTracker = tracker, hasPrewarmedCipherCache = { false })

        val result =
            strategy.selectClients(
                ClientSelectionRequest(
                    hints = ContentHints(),
                    authenticated = false,
                    javaScriptRuntimeAvailable = false,
                ),
            )

        val top = result.candidates.firstOrNull()
        assertNotNull("应至少返回一个候选客户端", top)
        val topClient = top!!.client
        assertFalse("常规点播快路径首选项不应强制依赖 PoToken: ${topClient.clientName}", topClient.requirePoToken)
        assertFalse("常规点播快路径首选项不应依赖 WebPoToken: ${topClient.clientName}", topClient.useWebPoTokens)
        assertFalse("常规点播快路径首选项不应强制走 SABR: ${topClient.clientName}", topClient.useSabr)
    }

    @Test
    fun strategy_rescoresWhenFastestClientStartsFailing() {
        val tracker = AdaptiveClientHealthTracker()
        val strategy = FastClientFallbackStrategy(healthTracker = tracker)

        val initialFirst =
            strategy
                .selectClients(ClientSelectionRequest(hints = ContentHints(), authenticated = false))
                .candidates
                .first()
                .client
                .clientName

        repeat(4) { tracker.recordFailure(initialFirst) }
        val reranked =
            strategy
                .selectClients(ClientSelectionRequest(hints = ContentHints(), authenticated = false))
                .candidates
        val nextFirst = reranked.first().client.clientName

        assertTrue("连续失败后应优先切换其他健康客户端（原 $initialFirst，现 $nextFirst）", nextFirst != initialFirst)
    }

    @Test
    fun strategy_respectsExplicitClientOverride() {
        val tracker = AdaptiveClientHealthTracker()
        val strategy = FastClientFallbackStrategy(healthTracker = tracker)
        val request =
            ClientSelectionRequest(
                hints = ContentHints(playbackClientOverrideId = "WEB_REMIX"),
                authenticated = false,
            )

        val result = strategy.selectClients(request)
        assertFalse(result.candidates.isEmpty())
        assertEquals("WEB_REMIX", result.candidates.first().client.clientName)
    }

    @Test
    fun preprocessedDiskCache_roundTripsAndEvictsOldestEntries() {
        val cacheDir = File(tempFolder.root, "cipher_cache")
        val cache = PreprocessedPlayerDiskCache(cacheDir = cacheDir, maxEntries = 2)

        assertFalse(cache.hasAnyCachedPlayer())
        assertNull(cache.read("https://youtube.com/s/player/v1/base.js"))

        cache.write("https://youtube.com/s/player/v1/base.js", "code-v1")
        cacheDir.listFiles()?.forEach { it.setLastModified(1_000L) }
        cache.write("https://youtube.com/s/player/v2/base.js", "code-v2")
        cacheDir
            .listFiles()
            ?.firstOrNull { it.readText() == "code-v2" }
            ?.setLastModified(2_000L)
        cache.write("https://youtube.com/s/player/v3/base.js", "code-v3")
        cacheDir
            .listFiles()
            ?.firstOrNull { it.readText() == "code-v3" }
            ?.setLastModified(3_000L)

        assertTrue(cache.hasAnyCachedPlayer())
        assertEquals("code-v2", cache.read("https://youtube.com/s/player/v2/base.js"))
        assertEquals("code-v3", cache.read("https://youtube.com/s/player/v3/base.js"))
        assertNull("超出 maxEntries 后最早写入的条目应被淘汰", cache.read("https://youtube.com/s/player/v1/base.js"))
    }

    @Test
    fun singleFlight_deduplicatesConcurrentCallsForSameKey() =
        runBlocking {
            val singleFlight = CoroutineSingleFlight<String, String>(this)
            val executions = AtomicInteger(0)
            val gate = CompletableDeferred<Unit>()

            val jobs =
                (1..8).map {
                    async {
                        singleFlight.run("song-1") {
                            executions.incrementAndGet()
                            gate.await()
                            "stream-ok"
                        }
                    }
                }

            // 确保首批协程已挂起在同一单飞任务上
            kotlinx.coroutines.yield()
            assertTrue(singleFlight.isInFlight("song-1"))
            gate.complete(Unit)

            val results = jobs.awaitAll()
            assertEquals(1, executions.get())
            assertTrue(results.all { it == "stream-ok" })
            assertFalse(singleFlight.isInFlight("song-1"))
        }
}
