package fr.shikkanime.ktor

import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.server.plugins.origin
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

@DisplayName("tests for reverse-proxy forwarded headers configuration")
class ForwardedHeadersTest {

    @Test
    @DisplayName("should resolve https origin and accept same-origin JSON POST behind X-Forwarded headers")
    fun `should resolve https origin and accept same-origin JSON POST behind X-Forwarded headers`() {
        testApplication {
            // Given
            application {
                configureDefaultModules()
                routing {
                    post("/items") {
                        val origin = call.request.origin
                        call.respondText("${origin.scheme}://${origin.serverHost}:${origin.serverPort}")
                    }
                }
            }

            // When
            val response = client.post("/items") {
                header(HttpHeaders.Host, "app.example.com")
                header(HttpHeaders.XForwardedProto, "https")
                header(HttpHeaders.XForwardedHost, "app.example.com")
                header(HttpHeaders.Origin, "https://app.example.com")
                contentType(ContentType.Application.Json)
                setBody("{}")
            }

            // Then
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("https://app.example.com:443", response.bodyAsText())
        }
    }

    @Test
    @DisplayName("should resolve https origin from RFC 7239 Forwarded header")
    fun `should resolve https origin from RFC 7239 Forwarded header`() {
        testApplication {
            // Given
            application {
                configureDefaultModules()
                routing {
                    get("/origin") {
                        val origin = call.request.origin
                        call.respondText("${origin.scheme}://${origin.serverHost}")
                    }
                }
            }

            // When
            val response = client.get("/origin") {
                header(HttpHeaders.Forwarded, "proto=https;host=proxy.example.com")
            }

            // Then
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("https://proxy.example.com", response.bodyAsText())
        }
    }
}
