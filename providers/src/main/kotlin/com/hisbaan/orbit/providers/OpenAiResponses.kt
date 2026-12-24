package com.hisbaan.orbit.providers

import io.ktor.client.HttpClient
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.utils.io.readLine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Stateless Responses API. Orbit owns history and decides which tool results to forget. */
class OpenAiResponses(
    baseUrl: String,
    credential: Credential,
    client: HttpClient,
    private val reasoningEffort: String? = null,
    private val chatGptPlan: Boolean = false,
) : ChatTransport {
    private val http = OpenAiHttp(baseUrl, credential, client)

    override suspend fun listModels() = http.listModels()

    override suspend fun complete(request: ChatRequest, onTextDelta: (String) -> Unit): ChatResponse =
        http.post("responses", encode(request)) { response ->
            if (response.contentType()?.match(ContentType.Application.Json) == true) {
                decode(Json.parseToJsonElement(response.bodyAsText()).jsonObject, "", onTextDelta)
            } else {
                stream(response, onTextDelta)
            }
        }

    private fun encode(request: ChatRequest) = buildJsonObject {
        put("model", request.model)
        put("stream", true)
        put("store", false)
        putJsonArray("include") { add(JsonPrimitive("reasoning.encrypted_content")) }
        reasoningEffort?.let { putJsonObject("reasoning") { put("effort", it) } }
        put("input", input(request.messages))
        if (request.tools.isNotEmpty()) {
            val functions = buildJsonArray {
                for (tool in request.tools) addJsonObject {
                    put("type", "function")
                    put("name", tool.name)
                    put("description", tool.description)
                    put("parameters", tool.parameters)
                    // Orbit's schemas allow optional arguments.
                    put("strict", false)
                }
            }
            if (chatGptPlan) putJsonArray("tools") {
                addJsonObject {
                    put("type", "namespace")
                    put("name", "orbit")
                    put("description", "Orbit phone assistant tools")
                    put("tools", functions)
                }
            } else put("tools", functions)
        }
    }

    private fun input(messages: List<ChatMessage>) = buildJsonArray {
        for (message in messages) when (message) {
            is ChatMessage.System -> addJsonObject {
                put("role", if (chatGptPlan) "developer" else "system")
                put("content", message.content)
            }
            is ChatMessage.User -> addJsonObject {
                put("role", "user")
                putJsonArray("content") {
                    addJsonObject {
                        put("type", "input_text")
                        put("text", message.content)
                    }
                    for (image in message.images) addJsonObject {
                        put("type", "input_image")
                        put("image_url", "data:${image.mimeType};base64,${image.base64}")
                    }
                }
            }
            is ChatMessage.Assistant -> {
                if (message.continuation.isNotEmpty()) {
                    // Preserve the order of reasoning, messages and calls from this step.
                    addAll(message.continuation)
                    continue
                }
                message.content?.let { text ->
                    addJsonObject {
                        put("role", "assistant")
                        put("content", text)
                    }
                }
                for (call in message.toolCalls) addJsonObject {
                    put("type", "function_call")
                    if (chatGptPlan) put("namespace", "orbit")
                    put("call_id", call.id)
                    put("name", call.name)
                    put("arguments", call.argumentsJson)
                }
            }
            is ChatMessage.ToolResult -> addJsonObject {
                put("type", "function_call_output")
                put("call_id", message.toolCallId)
                put("output", message.content)
            }
        }
    }

    private suspend fun stream(response: HttpResponse, emit: (String) -> Unit): ChatResponse {
        val channel = response.bodyAsChannel()
        val spoken = StringBuilder()
        while (true) {
            val line = channel.readLine() ?: break
            if (!line.startsWith("data:")) continue
            val data = line.removePrefix("data:").trim()
            if (data == "[DONE]") break
            if (data.isEmpty()) continue
            val event = Json.parseToJsonElement(data).jsonObject
            when (event.string("type")) {
                "response.output_text.delta", "response.refusal.delta" -> event.string("delta")?.let {
                    spoken.append(it)
                    emit(it)
                }
                "response.completed" -> {
                    val result = event["response"] as? JsonObject ?: throw ProviderException("Missing completed response")
                    return decode(result, spoken.toString(), emit)
                }
                "response.failed", "response.incomplete", "error" -> fail(event["response"] as? JsonObject ?: event)
            }
        }
        throw ProviderException("Responses stream ended before completion")
    }

    private fun fail(root: JsonObject): Nothing {
        val reason = (root["error"] as? JsonObject)?.string("message")
            ?: (root["incomplete_details"] as? JsonObject)?.string("reason")
            ?: root.string("message") ?: root.string("status") ?: "unknown error"
        throw ProviderException("Responses API: $reason")
    }

    // Only accept calls from the completed snapshot. Argument deltas can be truncated.
    private fun decode(root: JsonObject, spoken: String, emit: (String) -> Unit): ChatResponse {
        if (root.string("status") != "completed" || root["error"] is JsonObject) fail(root)
        val output = (root["output"] as? JsonArray)?.map { it.jsonObject }
            ?: throw ProviderException("Missing response output")
        val calls = mutableListOf<ToolCall>()
        val text = buildString {
            for (item in output) when (item.string("type")) {
                "function_call" -> calls += ToolCall(
                    item.required("call_id"), item.required("name"), item.required("arguments"),
                )
                "message" -> for (part in (item["content"] as? JsonArray).orEmpty()) {
                    when (part.jsonObject.string("type")) {
                        "output_text" -> append(part.jsonObject.required("text"))
                        "refusal" -> append(part.jsonObject.required("refusal"))
                    }
                }
            }
        }
        if (text.length > spoken.length && text.startsWith(spoken)) emit(text.substring(spoken.length))
        return if (calls.isEmpty()) ChatResponse(text, calls, "stop")
        else ChatResponse(text, calls, "tool_calls", output)
    }

    private fun JsonObject.required(key: String) = string(key)
        ?: throw ProviderException("Missing $key in response output")
}
