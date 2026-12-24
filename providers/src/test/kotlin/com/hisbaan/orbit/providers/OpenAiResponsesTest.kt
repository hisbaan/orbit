package com.hisbaan.orbit.providers

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAiResponsesTest {
    private val requests = mutableListOf<JsonObject>()
    private val request = ChatRequest("model", listOf(ChatMessage.User("hi")))

    private fun transport(vararg bodies: String): OpenAiResponses {
        val engine = MockEngine { request ->
            assertEquals("https://example.test/v1/responses", request.url.toString())
            assertEquals("Bearer key", request.headers[HttpHeaders.Authorization])
            val body = bodies[requests.size]
            requests += Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            val type = if (body.startsWith("{")) "application/json" else "text/event-stream"
            respond(body, headers = headersOf(HttpHeaders.ContentType, type))
        }
        return OpenAiResponses("https://example.test/v1/", ApiKeyCredential("key"), HttpClient(engine), "low")
    }

    @Test
    fun `streams text once and ignores reasoning summaries`() = runTest {
        val api = transport(
            """
            data: {"type":"response.reasoning_summary_text.delta","delta":"thinking"}
            data: {"type":"response.output_text.delta","delta":"Hi"}
            data: {"type":"response.output_text.delta","delta":"!"}
            data: {"type":"response.completed","response":{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"Hi!"}]}]}}
            """.trimIndent(),
        )
        val chunks = mutableListOf<String>()
        assertEquals("Hi!", api.complete(request) { chunks += it }.text)
        assertEquals(listOf("Hi", "!"), chunks)
    }

    @Test
    fun `replays encrypted reasoning and calls in order with matching outputs and image`() = runTest {
        val items = """[{"type":"reasoning","encrypted_content":"opaque"},{"type":"function_call","id":"fc_1","call_id":"a","name":"read","arguments":"{}"},{"type":"function_call","call_id":"b","name":"read","arguments":"{}"}]"""
        val api = transport(
            """data: {"type":"response.completed","response":{"status":"completed","output":$items}}""",
            """{"status":"completed","output":[{"type":"message","content":[{"type":"refusal","refusal":"Sorry"}]}]}""",
        )
        val step = api.complete(request.copy(tools = listOf(ToolSpec("read", "Read", JsonObject(emptyMap())))))
        val body = requests.first()
        assertEquals("false", body["store"].toString())
        assertEquals("low", body.getValue("reasoning").jsonObject.string("effort"))
        assertEquals("""["reasoning.encrypted_content"]""", body["include"].toString())
        val tool = body.getValue("tools").jsonArray.single().jsonObject
        assertEquals("read", tool.string("name"))
        assertEquals("false", tool["strict"].toString())
        assertEquals(listOf("a", "b"), step.toolCalls.map { it.id })
        val messages = request.messages + ChatMessage.Assistant(null, step.toolCalls, step.continuation) +
            step.toolCalls.map { ChatMessage.ToolResult(it.id, "ok") } +
            ChatMessage.User("screen", listOf(ChatImage("image/jpeg", "abc")))
        assertEquals("Sorry", api.complete(request.copy(messages = messages)).text)
        val input = requests.last().getValue("input").jsonArray
        assertEquals(Json.parseToJsonElement(items).jsonArray.toList(), input.subList(1, 4))
        assertEquals("function_call_output", input[4].jsonObject.string("type"))
        assertEquals("a", input[4].jsonObject.string("call_id"))
        assertEquals("b", input[5].jsonObject.string("call_id"))
        val image = input.last().jsonObject.getValue("content").jsonArray.last().jsonObject
        assertEquals("data:image/jpeg;base64,abc", image.string("image_url"))
    }

    @Test
    fun `never returns calls from interrupted or failed streams`() = runTest {
        val call = """data: {"type":"response.output_item.done","item":{"type":"function_call","call_id":"a","name":"read","arguments":"{}"}}"""
        val api = transport(
            call,
            call + "\n" + """data: {"type":"response.incomplete","response":{"incomplete_details":{"reason":"limit"}}}""",
            """data: {"type":"response.failed","response":{"error":{"message":"busy"}}}""",
            """data: {"type":"error","message":"invalid"}""",
        )
        for (reason in listOf("before completion", "limit", "busy", "invalid")) {
            val error = runCatching { api.complete(request) }.exceptionOrNull()
            assertTrue(error is ProviderException && error.message.orEmpty().contains(reason))
        }
    }
}
