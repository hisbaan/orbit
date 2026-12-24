package com.hisbaan.orbit.settings

import com.hisbaan.orbit.providers.Credential
import com.hisbaan.orbit.providers.OpenAiResponses
import com.hisbaan.orbit.providers.ProviderException
import io.ktor.client.HttpClient
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.Parameters
import io.ktor.http.ParametersBuilder
import io.ktor.http.formUrlEncode
import io.ktor.http.isSuccess
import io.ktor.http.parameters
import io.ktor.http.parseQueryString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import java.util.UUID

private const val AUTH = "https://auth.openai.com"
private const val API = "https://api.openai.com/v1"
private const val REGISTER = "dynamic_agent_client"
private const val PLAN = "chatgpt.tokens.use.direct"

@Serializable
private data class Registration(
    val host: String,
    val clientId: String = REGISTER,
    val subject: String? = null,
    val tokens: Tokens? = null,
)

@Serializable
private class Tokens(
    val access: String,
    val refresh: String,
    val id: String,
    val scope: String,
    val expires: Long,
)

/** One local ChatGPT account. Its credential can only reach the fixed OpenAI endpoints. */
class ChatGptSession(private val repo: SettingsRepository, private val http: HttpClient) {
    private val lock = Mutex()
    private suspend fun read() = repo.readSession()?.let { Json.decodeFromString<Registration>(it) }
    private suspend fun save(account: Registration) = repo.writeSession(Json.encodeToString(account))
    suspend fun connected() = read()?.tokens != null

    fun transport(effort: String?) = OpenAiResponses(
        API, Credential { mapOf("Authorization" to "Bearer ${access()}") }, http, effort, chatGptPlan = true,
    )

    suspend fun signIn(open: (String) -> Unit) = withContext(Dispatchers.IO) {
        val account = lock.withLock {
            read() ?: Registration("urn:uuid:${UUID.randomUUID()}").also { save(it) }
        }
        require(account.tokens == null)
        val state = randomToken()
        val nonce = randomToken()
        val verifier = randomToken()
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()),
        )
        val (redirect, callback) = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            val redirect = "http://127.0.0.1:${server.localPort}/auth/callback"
            val query = parameters {
                append("client_id", account.clientId)
                if (account.clientId == REGISTER) append("agent_name_hint", "Orbit")
                append("ext_agent_host_id", account.host)
                append("response_type", "code")
                append("redirect_uri", redirect)
                append("resource", API)
                append("scope", "openid profile email offline_access resource.invoke $PLAN")
                append("state", state)
                append("nonce", nonce)
                append("code_challenge_method", "S256")
                append("code_challenge", challenge)
            }
            withContext(Dispatchers.Main) { open("$AUTH/api/accounts/authorize?${query.formUrlEncode()}") }
            redirect to server.callback(state)
        }
        val issued = callback["client_id"] ?: account.clientId
        require(issued.isNotBlank() && issued != REGISTER && (account.clientId == REGISTER || issued == account.clientId))
        val result = token(issued) {
            append("grant_type", "authorization_code")
            append("code", requireNotNull(callback["code"]))
            append("redirect_uri", redirect)
            append("code_verifier", verifier)
        }
        val tokens = tokens(result, null)
        val keys = http.get(endpoint("jwks_uri")).json()
        val subject = verifyIdentity(tokens.id, issued, nonce, keys)
        if (account.subject != null && account.subject != subject) throw ProviderException("Use the ChatGPT account previously linked to Orbit.")
        lock.withLock {
            require(read()?.host == account.host)
            save(account.copy(clientId = issued, subject = subject, tokens = tokens))
        }
    }

    private suspend fun access(): String = lock.withLock {
        val account = read()
        val current = account?.tokens ?: throw ProviderException("Sign in to ChatGPT in Orbit settings.")
        if (current.expires > System.currentTimeMillis() + 90_000) return current.access
        withContext(NonCancellable + Dispatchers.IO) {
            val result = token(account.clientId) {
                append("grant_type", "refresh_token")
                append("refresh_token", current.refresh)
            }
            val next = tokens(result, current)
            save(account.copy(tokens = next))
            next.access
        }
    }

    suspend fun signOut(): Boolean = lock.withLock {
        val account = read() ?: return true
        val current = account.tokens ?: return true
        try {
            repeat(2) { attempt ->
                try {
                    val response = http.submitForm(endpoint("revocation_endpoint"), parameters {
                        append("client_id", account.clientId)
                        append("token_type_hint", "refresh_token")
                        append("token", current.refresh)
                    })
                    if (response.status.value == 200) return true
                    if (response.status.value < 500) return false
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Still remove local credentials when offline.
                }
                if (attempt == 0) delay(500)
            }
            false
        } finally {
            withContext(NonCancellable) { save(account.copy(tokens = null)) }
        }
    }

    private suspend fun endpoint(name: String): String {
        val config = http.get("$AUTH/.well-known/openid-configuration").json()
        require(config.field("issuer") == AUTH)
        return config.field(name).also { require(it.startsWith("$AUTH/")) }
    }

    private suspend fun token(id: String, grant: ParametersBuilder.() -> Unit): JsonObject =
        http.submitForm("$AUTH/api/accounts/oauth/token", parameters {
            append("client_id", id)
            append("resource", API)
            grant()
        }).json()

    private suspend fun HttpResponse.json(): JsonObject {
        if (!status.isSuccess()) throw ProviderException("ChatGPT authorization failed (HTTP ${status.value}). Sign in again.")
        return Json.parseToJsonElement(bodyAsText()).jsonObject
    }

    private fun tokens(result: JsonObject, old: Tokens?): Tokens {
        val scope = result.value("scope") ?: old?.scope.orEmpty()
        if (PLAN !in scope.split(' ')) throw ProviderException("ChatGPT plan usage was not granted.")
        require(result.field("token_type").equals("Bearer", ignoreCase = true))
        return Tokens(
            result.field("access_token"), result.value("refresh_token") ?: requireNotNull(old).refresh,
            old?.id ?: result.field("id_token"), scope,
            System.currentTimeMillis() + result.field("expires_in").toLong() * 1000,
        )
    }
}

private fun JsonObject.value(name: String) = (get(name) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
private fun JsonObject.field(name: String) = requireNotNull(value(name))
private fun randomToken() = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))

internal fun verifyIdentity(jwt: String, client: String, nonce: String, keys: JsonObject): String {
    val parts = jwt.split('.')
    require(parts.size == 3)
    val decoder = Base64.getUrlDecoder()
    fun part(i: Int) = Json.parseToJsonElement(decoder.decode(parts[i]).decodeToString()).jsonObject
    val header = part(0)
    require(header.field("alg") == "RS256")
    val key = (keys["keys"] as JsonArray).map { it.jsonObject }.single {
        it.value("kid") == header.field("kid") && it.value("kty") == "RSA"
    }
    fun number(name: String) = BigInteger(1, decoder.decode(key.field(name)))
    val publicKey = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(number("n"), number("e")))
    val signature = Signature.getInstance("SHA256withRSA")
    signature.initVerify(publicKey)
    signature.update("${parts[0]}.${parts[1]}".toByteArray())
    require(signature.verify(decoder.decode(parts[2])))
    val claims = part(1)
    require(claims.field("iss") == AUTH && claims.field("nonce") == nonce)
    require(claims.field("exp").toLong() > System.currentTimeMillis() / 1000)
    val aud = claims["aud"]
    if (aud is JsonArray) {
        require(aud.any { it.jsonPrimitive.content == client })
        if (aud.size > 1) require(claims.field("azp") == client)
    } else require(claims.field("aud") == client)
    return claims.field("sub")
}

internal suspend fun ServerSocket.callback(state: String): Parameters {
    soTimeout = 500
    val start = System.nanoTime()
    while (System.nanoTime() - start < 300_000_000_000L) {
        currentCoroutineContext().ensureActive()
        try {
            accept().use { socket ->
                socket.soTimeout = 2000
                val reader = socket.getInputStream().bufferedReader()
                val line = StringBuilder()
                while (line.length < 16384) {
                    val c = reader.read()
                    if (c < 0 || c == 10) break
                    line.append(c.toChar())
                }
                if (line.length >= 16384) return@use
                if (!line.startsWith("GET /auth/callback?")) return@use
                val query = parseQueryString(line.toString().substringAfter('?').substringBefore(' '))
                if (query.getAll("state") != listOf(state)) return@use
                val ok = query["error"] == null && query.getAll("code")?.size == 1
                val message = if (ok) "Return to Orbit to finish signing in." else "Sign-in cancelled. Return to Orbit."
                socket.getOutputStream().write(
                    "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n$message".toByteArray(),
                )
                if (!ok) throw ProviderException("ChatGPT sign-in cancelled.")
                return query
            }
        } catch (_: SocketTimeoutException) {
            // Check cancellation even when the browser never comes back.
        }
    }
    throw ProviderException("ChatGPT sign-in timed out.")
}
