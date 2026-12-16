# Native Monitoring (`:monitoring`)

`fr.shikkanime.framework:monitoring` provides zero-lock-in, Ktor-native HTTP, coroutine CPU/allocation, Exposed database, HikariCP pool, and two-level cache monitoring designed to feed a custom central monitoring collector (push) and/or internal admin dashboards (pull).

---

## 1. Quick Start

```kotlin
dependencies {
    implementation("fr.shikkanime.framework:monitoring:<version>")
}
```

### Pull mode (local ring-buffer + opt-in JSON endpoints)

```kotlin
val monitoringStore = InMemoryMonitoringStore(maxRecords = 10_000)

fun Application.module() {
    configureDefaultModules()
    configureMonitoring(
        MonitoringConfig(
            service = "api",
            environment = "production",
            exporter = monitoringStore
        )
    )

    routing {
        authenticate("admin") {
            configureMonitoringRoutes(monitoringStore, path = "/v1/monitoring")
        }
    }
}
```

### Push mode (batched HTTP JSON ingest to your central collector)

```kotlin
val pushExporter = HttpMonitoringExporter(
    HttpMonitoringExporterConfig(
        endpointUrl = "https://monitor.internal.shikkanime.fr/v1/ingest",
        service = "api",
        environment = "production",
        apiKey = System.getenv("MONITORING_API_KEY"),
        maxBatchSize = 100,
        flushIntervalMs = 5_000L
    )
)

configureMonitoring(
    MonitoringConfig(
        service = "api",
        environment = "production",
        exporter = CompositeMonitoringExporter(monitoringStore, pushExporter),
        systemSnapshotIntervalMs = 15_000L
    )
)
```

---

## 2. Collected Metrics

### Per-HTTP Request (`HttpRequestMetric`)
- **Latency**: `durationMs`, `durationNanos`, plus `slow = durationMs >= slowRequestThresholdMs`.
- **Payload sizes**:
  - `requestBytes`: captured directly from `Content-Length` when present, or via a streaming counting `ByteReadChannel` when `Transfer-Encoding: chunked` is used (zero full-body buffering).
  - `responseBytes`: captured by `ResponseSizeRecorder` (O(1) memory streaming for `ReadChannelContent`). Note: `ResponseSizeRecorder` runs before Ktor's `Compression` plugin, so it measures uncompressed payload size.
- **CPU & Memory allocations (coroutine-aware)**:
  - Enabled by default (`trackCpuAndMemory = true`, configurable `resourceSampleRate = 0.0..1.0`).
  - Uses `TelemetryCoroutineContextElement` (`ThreadContextElement`) + `com.sun.management.ThreadMXBean` to accumulate `cpuTimeNanos` and `allocatedBytes` (TLAB allocations) cleanly across coroutine suspension points and thread hops.
  - **Scope & limits**: Measures JVM user/system CPU time and allocation pressure (not retained heap, since GC runs globally and asynchronously). Work dispatched on `GlobalScope` or unmanaged external OS subprocesses (such as Playwright Chromium processes in workers) is excluded from per-request `ThreadMXBean` deltas and should be observed via `SystemMetricsSnapshot` / process metrics.
- **Database (`:exposed` + HikariCP)**:
  - `dbQueryCount`, `dbDurationMs`, `dbTransactionCount`, `dbRollbackCount`, and automatic `nPlusOneSuspected` detection (`dbQueryCount > maxDbQueriesWarning`, logging a warning).
- **Cache (`:cache`)**:
  - `cacheL1Hits`, `cacheL2Hits`, `cacheMisses` per request.
- **Distributed tracing correlation**:
  - `traceId` and `spanId` populated automatically when `configureTracing()` is active.

### Infrastructure Snapshot (`SystemMetricsSnapshot`)
- JVM uptime, available processors, `processCpuLoad`, `systemCpuLoad`
- Heap (`used`, `committed`, `max`) & non-heap memory
- Live/peak/daemon thread counts & GC collections/time
- Concurrent `inFlightRequests`
- HikariCP pools (`activeConnections`, `idleConnections`, `totalConnections`, `threadsAwaitingConnection`, `maxPoolSize`)
- Global per-bucket cache counters (`l1Hits`, `l2Hits`, `misses`, `hitRate`)

---

## 3. Collector HTTP Contract (`MonitoringBatchPayload`)

`HttpMonitoringExporter` sends `POST <endpointUrl>` (`Content-Type: application/json`) with optional `Authorization: Bearer <apiKey>`:

```json
{
  "schemaVersion": 1,
  "service": "api",
  "environment": "production",
  "sentAt": "2026-12-16T21:00:00Z",
  "requests": [
    {
      "service": "api",
      "environment": "production",
      "timestamp": "2026-12-16T20:59:58Z",
      "method": "GET",
      "route": "/v1/animes/{id}",
      "statusCode": 200,
      "durationMs": 14,
      "durationNanos": 14210000,
      "requestBytes": 0,
      "responseBytes": 1842,
      "cpuTimeNanos": 2150000,
      "allocatedBytes": 163840,
      "dbQueryCount": 2,
      "dbDurationMs": 4,
      "dbTransactionCount": 1,
      "dbRollbackCount": 0,
      "cacheL1Hits": 1,
      "cacheL2Hits": 0,
      "cacheMisses": 0,
      "traceId": "4bf92f3577b34da6a3ce929d0e0e4736",
      "spanId": "00f067aa0ba902b7",
      "slow": false,
      "nPlusOneSuspected": false
    }
  ],
  "system": {
    "service": "api",
    "environment": "production",
    "timestamp": "2026-12-16T21:00:00Z",
    "uptimeMs": 60000,
    "availableProcessors": 8,
    "heapUsedBytes": 67108864,
    "heapCommittedBytes": 134217728,
    "heapMaxBytes": 536870912,
    "nonHeapUsedBytes": 33554432,
    "threadCount": 24,
    "peakThreadCount": 28,
    "daemonThreadCount": 18,
    "gcCollections": 4,
    "gcTimeMs": 19,
    "inFlightRequests": 1,
    "databasePools": [],
    "cacheBuckets": []
  }
}
```

---

## 4. Security & Privacy

- Always protect `configureMonitoringRoutes(...)` behind authentication or an internal-only network listener.
- Route labels use matched Ktor route templates (`GET /v1/animes/{id}` or `UNMATCHED`), never raw URLs or query strings.
- Error tracking records only the sanitized exception simple class name (`errorType`), never raw exception messages, payloads, headers, or PII.
