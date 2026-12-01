/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.api

import com.metrolist.music.constants.OpenRouterDefaultBaseUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

private val translationJson = Json { ignoreUnknownKeys = true }

object OpenRouterService {
    private val client =
        OkHttpClient
            .Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    internal val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    suspend fun translate(
        text: String,
        targetLanguage: String,
        apiKey: String,
        baseUrl: String,
        model: String,
        mode: String,
        maxRetries: Int = 3,
        customSystemPrompt: String = "",
    ): Result<List<String>> =
        withContext(Dispatchers.IO) {
            if (text.isBlank()) return@withContext Result.failure(Exception("Input text is empty"))

            val resolvedUrl = baseUrl.ifBlank { OpenRouterDefaultBaseUrl }
            val anthropic = isAnthropicEndpoint(resolvedUrl)

            repeat(maxRetries) { attempt ->
                try {
                    var body =
                        buildTranslationRequest(
                            text = text,
                            targetLanguage = targetLanguage,
                            model = model,
                            mode = mode,
                            customSystemPrompt = customSystemPrompt,
                            baseUrl = resolvedUrl,
                        )
                    var retriedWithoutResponseFormat = false

                    while (true) {
                        val request = buildTranslationHttpRequest(resolvedUrl, apiKey, body)
                        var retryPlainJson = false

                        val result =
                            client.newCall(request).execute().use { response ->
                                val responseBody = response.body.string()
                                if (!response.isSuccessful) {
                                    val error = apiErrorMessage(responseBody, response.code, response.message)
                                    // 部分 OpenAI 兼容或自定义端点不支持 strict json_schema，遇到 400 时自动降级去掉 response_format 重试一次
                                    if (
                                        !anthropic &&
                                        !retriedWithoutResponseFormat &&
                                        shouldFallbackFromStructuredFormat(response.code, error, body)
                                    ) {
                                        retriedWithoutResponseFormat = true
                                        body = stripStructuredResponseFormat(body)
                                        retryPlainJson = true
                                        return@use null
                                    }
                                    if (response.code >= 500) throw Exception(error)
                                    return@use Result.failure(Exception("Translation failed: $error"))
                                }

                                val content = extractAssistantContent(responseBody.orEmpty(), resolvedUrl)
                                return@use parseTranslationContent(content, text.lines().size)
                            }

                        if (!retryPlainJson && result != null) {
                            return@withContext result
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (attempt == maxRetries - 1) return@withContext Result.failure(error)
                    delay(1000L * (attempt + 1))
                }
            }

            Result.failure(Exception("Max retries exceeded"))
        }
}

internal fun isAnthropicEndpoint(baseUrl: String): Boolean {
    val normalized = baseUrl.trim().lowercase().trimEnd('/')
    return "api.anthropic.com" in normalized || normalized.endsWith("/v1/messages")
}

internal fun buildTranslationHttpRequest(
    baseUrl: String,
    apiKey: String,
    body: JsonObject,
): Request {
    val resolvedUrl = baseUrl.ifBlank { OpenRouterDefaultBaseUrl }
    val trimmedKey = apiKey.trim()
    return Request
        .Builder()
        .url(resolvedUrl)
        .apply {
            if (isAnthropicEndpoint(resolvedUrl)) {
                if (trimmedKey.isNotEmpty()) addHeader("x-api-key", trimmedKey)
                addHeader("anthropic-version", "2023-06-01")
            } else {
                if (trimmedKey.isNotEmpty()) addHeader("Authorization", "Bearer $trimmedKey")
                if (resolvedUrl.contains("openrouter.ai", ignoreCase = true)) {
                    addHeader("HTTP-Referer", "https://github.com/MetrolistGroup/Metrolist")
                    addHeader("X-Title", "Interlude")
                }
            }
        }.addHeader("Content-Type", "application/json")
        .post(body.toString().toRequestBody(OpenRouterService.jsonMediaType))
        .build()
}

internal fun shouldFallbackFromStructuredFormat(
    statusCode: Int,
    errorMessage: String,
    body: JsonObject,
): Boolean {
    if (statusCode != 400 && statusCode != 422) return false
    if (!body.containsKey("response_format")) return false
    val lower = errorMessage.lowercase()
    return "response_format" in lower || "json_schema" in lower || "structured" in lower || "schema" in lower
}

internal fun stripStructuredResponseFormat(body: JsonObject): JsonObject =
    buildJsonObject {
        body.forEach { (key, value) ->
            if (key != "response_format" && key != "provider") {
                put(key, value)
            }
        }
    }

internal fun extractAssistantContent(
    responseBody: String,
    baseUrl: String,
): String =
    runCatching {
        val root = translationJson.parseToJsonElement(responseBody).jsonObject
        if (isAnthropicEndpoint(baseUrl)) {
            root["content"]
                ?.jsonArray
                ?.mapNotNull { block ->
                    val obj = block.jsonObject
                    if (obj["type"]?.jsonPrimitive?.contentOrNull == "text" || obj.containsKey("text")) {
                        obj["text"]?.jsonPrimitive?.contentOrNull
                    } else {
                        null
                    }
                }?.joinToString("")
                .orEmpty()
        } else {
            root["choices"]
                ?.jsonArray
                ?.getOrNull(0)
                ?.jsonObject
                ?.get("message")
                ?.jsonObject
                ?.get("content")
                ?.jsonPrimitive
                ?.contentOrNull
                .orEmpty()
        }
    }.getOrDefault("")

internal fun extractStreamDelta(
    data: String,
    baseUrl: String,
): String? =
    runCatching {
        val root = translationJson.parseToJsonElement(data).jsonObject
        if (isAnthropicEndpoint(baseUrl)) {
            if (root["type"]?.jsonPrimitive?.contentOrNull == "content_block_delta") {
                root["delta"]?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
            } else {
                null
            }
        } else {
            root["choices"]
                ?.jsonArray
                ?.getOrNull(0)
                ?.jsonObject
                ?.get("delta")
                ?.jsonObject
                ?.get("content")
                ?.jsonPrimitive
                ?.contentOrNull
        }
    }.getOrNull()

internal fun extractStreamEventType(data: String): String? =
    runCatching {
        translationJson.parseToJsonElement(data).jsonObject["type"]?.jsonPrimitive?.contentOrNull
    }.getOrNull()

internal fun buildTranslationRequest(
    text: String,
    targetLanguage: String,
    model: String,
    mode: String,
    customSystemPrompt: String,
    baseUrl: String = OpenRouterDefaultBaseUrl,
    stream: Boolean = false,
): JsonObject {
    val lineCount = text.lines().size
    val systemPrompt =
        customSystemPrompt.takeIf(String::isNotBlank)?.replace("{lineCount}", lineCount.toString())
            ?: """You are a precise lyrics translation assistant. Your output must ALWAYS be a valid JSON object of the form {"lines": ["line1", "line2", "line3"]}.

CRITICAL RULES:
1. Output ONLY the JSON object: {"lines": ["line1", "line2", "line3"]}
2. NO explanations, NO questions, NO additional text
3. Each input line maps to exactly one entry in the "lines" array
4. Preserve empty lines as empty strings ""
5. The "lines" array must contain EXACTLY $lineCount items
6. If uncertain, provide best approximation but maintain line count"""
    val userPrompt =
        when (mode) {
            "Romanized" -> {
                """Romanize/transliterate the following $lineCount lines into simple Latin script using ONLY basic English letters (a-z, A-Z).

CRITICAL REQUIREMENTS:
- Use ONLY simple ASCII characters (a-z, A-Z, 0-9, basic punctuation)
- NO special characters like ā, ī, ū, ñ, ç, etc.
- NO diacritics or accent marks
- If text is already in Latin script, return it UNCHANGED
- For non-Latin scripts (Hindi, Chinese, Japanese, Korean, Cyrillic, etc.), provide simple romanization
- DO NOT translate meaning, only convert script to simple English letters
- Keep all punctuation and formatting
- Preserve line-by-line structure exactly

Examples of correct simple romanization:
- Sanskrit/Hindi "आ" → "aa" (not "ā")
- Japanese "東京" → "toukyou" or "tokyo" (not "tōkyō")
- Korean "서울" → "seoul" (not "sŏul")

Input ($lineCount lines):
$text

Output MUST be a JSON object {"lines": [...]} with EXACTLY $lineCount strings using ONLY simple ASCII characters."""
            }

            "Transcribed" -> {
                """Transcribe/transliterate the following $lineCount lines phonetically into $targetLanguage script.

CRITICAL REQUIREMENTS:
- Convert the SOUND/PRONUNCIATION of the original text into $targetLanguage script
- DO NOT translate the meaning - only represent how the original words SOUND
- Use the native script of $targetLanguage (e.g., Devanagari for Hindi, Hangul for Korean, etc.)
- Preserve the original pronunciation as closely as possible in the target script
- Keep punctuation and formatting
- Preserve line-by-line structure exactly
- If text is already in $targetLanguage script, return it UNCHANGED

Examples:
- Japanese "こんにちは" to Hindi → "कोन्निचिवा" (phonetic, not translation)
- English "Hello" to Hindi → "हेलो" (phonetic)
- Korean "안녕하세요" to Hindi → "अन्न्योंग हासेयो" (phonetic)

Input ($lineCount lines):
$text

Output MUST be a JSON object {"lines": [...]} with EXACTLY $lineCount strings in $targetLanguage script."""
            }

            else -> {
                """Translate the following $lineCount lines to $targetLanguage.

IMPORTANT:
- Provide natural, accurate translation
- Maintain poetic flow and meaning
- Keep punctuation appropriate for target language
- Preserve line-by-line structure exactly
- For song lyrics, prioritize singability

Input ($lineCount lines):
$text

Output MUST be a JSON object {"lines": [...]} with EXACTLY $lineCount strings."""
            }
        }

    val anthropic = isAnthropicEndpoint(baseUrl)
    val resolvedMaxTokens = (lineCount * 100).coerceAtLeast(512)

    return buildJsonObject {
        if (anthropic) {
            // Anthropic Messages API 将 system prompt 作为顶层字段传递，且不支持 OpenAI response_format
            put("system", systemPrompt)
            put(
                "messages",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("role", "user")
                            put("content", userPrompt)
                        },
                    )
                },
            )
            if (model.isNotBlank()) put("model", model)
            put("temperature", 0.3)
            put("max_tokens", resolvedMaxTokens)
            if (stream) put("stream", true)
            return@buildJsonObject
        }

        put(
            "messages",
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("role", "system")
                        put("content", systemPrompt)
                    },
                )
                add(
                    buildJsonObject {
                        put("role", "user")
                        put("content", userPrompt)
                    },
                )
            },
        )
        if (model.isNotBlank()) put("model", model)
        put("temperature", 0.3)
        put("max_tokens", resolvedMaxTokens)
        put(
            "response_format",
            buildJsonObject {
                put("type", "json_schema")
                put(
                    "json_schema",
                    buildJsonObject {
                        put("name", "translated_lyrics")
                        put("strict", true)
                        put(
                            "schema",
                            buildJsonObject {
                                put("type", "object")
                                put(
                                    "properties",
                                    buildJsonObject {
                                        put(
                                            "lines",
                                            buildJsonObject {
                                                put("type", "array")
                                                put(
                                                    "description",
                                                    "Translated lines, one per input line, empty lines preserved as empty strings",
                                                )
                                                put(
                                                    "items",
                                                    buildJsonObject {
                                                        put("type", "string")
                                                    },
                                                )
                                            },
                                        )
                                    },
                                )
                                put(
                                    "required",
                                    buildJsonArray {
                                        add("lines")
                                    },
                                )
                                put("additionalProperties", false)
                            },
                        )
                    },
                )
            },
        )
        // OpenRouter-only routing preference; fail instead of silently degrading to
        // unvalidated JSON on endpoints without structured-output support
        if (baseUrl.contains("openrouter.ai")) {
            put(
                "provider",
                buildJsonObject {
                    put("require_parameters", true)
                },
            )
        }
        if (stream) put("stream", true)
    }
}

internal fun parseTranslationContent(
    content: String,
    expectedLineCount: Int,
): Result<List<String>> =
    runCatching {
        val cleaned = content.replace("```json", "").replace("```", "").trim()
        val bracketed =
            cleaned
                .substringAfter('[', "")
                .substringBeforeLast(']', "")
                .takeIf(String::isNotEmpty)
                ?.let { "[$it]" }
        val translatedLines =
            sequenceOf(content.trim(), cleaned, bracketed)
                .filterNotNull()
                .mapNotNull { candidate ->
                    runCatching { extractLines(translationJson.parseToJsonElement(candidate)) }.getOrNull()
                }.firstOrNull()
                ?: cleaned
                    .lines()
                    .filter(String::isNotBlank)
                    .map { it.trim().removeSurrounding("\"").removeSurrounding("'") }
                    .takeIf(List<String>::isNotEmpty)
                ?: error("Failed to parse translation")

        translatedLines.take(expectedLineCount) + List((expectedLineCount - translatedLines.size).coerceAtLeast(0)) { "" }
    }

private fun extractLines(element: JsonElement): List<String>? =
    when (element) {
        // structured-output schema shape
        is JsonObject -> (element["lines"] as? JsonArray)?.map { it.jsonPrimitive.content }
        // legacy lenient path: bare arrays from models/providers that ignore the schema
        is JsonArray -> element.map { it.jsonPrimitive.content }
        else -> null
    }

internal fun apiErrorMessage(
    body: String?,
    code: Int,
    message: String,
): String =
    runCatching {
        translationJson
            .parseToJsonElement(body.orEmpty())
            .jsonObject["error"]
            ?.jsonObject
            ?.get("message")
            ?.jsonPrimitive
            ?.contentOrNull
    }.getOrNull()
        .takeUnless { it.isNullOrBlank() }
        ?: "HTTP $code: $message"
