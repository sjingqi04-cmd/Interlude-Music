/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.api

import com.metrolist.music.constants.OpenRouterDefaultBaseUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import okhttp3.OkHttpClient
import timber.log.Timber
import java.util.concurrent.TimeUnit

object OpenRouterStreamingService {
    private val client =
        OkHttpClient
            .Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()

    fun streamTranslation(
        text: String,
        targetLanguage: String,
        apiKey: String,
        baseUrl: String,
        model: String,
        mode: String,
        customSystemPrompt: String = "",
    ): Flow<StreamChunk> =
        flow {
            if (text.isBlank()) {
                emit(StreamChunk.Error("Input text is empty"))
                return@flow
            }

            try {
                val resolvedUrl = baseUrl.ifBlank { OpenRouterDefaultBaseUrl }
                val anthropic = isAnthropicEndpoint(resolvedUrl)
                var body =
                    buildTranslationRequest(
                        text = text,
                        targetLanguage = targetLanguage,
                        model = model,
                        mode = mode,
                        customSystemPrompt = customSystemPrompt,
                        baseUrl = resolvedUrl,
                        stream = true,
                    )
                var retriedWithoutResponseFormat = false

                while (true) {
                    val request = buildTranslationHttpRequest(resolvedUrl, apiKey, body)
                    var shouldRetryPlainJson = false

                    client.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) {
                            val responseText = response.body.string()
                            val error = apiErrorMessage(responseText, response.code, response.message)
                            if (
                                !anthropic &&
                                !retriedWithoutResponseFormat &&
                                shouldFallbackFromStructuredFormat(response.code, error, body)
                            ) {
                                retriedWithoutResponseFormat = true
                                body = stripStructuredResponseFormat(body)
                                shouldRetryPlainJson = true
                                return@use
                            }
                            emit(StreamChunk.Error("Translation failed: $error"))
                            return@flow
                        }

                        val content = StringBuilder()
                        response.body.byteStream().bufferedReader().use { reader ->
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (!line.startsWith("data:")) continue
                                val data = line.removePrefix("data:").trim()
                                if (data == "[DONE]") break

                                val eventType = extractStreamEventType(data)
                                if (eventType == "message_stop") break
                                if (eventType == "error") {
                                    emit(StreamChunk.Error(apiErrorMessage(data, 500, "Stream error")))
                                    return@flow
                                }

                                extractStreamDelta(data, resolvedUrl)?.let { chunk ->
                                    content.append(chunk)
                                    emit(StreamChunk.Content(chunk))
                                }
                            }
                        }

                        parseTranslationContent(content.toString(), text.lines().size)
                            .onSuccess { emit(StreamChunk.Complete(it)) }
                            .onFailure { emit(StreamChunk.Error(it.message ?: "Parsing failed")) }
                    }

                    if (!shouldRetryPlainJson) break
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Timber.e(error, "Streaming translation failed")
                emit(StreamChunk.Error(error.message ?: "Unknown error"))
            }
        }.flowOn(Dispatchers.IO)

    sealed interface StreamChunk {
        data class Content(
            val text: String,
        ) : StreamChunk

        data class Complete(
            val translatedLines: List<String>,
        ) : StreamChunk

        data class Error(
            val message: String,
        ) : StreamChunk
    }
}
