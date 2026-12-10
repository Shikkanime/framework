package fr.shikkanime.ktor.tracing

import fr.shikkanime.core.LoggerFactory
import fr.shikkanime.core.pagination.Page
import fr.shikkanime.core.pagination.PageRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import java.io.BufferedWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * Non-blocking, daily-rotated JSONL [SpanExporter] and [SpanReader].
 *
 * Writes spans asynchronously on a single low-priority daemon thread to
 * `<directory>/<service>/traces-YYYY-MM-DD.jsonl`. Neither HTTP header values nor trace identifiers
 * ever participate in file paths, preventing path-traversal vulnerabilities and inode exhaustion.
 *
 * Request threads only enqueue into a bounded [ArrayBlockingQueue]; when saturated, incoming spans
 * are dropped and counted in [droppedSpans] rather than blocking request execution. Daily files
 * older than [retention] are purged automatically.
 *
 * @property directory root directory holding per-service trace folders.
 * @property service validated service directory name (`[A-Za-z0-9._-]{1,64}`).
 * @property retention duration after which past daily trace files are deleted (minimum 1 day).
 * @property queueCapacity bounded in-memory queue capacity between request threads and writer.
 * @property clock UTC clock used for daily file rotation and retention calculations.
 */
class JsonlSpanStore(
    private val directory: Path = defaultTracingDirectory(),
    private val service: String = resolveDefaultService(),
    private val retention: Duration = DEFAULT_RETENTION,
    queueCapacity: Int = DEFAULT_QUEUE_CAPACITY,
    private val clock: Clock = Clock.systemUTC()
) : SpanExporter, SpanReader {
    private val serviceDir: Path
    private val queue = ArrayBlockingQueue<SpanRecord>(queueCapacity)
    private val closed = AtomicBoolean(false)
    private val droppedCount = AtomicLong(0L)
    private val writing = AtomicBoolean(false)
    private val fileLock = Any()
    private val writerThread: Thread

    @Volatile private var lastPurgeDate: LocalDate? = null

    /** Total number of spans dropped because the bounded writer queue was full. */
    val droppedSpans: Long
        get() = droppedCount.get()

    init {
        require(isValidServiceName(service)) {
            "service must match [A-Za-z0-9._-]{1,64}"
        }
        require(retention >= Duration.ofDays(1)) {
            "retention must be at least 1 day"
        }
        require(queueCapacity > 0) {
            "queueCapacity must be positive"
        }

        serviceDir = directory.resolve(service).normalize()
        writerThread = thread(
            start = true,
            isDaemon = true,
            name = "shikkanime-trace-writer-$service",
            priority = Thread.MIN_PRIORITY
        ) {
            runWriterLoop()
        }
    }

    override fun export(span: SpanRecord) {
        if (closed.get())
            return

        if (!queue.offer(span))
            droppedCount.incrementAndGet()
    }

    /**
     * Waits until all currently queued spans are flushed to disk, or until [timeoutMillis] elapses.
     *
     * @param timeoutMillis maximum wait time in milliseconds.
     * @return `true` when the queue drained and no write batch remains in progress.
     */
    fun flush(timeoutMillis: Long = DEFAULT_FLUSH_TIMEOUT_MS): Boolean {
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (queue.isNotEmpty() || writing.get()) {
            if (System.nanoTime() >= deadlineNanos)
                return false

            Thread.sleep(FLUSH_POLL_INTERVAL_MS)
        }
        return true
    }

    override fun close() {
        if (!closed.compareAndSet(false, true))
            return

        flush(DEFAULT_FLUSH_TIMEOUT_MS)
        writerThread.interrupt()
        writerThread.join(DEFAULT_CLOSE_JOIN_MS)
    }

    override suspend fun findTraces(
        pageRequest: PageRequest,
        filter: TraceFilter
    ): Page<TraceSummaryDto> =
        withContext(Dispatchers.IO) {
            aggregateTraces(readAllSpans(), pageRequest, filter)
        }

    override suspend fun findByTraceId(traceId: String): TraceDetailDto? =
        withContext(Dispatchers.IO) {
            if (!TraceContext.isValidTraceId(traceId))
                null
            else
                buildTraceDetail(readAllSpans(), traceId)
        }

    override suspend fun deleteByCorrelationId(correlationId: String): Int =
        withContext(Dispatchers.IO) {
            if (!TraceContext.isValidCorrelationId(correlationId))
                return@withContext 0

            flush(DEFAULT_FLUSH_TIMEOUT_MS)
            synchronized(fileLock) {
                if (!Files.isDirectory(serviceDir))
                    return@synchronized 0

                var deletedTotal = 0
                listTraceFiles().forEach { file ->
                    deletedTotal += rewriteWithoutCorrelation(file, correlationId)
                }
                deletedTotal
            }
        }

    private fun runWriterLoop() {
        val batch = ArrayList<SpanRecord>(MAX_BATCH_SIZE)
        while (!closed.get() || queue.isNotEmpty()) {
            try {
                val first = queue.poll(WRITER_POLL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                if (first == null) {
                    maybePurgeExpiredFiles()
                    continue
                }

                writing.set(true)
                try {
                    batch.add(first)
                    queue.drainTo(batch, MAX_BATCH_SIZE - 1)
                    writeBatch(batch)
                    maybePurgeExpiredFiles()
                } finally {
                    batch.clear()
                    writing.set(false)
                }
            } catch (_: InterruptedException) {
                if (closed.get() && queue.isEmpty())
                    break
            } catch (e: Exception) {
                logger.warning("Trace writer failed (${e::class.simpleName}): ${e.message}")
            }
        }
    }

    private fun writeBatch(batch: List<SpanRecord>) {
        val today = LocalDate.now(clock.withZone(ZoneOffset.UTC))
        val targetFile = serviceDir.resolve(fileNameForDate(today))

        synchronized(fileLock) {
            ensureServiceDirectory()
            val isNewFile = Files.notExists(targetFile)
            Files.newBufferedWriter(
                targetFile,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.APPEND
            ).use { writer ->
                appendLines(writer, batch)
            }
            if (isNewFile)
                applyOwnerOnlyFilePermissions(targetFile)
        }
    }

    private fun appendLines(writer: BufferedWriter, batch: List<SpanRecord>) {
        batch.forEach { span ->
            writer.write(lineJson.encodeToString(span))
            writer.newLine()
        }
        writer.flush()
    }

    private fun maybePurgeExpiredFiles() {
        val today = LocalDate.now(clock.withZone(ZoneOffset.UTC))
        if (lastPurgeDate == today)
            return

        val cutoffDate = today.minusDays(retention.toDays())
        synchronized(fileLock) {
            lastPurgeDate = today
            if (!Files.isDirectory(serviceDir))
                return

            listTraceFiles().forEach { file ->
                val fileDate = parseDateFromFileName(file.fileName.toString()) ?: return@forEach
                if (fileDate.isBefore(cutoffDate))
                    Files.deleteIfExists(file)
            }
        }
    }

    private fun readAllSpans(): List<SpanRecord> =
        synchronized(fileLock) {
            if (!Files.isDirectory(serviceDir))
                return emptyList()

            val spans = mutableListOf<SpanRecord>()
            listTraceFiles().forEach { file ->
                readSpansFromFile(file, spans)
            }
            spans
        }

    private fun readSpansFromFile(file: Path, out: MutableList<SpanRecord>) {
        Files.newBufferedReader(file, StandardCharsets.UTF_8).use { reader ->
            reader.lineSequence().forEach { line ->
                if (line.isBlank())
                    return@forEach

                // Ignore truncated trailing lines written just before an unexpected process crash.
                runCatching { lineJson.decodeFromString<SpanRecord>(line) }
                    .onSuccess(out::add)
            }
        }
    }

    private fun rewriteWithoutCorrelation(file: Path, correlationId: String): Int {
        val kept = mutableListOf<String>()
        var removed = 0
        Files.newBufferedReader(file, StandardCharsets.UTF_8).use { reader ->
            reader.lineSequence().forEach { line ->
                if (line.isBlank())
                    return@forEach

                val decoded = runCatching { lineJson.decodeFromString<SpanRecord>(line) }.getOrNull()
                if (decoded == null)
                    return@forEach

                if (decoded.correlationId == correlationId)
                    removed++
                else
                    kept.add(line)
            }
        }

        if (removed == 0)
            return 0

        if (kept.isEmpty()) {
            Files.deleteIfExists(file)
            return removed
        }

        val tempFile = Files.createTempFile(serviceDir, "erase-", ".tmp")
        try {
            Files.write(tempFile, kept, StandardCharsets.UTF_8)
            applyOwnerOnlyFilePermissions(tempFile)
            Files.move(tempFile, file, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tempFile)
        }
        return removed
    }

    private fun listTraceFiles(): List<Path> =
        Files.list(serviceDir).use { stream ->
            stream.filter { path ->
                Files.isRegularFile(path) && parseDateFromFileName(path.fileName.toString()) != null
            }
                .sorted(Comparator.reverseOrder())
                .toList()
        }

    private fun ensureServiceDirectory() {
        if (Files.exists(serviceDir))
            return

        Files.createDirectories(serviceDir)
        applyOwnerOnlyDirPermissions(serviceDir)
    }

    private fun applyOwnerOnlyDirPermissions(dir: Path) {
        runCatching {
            Files.setPosixFilePermissions(
                dir,
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE
                )
            )
        }
    }

    private fun applyOwnerOnlyFilePermissions(file: Path) {
        runCatching {
            Files.setPosixFilePermissions(
                file,
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE
                )
            )
        }
    }

    companion object {
        private const val FILE_PREFIX = "traces-"
        private const val FILE_SUFFIX = ".jsonl"
        private const val DEFAULT_QUEUE_CAPACITY = 4_096
        private const val MAX_BATCH_SIZE = 128
        private const val WRITER_POLL_TIMEOUT_MS = 250L
        private const val FLUSH_POLL_INTERVAL_MS = 10L
        private const val DEFAULT_FLUSH_TIMEOUT_MS = 2_000L
        private const val DEFAULT_CLOSE_JOIN_MS = 1_000L
        private const val DEFAULT_RETENTION_DAYS = 7L

        private val DEFAULT_RETENTION: Duration = Duration.ofDays(DEFAULT_RETENTION_DAYS)
        private val logger = LoggerFactory.getLogger(JsonlSpanStore::class.java)

        @OptIn(ExperimentalSerializationApi::class)
        private val lineJson: Json = Json {
            encodeDefaults = true
            ignoreUnknownKeys = true
            explicitNulls = false
            prettyPrint = false
        }

        private fun fileNameForDate(date: LocalDate): String =
            "$FILE_PREFIX$date$FILE_SUFFIX"

        private fun parseDateFromFileName(name: String): LocalDate? {
            if (!name.startsWith(FILE_PREFIX) || !name.endsWith(FILE_SUFFIX))
                return null

            val rawDate = name.removePrefix(FILE_PREFIX).removeSuffix(FILE_SUFFIX)
            return runCatching { LocalDate.parse(rawDate) }.getOrNull()
        }
    }
}

/**
 * Resolves the default root directory for [JsonlSpanStore] from `SHIKKANIME_LOGS_DIR`, falling back
 * to `logs/traces` relative to the current working directory.
 *
 * @return normalized root path for JSONL trace storage.
 */
fun defaultTracingDirectory(): Path {
    val base = System.getenv("SHIKKANIME_LOGS_DIR")?.takeIf(String::isNotBlank)
    return if (base != null) Path.of(base, "traces") else Path.of("logs", "traces")
}
