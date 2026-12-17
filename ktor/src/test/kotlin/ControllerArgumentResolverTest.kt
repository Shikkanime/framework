package fr.shikkanime.ktor

import fr.shikkanime.ktor.builders.ApplicationCallMockKBuilder
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.uuid.Uuid

class ControllerArgumentResolverTest {
    enum class TestStatus { ACTIVE, INACTIVE }

    class SampleController {
        fun sampleEndpoint(
            @QueryParam("name") name: String,
            @PathParam("id") id: Int
        ): ResponseEntity<String> =
            ResponseEntity.ok("Hello $name ($id)")

        fun typeEndpoint(
            @QueryParam("longVal") longVal: Long,
            @QueryParam("doubleVal") doubleVal: Double,
            @QueryParam("boolVal") boolVal: Boolean,
            @QueryParam("status") status: TestStatus,
            @QueryParam("uuid") uuid: Uuid,
            @QueryParam("optional", required = false) optional: String?
        ): ResponseEntity<String> =
            ResponseEntity.ok("ok")

        fun optionalEndpoint(
            @QueryParam("id", required = false) id: Uuid?
        ): ResponseEntity<String> =
            ResponseEntity.ok(id?.toString() ?: "none")

        fun headerEndpoint(
            @HttpHeader("If-None-Match") ifNoneMatch: String,
            @HttpHeader("If-Modified-Since", required = false) lastModified: String?
        ): ResponseEntity<String> =
            ResponseEntity.ok("$ifNoneMatch / ${lastModified ?: "none"}")

        fun modelAttributeEndpoint(
            @ModelAttribute query: PageQuery
        ): ResponseEntity<String> =
            ResponseEntity.ok("${query.page}/${query.size}")

        fun requiredModelAttributeEndpoint(
            @ModelAttribute query: TermQuery
        ): ResponseEntity<String> =
            ResponseEntity.ok(query.term)
    }

    data class PageQuery(val page: Int = 1, val size: Int = 20)

    data class TermQuery(val term: String)

    @Nested
    @DisplayName("tests for parameter resolution and type conversion")
    inner class ResolutionTests {

        @Test
        @DisplayName("should resolve query and path parameters natively in suspend test")
        suspend fun `should resolve query and path parameters natively in suspend test`() {
            // Given
            val call = ApplicationCallMockKBuilder {
                queryParameters = mapOf("name" to "Shikkanime")
                pathParameters = mapOf("id" to "123")
            }
                .build()

            val controller = SampleController()
            val function = SampleController::sampleEndpoint

            // When
            val args = ControllerArgumentResolver.resolve(call, function, controller)

            // Then
            assertEquals(3, args.size)
            assertTrue(args.values.contains(controller))
            assertTrue(args.values.contains("Shikkanime"))
            assertTrue(args.values.contains(123))
        }

        @Test
        @DisplayName("should convert Long Double Boolean Enum and Uuid parameter types")
        suspend fun `should convert Long Double Boolean Enum and Uuid parameter types`() {
            // Given
            val targetUuid = Uuid.random()
            val call = ApplicationCallMockKBuilder {
                queryParameters = mapOf(
                    "longVal" to "9876543210",
                    "doubleVal" to "3.14159",
                    "boolVal" to "true",
                    "status" to "active",
                    "uuid" to targetUuid.toString(),
                    "optional" to null
                )
            }
                .build()

            val controller = SampleController()
            val function = SampleController::typeEndpoint

            // When
            val args = ControllerArgumentResolver.resolve(call, function, controller)

            // Then
            assertTrue(args.values.contains(9876543210L))
            assertTrue(args.values.contains(3.14159))
            assertTrue(args.values.contains(true))
            assertTrue(args.values.contains(TestStatus.ACTIVE))
            assertTrue(args.values.contains(targetUuid))
            assertTrue(args.values.contains(null))
        }

        @Test
        @DisplayName("should refuse the request when a numeric or boolean conversion fails")
        suspend fun `should refuse the request when a numeric or boolean conversion fails`() {
            // Given
            val call = ApplicationCallMockKBuilder {
                queryParameters = mapOf(
                    "longVal" to "invalid_number",
                    "boolVal" to "not_a_bool"
                )
            }
                .build()

            val controller = SampleController()
            val function = SampleController::typeEndpoint

            // When
            val exception = assertThrows<InvalidParameterException> {
                ControllerArgumentResolver.resolve(call, function, controller)
            }

            // Then
            assertTrue(exception.message.contains("must be a valid"))
        }

        @Test
        @DisplayName("should resolve an optional parameter to null when its value does not match its type")
        suspend fun `should resolve an optional parameter to null when its value does not match its type`() {
            // Given
            val call = ApplicationCallMockKBuilder {
                queryParameters = mapOf("id" to "not-a-uuid")
            }
                .build()

            val controller = SampleController()
            val function = SampleController::optionalEndpoint

            // When
            val args = ControllerArgumentResolver.resolve(call, function, controller)

            // Then
            assertTrue(args.values.contains(null))
        }
    }

    @Nested
    @DisplayName("tests for header parameter resolution")
    inner class HeaderResolutionTests {

        @Test
        @DisplayName("should resolve a required header")
        suspend fun `should resolve a required header`() {
            // Given
            val call = ApplicationCallMockKBuilder {
                headers = mapOf("If-None-Match" to "\"a1b2c3d4\"")
            }
                .build()

            // When
            val args = ControllerArgumentResolver.resolve(
                call,
                SampleController::headerEndpoint,
                SampleController()
            )

            // Then
            val ifNoneMatch = SampleController::headerEndpoint.parameters.first { it.name == "ifNoneMatch" }
            assertEquals("\"a1b2c3d4\"", args[ifNoneMatch])
        }

        @Test
        @DisplayName("should leave an absent optional header null")
        suspend fun `should leave an absent optional header null`() {
            // Given
            val call = ApplicationCallMockKBuilder {
                headers = mapOf(
                    "If-None-Match" to "\"a1b2c3d4\"",
                    "If-Modified-Since" to null
                )
            }
                .build()

            // When
            val args = ControllerArgumentResolver.resolve(
                call,
                SampleController::headerEndpoint,
                SampleController()
            )

            // Then
            val lastModified = SampleController::headerEndpoint.parameters
                .first { it.name == "lastModified" }
            assertTrue(!args.containsKey(lastModified) || args[lastModified] == null)
        }

        @Test
        @DisplayName("should refuse an absent required header")
        suspend fun `should refuse an absent required header`() {
            // Given
            val call = ApplicationCallMockKBuilder {
                headers = mapOf("If-None-Match" to null)
            }
                .build()

            // When / Then
            assertThrows<InvalidParameterException> {
                runBlocking {
                    ControllerArgumentResolver.resolve(
                        call,
                        SampleController::headerEndpoint,
                        SampleController()
                    )
                }
            }
        }
    }

    @Nested
    @DisplayName("tests for the 'ModelAttribute' binding")
    inner class ModelAttributeTests {

        @Test
        @DisplayName("should read every property from the query parameters")
        suspend fun `should read every property from the query parameters`() {
            // Given
            val call = ApplicationCallMockKBuilder {
                queryParameters = mapOf("page" to "3", "size" to "50")
            }
                .build()

            // When
            val args = ControllerArgumentResolver.resolve(
                call,
                SampleController::modelAttributeEndpoint,
                SampleController()
            )

            // Then
            assertTrue(args.values.contains(PageQuery(page = 3, size = 50)))
        }

        @Test
        @DisplayName("should keep the constructor defaults when a property is absent")
        suspend fun `should keep the constructor defaults when a property is absent`() {
            // Given
            val call = ApplicationCallMockKBuilder {
                queryParameters = mapOf("page" to null, "size" to null)
            }
                .build()

            // When
            val args = ControllerArgumentResolver.resolve(
                call,
                SampleController::modelAttributeEndpoint,
                SampleController()
            )

            // Then
            assertTrue(args.values.contains(PageQuery()))
        }

        @Test
        @DisplayName("should refuse the request when a required property is absent")
        suspend fun `should refuse the request when a required property is absent`() {
            // Given
            val call = ApplicationCallMockKBuilder {
                queryParameters = mapOf("term" to null)
            }
                .build()

            // When / Then
            assertThrows<InvalidParameterException> {
                runBlocking {
                    ControllerArgumentResolver.resolve(
                        call,
                        SampleController::requiredModelAttributeEndpoint,
                        SampleController()
                    )
                }
            }
        }

        @Test
        @DisplayName("should refuse the request when a required property is not convertible")
        suspend fun `should refuse the request when a required property is not convertible`() {
            // Given
            val call = ApplicationCallMockKBuilder {
                queryParameters = mapOf("page" to "not-a-number", "size" to null)
            }
                .build()

            // When / Then
            assertThrows<InvalidParameterException> {
                runBlocking {
                    ControllerArgumentResolver.resolve(
                        call,
                        SampleController::modelAttributeEndpoint,
                        SampleController()
                    )
                }
            }
        }
    }
}
