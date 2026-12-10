# Distributed Tracing in `:ktor`

This guide explains how distributed tracing works in the `ktor` module, what guarantees it
enforces for performance and GDPR/ePrivacy compliance, and how to configure, query, and extend it
across Shikkanime services.

## 1. Architecture & W3C Trace Context

Tracing follows the **W3C Trace Context Level 1** standard (`traceparent` / `tracestate`) and is
split into two independent concerns:

1. **Context propagation (always enabled by default in `configureDefaultModules()` and
   `createHttpClient()`)**:
   - Reads incoming `traceparent` (`00-<traceId>-<spanId>-<flags>`) and `tracestate` headers.
   - Creates a local child `spanId` linked to `parentSpanId`, or generates a fresh root trace
     when headers are missing or malformed (invalid headers never fail a request).
   - Echoes `traceparent` on the HTTP response and allows/exposes W3C headers via CORS.
   - Binds the active `TraceContext` to the coroutine via `TraceContextElement`, so any
     `createHttpClient()` call or `withSpan(...)` automatically continues the same trace.
2. **Span export (opt-in via `TracingConfig.exporter`)**:
   - Defaults to `NoopSpanExporter`, so applications and test suites perform zero disk or network
     I/O unless a sink (`JsonlSpanStore`, `InMemorySpanStore`, or a custom exporter) is supplied.

### Package layout (`ktor/src/main/kotlin/tracing/`)

- `TraceContext.kt` — W3C `traceparent` parser/formatter, `SecureRandom` hex ID generation,
  `TraceContextElement`, `currentTraceContext()`, `withTraceContext()`, and call attributes.
- `SpanRecord.kt` — `SpanRecord`, `SpanKind` (`SERVER`, `CLIENT`, `INTERNAL`), `TraceSummaryDto`,
  `TraceDetailDto`, and `TraceFilter`.
- `SpanExporter.kt` — `SpanExporter`, `NoopSpanExporter`, `SpanReader`, `InMemorySpanStore`, and
  shared trace aggregation/filtering/pagination helpers.
- `JsonlSpanStore.kt` — non-blocking daily-rotated JSONL file exporter and reader with retention
  and GDPR erasure support.
- `TracingConfig.kt` — `TracingConfig`, service name validation/resolution, and sampling defaults.
- `TracingPlugin.kt` — `Application.configureTracing()`, `withSpan()`, `SkipTracingPlugin`, and
  Ktor route template extraction.
- `TracingClientPlugin.kt` — `TracingClient` Ktor HTTP client plugin installed by
  `createHttpClient()`.
- `TracingController.kt` — `TraceQuery` (`@ModelAttribute` + `@Valid`) and `TracingController`
  backing `Route.configureTracingRoutes(...)`.

## 2. Server Configuration

Every application calling `configureDefaultModules()` gets W3C propagation automatically:

```kotlin
fun Application.module() {
    val traceStore = JsonlSpanStore(
        directory = defaultTracingDirectory(),
        service = "api",
        retention = Duration.ofDays(7)
    )

    configureDefaultModules(
        tracing = TracingConfig(
            service = "api",
            exporter = traceStore,
            sampleRate = 1.0,
            alwaysSampleErrors = true,
            slowThresholdMs = 1_000L
        )
    )
}
```

### Configuration options (`TracingConfig`)

- `enabled`: disables propagation and span export when `false`.
- `service`: defaults to `SHIKKANIME_SERVICE`, then `MODULE_NAME`, then `"default"`, sanitized to
  `[A-Za-z0-9._-]{1,64}`.
- `exporter`: non-blocking `SpanExporter` sink (defaults to `NoopSpanExporter`).
- `sampleRate`: head-sampling ratio in `0.0..1.0` applied to newly created root traces.
- `alwaysSampleErrors`: tail-sampling override guaranteeing capture of HTTP `>= 500` or
  exception spans even when `sampleRate` dropped the root decision.
- `slowThresholdMs`: tail-sampling threshold in milliseconds (default `1_000L`, `null` to
  disable).
- `excludedPathPrefixes`: defaults to `setOf("/health", "/swagger", "/v1/traces")`.
- `exposeCorsHeaders`: permits `traceparent`/`tracestate` and exposes `traceparent` on CORS.
- `closeExporterOnStop`: closes `exporter` on Ktor `ApplicationStopped` (flushing buffered spans).
- `correlationIdResolver`: optional `(ApplicationCall) -> String?` callback for explicit opt-in
  grouping (e.g., an authenticated admin session identifier); malformed tokens are ignored.

## 3. Outgoing HTTP Calls & Internal Spans

`createHttpClient()` installs `TracingClient` automatically:

```kotlin
// Propagation only (zero I/O):
val httpClient = createHttpClient()

// Propagation + CLIENT span export:
val tracedClient = createHttpClient(service = "site", exporter = traceStore)
```

Inside a server request, `TracingClient` reads `currentTraceContext()`, creates a child `spanId`,
injects `traceparent` and `tracestate` unless the caller already set them, and records a
`SpanKind.CLIENT` span named `"<METHOD> <host>"` (never storing paths or query parameters).

For expensive in-process operations (DB batches, external parsers, cache rebuilds), wrap the block
with `withSpan`:

```kotlin
val result = withSpan(
    name = "ingest-harvest",
    service = "jobs",
    exporter = traceStore,
    attributes = mapOf("platform" to "crunchyroll")
) {
    ingestionService.saveAll(harvest)
}
```

Attributes are bounded by `maxAttributes` (16) and `maxAttributeValueLength` (128).

## 4. Storage & Performance Contract

### `SpanExporter.export(span)` must never block

`configureTracing()` and `TracingClient` invoke `export(span)` on the request/call path. Custom
exporters must enqueue or emit asynchronously without blocking on disk or network I/O.

### `JsonlSpanStore`

`JsonlSpanStore` writes one line per span into daily UTC files:

```text
<SHIKKANIME_LOGS_DIR>/traces/<service>/traces-YYYY-MM-DD.jsonl
```

(Default directory: `$SHIKKANIME_LOGS_DIR/traces`, or `logs/traces` relative to the working
directory.)

- **Bounded queue**: `ArrayBlockingQueue` (default `4096`). If saturated, `export` drops the span
  and increments `droppedSpans` rather than slowing requests.
- **Single daemon writer**: runs at `Thread.MIN_PRIORITY`, drains batches up to 128 spans, flushes
  each batch, and runs retention purge once per UTC day.
- **Crash recovery**: truncated or malformed trailing lines written before an unexpected shutdown
  are silently skipped on read.
- **POSIX permissions**: creates service directories with `0700` and trace files with `0600` on
  POSIX filesystems.

### Writing a custom exporter (OTLP, Valkey, SQL)

Implement `SpanExporter` (and optionally `SpanReader` if you want `configureTracingRoutes` to
query it) outside `:ktor` (e.g., in `:exposed` or a dedicated telemetry adapter) so `:ktor` stays
free of storage dependencies.

## 5. Read API (`Route.configureTracingRoutes`)

Like `Route.configureSwaggerRoute`, the read API is **opt-in** and mounted inside `routing { ... }`:

```kotlin
routing {
    configureSwaggerRoute("Shikkanime API", "1.0.0")
    configureTracingRoutes(traceStore) // mounts GET /v1/traces and GET /v1/traces/{traceId}
}
```

- `GET <path>` — paginated `PageDto<TraceSummaryDto>` ordered newest-first, backed by validated
  `@Valid @ModelAttribute query: TraceQuery` (`page`, `size`, `service`, `errorsOnly`,
  `correlationId`, `minDurationMs`). Invalid bounds return HTTP `400`.
- `GET <path>/{traceId}` — chronological `TraceDetailDto` containing all spans for `traceId`, or
  `400` on invalid hex / `404` when absent.
- Both endpoints are annotated with `@Operation` and `@ApiResponses`, so Swagger/OpenAPI documents
  them automatically.
- `SkipTracingPlugin` is installed on the mounted route block so reads under any custom `path`
  never generate recursive self-tracing spans.

## 6. GDPR & Privacy-by-Design Guarantees

1. **No client-side tracking cookie or persistent ID by default**: W3C `traceparent` correlates a
   single request tree across services without cross-visit user tracking, avoiding ePrivacy/cookie
   consent requirements for purely technical diagnostics.
2. **Route templates instead of raw URLs**: `TracingPlugin` captures Ktor's matched route pattern
   via `RoutingRoot.RoutingCallStarted` (e.g., `GET /v1/animes/{id}` or `GET UNMATCHED`), never
   raw path parameter values or query strings.
3. **No raw exception messages**: `ControllerRequestHandler`, `TracingPlugin`, and `TracingClient`
   record only `cause::class.simpleName` in `errorType`, preventing accidental leakage of emails,
   tokens, or SQL fragments.
4. **No PII payloads**: request/response bodies, `Authorization`/`Cookie` headers, client IPs, and
   `User-Agent` strings are never collected.
5. **Path-traversal immunity**: HTTP headers never enter file paths; `JsonlSpanStore` only uses
   validated `service` names and UTC `LocalDate` filenames.
6. **Bounded retention & erasure**: daily files older than `retention` (default 7 days) are purged
   automatically, and `SpanReader.deleteByCorrelationId(correlationId)` supports targeted erasure
   when opt-in `correlationId` tracking is used.

## 7. Next Steps & Future Extensions

- **Security / Authentication module**: once the framework's authentication/RBAC plugin lands,
  wrap `configureTracingRoutes(traceStore)` inside Ktor's `authenticate("admin") { ... }` route
  group so trace inspection endpoints are never exposed unauthenticated in production.
- **OTLP exporter**: implement `SpanExporter` backed by an OpenTelemetry OTLP/HTTP or gRPC
  collector for Grafana Tempo / Jaeger / SigNoz without changing application code.
- **Log correlation**: optionally inject `traceId` / `spanId` into `LoggerFactory` (`:core`) so
  application logs correlate directly with recorded spans.
