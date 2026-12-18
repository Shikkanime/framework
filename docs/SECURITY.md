# Security (`fr.shikkanime.ktor.security`)

This guide documents the annotation-driven, project-configurable authentication and authorization
system provided by the `:ktor` module (`fr.shikkanime.ktor.security`), along with concrete setup
patterns for `core:api`, `core:admin`, and `shikkanime-worker`.

---

## 1. Architecture Overview

Security is separated into three orthogonal layers:

1. **Declarative Route Intent (`@Secured`, `@Public`, `@CurrentPrincipal`)**
   Controllers declare *whether* an endpoint requires authentication and *which* `roles` or `scopes`
   are required, without coupling controller code to JWT, cookies, or API keys.
2. **Framework Identity Contract (`AuthPrincipal`)**
   Providers produce an `AuthPrincipal` (`DefaultAuthPrincipal` or a project-defined subtype)
   carrying `subject`, `roles`, `scopes`, `provider`, and `attributes`. Third-party token types
   (`DecodedJWT`, `JWTPrincipal`) never leak into controllers.
3. **Project-Level Configuration (`Application.configureSecurity { ... }`)**
   Each application chooses its default posture (`SecurityPolicy.PUBLIC` or
   `SecurityPolicy.AUTHENTICATED`), registers one or more named providers (`jwt`, `apiKey`, `custom`),
   and optionally customizes 401/403 responses.

### Package Layout (`ktor/src/main/kotlin/security/`)

- `SecurityAnnotations.kt` — `@Secured`, `@Public`, `@CurrentPrincipal`, `AccessMatch`.
- `AuthPrincipal.kt` — `AuthPrincipal`, `DefaultAuthPrincipal`, `ApplicationCall.authPrincipal()`.
- `SecurityExceptions.kt` — `SecurityPolicy`, `MissingPrincipalException`,
  `PrincipalTypeMismatchException`.
- `TokenSource.kt` — `TokenExtractor` and `TokenSources` (`bearer`, `cookie`, `bearerOrCookie`,
  `header`).
- `JwtConfig.kt` & `JwtModels.kt` — `JwtConfig`, `JwtIdentity`, `VerifiedJwt`, `TokenPair`.
- `JwtTokenService.kt` — RFC 8725-compliant access/refresh JWT issuance and verification.
- `RefreshTokenService.kt` — RFC 9700 single-use refresh rotation with reuse detection and
  `RefreshTokenStore` SPI (`InMemoryRefreshTokenStore` included).
- `SecurityProviders.kt` — `JwtProviderConfig`, `ApiKeyProviderConfig`, `CustomProviderConfig`.
- `SecurityConfig.kt` — `Application.configureSecurity { ... }` and `SecurityConfigBuilder`.
- `SecurityRouteResolver.kt` — annotation/meta-annotation precedence and fail-fast startup checks.
- `client/ClientAuth.kt` & `client/ClientAuthPlugin.kt` — `ClientAuth` strategies,
  `ClientTokenStorage`, and `ClientAuthPlugin` integrated into `createHttpClient(auth = ...)`.

---

## 2. Annotations, Precedence & Fail-Fast Validation

### Route Annotations

| Annotation | Targets | Purpose |
|---|---|---|
| `@Secured(...)` | Class, Method, Annotation | Requires authentication and optional `roles`, `scopes`, `providers`, `optional`, `match` (`AccessMatch.ANY` or `AccessMatch.ALL`). |
| `@Public` | Class, Method, Annotation | Marks a route or controller open without authentication (pierces `@Secured` classes and `SecurityPolicy.AUTHENTICATED`). |
| `@CurrentPrincipal` | Parameter | Injects the authenticated principal (`AuthPrincipal`, custom subtype, `String`, or `kotlin.uuid.Uuid`). Must be nullable when `optional = true`. |

### Project Meta-Annotations (1-Level Discovery)

Both `@Secured` and `@Public` can be placed on project-specific annotations so controllers stay
concise and strongly typed:

```kotlin
@Secured(roles = ["ADMIN"])
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class AdminOnly
```

### Resolution Precedence

For each mapped endpoint (`@GetMapping`, `@PostMapping`, `@PatchMapping`), `ControllerBinder`
resolves the effective requirement in strict order:

1. Method-level `@Public` or `@Secured` (direct or meta-annotation)
2. Class-level `@Public` or `@Secured` (direct or meta-annotation)
3. Application `defaultPolicy` (`SecurityPolicy.PUBLIC` or `SecurityPolicy.AUTHENTICATED` with
   `defaultRoles`, `defaultScopes`, `defaultProviders`)

> `HealthController` (`GET /health`) is annotated `@Public` by the framework, so health checks
> stay accessible even with `defaultPolicy = SecurityPolicy.AUTHENTICATED`, regardless of whether
> `configureDefaultModules()` is called before or after `configureSecurity()`.

### Startup Fail-Fast Guarantees

`ControllerBinder.register(...)` validates every route at startup and throws `IllegalStateException`
immediately when:

- `@Secured` and `@Public` (or multiple `@Secured` annotations) conflict on the same class or method.
- A route requires authentication, but `configureSecurity { ... }` was never called.
- `@Secured(optional = true)` is combined with non-empty `roles` or `scopes`.
- `@Secured(providers = [...])` references an unregistered provider name.
- `@CurrentPrincipal` is declared on a `@Public` route.
- A non-nullable `@CurrentPrincipal` parameter is declared on a `@Secured(optional = true)` route.
- A `@CurrentPrincipal` parameter has an unsupported type (only `String`, `kotlin.uuid.Uuid`, and
  `AuthPrincipal` subtypes are accepted).

### Runtime Execution Order

1. Ktor `Authentication` authenticates credentials via the allowed provider(s) (HTTP 401 on failure).
2. `ControllerBinder` checks `roles` and `scopes` **before** argument resolution or `@RequestBody`
   deserialization (HTTP 403 on insufficient rights, never parsing untrusted payloads first).
3. `ControllerArgumentResolver` binds `@CurrentPrincipal` and HTTP parameters, runs `@Valid`, and
   invokes the controller function.
4. `OpenApiOperationDescriber` automatically documents `401` (when `optional = false`) and `403`
   (when `roles` or `scopes` are non-empty) unless explicitly overridden via `@ApiResponse`.

---

## 3. Providers & Token Services

### JWT Provider (`jwt`)

1. Configure `JwtConfig` and `JwtTokenService`:

```kotlin
val jwtConfig = JwtConfig(
    algorithm = Algorithm.HMAC256(jwtSecret), // or Algorithm.RSA256(publicKey, privateKey)
    issuer = "https://auth.shikkanime.fr",
    audience = "shikkanime-api",
    accessTtl = 15.minutes,
    refreshTtl = 30.days
)
val jwtTokenService = JwtTokenService(jwtConfig)
```

2. Optionally attach `RefreshTokenService` with a persistent `RefreshTokenStore` (for example backed
   by Valkey or Exposed/PostgreSQL; `InMemoryRefreshTokenStore` is built in for local dev/tests):

```kotlin
val refreshTokenService = RefreshTokenService(
    tokenService = jwtTokenService,
    store = persistentRefreshTokenStore
)
```

3. Register the provider in `configureSecurity { ... }`:

```kotlin
configureSecurity {
    jwt {
        tokenService = jwtTokenService
        tokenExtractor = TokenSources.bearer() // or cookie("..."), bearerOrCookie("..."), header("...")
        validate = { verified ->
            // Optional: return null if revoked, or return a custom AuthPrincipal subtype
            verified.toDefaultPrincipal(DEFAULT_JWT_PROVIDER)
        }
    }
}
```

### API Key Provider (`apiKey`)

Static keys are hashed with SHA-256 at startup and checked in constant time (`MessageDigest.isEqual`
across all registered entries without short-circuiting):

```kotlin
configureSecurity {
    defaultPolicy = SecurityPolicy.AUTHENTICATED
    apiKey {
        headerName = "X-API-Key" // optional, default "X-API-Key"
        prefix = null            // optional, e.g. "Key "
        staticKey(
            key = workerApiKey,
            subject = "core",
            roles = setOf("WORKER")
        )
        // Or dynamic lookup:
        // validate { rawKey -> ... }
    }
}
```

### Custom Provider (`custom`) & Multi-Provider Fallback

Use `custom("name") { ... }` for any project-specific credential (reverse-proxy headers, mTLS,
custom sessions). Combine multiple providers in one application and restrict routes via
`@Secured(providers = ["..."])`:

```kotlin
configureSecurity {
    jwt { tokenService = jwtTokenService }
    apiKey { staticKey(internalKey, subject = "internal-job", roles = setOf("INTERNAL")) }
    custom("proxy") {
        presentWhen { call -> call.request.headers["X-Proxy-User"] != null }
        authenticate { call ->
            val user = call.request.headers["X-Proxy-User"] ?: return@authenticate null
            DefaultAuthPrincipal(subject = user, provider = "proxy")
        }
    }
}
```

### Customizing 401 / 403 Responses

By default, HTTP 401 responds with `MessageDto.error("Authentication required")` and HTTP 403 with
`MessageDto.error("Access denied")`. Both can be customized globally (`onUnauthorized` /
`onForbidden` inside `configureSecurity { ... }`) or per provider (`onUnauthorized` inside
`jwt { ... }`, `apiKey { ... }`, `custom { ... }`).

---

## 4. Project Setup Recipes

### A. `core:api` (Public-by-Default + Member JWT + Optional Auth)

`core:api` serves public catalog routes alongside authenticated member endpoints and optional
personalization:

```kotlin
// Application startup (core:api)
val jwtTokenService = JwtTokenService(
    JwtConfig(
        algorithm = Algorithm.RSA256(publicKey, privateKey), // or HMAC256 from env secret
        issuer = jwtIssuer,
        audience = "shikkanime-api",
        accessTtl = 15.minutes,
        refreshTtl = 30.days
    )
)
val refreshTokenService = RefreshTokenService(jwtTokenService, valkeyRefreshTokenStore)

embeddedServer(CIO, port = port) {
    configureDefaultModules()
    configureSecurity {
        defaultPolicy = SecurityPolicy.PUBLIC
        jwt {
            tokenService = jwtTokenService
        }
    }

    routing {
        configureSwaggerRoute("Shikkanime API", "1.0.0")
        ControllerBinder.register(this, koin.getAll<IController>())
    }
}.start(wait = true)
```

In `core:api` controllers:

```kotlin
@RestController("/v1/animes")
class AnimeController : IController {
    @GetMapping
    @Secured(optional = true)
    fun findAll(@CurrentPrincipal memberId: Uuid?): ResponseEntity<*> =
        // memberId is null for anonymous callers and populated when a valid Bearer token is sent
        ResponseEntity.ok(...)
}

@Secured
@RestController("/v1/members")
class MemberController(
    private val refreshTokenService: RefreshTokenService
) : IController {
    @Public
    @PostMapping("/login")
    suspend fun login(@RequestBody @Valid request: LoginRequest): ResponseEntity<TokenPair> =
        ResponseEntity.ok(refreshTokenService.issueTokenPair(JwtIdentity(subject = memberId.toString())))

    @Public
    @PostMapping("/refresh")
    suspend fun refresh(@RequestBody @Valid request: RefreshRequest): ResponseEntity<*> =
        refreshTokenService.rotate(request.refreshToken)
            ?.let(ResponseEntity.Companion::ok)
            ?: ResponseEntity(MessageDto.error("Invalid refresh token"), HttpStatusCode.Unauthorized)

    @GetMapping("/me")
    fun me(@CurrentPrincipal memberId: Uuid): ResponseEntity<*> =
        ResponseEntity.ok(...)
}
```

### B. `core:admin` (Secure-by-Default + `ADMIN` Role + Live Revalidation)

`core:admin` protects every admin route by default (`SecurityPolicy.AUTHENTICATED` +
`defaultRoles = setOf(UserRole.ADMIN.name)`), opens only `/v1/users/login`, and can support both
`Bearer` headers and `HttpOnly` cookies with live database/cache validation:

```kotlin
// Project-specific principal & validate hook
data class AdminPrincipal(
    override val subject: String,
    override val roles: Set<String>,
    override val scopes: Set<String> = emptySet(),
    override val provider: String = DEFAULT_JWT_PROVIDER,
    override val attributes: Map<String, Any?> = emptyMap(),
    val username: String
) : AuthPrincipal

// Application startup (core:admin)
embeddedServer(CIO, port = port) {
    configureDefaultModules()
    configureSecurity {
        defaultPolicy = SecurityPolicy.AUTHENTICATED
        defaultRoles = setOf(UserRole.ADMIN.name)
        jwt {
            tokenService = adminJwtTokenService
            tokenExtractor = TokenSources.bearerOrCookie("admin_session")
            validate = { verified ->
                val userId = Uuid.parseOrNull(verified.subject) ?: return@jwt null
                val user = userService.findById(userId) ?: return@jwt null
                if (UserRole.ADMIN !in user.roles.orEmpty()) return@jwt null

                AdminPrincipal(
                    subject = userId.toString(),
                    roles = user.roles.orEmpty().map { it.name }.toSet(),
                    username = user.username.orEmpty()
                )
            }
        }
    }

    routing {
        configureSwaggerRoute("Admin API", "1.0-SNAPSHOT")
        webApp()
        ControllerBinder.register(this, koin.getAll<IController>())
    }
}.start(wait = true)
```

In `core:admin` controllers:

- `AnimeController`, `EpisodeController`, `ImageController`: no extra annotations needed — they are
  automatically restricted to `ADMIN`.
- `UserController.login`: annotate with `@Public` so administrators can sign in.
- Any endpoint needing the current admin identity injects `@CurrentPrincipal admin: AdminPrincipal`
  or `@CurrentPrincipal adminId: Uuid`.

> **CORS note for browser / Flutter Web clients:** When serving the Flutter admin SPA from a
> different origin in development, configure CORS to allow `HttpHeaders.Authorization` (or
> `allowCredentials = true` with explicit allowed origins if using cookies). Same-origin deployments
> via `webApp()` do not trigger cross-origin preflights.

### C. `shikkanime-worker` (Secure-by-Default + Machine-to-Machine API Key)

`shikkanime-worker` exposes internal endpoints consumed by `core`:

```kotlin
// shikkanime-worker Main.kt
val workerApiKey = System.getenv("WORKER_API_KEY")
    ?.takeIf(String::isNotBlank)
    ?: error("WORKER_API_KEY environment variable is required")

embeddedServer(CIO, port = 8080) {
    configureDefaultModules()
    configureSecurity {
        defaultPolicy = SecurityPolicy.AUTHENTICATED
        apiKey {
            headerName = "X-API-Key"
            staticKey(key = workerApiKey, subject = "core", roles = setOf("WORKER"))
        }
    }

    routing {
        route("/api") {
            configureSwaggerRoute("Worker API", "1.0-SNAPSHOT")
        }
        ControllerBinder.register(this, koin.getAll<IController>())
    }
}.start(wait = true)
```

Because `HealthController` is `@Public`, Docker/Kubernetes healthchecks calling `GET /health` keep
receiving `200 OK`, while `POST /netflix-episodes` rejects any request missing a valid `X-API-Key`.

---

## 5. HTTP Client Authentication (`createHttpClient`)

Pass a `ClientAuth` strategy to `createHttpClient(auth = ...)` (or install `ClientAuthPlugin` on a
custom client):

```kotlin
// Service-to-service call from core to shikkanime-worker:
val workerClient = createHttpClient(
    auth = ClientAuth.ApiKey(
        key = workerApiKey,
        headerName = "X-API-Key"
    )
)

// Static Bearer token:
val serviceClient = createHttpClient(
    auth = ClientAuth.StaticBearer(token = serviceToken)
)

// Interactive user client with single-flight refresh on 401:
val tokenStorage = InMemoryClientTokenStorage()
val apiClient = createHttpClient(
    auth = ClientAuth.BearerRefresh(tokenStorage) { refreshToken ->
        authClient.post("$baseUrl/v1/members/refresh") {
            setBody(RefreshRequest(refreshToken))
        }.takeIf { it.status == HttpStatusCode.OK }?.body<TokenPair>()
    }
)
```

`ClientAuthPlugin` guarantees:
- Caller-supplied headers on an individual request override the plugin default.
- Concurrent `401 Unauthorized` responses serialize on a mutex so only one refresh exchange runs.
- A replayed request executes **at most once** (no retry loops if the server still returns `401`).
- Failed refresh clears `ClientTokenStorage` and propagates the `401` response.

---

## 6. Testing Secured Controllers

Each `testApplication` instance holds its own isolated `SecurityConfiguration` in
`Application.attributes`, so tests run cleanly in parallel without global state resets.

You can test with real tokens (`JwtTokenService` / `ClientAuth.ApiKey`) or use a lightweight
`custom("test")` provider to stub principals per test:

```kotlin
testApplication {
    application {
        configureDefaultModules()
        configureSecurity {
            defaultPolicy = SecurityPolicy.AUTHENTICATED
            custom("test") {
                authenticate { call ->
                    val role = call.request.headers["X-Test-Role"] ?: return@authenticate null
                    DefaultAuthPrincipal(
                        subject = "00000000-0000-0000-0000-000000000001",
                        roles = setOf(role),
                        provider = "test"
                    )
                }
            }
        }
        routing {
            ControllerBinder.register(this, listOf(AdminController()))
        }
    }

    val ok = client.get("/v1/animes") { header("X-Test-Role", "ADMIN") }
    assertEquals(HttpStatusCode.OK, ok.status)
}
```

---

## 7. Security Invariants

1. **Pinned algorithm (RFC 8725)**: `JwtConfig` forbids `Algorithm.none()`, and `JwtTokenService`
   rejects tokens whose `alg` header differs from the configured algorithm.
2. **Explicit token typing (RFC 8725 §3.11)**: `token_type` (`"access"` vs `"refresh"`) prevents a
   refresh token from ever authenticating an API call, or an access token from rotating tokens.
3. **Refresh rotation & reuse detection (RFC 9700)**: `RefreshTokenService` stores only SHA-256
   hex digests and revokes the entire token family if a consumed refresh token is presented again.
4. **Constant-time API key comparison**: static keys are pre-hashed with SHA-256 and compared via
   `MessageDigest.isEqual` across all entries without early exit.
5. **Anti-oracle error responses**: default HTTP 401 and 403 payloads are identical across all
   failure causes (missing, expired, malformed, or tampered credentials) and never expose internal
   exceptions or raw tokens.
