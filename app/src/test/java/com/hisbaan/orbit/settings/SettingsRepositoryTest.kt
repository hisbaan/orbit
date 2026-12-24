package com.hisbaan.orbit.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.hisbaan.orbit.homeassistant.HaCredential
import com.hisbaan.orbit.providers.ChatMessage
import com.hisbaan.orbit.providers.ChatRequest
import com.hisbaan.orbit.providers.ToolSpec
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SettingsRepositoryTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun stop() = scope.cancel()

    /** Reversible, so tests can read what was stored; [readable] false acts like another phone's Keystore. */
    private class FakeCipher(var readable: Boolean = true) : SecretCipher {
        override fun encrypt(plain: String) = "enc:$plain"
        override fun decrypt(encoded: String) = if (readable) encoded.removePrefix("enc:") else null
    }

    private val settingsStore = store("settings")
    private val secretsStore = store("secrets")
    private val cipher = FakeCipher()

    private fun store(name: String): DataStore<Preferences> =
        PreferenceDataStoreFactory.create(scope = scope) { folder.root.resolve("$name.preferences_pb") }

    private fun repository() = SettingsRepository(settingsStore, secretsStore, scope, cipher)

    private val apiKey = stringPreferencesKey("api_key_encrypted")
    private val setSecrets = stringSetPreferencesKey("set_secrets")

    @Test
    fun `plan requests refresh once and stay pinned to OpenAI even with a custom API host`() = runBlocking {
        val repo = repository()
        repo.writeSession(
            """{"host":"urn:uuid:test","clientId":"app","subject":"user","tokens":{"access":"old","refresh":"rotate","id":"id","scope":"chatgpt.tokens.use.direct","expires":1}}""",
        )
        val draft = repo.current().copy(useChatGpt = true, baseUrl = "https://example.test", apiKey = "private")
        var refreshes = 0
        val engine = MockEngine { request ->
            val body = when (request.url.toString()) {
                "https://auth.openai.com/api/accounts/oauth/token" -> {
                    refreshes++
                    val form = request.body.toByteArray().decodeToString()
                    assertTrue(form.contains("refresh_token=rotate"))
                    assertTrue(form.contains("client_id=app"))
                    """{"access_token":"new","refresh_token":"rotated","token_type":"Bearer","expires_in":3600}"""
                }
                "https://api.openai.com/v1/models" -> {
                    assertEquals("Bearer new", request.headers["Authorization"])
                    """{"models":[{"slug":"b","visibility":"list"},{"slug":"hidden"},{"slug":"a","visibility":"list"}]}"""
                }
                "https://api.openai.com/v1/responses" -> {
                    val json = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                    assertEquals("developer", json.getValue("input").jsonArray.first().jsonObject.getValue("role").jsonPrimitive.content)
                    val ns = json.getValue("tools").jsonArray.single().jsonObject
                    assertEquals("namespace", ns.getValue("type").jsonPrimitive.content)
                    assertEquals("orbit", ns.getValue("name").jsonPrimitive.content)
                    assertEquals(1, ns.getValue("tools").jsonArray.size)
                    """data: {"type":"response.completed","response":{"status":"completed","output":[]}}"""
                }
                "https://auth.openai.com/.well-known/openid-configuration" ->
                    """{"issuer":"https://auth.openai.com","revocation_endpoint":"https://auth.openai.com/revoke"}"""
                "https://auth.openai.com/revoke" -> {
                    assertTrue(request.body.toByteArray().decodeToString().contains("token=rotated"))
                    ""
                }
                else -> error("Unexpected host or path")
            }
            respond(body)
        }
        HttpClient(engine).use { client ->
            val session = ChatGptSession(repo, client)
            val transport = draft.chatTransport(client, session)
            assertEquals(listOf("b", "a"), transport.listModels())
            repo.update { draft }
            transport.complete(ChatRequest("b", listOf(ChatMessage.System("prompt")), listOf(ToolSpec("read", "read", JsonObject(emptyMap())))))
            assertEquals(1, refreshes)
            assertTrue(session.signOut())
            assertFalse(session.connected())
            assertFalse(repo.readSession()!!.contains("rotated"))
            assertTrue(runCatching { transport.listModels() }.isFailure)
        }
    }

    @Test
    fun `moves secrets out of the backed-up settings`() = runBlocking {
        // As earlier versions stored them: next to everything else.
        settingsStore.edit {
            it[stringPreferencesKey("model")] = "gpt-6-luna"
            it[apiKey] = "enc:sk-123"
        }
        val repo = repository()

        settingsStore.data.first { it[apiKey] == null }
        assertEquals("enc:sk-123", secretsStore.data.first()[apiKey])
        assertEquals(setOf("API_KEY"), settingsStore.data.first()[setSecrets])
        val settings = repo.current()
        assertEquals("sk-123", settings.apiKey)
        assertEquals("gpt-6-luna", settings.model)
        assertTrue(settings.missingSecrets.isEmpty())
    }

    @Test
    fun `secrets go to their own store, and the settings note which are set`() = runBlocking {
        val repo = repository()
        repo.update { it.copy(model = "m", apiKey = "sk-1", homeAssistantUrl = "http://ha.lan", homeAssistant = HaCredential.LongLived("t")) }

        assertEquals("enc:sk-1", secretsStore.data.first()[apiKey])
        assertNull(settingsStore.data.first()[apiKey])
        assertEquals(setOf("API_KEY", "HOME_ASSISTANT"), settingsStore.data.first()[setSecrets])
    }

    @Test
    fun `after a restore, says which secrets to enter again`() = runBlocking {
        // The settings came back from a backup; the secrets didn't.
        settingsStore.edit {
            it[stringPreferencesKey("model")] = "m"
            it[stringPreferencesKey("home_assistant_url")] = "http://ha.lan"
            it[stringPreferencesKey("weather_provider")] = "OPEN_METEO"
            it[setSecrets] = setOf("API_KEY", "HOME_ASSISTANT", "PIRATE_WEATHER_KEY")
        }
        val repo = repository()

        var settings = repo.current()
        assertEquals(setOf(Secret.API_KEY, Secret.HOME_ASSISTANT, Secret.PIRATE_WEATHER_KEY), settings.missingSecrets)
        // The weather key doesn't matter while another provider is chosen.
        assertEquals(listOf(Secret.API_KEY, Secret.HOME_ASSISTANT), settings.secretsToReenter)
        assertFalse(settings.isProviderConfigured)

        // Changing something else doesn't forget what's missing.
        repo.update { it.copy(musicPackage = "com.spotify.music") }
        assertEquals(3, repo.current().missingSecrets.size)

        // Entering the key, and disconnecting Home Assistant, clear theirs.
        repo.update { it.copy(apiKey = "sk-2") }
        repo.update { it.copy(missingSecrets = it.missingSecrets - Secret.HOME_ASSISTANT) }
        settings = repo.latest.first { it?.apiKey == "sk-2" && Secret.HOME_ASSISTANT !in it.missingSecrets }!!
        assertEquals(setOf(Secret.PIRATE_WEATHER_KEY), settings.missingSecrets)
        assertTrue(settings.isProviderConfigured)
    }

    @Test
    fun `secrets this phone can't decrypt count as missing`() = runBlocking {
        val repo = repository()
        repo.update { it.copy(model = "m", apiKey = "sk-1") }
        cipher.readable = false

        val settings = repository().current()
        assertEquals("", settings.apiKey)
        assertEquals(setOf(Secret.API_KEY), settings.missingSecrets)
    }

    @Test
    fun `web search keeps its key with the secrets and its address with the settings`() = runBlocking {
        val repo = repository()
        repo.update { it.copy(webSearch = SearchSource.TAVILY, tavilyKey = "tvly-1", searxngUrl = " https://s.example.com ") }

        val settings = repository().current()
        assertEquals(SearchSource.TAVILY, settings.webSearch)
        assertEquals("tvly-1", settings.tavilyKey)
        assertEquals("https://s.example.com", settings.searxngUrl)
        assertEquals("enc:tvly-1", secretsStore.data.first()[stringPreferencesKey("tavily_key_encrypted")])
        // After a restore, the key only needs entering again while Tavily is chosen.
        val restored = settings.copy(tavilyKey = "", missingSecrets = setOf(Secret.TAVILY_KEY))
        assertEquals(listOf(Secret.TAVILY_KEY), restored.secretsToReenter)
        assertTrue(restored.copy(webSearch = SearchSource.SEARXNG).secretsToReenter.isEmpty())
    }
}
