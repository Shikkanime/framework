package fr.shikkanime.ktor.security

import com.auth0.jwt.algorithms.Algorithm
import fr.shikkanime.ktor.GetMapping
import fr.shikkanime.ktor.IController
import fr.shikkanime.ktor.Operation
import fr.shikkanime.ktor.PostMapping
import fr.shikkanime.ktor.RequestBody
import fr.shikkanime.ktor.ResponseEntity
import fr.shikkanime.ktor.RestController
import fr.shikkanime.ktor.configureDefaultModules
import fr.shikkanime.ktor.configureSwaggerRoute
import fr.shikkanime.ktor.ControllerBinder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.openapi.OpenApiDoc
import io.ktor.openapi.OpenApiInfo
import io.ktor.server.response.respond
import io.ktor.server.routing.openapi.OpenApiDocSource
import io.ktor.server.routing.routing
import io.ktor.server.routing.routingRoot
import io.ktor.server.testing.testApplication
import kotlinx.serialization.Serializable
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

class SecurityServerIntegrationTest {
    // Fixtures declared first per testing conventions.
    @Secured(roles = ["ADMIN"])
    @Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
    @Retention(AnnotationRetention.RUNTIME)
    annotation class AdminOnly

    data class EnrichedAdminPrincipal(
        override val subject: String,
        override val roles: Set<String>,
        override val scopes: Set<String>,
        override val provider: String,
        override val attributes: Map<String, Any?> = emptyMap(),
        val displayName: String
    ) : AuthPrincipal

    @Serializable
    data class PayloadDto(val title: String)

    @RestController("/api/catalog")
    class CatalogController : IController {
        @GetMapping("/public")
        fun publicList(): String =
            "public-list"

        @Secured(optional = true)
        @GetMapping("/personalized")
        fun personalized(
            @CurrentPrincipal memberId: Uuid?
        ): String =
            memberId?.toString() ?: "anonymous"

        @Secured
        @GetMapping("/me")
        fun me(
            @CurrentPrincipal memberId: Uuid
        ): String =
            memberId.toString()

        @Secured(roles = ["ADMIN"])
        @Operation(summary = "Create item", tags = ["Catalog"])
        @PostMapping("/items")
        fun createItem(
            @RequestBody payload: PayloadDto
        ): ResponseEntity<String> =
            ResponseEntity.ok("created:${payload.title}")

        @Secured(roles = ["ADMIN", "MODERATOR"], match = AccessMatch.ANY)
        @GetMapping("/any-role")
        fun anyRole(): String =
            "any-role-ok"

        @Secured(roles = ["ADMIN"], scopes = ["catalog:write"], match = AccessMatch.ALL)
        @GetMapping("/all-match")
        fun allMatch(): String =
            "all-match-ok"
    }

    @Secured(roles = ["MEMBER"])
    @RestController("/api/members")
    class MemberController : IController {
        @Public
        @PostMapping("/login")
        fun login(): String =
            "logged-in"

        @GetMapping("/profile")
        fun profile(
            @CurrentPrincipal subject: String
        ): String =
            "profile:$subject"

        @AdminOnly
        @GetMapping("/audit")
        fun audit(): String =
            "audit-ok"
    }

    @RestController("/api/worker")
    class WorkerTasksController : IController {
        @GetMapping("/tasks")
        fun tasks(
            @CurrentPrincipal principal: AuthPrincipal
        ): String =
            "${principal.provider}:${principal.subject}"
    }

    @RestController("/api/multi")
    class MultiProviderController : IController {
        @Secured(providers = ["api-key"])
        @GetMapping("/key-only")
        fun keyOnly(
            @CurrentPrincipal principal: AuthPrincipal
        ): String =
            "${principal.provider}:${principal.subject}"

        @Secured(providers = ["jwt", "api-key"])
        @GetMapping("/either")
        fun either(
            @CurrentPrincipal principal: AuthPrincipal
        ): String =
            "${principal.provider}:${principal.subject}"
    }

    @RestController("/api/admin-enriched")
    class EnrichedAdminController : IController {
        @AdminOnly
        @GetMapping("/who")
        fun who(
            @CurrentPrincipal admin: EnrichedAdminPrincipal
        ): String =
            admin.displayName
    }

    @RestController("/api/custom-auth")
    class CustomAuthController : IController {
        @Secured(providers = ["proxy"])
        @GetMapping("/whoami")
        fun whoami(
            @CurrentPrincipal subject: String
        ): String =
            subject
    }

    // Misconfigured controllers for fail-fast registration checks.
    @RestController("/bad/conflict")
    class ConflictingAnnotationsController : IController {
        @Public
        @Secured
        @GetMapping
        fun endpoint(): String =
            "bad"
    }

    @RestController("/bad/no-config")
    class MissingConfigController : IController {
        @Secured
        @GetMapping
        fun endpoint(): String =
            "bad"
    }

    @RestController("/bad/optional-roles")
    class OptionalWithRolesController : IController {
        @Secured(optional = true, roles = ["ADMIN"])
        @GetMapping
        fun endpoint(): String =
            "bad"
    }

    @RestController("/bad/unknown-provider")
    class UnknownProviderController : IController {
        @Secured(providers = ["does-not-exist"])
        @GetMapping
        fun endpoint(): String =
            "bad"
    }

    @RestController("/bad/principal-public")
    class PrincipalOnPublicController : IController {
        @Public
        @GetMapping
        fun endpoint(
            @CurrentPrincipal subject: String
        ): String =
            subject
    }

    @RestController("/bad/principal-nonnull-optional")
    class NonNullPrincipalOnOptionalController : IController {
        @Secured(optional = true)
        @GetMapping
        fun endpoint(
            @CurrentPrincipal subject: String
        ): String =
            subject
    }

    @RestController("/bad/principal-type")
    class UnsupportedPrincipalTypeController : IController {
        @Secured
        @GetMapping
        fun endpoint(
            @CurrentPrincipal count: Int
        ): String =
            count.toString()
    }

    private fun createJwtService(clock: () -> Long = System::currentTimeMillis): JwtTokenService =
        JwtTokenService(
            JwtConfig(
                algorithm = Algorithm.HMAC256("integration-test-secret-key-at-least-32-bytes"),
                issuer = "https://auth.shikkanime.test",
                audience = "shikkanime-api",
                accessTtl = 15.minutes
            ),
            clock = clock
        )

    @Nested
    @DisplayName("tests for JWT authentication with Bearer and cookies")
    inner class JwtAuthenticationTests {
        @Test
        @DisplayName("should authenticate Bearer JWT and return identical sanitized 401 across failure causes")
        suspend fun `should authenticate Bearer JWT and return identical sanitized 401 across failure causes`() {
            var now = 1_700_000_000_000L
            val jwtService = createJwtService { now }
            val userId = Uuid.random()
            val validToken = jwtService.createAccessToken(JwtIdentity(subject = userId.toString()))
            val refreshToken = jwtService.createRefreshToken(JwtIdentity(subject = userId.toString()))

            testApplication {
                application {
                    configureDefaultModules()
                    configureSecurity {
                        defaultPolicy = SecurityPolicy.PUBLIC
                        jwt { tokenService = jwtService }
                    }
                    routing {
                        ControllerBinder.register(this, listOf(CatalogController()))
                    }
                }

                // Valid Bearer access token
                val ok = client.get("/api/catalog/me") {
                    header(HttpHeaders.Authorization, "Bearer $validToken")
                }
                assertEquals(HttpStatusCode.OK, ok.status)
                assertEquals(userId.toString(), ok.bodyAsText())

                // Failure causes must produce identical sanitized 401 payloads
                val missing = client.get("/api/catalog/me")
                val tampered = client.get("/api/catalog/me") {
                    header(HttpHeaders.Authorization, "Bearer ${validToken}tampered")
                }
                val refreshUsedAsAccess = client.get("/api/catalog/me") {
                    header(HttpHeaders.Authorization, "Bearer $refreshToken")
                }
                now += 20.minutes.inWholeMilliseconds
                val expired = client.get("/api/catalog/me") {
                    header(HttpHeaders.Authorization, "Bearer $validToken")
                }

                listOf(missing, tampered, refreshUsedAsAccess, expired)
                    .forEach { response ->
                        assertEquals(HttpStatusCode.Unauthorized, response.status)
                        assertEquals(missing.bodyAsText(), response.bodyAsText())
                    }
            }
        }

        @Test
        @DisplayName("should support bearerOrCookie token extraction with Bearer taking precedence")
        suspend fun `should support bearerOrCookie token extraction with Bearer taking precedence`() {
            val jwtService = createJwtService()
            val headerId = Uuid.random()
            val cookieId = Uuid.random()
            val headerToken = jwtService.createAccessToken(JwtIdentity(subject = headerId.toString()))
            val cookieToken = jwtService.createAccessToken(JwtIdentity(subject = cookieId.toString()))

            testApplication {
                application {
                    configureDefaultModules()
                    configureSecurity {
                        jwt {
                            tokenService = jwtService
                            tokenExtractor = TokenSources.bearerOrCookie("admin_session")
                        }
                    }
                    routing {
                        ControllerBinder.register(this, listOf(CatalogController()))
                    }
                }

                val viaCookie = client.get("/api/catalog/me") {
                    header(HttpHeaders.Cookie, "admin_session=$cookieToken")
                }
                assertEquals(HttpStatusCode.OK, viaCookie.status)
                assertEquals(cookieId.toString(), viaCookie.bodyAsText())

                val viaBoth = client.get("/api/catalog/me") {
                    header(HttpHeaders.Authorization, "Bearer $headerToken")
                    header(HttpHeaders.Cookie, "admin_session=$cookieToken")
                }
                assertEquals(HttpStatusCode.OK, viaBoth.status)
                assertEquals(headerId.toString(), viaBoth.bodyAsText())

                val viaNothing = client.get("/api/catalog/me")
                assertEquals(HttpStatusCode.Unauthorized, viaNothing.status)
            }
        }

        @Test
        @DisplayName("should invoke custom JWT validate hook for revocation and enriched principal injection")
        suspend fun `should invoke custom JWT validate hook for revocation and enriched principal injection`() {
            val jwtService = createJwtService()
            var revoked = false
            val token = jwtService.createAccessToken(
                JwtIdentity(subject = "admin-1", roles = setOf("ADMIN"))
            )

            testApplication {
                application {
                    configureDefaultModules()
                    configureSecurity {
                        jwt {
                            tokenService = jwtService
                            validate = { verified ->
                                if (revoked) {
                                    null
                                } else {
                                    EnrichedAdminPrincipal(
                                        subject = verified.subject,
                                        roles = verified.roles,
                                        scopes = verified.scopes,
                                        provider = DEFAULT_JWT_PROVIDER,
                                        displayName = "Alice Admin"
                                    )
                                }
                            }
                        }
                    }
                    routing {
                        ControllerBinder.register(this, listOf(EnrichedAdminController()))
                    }
                }

                val active = client.get("/api/admin-enriched/who") {
                    header(HttpHeaders.Authorization, "Bearer $token")
                }
                assertEquals(HttpStatusCode.OK, active.status)
                assertEquals("Alice Admin", active.bodyAsText())

                revoked = true
                val revokedResponse = client.get("/api/admin-enriched/who") {
                    header(HttpHeaders.Authorization, "Bearer $token")
                }
                assertEquals(HttpStatusCode.Unauthorized, revokedResponse.status)
            }
        }
    }

    @Nested
    @DisplayName("tests for API Key, Custom, and multi-provider authentication")
    inner class MultiProviderTests {
        @Test
        @DisplayName("should authenticate static API key with custom header and prefix")
        suspend fun `should authenticate static API key with custom header and prefix`() {
            testApplication {
                application {
                    configureDefaultModules()
                    configureSecurity {
                        defaultPolicy = SecurityPolicy.AUTHENTICATED
                        apiKey {
                            headerName = "X-Worker-Key"
                            prefix = "Key "
                            staticKey(key = "secret-worker-key", subject = "core", roles = setOf("WORKER"))
                        }
                    }
                    routing {
                        ControllerBinder.register(this, listOf(WorkerTasksController()))
                    }
                }

                val missing = client.get("/api/worker/tasks")
                val wrong = client.get("/api/worker/tasks") {
                    header("X-Worker-Key", "Key wrong-key")
                }
                val noPrefix = client.get("/api/worker/tasks") {
                    header("X-Worker-Key", "secret-worker-key")
                }
                val valid = client.get("/api/worker/tasks") {
                    header("X-Worker-Key", "Key secret-worker-key")
                }

                assertEquals(HttpStatusCode.Unauthorized, missing.status)
                assertEquals(HttpStatusCode.Unauthorized, wrong.status)
                assertEquals(HttpStatusCode.Unauthorized, noPrefix.status)
                assertEquals(HttpStatusCode.OK, valid.status)
                assertEquals("api-key:core", valid.bodyAsText())
            }
        }

        @Test
        @DisplayName("should support custom validate callback on API key provider")
        suspend fun `should support custom validate callback on API key provider`() {
            testApplication {
                application {
                    configureDefaultModules()
                    configureSecurity {
                        defaultPolicy = SecurityPolicy.AUTHENTICATED
                        apiKey {
                            validate { key ->
                                if (key == "dynamic-key")
                                    DefaultAuthPrincipal(subject = "dynamic-svc", provider = DEFAULT_API_KEY_PROVIDER)
                                else
                                    null
                            }
                        }
                    }
                    routing {
                        ControllerBinder.register(this, listOf(WorkerTasksController()))
                    }
                }

                val ok = client.get("/api/worker/tasks") {
                    header("X-API-Key", "dynamic-key")
                }
                val bad = client.get("/api/worker/tasks") {
                    header("X-API-Key", "other")
                }

                assertEquals(HttpStatusCode.OK, ok.status)
                assertEquals("api-key:dynamic-svc", ok.bodyAsText())
                assertEquals(HttpStatusCode.Unauthorized, bad.status)
            }
        }

        @Test
        @DisplayName("should support multi-provider fallback and explicit provider pinning")
        suspend fun `should support multi-provider fallback and explicit provider pinning`() {
            val jwtService = createJwtService()
            val jwtToken = jwtService.createAccessToken(JwtIdentity(subject = "jwt-user"))

            testApplication {
                application {
                    configureDefaultModules()
                    configureSecurity {
                        jwt { tokenService = jwtService }
                        apiKey {
                            staticKey(key = "worker-key", subject = "worker-client")
                        }
                    }
                    routing {
                        ControllerBinder.register(this, listOf(MultiProviderController()))
                    }
                }

                // Route allowing ["jwt", "api-key"] accepts both
                val viaJwt = client.get("/api/multi/either") {
                    header(HttpHeaders.Authorization, "Bearer $jwtToken")
                }
                val viaKey = client.get("/api/multi/either") {
                    header("X-API-Key", "worker-key")
                }
                assertEquals(HttpStatusCode.OK, viaJwt.status)
                assertEquals("jwt:jwt-user", viaJwt.bodyAsText())
                assertEquals(HttpStatusCode.OK, viaKey.status)
                assertEquals("api-key:worker-client", viaKey.bodyAsText())

                // Route pinned to ["api-key"] rejects JWT
                val jwtOnKeyOnly = client.get("/api/multi/key-only") {
                    header(HttpHeaders.Authorization, "Bearer $jwtToken")
                }
                val keyOnKeyOnly = client.get("/api/multi/key-only") {
                    header("X-API-Key", "worker-key")
                }
                assertEquals(HttpStatusCode.Unauthorized, jwtOnKeyOnly.status)
                assertEquals(HttpStatusCode.OK, keyOnKeyOnly.status)
            }
        }

        @Test
        @DisplayName("should authenticate custom provider")
        suspend fun `should authenticate custom provider`() {
            testApplication {
                application {
                    configureDefaultModules()
                    configureSecurity {
                        custom("proxy") {
                            presentWhen { call -> call.request.headers["X-Proxy-User"] != null }
                            authenticate { call ->
                                val user = call.request.headers["X-Proxy-User"] ?: return@authenticate null
                                DefaultAuthPrincipal(subject = user, provider = "proxy")
                            }
                        }
                    }
                    routing {
                        ControllerBinder.register(this, listOf(CustomAuthController()))
                    }
                }

                val missing = client.get("/api/custom-auth/whoami")
                val ok = client.get("/api/custom-auth/whoami") {
                    header("X-Proxy-User", "internal-job")
                }

                assertEquals(HttpStatusCode.Unauthorized, missing.status)
                assertEquals(HttpStatusCode.OK, ok.status)
                assertEquals("internal-job", ok.bodyAsText())
            }
        }
    }

    @Nested
    @DisplayName("tests for annotations, precedence, authorization, and default policies")
    inner class AuthorizationAndPolicyTests {
        @Test
        @DisplayName("should enforce class Secured, method Public, meta-annotation, and optional auth")
        suspend fun `should enforce class Secured, method Public, meta-annotation, and optional auth`() {
            val jwtService = createJwtService()
            val memberId = Uuid.random()
            val memberToken = jwtService.createAccessToken(
                JwtIdentity(subject = memberId.toString(), roles = setOf("MEMBER"))
            )
            val adminToken = jwtService.createAccessToken(
                JwtIdentity(subject = memberId.toString(), roles = setOf("ADMIN"))
            )

            testApplication {
                application {
                    configureDefaultModules()
                    configureSecurity {
                        defaultPolicy = SecurityPolicy.PUBLIC
                        jwt { tokenService = jwtService }
                    }
                    routing {
                        ControllerBinder.register(
                            this,
                            listOf(CatalogController(), MemberController())
                        )
                    }
                }

                // Public route and @Public override inside @Secured controller
                assertEquals(HttpStatusCode.OK, client.get("/api/catalog/public").status)
                assertEquals(HttpStatusCode.OK, client.post("/api/members/login").status)

                // @Secured class protects profile unless role matches
                assertEquals(HttpStatusCode.Unauthorized, client.get("/api/members/profile").status)
                val profile = client.get("/api/members/profile") {
                    header(HttpHeaders.Authorization, "Bearer $memberToken")
                }
                assertEquals(HttpStatusCode.OK, profile.status)
                assertEquals("profile:$memberId", profile.bodyAsText())

                // @AdminOnly meta-annotation overrides class @Secured(roles = ["MEMBER"])
                val auditAsMember = client.get("/api/members/audit") {
                    header(HttpHeaders.Authorization, "Bearer $memberToken")
                }
                val auditAsAdmin = client.get("/api/members/audit") {
                    header(HttpHeaders.Authorization, "Bearer $adminToken")
                }
                assertEquals(HttpStatusCode.Forbidden, auditAsMember.status)
                assertEquals(HttpStatusCode.OK, auditAsAdmin.status)

                // @Secured(optional = true) allows anonymous and authenticated requests
                val anonPersonalized = client.get("/api/catalog/personalized")
                val authPersonalized = client.get("/api/catalog/personalized") {
                    header(HttpHeaders.Authorization, "Bearer $memberToken")
                }
                assertEquals(HttpStatusCode.OK, anonPersonalized.status)
                assertEquals("anonymous", anonPersonalized.bodyAsText())
                assertEquals(HttpStatusCode.OK, authPersonalized.status)
                assertEquals(memberId.toString(), authPersonalized.bodyAsText())
            }
        }

        @Test
        @DisplayName("should keep HealthController public regardless of setup order")
        suspend fun `should keep HealthController public when defaultPolicy is AUTHENTICATED`() {
            val jwtService = createJwtService()

            testApplication {
                application {
                    // Configure security BEFORE configureDefaultModules() to verify HealthController @Public
                    configureSecurity {
                        defaultPolicy = SecurityPolicy.AUTHENTICATED
                        defaultRoles = setOf("ADMIN")
                        jwt { tokenService = jwtService }
                    }
                    configureDefaultModules()
                    routing {
                        ControllerBinder.register(this, listOf(CatalogController()))
                    }
                }

                // Health remains open
                val health = client.get("/health")
                assertEquals(HttpStatusCode.OK, health.status)
                assertEquals("OK", health.bodyAsText())

                // Unannotated route inherits defaultPolicy = AUTHENTICATED + defaultRoles = ["ADMIN"]
                assertEquals(HttpStatusCode.Unauthorized, client.get("/api/catalog/public").status)

                val userToken = jwtService.createAccessToken(JwtIdentity(subject = "u1", roles = setOf("USER")))
                val adminToken = jwtService.createAccessToken(JwtIdentity(subject = "a1", roles = setOf("ADMIN")))
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.get("/api/catalog/public") {
                        header(HttpHeaders.Authorization, "Bearer $userToken")
                    }.status
                )
                assertEquals(
                    HttpStatusCode.OK,
                    client.get("/api/catalog/public") {
                        header(HttpHeaders.Authorization, "Bearer $adminToken")
                    }.status
                )
            }
        }

        @Test
        @DisplayName("should evaluate AccessMatch ANY and ALL and enforce 403 before body deserialization")
        suspend fun `should evaluate AccessMatch ANY and ALL and enforce 403 before body deserialization`() {
            val jwtService = createJwtService()
            val modToken = jwtService.createAccessToken(
                JwtIdentity(subject = "m1", roles = setOf("MODERATOR"))
            )
            val adminNoScope = jwtService.createAccessToken(
                JwtIdentity(subject = "a1", roles = setOf("ADMIN"))
            )
            val adminWithScope = jwtService.createAccessToken(
                JwtIdentity(subject = "a2", roles = setOf("ADMIN"), scopes = setOf("catalog:write"))
            )

            testApplication {
                application {
                    configureDefaultModules()
                    configureSecurity {
                        jwt { tokenService = jwtService }
                    }
                    routing {
                        ControllerBinder.register(this, listOf(CatalogController()))
                    }
                }

                assertEquals(
                    HttpStatusCode.OK,
                    client.get("/api/catalog/any-role") {
                        header(HttpHeaders.Authorization, "Bearer $modToken")
                    }.status
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.get("/api/catalog/all-match") {
                        header(HttpHeaders.Authorization, "Bearer $adminNoScope")
                    }.status
                )
                assertEquals(
                    HttpStatusCode.OK,
                    client.get("/api/catalog/all-match") {
                        header(HttpHeaders.Authorization, "Bearer $adminWithScope")
                    }.status
                )

                // Send malformed JSON with insufficient role: must reject with 403 BEFORE body parsing (400)
                val forbiddenBeforeBody = client.post("/api/catalog/items") {
                    header(HttpHeaders.Authorization, "Bearer $modToken")
                    header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    setBody("{invalid-json")
                }
                assertEquals(HttpStatusCode.Forbidden, forbiddenBeforeBody.status)
            }
        }

        @Test
        @DisplayName("should support custom onUnauthorized and onForbidden handlers")
        suspend fun `should support custom onUnauthorized and onForbidden handlers`() {
            val jwtService = createJwtService()
            val userToken = jwtService.createAccessToken(JwtIdentity(subject = "u1", roles = setOf("USER")))

            testApplication {
                application {
                    configureDefaultModules()
                    configureSecurity {
                        jwt { tokenService = jwtService }
                        onUnauthorized { call -> call.respond(HttpStatusCode.Unauthorized, "custom-401") }
                        onForbidden { call -> call.respond(HttpStatusCode.Forbidden, "custom-403") }
                    }
                    routing {
                        ControllerBinder.register(this, listOf(CatalogController()))
                    }
                }

                val unauthorized = client.get("/api/catalog/any-role")
                val forbidden = client.get("/api/catalog/any-role") {
                    header(HttpHeaders.Authorization, "Bearer $userToken")
                }

                assertEquals(HttpStatusCode.Unauthorized, unauthorized.status)
                assertEquals("custom-401", unauthorized.bodyAsText())
                assertEquals(HttpStatusCode.Forbidden, forbidden.status)
                assertEquals("custom-403", forbidden.bodyAsText())
            }
        }

        @Test
        @DisplayName("should isolate security configurations across independent applications")
        suspend fun `should isolate security configurations across independent applications`() {
            val jwtService = createJwtService()

            testApplication {
                application {
                    configureDefaultModules()
                    configureSecurity {
                        defaultPolicy = SecurityPolicy.PUBLIC
                        jwt { tokenService = jwtService }
                    }
                    routing { ControllerBinder.register(this, listOf(CatalogController())) }
                }
                assertEquals(HttpStatusCode.OK, client.get("/api/catalog/public").status)
            }

            testApplication {
                application {
                    configureDefaultModules()
                    configureSecurity {
                        defaultPolicy = SecurityPolicy.AUTHENTICATED
                        apiKey { staticKey("k1", "svc") }
                    }
                    routing { ControllerBinder.register(this, listOf(CatalogController())) }
                }
                assertEquals(HttpStatusCode.Unauthorized, client.get("/api/catalog/public").status)
            }
        }
    }

    @Nested
    @DisplayName("tests for fail-fast startup validation and OpenAPI metadata")
    inner class StartupValidationAndOpenApiTests {
        @Test
        @DisplayName("should fail fast on all invalid security controller declarations")
        suspend fun `should fail fast on all invalid security controller declarations`() {
            val jwtService = createJwtService()
            val invalidControllers = listOf(
                ConflictingAnnotationsController(),
                OptionalWithRolesController(),
                UnknownProviderController(),
                PrincipalOnPublicController(),
                NonNullPrincipalOnOptionalController(),
                UnsupportedPrincipalTypeController()
            )

            invalidControllers.forEach { controller ->
                assertThrows<IllegalStateException> {
                    testApplication {
                        application {
                            configureSecurity {
                                jwt { tokenService = jwtService }
                            }
                            routing {
                                ControllerBinder.register(this, listOf(controller))
                            }
                        }
                    }
                }
            }

            // Secured controller without configureSecurity called
            assertThrows<IllegalStateException> {
                testApplication {
                    application {
                        routing {
                            ControllerBinder.register(this, listOf(MissingConfigController()))
                        }
                    }
                }
            }
        }

        @Test
        @DisplayName("should document 401 and 403 responses in OpenAPI for secured operations")
        suspend fun `should document 401 and 403 responses in OpenAPI for secured operations`() {
            val jwtService = createJwtService()
            var openApiJson = ""

            testApplication {
                application {
                    configureDefaultModules()
                    configureSecurity {
                        jwt { tokenService = jwtService }
                    }
                    routing {
                        configureSwaggerRoute("Secured API", "1.0.0")
                        ControllerBinder.register(this, listOf(CatalogController()))
                    }

                    openApiJson = OpenApiDocSource.Routing(ContentType.Application.Json) {
                        routingRoot.descendants()
                    }
                        .read(this, OpenApiDoc(info = OpenApiInfo("Secured API", "1.0.0")))
                        .content
                }

                val swagger = client.get("/swagger")
                assertEquals(HttpStatusCode.OK, swagger.status)
                assertTrue(openApiJson.contains("\"401\""))
                assertTrue(openApiJson.contains("Authentication required"))
                assertTrue(openApiJson.contains("\"403\""))
                assertTrue(openApiJson.contains("Access denied"))
            }
        }
    }
}
