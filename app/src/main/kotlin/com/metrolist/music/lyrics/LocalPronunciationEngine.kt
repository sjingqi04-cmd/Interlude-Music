/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.lyrics

import com.metrolist.music.lyrics.LyricsUtils.detectLanguage
import com.metrolist.music.lyrics.LyricsUtils.romanizeChinese
import com.metrolist.music.lyrics.LyricsUtils.romanizeCyrillic
import com.metrolist.music.lyrics.LyricsUtils.romanizeHindi
import com.metrolist.music.lyrics.LyricsUtils.romanizeJapanese
import com.metrolist.music.lyrics.LyricsUtils.romanizeKorean

/**
 * 本地极速歌词发音 / 音译引擎：
 * 负责在不依赖远程大模型和网络请求的条件下，于本地毫秒级完成多语言歌词读音标注
 * （支持日语汉字+假名罗马音/假名注音、韩语罗马音、中文拼音、西里尔字母、印地语及希腊语）。
 */
internal object LocalPronunciationEngine {
    private val supportedLocalScripts =
        listOf(
            "Japanese",
            "Korean",
            "Chinese",
            "Hindi",
            "Ukrainian",
            "Russian",
            "Serbian",
            "Bulgarian",
            "Belarusian",
            "Kyrgyz",
            "Macedonian",
        )

    private val greekMap =
        mapOf(
            'α' to "a", 'β' to "v", 'γ' to "g", 'δ' to "d", 'ε' to "e", 'ζ' to "z", 'η' to "i", 'θ' to "th",
            'ι' to "i", 'κ' to "k", 'λ' to "l", 'μ' to "m", 'ν' to "n", 'ξ' to "x", 'ο' to "o",
            'π' to "p", 'ρ' to "r", 'σ' to "s", 'ς' to "s", 'τ' to "t", 'υ' to "y", 'φ' to "f", 'χ' to "ch",
            'ψ' to "ps", 'ω' to "o", 'ά' to "a", 'έ' to "e", 'ή' to "i", 'ί' to "i", 'ό' to "o", 'ύ' to "y",
            'ώ' to "o", 'ϊ' to "i", 'ϋ' to "y", 'ΐ' to "i", 'ΰ' to "y",
        )

    /**
     * 判断整段歌词文本是否可由本地引擎完全覆盖发音转换：
     * 只要包含非拉丁目标字符集（日/韩/中/印地/西里尔/希腊）且非纯未知外文，或使用的是内置 Free 模式，均可本地瞬时完成。
     */
    fun canHandleLocally(
        lines: List<String>,
        allowPureLatinPassThrough: Boolean,
    ): Boolean {
        val hasLocalScript = lines.any { containsLocalPronounceableScript(it) }
        return hasLocalScript || allowPureLatinPassThrough
    }

    /**
     * 将给定非空歌词列表在本地极速转换为可读发音文本，保持与输入严格一一对应的行数。
     */
    suspend fun transcribeLines(
        lines: List<String>,
        targetLanguage: String,
    ): List<String> {
        if (lines.isEmpty()) return emptyList()

        // 先根据整首文本探测主导语言（处理全曲无假名的纯汉字歌名/中文/日语语境），逐行再智能细化混排句。
        val wholeText = lines.joinToString("\n")
        val songDominantLanguage = detectLanguage(wholeText, supportedLocalScripts)
        val resultCache = HashMap<String, String>(lines.size)

        return lines.map { rawLine ->
            if (rawLine.isBlank()) {
                ""
            } else {
                resultCache.getOrPut(rawLine) {
                    transcribeSingleLine(
                        line = rawLine,
                        songDominantLanguage = songDominantLanguage,
                        targetLanguage = targetLanguage,
                    )
                }
            }
        }
    }

    internal suspend fun transcribeSingleLine(
        line: String,
        songDominantLanguage: String? = null,
        targetLanguage: String = "zh-CN",
    ): String {
        if (line.isBlank()) return ""
        if (isPureAsciiOrLatin(line)) {
            // 纯拉丁字母行本身已是可读发音拼写，直接保留以保持混排歌曲中英文行的完整。
            return line
        }

        if (containsGreek(line)) {
            return transliterateGreek(line)
        }

        val lineLanguage = detectLineLanguage(line, songDominantLanguage)
        return when (lineLanguage) {
            "Japanese" -> {
                if (targetLanguage.startsWith("ja", ignoreCase = true)) {
                    // 目标就是日语时提供平假名读音注解，其它语言输出标准罗马音
                    LyricsUtils.japaneseToHiragana(line) ?: romanizeJapanese(line)
                } else {
                    romanizeJapanese(line)
                }
            }
            "Korean" -> romanizeKorean(line)
            "Chinese" -> romanizeChinese(line)
            "Hindi" -> romanizeHindi(line)
            "Ukrainian", "Russian", "Serbian", "Bulgarian", "Belarusian", "Kyrgyz", "Macedonian" ->
                romanizeCyrillic(line, lineLanguage) ?: line
            else -> line
        }
    }

    private fun detectLineLanguage(
        line: String,
        songDominantLanguage: String?,
    ): String? {
        var hasKana = false
        var hasHangul = false
        var hasHan = false
        var hasCyrillic = false
        var hasDevanagari = false

        for (ch in line) {
            when (ch.code) {
                in 0x3040..0x30FF, in 0x31F0..0x31FF -> hasKana = true
                in 0xAC00..0xD7AF, in 0x1100..0x11FF, in 0x3130..0x318F -> hasHangul = true
                in 0x4E00..0x9FFF, in 0x3400..0x4DBF -> hasHan = true
                in 0x0400..0x04FF -> hasCyrillic = true
                in 0x0900..0x097F -> hasDevanagari = true
            }
        }

        return when {
            hasKana -> "Japanese"
            hasHangul -> "Korean"
            hasDevanagari -> "Hindi"
            hasHan -> if (songDominantLanguage == "Japanese") "Japanese" else "Chinese"
            hasCyrillic -> detectLanguage(line, supportedLocalScripts) ?: "Russian"
            else -> songDominantLanguage
        }
    }

    private fun containsLocalPronounceableScript(text: String): Boolean {
        for (ch in text) {
            val code = ch.code
            if (code > 0x024F) {
                when (code) {
                    in 0x3040..0x30FF,
                    in 0x31F0..0x31FF,
                    in 0xAC00..0xD7AF,
                    in 0x1100..0x11FF,
                    in 0x3130..0x318F,
                    in 0x4E00..0x9FFF,
                    in 0x3400..0x4DBF,
                    in 0x0400..0x04FF,
                    in 0x0900..0x097F,
                    in 0x0370..0x03FF,
                    -> return true
                }
            }
        }
        return false
    }

    private fun isPureAsciiOrLatin(text: String): Boolean {
        for (ch in text) {
            val code = ch.code
            // 允许基本 ASCII 与扩展拉丁字符、常用标点与空白
            if (code > 0x024F && ch !in '\u2000'..'\u206F') {
                return false
            }
        }
        return true
    }

    private fun containsGreek(text: String): Boolean {
        for (ch in text) {
            if (ch.code in 0x0370..0x03FF) return true
        }
        return false
    }

    private fun transliterateGreek(text: String): String {
        val sb = StringBuilder(text.length * 2)
        for (ch in text) {
            val lower = ch.lowercaseChar()
            val mapped = greekMap[lower]
            if (mapped != null) {
                sb.append(if (ch.isUpperCase()) mapped.replaceFirstChar { it.uppercaseChar() } else mapped)
            } else {
                sb.append(ch)
            }
        }
        return sb.toString()
    }
}
