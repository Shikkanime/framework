package fr.shikkanime.ktor.security

import fr.shikkanime.ktor.createHttpClient
import fr.shikkanime.ktor.security.client.ClientAuth
import fr.shikkanime.ktor.security.client.ClientAuthPlugin
import fr.shikkanime.ktor.security.client.InMemoryClientTokenStorage
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicInteger

class ClientAuthPluginTest {
    private fun mockClient(
        auth: ClientAuth,
        engine: MockEngine
    ): HttpClient =
        HttpClient(engine) {
            install(ClientAuthPlugin) {
                this.auth = auth
            }
        }

    @Nested
    @DisplayName("tests for createHttpClient integration and configuration validation")
    inner class ClientFactoryTests {
        @Test
        @DisplayName("should install ClientAuthPlugin only when auth is provided")
        fun `should install ClientAuthPlugin only when auth is provided`() {
            // Given / When
            val plainClient = createHttpClient()
            val authClient = createHttpClient(
                auth = ClientAuth.ApiKey("worker-secret")
            )

            // Then
            assertNull(plainClient.pluginOrNull(ClientAuthPlugin))
            assertNotNull(authClient.pluginOrNull(ClientAuthPlugin))
            plainClient.close()
            authClient.close()
        }

        @Test
        @DisplayName("should reject blank API keys, headers, and static bearer tokens")
        fun `should reject blank API keys, headers, and static bearer tokens`() {
            // Given / When / Then
            assertThrows<IllegalArgumentException> { ClientAuth.ApiKey(" ") }
            assertThrows<IllegalArgumentException> { ClientAuth.ApiKey("secret", headerName = "") }
            assertThrows<IllegalArgumentException> { ClientAuth.StaticBearer(" ") }
        }
    }

    @Nested
    @DisplayName("tests for ApiKey and StaticBearer client auth")
    inner class StaticCredentialTests {
        @Test
        @DisplayName("should inject default and custom API key headers while honoring per-request overrides")
        suspend fun `should inject default and custom API key headers while honoring per-request overrides`() {
            // Given
            val observedHeaders = mutableListOf<String?>()
            val engine = MockEngine { request ->
                observedHeaders.add(request.headers["X-Worker-Key"])
                respond("ok", HttpStatusCode.OK)
            }
            val client = mockClient(
                ClientAuth.ApiKey(key = "secret-123", headerName = "X-Worker-Key", prefix = "Key "),
                engine
            )

            // When
            client.get("https://worker.test/items")
            client.get("https://worker.test/items") {
                header("X-Worker-Key", "Key override-key")
            }

            // Then
            assertEquals(listOf("Key secret-123", "Key override-key"), observedHeaders)
            client.close()
        }

        @Test
        @DisplayName("should inject StaticBearer Authorization header")
        suspend fun `should inject StaticBearer Authorization header`() {
            // Given
            var seenAuth: String? = null
            val engine = MockEngine { request ->
                seenAuth = request.headers[HttpHeaders.Authorization]
                respond("ok", HttpStatusCode.OK)
            }
            val client = mockClient(ClientAuth.StaticBearer("static-jwt"), engine)

            // When
            val response = client.get("https://api.test/resource")

            // Then
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("Bearer static-jwt", seenAuth)
            client.close()
        }
    }

    @Nested
    @DisplayName("tests for BearerRefresh single-flight rotation and replay")
    inner class BearerRefreshTests {
        @Test
        @DisplayName("should refresh once on 401 and replay request to 200")
        suspend fun `should refresh once on 401 and replay request to 200`() {
            // Given
            val storage = InMemoryClientTokenStorage(
                TokenPair(accessToken = "expired-access", refreshToken = "refresh-1")
            )
            val refreshCalls = AtomicInteger(0)
            val engine = MockEngine { request ->
                when (request.headers[HttpHeaders.Authorization]) {
                    "Bearer fresh-access" -> respond("replayed-ok", HttpStatusCode.OK)
                    else -> respond("unauthorized", HttpStatusCode.Unauthorized)
                }
            }
            val client = mockClient(
                ClientAuth.BearerRefresh(storage) { refreshToken ->
                    refreshCalls.incrementAndGet()
                    assertEquals("refresh-1", refreshToken)
                    TokenPair(accessToken = "fresh-access", refreshToken = "refresh-2")
                },
                engine
            )

            // When
            val response = client.get("https://api.test/protected")

            // Then
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("replayed-ok", response.bodyAsText())
            assertEquals(1, refreshCalls.get())
            assertEquals("fresh-access", storage.current()?.accessToken)
            assertEquals("refresh-2", storage.current()?.refreshToken)
            client.close()
        }

        @Test
        @DisplayName("should clear storage and return 401 when refresh returns null")
        suspend fun `should clear storage and return 401 when refresh returns null`() {
            // Given
            val storage = InMemoryClientTokenStorage(
                TokenPair(accessToken = "expired-access", refreshToken = "revoked-refresh")
            )
            val engine = MockEngine {
                respond("unauthorized", HttpStatusCode.Unauthorized)
            }
            val client = mockClient(
                ClientAuth.BearerRefresh(storage) { null },
                engine
            )

            // When
            val response = client.get("https://api.test/protected")

            // Then
            assertEquals(HttpStatusCode.Unauthorized, response.status)
            assertNull(storage.current())
            client.close()
        }

        @Test
        @DisplayName("should replay only once and avoid infinite loops when server still returns 401")
        suspend fun `should replay only once and avoid infinite loops when server still returns 401`() {
            // Given
            val storage = InMemoryClientTokenStorage(
                TokenPair(accessToken = "old-access", refreshToken = "refresh-1")
            )
            val requestCount = AtomicInteger(0)
            val refreshCalls = AtomicInteger(0)
            val engine = MockEngine {
                requestCount.incrementAndGet()
                respond(
                    "still-unauthorized",
                    HttpStatusCode.Unauthorized,
                    headersOf(HttpHeaders.ContentType, "text/plain")
                )
            }
            val client = mockClient(
                ClientAuth.BearerRefresh(storage) {
                    refreshCalls.incrementAndGet()
                    TokenPair(accessToken = "new-access", refreshToken = "refresh-2")
                },
                engine
            )

            // When
            val response = client.get("https://api.test/protected")

            // Then
            assertEquals(HttpStatusCode.Unauthorized, response.status)
            assertEquals(1, refreshCalls.get())
            assertEquals(2, requestCount.get())
            client.close()
        }

        @Test
        @DisplayName("should perform single-flight refresh across concurrent 401 responses")
        suspend fun `should perform single-flight refresh across concurrent 401 responses`() {
            // Given
            val storage = InMemoryClientTokenStorage(
                TokenPair(accessToken = "stale-access", refreshToken = "refresh-1")
            )
            val refreshCalls = AtomicInteger(0)
            val engine = MockEngine { request ->
                if (request.headers[HttpHeaders.Authorization] == "Bearer rotated-access")
                    respond("ok", HttpStatusCode.OK)
                else
                    respond("unauthorized", HttpStatusCode.Unauthorized)
            }
            val client = mockClient(
                ClientAuth.BearerRefresh(storage) {
                    refreshCalls.incrementAndGet()
                    delay(50)
                    TokenPair(accessToken = "rotated-access", refreshToken = "refresh-2")
                },
                engine
            )

            // When: fire 5 concurrent calls that all initially receive 401
            val statuses = coroutineScope {
                (1..5)
                    .map { async { client.get("https://api.test/protected").status } }
                    .awaitAll()
            }

            // Then: every request succeeds and only ONE refresh call occurred
            assertEquals(List(5) { HttpStatusCode.OK }, statuses)
            assertEquals(1, refreshCalls.get())
            client.close()
        }
    }
}
