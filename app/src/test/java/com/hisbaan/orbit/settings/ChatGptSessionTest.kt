package com.hisbaan.orbit.settings

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64

class ChatGptSessionTest {
    @Test(timeout = 5000)
    fun `loopback ignores unrelated and mismatched callbacks`() = runBlocking {
        val host = InetAddress.getByName("127.0.0.1")
        ServerSocket(0, 4, host).use { server ->
            val callback = async(Dispatchers.IO) { server.callback("expected") }
            for (path in listOf("favicon.ico", "auth/callback?state=wrong&code=no", "auth/callback?state=expected&code=yes")) {
                Socket(host, server.localPort).use { socket ->
                    socket.getOutputStream().write("GET /$path HTTP/1.1\r\n\r\n".toByteArray())
                    socket.getInputStream().readBytes()
                }
            }
            assertEquals("yes", callback.await()["code"])
        }
    }

    @Test
    fun `identity requires matching signature nonce audience issuer and expiry`() {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val key = pair.public as RSAPublicKey
        fun encode(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        val n = encode(key.modulus.toByteArray())
        val e = encode(key.publicExponent.toByteArray())
        val keys = Json.parseToJsonElement("""{"keys":[{"kid":"test","kty":"RSA","n":"$n","e":"$e"}]}""").jsonObject
        fun token(issuer: String = "https://auth.openai.com", expiry: Long = 4102444800): String {
            val header = encode("""{"kid":"test","alg":"RS256"}""".toByteArray())
            val claims = encode("""{"iss":"$issuer","sub":"user","aud":"app","exp":$expiry,"nonce":"nonce"}""".toByteArray())
            val signer = Signature.getInstance("SHA256withRSA")
            signer.initSign(pair.private)
            signer.update("$header.$claims".toByteArray())
            return "$header.$claims.${encode(signer.sign())}"
        }
        val valid = token()
        assertEquals("user", verifyIdentity(valid, "app", "nonce", keys))
        assertTrue(runCatching { verifyIdentity(valid, "other", "nonce", keys) }.isFailure)
        assertTrue(runCatching { verifyIdentity(valid, "app", "wrong", keys) }.isFailure)
        for (bad in listOf(token("https://example.test"), token(expiry = 1), valid.dropLast(5))) {
            assertTrue(runCatching { verifyIdentity(bad, "app", "nonce", keys) }.isFailure)
        }
    }
}
