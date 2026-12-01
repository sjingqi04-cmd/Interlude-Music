package com.metrolist.music.api

import com.metrolist.music.lyrics.LocalPronunciationEngine
import com.metrolist.music.utils.SharedHttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * Built-in free lyrics translator & local pronunciation helper.
 *
 * 1. 当模式为 "Transcribed"（发音/转录）时，优先走本地 [LocalPronunciationEngine] 毫秒级生成音译/拼音/罗马音，彻底免除网络 RTT；
 * 2. 当模式为 "Literal"（常规翻译）时，使用多行批量合包请求替代原先逐行串行 HTTP 调用，
 *    将整首歌的数十次网络往返压缩至 1~2 次请求并复用全局共享 [SharedHttpClient] 连接池。
 */
object FreeTranslationService {
    private val client: OkHttpClient
        get() = SharedHttpClient.streamClient()

    private val cache = ConcurrentHashMap<String, String>()
    private val requestLimit = Semaphore(4)

    private val CJK = Regex("[\u4E00-\u9FFF\u3400-\u4DBF]")
    private val KANA = Regex("[\u3040-\u309F\u30A0-\u30FF]")
    private val HANGUL = Regex("[\uAC00-\uD7AF\u1100-\u11FF]")
    private val CYRILLIC = Regex("[\u0400-\u04FF]")

    private const val MAX_BATCH_LINES = 24
    private const val MAX_BATCH_CHARS = 1_500

    suspend fun translate(
        text: String,
        targetLanguage: String,
        mode: String = "Literal",
    ): Result<List<String>> =
        withContext(Dispatchers.IO) {
            val lines = text.lines()
            if (lines.all { it.isBlank() }) {
                return@withContext Result.failure(Exception("No lyrics to translate"))
            }

            if (mode == "Transcribed") {
                val transcribed = LocalPronunciationEngine.transcribeLines(lines, targetLanguage)
                return@withContext Result.success(transcribed)
            }

            val target = normalizeTarget(targetLanguage)
            val uniqueLines = lines.filter { it.isNotBlank() }.distinct()
            val translatedByLine = ConcurrentHashMap<String, String>(uniqueLines.size)
            val missingLines = mutableListOf<String>()

            uniqueLines.forEach { line ->
                val cached = cache["$target|$line"]
                if (cached != null) {
                    translatedByLine[line] = cached
                } else {
                    missingLines.add(line)
                }
            }

            try {
                if (missingLines.isNotEmpty()) {
                    val batches = chunkLinesForBatching(missingLines)
                    coroutineScope {
                        batches
                            .map { batch ->
                                async {
                                    requestLimit.withPermit {
                                        translateBatchWithFallback(batch, target, translatedByLine)
                                    }
                                }
                            }.awaitAll()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Free batch translation failed")
                return@withContext Result.failure(e)
            }

            val result =
                lines.map { line ->
                    if (line.isBlank()) "" else (translatedByLine[line] ?: line)
                }
            if (uniqueLines.isNotEmpty() && uniqueLines.all { translatedByLine[it].isNullOrBlank() }) {
                Result.failure(Exception("Free translation failed for all lines"))
            } else {
                Result.success(result)
            }
        }

    private fun chunkLinesForBatching(lines: List<String>): List<List<String>> {
        val batches = mutableListOf<List<String>>()
        var current = mutableListOf<String>()
        var currentChars = 0

        for (line in lines) {
            val nextLen = line.length + 1
            if (current.isNotEmpty() && (current.size >= MAX_BATCH_LINES || currentChars + nextLen > MAX_BATCH_CHARS)) {
                batches.add(current)
                current = mutableListOf()
                currentChars = 0
            }
            current.add(line)
            currentChars += nextLen
        }
        if (current.isNotEmpty()) {
            batches.add(current)
        }
        return batches
    }

    private suspend fun translateBatchWithFallback(
        batch: List<String>,
        target: String,
        output: ConcurrentHashMap<String, String>,
    ) {
        if (batch.isEmpty()) return
        if (batch.size == 1) {
            val single = batch[0]
            translateLine(single, target)?.let { translated ->
                cache["$target|$single"] = translated
                output[single] = translated
            }
            return
        }

        val joined = batch.joinToString("\n")
        val translatedJoined = tryGoogle(joined, target)
        if (translatedJoined != null) {
            val splitLines = translatedJoined.split('\n').map { it.trim() }
            if (splitLines.size == batch.size && splitLines.none { it.isBlank() }) {
                batch.forEachIndexed { idx, original ->
                    val translated = splitLines[idx]
                    cache["$target|$original"] = translated
                    output[original] = translated
                }
                return
            }
        }

        // 若单批合包出现行对齐偏差（如句子内部含断行），则安全二分降级，小块并发完事
        if (batch.size > 4) {
            val mid = batch.size / 2
            translateBatchWithFallback(batch.subList(0, mid), target, output)
            translateBatchWithFallback(batch.subList(mid, batch.size), target, output)
        } else {
            coroutineScope {
                batch
                    .map { line ->
                        async {
                            translateLine(line, target)?.let { translated ->
                                cache["$target|$line"] = translated
                                output[line] = translated
                            }
                        }
                    }.awaitAll()
            }
        }
    }

    private fun translateLine(
        line: String,
        target: String,
    ): String? {
        tryGoogle(line, target)?.let { return it }
        tryMyMemory(line, target)?.let { return it }
        return null
    }

    private fun tryMyMemory(
        line: String,
        target: String,
    ): String? =
        runCatching {
            val source = detectSource(line)
            if (source.equals(target, ignoreCase = true)) return null
            val q = URLEncoder.encode(line, "UTF-8")
            val pair = URLEncoder.encode("$source|$target", "UTF-8")
            val req =
                Request
                    .Builder()
                    .url("https://api.mymemory.translated.net/get?q=$q&langpair=$pair")
                    .header("User-Agent", "Interlude-Music/1.5")
                    .build()
            client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return null
                val body = res.body.string()
                val root = JSONObject(body)
                if (root.optInt("responseStatus", 0) != 200) return null
                val translated =
                    root
                        .optJSONObject("responseData")
                        ?.optString("translatedText")
                        ?.let(::unescapeHtml)
                        ?.trim()
                        .orEmpty()
                if (translated.isBlank()) return null
                if (translated.startsWith("MYMEMORY WARNING", ignoreCase = true)) return null
                if (translated.startsWith("PLEASE SELECT TWO DISTINCT", ignoreCase = true)) return null
                if (translated.equals(line, ignoreCase = true)) return null
                translated
            }
        }.getOrNull()

    private fun tryGoogle(
        text: String,
        target: String,
    ): String? =
        runCatching {
            val q = URLEncoder.encode(text, "UTF-8")
            val tl = URLEncoder.encode(target, "UTF-8")
            val req =
                Request
                    .Builder()
                    .url("https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=$tl&dt=t&q=$q")
                    .header("User-Agent", "Mozilla/5.0")
                    .build()
            client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return null
                val body = res.body.string()
                val outer = JSONArray(body)
                val sentences = outer.optJSONArray(0) ?: return null
                val sb = StringBuilder()
                for (i in 0 until sentences.length()) {
                    val seg = sentences.optJSONArray(i)?.optString(0).orEmpty()
                    sb.append(seg)
                }
                sb.toString().trim().takeIf { it.isNotBlank() }
            }
        }.getOrNull()

    private fun detectSource(line: String): String =
        when {
            KANA.containsMatchIn(line) -> "ja"
            HANGUL.containsMatchIn(line) -> "ko"
            CYRILLIC.containsMatchIn(line) -> "ru"
            CJK.containsMatchIn(line) -> "zh-CN"
            else -> "en"
        }

    private fun normalizeTarget(language: String): String {
        val t = language.trim()
        return when {
            t.equals("zh", ignoreCase = true) || t.equals("zh-Hans", ignoreCase = true) -> "zh-CN"
            t.equals("zh-Hant", ignoreCase = true) -> "zh-TW"
            t.equals("he", ignoreCase = true) -> "iw"
            t.contains('-') && !t.startsWith("zh", ignoreCase = true) -> t.substringBefore('-')
            t.isBlank() -> "en"
            else -> t
        }
    }

    private fun unescapeHtml(text: String): String =
        text
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
}
