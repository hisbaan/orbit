package com.hisbaan.orbit.providers

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.content.TextContent
import io.ktor.http.isSuccess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

internal class OpenAiHttp(
    baseUrl: String,
    private val credential: Credential,
    private val client: HttpClient,
) {
    private val baseUrl = baseUrl.trimEnd('/')
    private val json = Json

    suspend fun post(
        path: String,
        body: JsonObject,
        decode: suspend (HttpResponse) -> ChatResponse,
    ): ChatResponse {
        return client.preparePost("$baseUrl/$path") {
            credential.headers().forEach { (k, v) -> header(k, v) }
            header("Accept", "text/event-stream")
            setBody(TextContent(body.toString(), ContentType.Application.Json))
        }.execute { response ->
            if (!response.status.isSuccess()) throw errorFrom(response)
            decode(response)
        }
    }

    suspend fun listModels(): List<String> {
        val response = client.get("$baseUrl/models") {
            credential.headers().forEach { (k, v) -> header(k, v) }
        }
        if (!response.status.isSuccess()) throw errorFrom(response)
        val root = json.parseToJsonElement(response.bodyAsText()).jsonObject
        // ChatGPT plan catalogs use visible slugs in provider preference order.
        (root["models"] as? JsonArray)?.let { models ->
            return models.filterIsInstance<JsonObject>().filter { it.string("visibility") == "list" }.mapNotNull { it.string("slug") }
        }
        return (root["data"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.string("id") }.sorted()
    }

    private suspend fun errorFrom(response: HttpResponse): ProviderException {
        val body = response.bodyAsText()
        val message = runCatching {
            errorMessage(json.parseToJsonElement(body).jsonObject["error"]!!.jsonObject)
        }.getOrNull() ?: body.take(300)
        return ProviderException("HTTP ${response.status.value}: $message", response.status.value)
    }

    private fun errorMessage(error: JsonObject): String = error.string("message") ?: error.toString()
}

internal fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
