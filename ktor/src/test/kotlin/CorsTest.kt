package fr.shikkanime.ktor

import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.response.respondText
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@DisplayName("tests for default CORS header configuration")
class CorsTest {

    @Test
    @DisplayName("should allow cross-origin JSON POST and PATCH requests")
    fun `should allow cross-origin JSON POST and PATCH requests`() {
        testApplication {
            // Given
            application {
                configureDefaultModules()
                routing {
                    post("/mutate") {
                        call.respondText("ok")
                    }
                    patch("/mutate") {
                        call.respondText("ok")
                    }
                }
            }

            // When
            val postResponse = client.post("/mutate") {
                header(HttpHeaders.Origin, "https://frontend.example.com")
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            val patchResponse = client.patch("/mutate") {
                header(HttpHeaders.Origin, "https://frontend.example.com")
                contentType(ContentType.Application.Json)
                setBody("{}")
            }

            // Then
            assertEquals(HttpStatusCode.OK, postResponse.status)
            assertEquals("*", postResponse.headers[HttpHeaders.AccessControlAllowOrigin])
            assertEquals(HttpStatusCode.OK, patchResponse.status)
            assertEquals("*", patchResponse.headers[HttpHeaders.AccessControlAllowOrigin])
        }
    }

    @Test
    @DisplayName("should allow preflight OPTIONS requests with Content-Type and Authorization headers")
    fun `should allow preflight OPTIONS requests with Content-Type and Authorization headers`() {
        testApplication {
            // Given
            application {
                configureDefaultModules()
                routing {
                    patch("/mutate") {
                        call.respondText("ok")
                    }
                }
            }

            // When
            val response = client.options("/mutate") {
                header(HttpHeaders.Origin, "https://frontend.example.com")
                header(HttpHeaders.AccessControlRequestMethod, "PATCH")
                header(HttpHeaders.AccessControlRequestHeaders, "content-type, authorization")
            }

            // Then
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("*", response.headers[HttpHeaders.AccessControlAllowOrigin])
            val allowHeaders = response.headers[HttpHeaders.AccessControlAllowHeaders]
                .orEmpty()
                .lowercase()
            assertTrue(allowHeaders.contains("content-type"), "Expected Content-Type in '$allowHeaders'")
            assertTrue(allowHeaders.contains("authorization"), "Expected Authorization in '$allowHeaders'")
        }
    }
}
