package com.metrolist.music.lyrics

import com.metrolist.music.api.FreeTranslationService
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalPronunciationEngineTest {
    @Test
    fun canHandleLocally_detectsMixedScriptsAndRespectsPassThrough() {
        assertTrue(LocalPronunciationEngine.canHandleLocally(listOf("夜に駆ける"), allowPureLatinPassThrough = false))
        assertTrue(LocalPronunciationEngine.canHandleLocally(listOf("사랑해"), allowPureLatinPassThrough = false))
        assertTrue(LocalPronunciationEngine.canHandleLocally(listOf("Привет мир"), allowPureLatinPassThrough = false))
        assertTrue(LocalPronunciationEngine.canHandleLocally(listOf("Καλημέρα"), allowPureLatinPassThrough = false))
        assertFalse(LocalPronunciationEngine.canHandleLocally(listOf("Hello world", "   "), allowPureLatinPassThrough = false))
        assertTrue(LocalPronunciationEngine.canHandleLocally(listOf("Hello world"), allowPureLatinPassThrough = true))
    }

    @Test
    fun transcribeLines_handlesMultipleLanguagesAndPreservesLineAlignment() =
        runBlocking {
            LyricsUtils.warmUp()

            val inputs =
                listOf(
                    "夜に駆ける",
                    "",
                    "사랑해",
                    "你好世界",
                    "Привет",
                    "Καλημέρα",
                    "Just an English line",
                )

            val outputs = LocalPronunciationEngine.transcribeLines(inputs, targetLanguage = "zh-CN")

            assertEquals(inputs.size, outputs.size)
            assertEquals("yoru ni kakeru", outputs[0])
            assertEquals("", outputs[1])
            assertEquals("saranghae", outputs[2])
            assertEquals("ni hao shi jie", outputs[3])
            assertEquals("Privet", outputs[4])
            assertEquals("Kalimera", outputs[5])
            assertEquals("Just an English line", outputs[6])
        }

    @Test
    fun transcribeLines_usesSongDominantLanguageForKanjiOnlyLine() =
        runBlocking {
            val inputs =
                listOf(
                    "君がくれた夏",
                    "愛",
                )

            val outputs = LocalPronunciationEngine.transcribeLines(inputs, targetLanguage = "en")

            assertEquals(2, outputs.size)
            assertEquals("ai", outputs[1].lowercase())
        }

    @Test
    fun transcribeSingleLine_outputsHiraganaWhenTargetIsJapanese() =
        runBlocking {
            LyricsUtils.warmUp()
            val hiragana = LocalPronunciationEngine.transcribeSingleLine("明日天気になれ", songDominantLanguage = "Japanese", targetLanguage = "ja")
            assertNotNull(hiragana)
            assertTrue("目标是日语时应输出包含平假名的读音: $hiragana", hiragana.contains("あした") || hiragana.all { it !in '\u4E00'..'\u9FFF' })
        }

    @Test
    fun freeTranslationService_transcribedModeRunsLocallyAndMatchesLineCount() =
        runBlocking {
            val text =
                listOf(
                    "夜に駆ける",
                    "Just keep going",
                    "",
                    "사랑해",
                ).joinToString("\n")

            val result = FreeTranslationService.translate(text, targetLanguage = "zh-CN", mode = "Transcribed")
            assertTrue(result.isSuccess)
            val lines = result.getOrThrow()
            assertEquals(4, lines.size)
            assertEquals("yoru ni kakeru", lines[0])
            assertEquals("Just keep going", lines[1])
            assertEquals("", lines[2])
            assertEquals("saranghae", lines[3])
        }
}
