# Module Rules: Ktor (`ktor`)

This file contains specific rules for the `ktor` submodule. All agents working within this submodule must strictly adhere to these guidelines in addition to the root [`AGENTS.md`](../AGENTS.md).

## Module Purpose & Scope
The `ktor` module provides web framework integration for Ktor (server **and client**). It handles `@RestController` discovery, route mapping (`@GetMapping`, `@PostMapping`, `@PatchMapping`), request argument resolution (`@QueryParam`, `@PathParam`, `@RequestBody`), automatic `@Valid` validation, `ResponseEntity` packaging, `MessageDto` response serialization, OpenAPI documentation generation, gzip/deflate response compression, as well as framework-aware HTTP clients (e.g. a preconfigured `HttpClient`).

## Submodule-Specific Rules

1. **Module Hierarchy & Dependencies**:
   - `ktor` depends on `core` and `validator`. It MUST NOT depend on `exposed`.

2. **Built-in Health Endpoint**:
   - `HealthController` (in `ktor/src/main/kotlin/HealthController.kt`) is auto-registered by
     `configureDefaultModules()` and exposes `GET /health` returning `OK`: every consumer gets the
     same UP endpoint for free. Consumers must NOT re-declare their own `/health` controller (it
     would be redundant).

3. **Controller & Route Binding**:
   - Controllers must be annotated with `@RestController(path = "...")`.
   - Controller methods mapped with `@GetMapping`, `@PostMapping`, or `@PatchMapping` must define clean route contracts.

4. **Argument Resolution & Validation**:
   - Parameters resolved via `@QueryParam`, `@PathParam`, `@ModelAttribute`, or `@RequestBody` must perform safe type conversions (supporting String, Int, Long, Double, Boolean, Enums, Uuid).
   - A paged endpoint takes `@Valid @ModelAttribute query: PageQuery` and calls `query.toPageRequest()`; `PageQuery` carries the `@Min`/`@Max` bounds of `PageRequest`, so page 0 and a size above `PageRequest.MAX_SIZE` answer HTTP 400 before the endpoint runs. Never re-declare `@QueryParam page`/`@QueryParam size`, and never call `PageRequest.of` in a controller.
   - A request object shared by several endpoints is a `@ModelAttribute` DTO: its primary constructor properties are read from the query string by name, honour their default values, and are documented one by one in the OpenAPI description. A new pagination parameter is added to the DTO, never to every endpoint.
   - When a parameter is annotated with `@Valid`, `ControllerBinder` must execute `Validator.validate(value)` and translate any `ObjectNotValidException` into an HTTP 400 response with an `ErrorMessageDto`. This applies to a `@ModelAttribute` DTO like any other argument: `@Valid @ModelAttribute query: PageQueryDto` validates the bound object and its `@Min`/`@Max` bounds before the endpoint runs.

5. **Standard Responses & OpenAPI Metadata**:
   - Methods should return responses wrapped in `ResponseEntity<T>` or direct serializable objects.
   - Error payloads must utilize `MessageDto.error(message)` or `ErrorMessageDto`.
   - Document endpoints with `@Operation`, `@ApiResponses`, and `@ApiResponse` to generate compliant OpenAPI documentation.

6. **Annotation-Driven Security & Client Auth (`fr.shikkanime.ktor.security`)**:
   - Configure authentication per application via `Application.configureSecurity { ... }` (`SecurityPolicy.PUBLIC` or `SecurityPolicy.AUTHENTICATED`, `jwt`, `apiKey`, `custom` providers). Never store security state in global/static variables (`Application.attributes` keeps every instance isolated).
   - Controllers declare intent with `@Secured`, `@Public`, and `@CurrentPrincipal` (plus 1-level meta-annotations). `HealthController` MUST stay `@Public` so `/health` works under `SecurityPolicy.AUTHENTICATED`.
   - `ControllerBinder.register` MUST enforce fail-fast validation at startup and verify `roles`/`scopes` before `ControllerArgumentResolver` parses request bodies or parameters.
   - Never expose third-party JWT types (`DecodedJWT`, `JWTPrincipal`) in controller signatures; always expose `AuthPrincipal` (or `String`/`Uuid`).
   - Outgoing client credentials use `createHttpClient(auth = ...)` / `ClientAuthPlugin` (`ApiKey`, `StaticBearer`, `BearerRefresh` with single-flight refresh).
   - See [Security Guide](../docs/SECURITY.md) for architecture, SPI contracts, and project setup recipes.
