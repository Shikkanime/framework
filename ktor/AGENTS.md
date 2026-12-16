# Module Rules: Ktor (`ktor`)

This file contains specific rules for the `ktor` submodule. All agents working within this submodule must strictly adhere to these guidelines in addition to the root [`AGENTS.md`](../AGENTS.md).

## Module Purpose & Scope
The `ktor` module provides web framework integration for Ktor (server **and client**). It handles `@RestController` discovery, route mapping (`@GetMapping`, `@PostMapping`, `@PatchMapping`), request argument resolution (`@QueryParam`, `@PathParam`, `@RequestBody`), automatic `@Valid` validation, `ResponseEntity` packaging, `MessageDto` response serialization, OpenAPI documentation generation, gzip/deflate response compression, W3C distributed tracing, as well as framework-aware HTTP clients (e.g. a preconfigured `HttpClient`).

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

6. **W3C Distributed Tracing & GDPR Minimization**:
   - `configureDefaultModules()` installs `configureTracing()` with `NoopSpanExporter` by default (W3C `traceparent` propagation active with zero disk I/O), and `createHttpClient()` installs `TracingClient` automatically.
   - `SpanExporter.export(span)` runs on request/client paths and MUST remain non-blocking (never perform synchronous serialization or file/network I/O on request threads).
   - Never record raw URL paths with parameters, query strings, request/response bodies, IP addresses, or raw `exception.message` strings in `SpanRecord`; always use Ktor route templates and `errorType` (`cause::class.simpleName`).
   - Trace read endpoints are opt-in via `Route.configureTracingRoutes(reader, path)` (designed to be wrapped in future authentication blocks) and must stay excluded from self-tracing via `SkipTracingPlugin`.
   - See [Distributed Tracing](../docs/TRACING.md) for architecture, storage, and GDPR guidelines.
