package com.metrolist.music.api

import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenRouterServiceTest {
    @Test
    fun `translation parsing handles fenced and short responses`() {
        assertEquals(
            listOf("uno", ""),
            parseTranslationContent("```json\n[\"uno\"]\n```", 2).getOrThrow(),
        )
    }

    @Test
    fun `translation parsing handles the structured output object shape`() {
        assertEquals(
            listOf("uno", "dos"),
            parseTranslationContent("""{"lines": ["uno", "dos"]}""", 2).getOrThrow(),
        )
    }

    @Test
    fun `request uses structured outputs with a lines schema and strict parameter routing`() {
        val request =
            buildTranslationRequest(
                text = "one\ntwo",
                targetLanguage = "Spanish",
                model = "model",
                mode = "Translated",
                customSystemPrompt = "",
            )

        val responseFormat = request.getValue("response_format").jsonObject
        assertEquals("json_schema", responseFormat.getValue("type").jsonPrimitive.content)
        val schema = responseFormat.getValue("json_schema").jsonObject.getValue("schema").jsonObject
        assertEquals("object", schema.getValue("type").jsonPrimitive.content)
        val lines = schema.getValue("properties").jsonObject.getValue("lines").jsonObject
        assertEquals("array", lines.getValue("type").jsonPrimitive.content)
        assertEquals("string", lines.getValue("items").jsonObject.getValue("type").jsonPrimitive.content)
        assertTrue(request.getValue("provider").jsonObject.getValue("require_parameters").jsonPrimitive.boolean)
    }

    @Test
    fun `openrouter-only provider routing is omitted for direct providers`() {
        val request =
            buildTranslationRequest(
                text = "one",
                targetLanguage = "Spanish",
                model = "mercury-2",
                mode = "Translated",
                customSystemPrompt = "",
                baseUrl = "https://api.inceptionlabs.ai/v1/chat/completions",
            )

        assertTrue("provider" !in request)
        assertTrue(request.containsKey("response_format"))
    }

    @Test
    fun `streaming romanization uses the romanization prompt`() {
        val request =
            buildTranslationRequest(
                text = "東京",
                targetLanguage = "English",
                model = "model",
                mode = "Romanized",
                customSystemPrompt = "",
                stream = true,
            )

        assertTrue(request.getValue("stream").jsonPrimitive.boolean)
        assertTrue(
            request
                .getValue("messages")
                .jsonArray[1]
                .jsonObject
                .getValue("content")
                .jsonPrimitive
                .content
                .startsWith("Romanize"),
        )
    }

    @Test
    fun `default system prompt encloses valid JSON example`() {
        val request =
            buildTranslationRequest(
                text = "hello",
                targetLanguage = "Chinese",
                model = "gpt-4.1-mini",
                mode = "Literal",
                customSystemPrompt = "",
            )

        val systemContent =
            request
                .getValue("messages")
                .jsonArray[0]
                .jsonObject
                .getValue("content")
                .jsonPrimitive
                .content
        assertTrue(systemContent.contains("""{"lines": ["line1", "line2", "line3"]}."""))
    }

    @Test
    fun `anthropic endpoint uses top-level system field without response_format and x-api-key header`() {
        val anthropicUrl = "https://api.anthropic.com/v1/messages"
        val body =
            buildTranslationRequest(
                text = "hello",
                targetLanguage = "Chinese",
                model = "claude-sonnet-4-20250514",
                mode = "Literal",
                customSystemPrompt = "",
                baseUrl = anthropicUrl,
                stream = true,
            )

        assertTrue(body.containsKey("system"))
        assertTrue("response_format" !in body)
        assertTrue("provider" !in body)
        assertEquals(1, body.getValue("messages").jsonArray.size)
        assertEquals("user", body.getValue("messages").jsonArray[0].jsonObject.getValue("role").jsonPrimitive.content)

        val httpRequest = buildTranslationHttpRequest(anthropicUrl, "sk-ant-test", body)
        assertEquals("sk-ant-test", httpRequest.header("x-api-key"))
        assertEquals("2023-06-01", httpRequest.header("anthropic-version"))
        assertEquals(null, httpRequest.header("Authorization"))
    }

    @Test
    fun `extracts both OpenAI and Anthropic non-streaming and streaming payloads`() {
        val anthropicUrl = "https://api.anthropic.com/v1/messages"
        val openaiUrl = "https://api.openai.com/v1/chat/completions"

        assertEquals(
            """{"lines":["你好"]}""",
            extractAssistantContent(
                """{"content":[{"type":"text","text":"{\"lines\":[\"你好\"]}"}]}""",
                anthropicUrl,
            ),
        )
        assertEquals(
            """{"lines":["你好"]}""",
            extractAssistantContent(
                """{"choices":[{"message":{"content":"{\"lines\":[\"你好\"]}"}}]}""",
                openaiUrl,
            ),
        )
        assertEquals(
            "你好",
            extractStreamDelta(
                """{"type":"content_block_delta","delta":{"type":"text_delta","text":"你好"}}""",
                anthropicUrl,
            ),
        )
        assertEquals(
            "你好",
            extractStreamDelta(
                """{"choices":[{"delta":{"content":"你好"}}]}""",
                openaiUrl,
            ),
        )
    }
}
