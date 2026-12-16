package fr.shikkanime.ktor.tracing.impl

import fr.shikkanime.core.LoggerFactory
import fr.shikkanime.core.pagination.Page
import fr.shikkanime.core.pagination.PageRequest
import fr.shikkanime.ktor.tracing.SpanExporter
import fr.shikkanime.ktor.tracing.SpanReader
import fr.shikkanime.ktor.tracing.TraceContext
import fr.shikkanime.ktor.tracing.dtos.TraceDetailDto
import fr.shikkanime.ktor.tracing.dtos.TraceSummaryDto
import fr.shikkanime.ktor.tracing.isValidServiceName
import fr.shikkanime.ktor.tracing.models.SpanRecord
import fr.shikkanime.ktor.tracing.models.TraceFilter
import fr.shikkanime.ktor.tracing.resolveDefaultService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
 * Persists spans asynchronously on a low-priority daemon thread to
 * `<directory>/<service>/traces-YYYY-MM-DD.jsonl`. HTTP headers never enter file paths, preventing
 * path-traversal vulnerabilities and inode exhaustion.
 */
class JsonlSpanStore(
    directory: Path = defaultTracingDirectory(),
    service: String = resolveDefaultService(),
    private val retention: Duration = DEFAULT_RETENTION,
    queueCapacity: Int = DEFAULT_QUEUE_CAPACITY,
    private val clock: Clock = Clock.systemUTC()
) : SpanExporter, SpanReader {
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
        private val lineJson: Json = Json {
            encodeDefaults = true
            ignoreUnknownKeys = true
            explicitNulls = false
            prettyPrint = false
        }

        /**
         * Formats the daily trace filename for UTC [date].
         *
         * @param date UTC calendar date.
         * @return filename following `traces-YYYY-MM-DD.jsonl`.
         */
        private fun fileNameForDate(date: LocalDate): String =
            "$FILE_PREFIX$date$FILE_SUFFIX"

        /**
         * Parses the UTC [LocalDate] encoded in [name], or returns `null` when malformed.
         *
         * @param name candidate trace filename.
         * @return parsed [LocalDate], or `null`.
         */
        private fun parseDateFromFileName(name: String): LocalDate? {
            if (!name.startsWith(FILE_PREFIX) || !name.endsWith(FILE_SUFFIX))
                return null

            val rawDate = name.removePrefix(FILE_PREFIX)
                .removeSuffix(FILE_SUFFIX)
            return runCatching { LocalDate.parse(rawDate) }
                .getOrNull()
        }
    }
    private val serviceDir: Path
    private val queue = ArrayBlockingQueue<SpanRecord>(queueCapacity)
    private val closed = AtomicBoolean(false)
    private val droppedCount = AtomicLong(0L)
    private val writing = AtomicBoolean(false)
    private val fileLock = Any()
    private val writerThread: Thread

    @Volatile private var lastPurgeDate: LocalDate? = null

    val droppedSpans: Long
        get() =
            droppedCount.get()

    init {
        require(isValidServiceName(service)) { "service must match [A-Za-z0-9._-]{1,64}" }
        require(retention >= Duration.ofDays(1)) { "retention must be at least 1 day" }
        require(queueCapacity > 0) { "queueCapacity must be positive" }

        serviceDir = directory.resolve(service)
            .normalize()
        writerThread = thread(
            start = true,
            isDaemon = true,
            name = "shikkanime-trace-writer-$service",
            priority = Thread.MIN_PRIORITY
        ) {
            runWriterLoop()
        }
    }

    /**
     * Lists daily JSONL trace files in [serviceDir], ordered newest date first.
     *
     * @return sorted list of daily trace file paths.
     */
    private fun listTraceFiles(): List<Path> =
        Files.list(serviceDir)
            .use { stream ->
                stream.filter { path ->
                    Files.isRegularFile(path) &&
                        parseDateFromFileName(path.fileName.toString()) != null
                }
                    .sorted(Comparator.reverseOrder())
                    .toList()
            }

    /**
     * Reads valid [SpanRecord] entries from [file], ignoring blank or truncated trailing lines.
     *
     * @param file JSONL trace file to read.
     * @param out accumulator receiving decoded spans.
     * @return nothing; valid spans are appended to [out].
     */
    private fun readSpansFromFile(file: Path, out: MutableList<SpanRecord>) {
        Files.newBufferedReader(file, StandardCharsets.UTF_8)
            .use { reader ->
                reader.lineSequence()
                    .forEach { line ->
                        if (line.isBlank())
                            return@forEach

                        // Ignore truncated trailing lines written just before an unexpected shutdown.
                        runCatching { lineJson.decodeFromString<SpanRecord>(line) }
                            .onSuccess(out::add)
                    }
            }
    }

    /**
     * Reads every valid [SpanRecord] across all retained daily files under [fileLock].
     *
     * @return list of persisted [SpanRecord] instances.
     */
    private fun readAllSpans(): List<SpanRecord> =
        synchronized(fileLock) {
            if (!Files.isDirectory(serviceDir))
                return emptyList()

            val spans = mutableListOf<SpanRecord>()
            listTraceFiles()
                .forEach { file -> readSpansFromFile(file, spans) }
            spans
        }

    override suspend fun findTraces(
        pageRequest: PageRequest,
        filter: TraceFilter
    ): Page<TraceSummaryDto> =
        withContext(Dispatchers.IO) {
            SpanAggregator.aggregateTraces(readAllSpans(), pageRequest, filter)
        }

    override suspend fun findByTraceId(traceId: String): TraceDetailDto? =
        withContext(Dispatchers.IO) {
            if (!TraceContext.isValidTraceId(traceId))
                null
            else
                SpanAggregator.buildTraceDetail(readAllSpans(), traceId)
        }

    /**
     * Applies `0700` owner-only permissions on [dir] when running on a POSIX filesystem.
     *
     * @param dir service trace directory to restrict.
     * @return nothing; failure on non-POSIX filesystems is ignored.
     */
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

    /**
     * Applies `0600` owner-only permissions on [file] when running on a POSIX filesystem.
     *
     * @param file trace file to restrict.
     * @return nothing; failure on non-POSIX filesystems is ignored.
     */
    private fun applyOwnerOnlyFilePermissions(file: Path) {
        runCatching {
            Files.setPosixFilePermissions(
                file,
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
            )
        }
    }

    /**
     * Creates [serviceDir] with owner-only permissions when it does not yet exist.
     *
     * @return nothing; directory creation is skipped when already present.
     */
    private fun ensureServiceDirectory() {
        if (Files.exists(serviceDir))
            return

        Files.createDirectories(serviceDir)
        applyOwnerOnlyDirPermissions(serviceDir)
    }

    /**
     * Serializes and appends [batch] lines to [writer] before flushing.
     *
     * @param writer open buffered writer targeting today's JSONL file.
     * @param batch non-empty batch of spans to write.
     * @return nothing; lines are flushed to the stream.
     */
    private fun appendLines(writer: BufferedWriter, batch: List<SpanRecord>) {
        batch.forEach { span ->
            writer.write(lineJson.encodeToString(span))
            writer.newLine()
        }
        writer.flush()
    }

    /**
     * Appends [batch] to today's UTC daily file under [fileLock].
     *
     * @param batch non-empty batch of spans drained from the queue.
     * @return nothing; spans are persisted on disk.
     */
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
            )
                .use { writer -> appendLines(writer, batch) }

            if (isNewFile)
                applyOwnerOnlyFilePermissions(targetFile)
        }
    }

    /**
     * Deletes daily JSONL files older than [retention] at most once per UTC day.
     *
     * @return nothing; expired files are removed from [serviceDir].
     */
    private fun maybePurgeExpiredFiles() {
        val today = LocalDate.now(clock.withZone(ZoneOffset.UTC))
        if (lastPurgeDate == today)
            return

        val cutoffDate = today.minusDays(retention.toDays())
        synchronized(fileLock) {
            lastPurgeDate = today
            if (!Files.isDirectory(serviceDir))
                return

            listTraceFiles()
                .forEach { file ->
                    val fileDate = parseDateFromFileName(file.fileName.toString()) ?: return@forEach
                    if (fileDate.isBefore(cutoffDate))
                        Files.deleteIfExists(file)
                }
        }
    }

    /**
     * Background writer loop draining queued spans in batches and running daily retention cleanup.
     *
     * @return nothing; runs until [close] completes and the queue is empty.
     */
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

    override fun export(span: SpanRecord) {
        if (closed.get())
            return

        if (!queue.offer(span))
            droppedCount.incrementAndGet()
    }

    /**
     * Waits until all queued spans are written to disk or [timeoutMillis] elapses.
     *
     * @param timeoutMillis maximum wait duration in milliseconds.
     * @return `true` when the queue drained and no write batch remains active.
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

    /**
     * Rewrites [file] without any span carrying [correlationId], deleting [file] if empty.
     *
     * @param file daily trace file to filter.
     * @param correlationId correlation token targeted for erasure.
     * @return the number of removed spans.
     */
    private fun rewriteWithoutCorrelation(file: Path, correlationId: String): Int {
        val kept = mutableListOf<String>()
        var removed = 0
        Files.newBufferedReader(file, StandardCharsets.UTF_8)
            .use { reader ->
                reader.lineSequence()
                    .forEach { line ->
                        if (line.isBlank())
                            return@forEach

                        val decoded = runCatching { lineJson.decodeFromString<SpanRecord>(line) }
                            .getOrNull()
                            ?: return@forEach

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

    override suspend fun deleteByCorrelationId(correlationId: String): Int =
        withContext(Dispatchers.IO) {
            if (!TraceContext.isValidCorrelationId(correlationId))
                return@withContext 0

            flush(DEFAULT_FLUSH_TIMEOUT_MS)
            synchronized(fileLock) {
                if (!Files.isDirectory(serviceDir))
                    return@synchronized 0

                listTraceFiles()
                    .sumOf { file -> rewriteWithoutCorrelation(file, correlationId) }
            }
        }

    override fun close() {
        if (!closed.compareAndSet(false, true))
            return

        flush(DEFAULT_FLUSH_TIMEOUT_MS)
        writerThread.interrupt()
        writerThread.join(DEFAULT_CLOSE_JOIN_MS)
    }
}

/**
 * Resolves the default root directory for [JsonlSpanStore] from `SHIKKANIME_LOGS_DIR`, falling back
 * to `logs/traces` relative to the working directory.
 *
 * @return the normalized root path for JSONL trace storage.
 */
fun defaultTracingDirectory(): Path {
    val base = System.getenv("SHIKKANIME_LOGS_DIR")
        ?.takeIf(String::isNotBlank)
    return if (base != null)
        Path.of(base, "traces")
    else
        Path.of("logs", "traces")
}
