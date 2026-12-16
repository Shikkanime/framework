package fr.shikkanime.core

import java.io.BufferedWriter
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Comparator

/**
 * Thread-safe writer for framework log files.
 *
 * Owns the daily log files produced by [FileLogHandler]:
 *  - one primary file per day (`<yyyy-MM-dd>.log`), started again on each new day;
 *  - a current-day file that reaches [maxFileBytes] rolls to `<yyyy-MM-dd>.N.log` (N = 1, 2, …);
 *  - records older than [retention] are purged (rolling retention, run at most once per day);
 *  - files are written in UTF-8, in append mode, never overwriting an existing segment.
 *
 * All rotation / retention / file-naming decisions derive from [clock] (injected for tests).
 * The log directory is resolved lazily on the first write (read once at first use).
 */
internal class LogFileWriter(
    private val configuredLogDirectory: Path? = null,
    private val maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
    private val retention: Duration = DEFAULT_RETENTION,
    private val clock: Clock = Clock.systemDefaultZone(),
) {
    companion object {
        private const val EXTENSION = "log"
        private const val LOG_DIRECTORY_ENV = "SHIKKANIME_LOGS_DIR"
        private const val LOG_DIRECTORY_PROPERTY = "shikkanime.logs.dir"
        private const val DEFAULT_MAX_FILE_BYTES = 5L * 1024L * 1024L
        private val LOG_FILE_NAME = Regex("^\\d{4}-\\d{2}-\\d{2}(\\.\\d+)?\\.log$")
        private val DEFAULT_RETENTION: Duration = Duration.ofHours(72)
    }

    private val lock = Any()
    private val dateFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")

    private var logDirectory: Path? = null
    private var currentDate: LocalDate? = null
    private var currentSegment = 0
    private var bytesWritten = 0L
    private var writer: BufferedWriter? = null
    private var retentionRunDate: LocalDate? = null
    private var failed = false

    /**
     * Writes a single already-formatted log line.
     *
     * The caller (a [FileLogHandler]) provides the output of [LoggerFactory.LogFormatter.format],
     * which is already newline-terminated, so this method writes it verbatim (no extra separator).
     *
     * @param text The formatted, newline-terminated log line.
     * @see [FileLogHandler]
     */
    fun write(text: String) {
        synchronized(lock) {
            if (failed)
                return
            try {
                ensureOpen()

                val today = LocalDate.now(clock)
                if (currentDate != today)
                    rollToNewDay(today)

                // Soft per-file target: a single oversized record is written as-is (never split).
                val bytes = text.toByteArray(StandardCharsets.UTF_8)
                if (bytesWritten > 0 && bytesWritten + bytes.size > maxFileBytes)
                    rollSegment(today)

                writer!!.write(text)
                bytesWritten += bytes.size
                writer!!.flush()
            } catch (error: Exception) {
                // Shared across every logger: disable the whole file sink on the first failure.
                failed = true
                throw error
            }
        }
    }

    /**
     * Flushes the current log file, if any.
     *
     * @see [write]
     */
    fun flush() {
        synchronized(lock) {
            writer?.flush()
        }
    }

    /**
     * Flushes and releases the current log file handle.
     *
     * Idempotent: multiple handlers may share this writer and JUL calls [close] on every handler
     * at shutdown / [java.util.logging.LogManager.reset]. Closing does not disable the sink: the
     * next [write] transparently re-opens the file (append), so file logging survives a reset.
     *
     * @see [write]
     */
    fun close() {
        synchronized(lock) {
            writer?.flush()
            writer?.close()
            writer = null
            bytesWritten = 0L
        }
    }

    /**
     * Opens the active log file for today when no writer is currently open.
     *
     * @see [open]
     */
    private fun ensureOpen() {
        if (writer != null)
            return
        val dir = resolveLogDirectory()
        Files.createDirectories(dir)

        val today = LocalDate.now(clock)
        runRetentionIfNeeded(dir, today)
        val segment = selectActiveSegment(dir, today)
        currentDate = today
        currentSegment = segment
        open(dir, today, segment)
    }

    /**
     * Opens the log file for [date] and [segment] in append mode.
     *
     * @param dir Resolved log directory.
     * @param date Target calendar date.
     * @param segment Segment number within [date].
     * @see [fileFor]
     */
    private fun open(dir: Path, date: LocalDate, segment: Int) {
        val file = fileFor(dir, date, segment)
        writer = Files.newBufferedWriter(
            file,
            StandardCharsets.UTF_8,
            StandardOpenOption.CREATE,
            StandardOpenOption.APPEND
        )
        bytesWritten = Files.size(file)
    }

    /**
     * Closes the active writer and resets the byte counter.
     *
     * @see [close]
     */
    private fun closeCurrent() {
        writer?.close()
        writer = null
        bytesWritten = 0L
    }

    /**
     * Rolls the active writer over to the first segment of [today].
     *
     * @param today New calendar date.
     * @see [rollSegment]
     */
    private fun rollToNewDay(today: LocalDate) {
        closeCurrent()
        val dir = requireLogDirectory()
        currentSegment = 0
        runRetentionIfNeeded(dir, today)
        open(dir, today, 0)
        currentDate = today
    }

    /**
     * Advances to the next unused log file segment for [today].
     *
     * @param today Active calendar date.
     * @see [rollToNewDay]
     */
    private fun rollSegment(today: LocalDate) {
        closeCurrent()
        val dir = requireLogDirectory()
        var segment = currentSegment + 1
        while (Files.exists(fileFor(dir, today, segment))) {
            segment++
        }
        currentSegment = segment
        open(dir, today, segment)
    }

    /**
     * Finds the highest existing segment index for [date] inside [dir].
     *
     * @param dir Log directory to scan.
     * @param date Target calendar date.
     * @return Highest segment index, or `0` when none exist or listing fails.
     * @see [segmentOf]
     */
    private fun selectActiveSegment(dir: Path, date: LocalDate): Int =
        try {
            Files.list(dir)
                .use { stream ->
                    stream.filter { Files.isRegularFile(it) }
                        .map { segmentOf(date, it.fileName.toString()) }
                        .filter { it != null }
                        .map { it!! }
                        .max(Comparator.naturalOrder())
                        .orElse(0)
                }
        } catch (_: IOException) {
            0
        }

    /**
     * Extracts the segment index from [fileName] if it belongs to [date].
     *
     * @param date Expected calendar date.
     * @param fileName File name to parse.
     * @return Segment index, or `null` when [fileName] does not match.
     * @see [selectActiveSegment]
     */
    private fun segmentOf(date: LocalDate, fileName: String): Int? {
        val prefix = dateFormatter.format(date)
        val match = Regex("^$prefix(?:\\.(\\d+))?\\.$EXTENSION$")
            .matchEntire(fileName) ?: return null
        val segment = match.groupValues[1]
            .takeIf(String::isNotEmpty)
        return segment?.toIntOrNull()
            ?: if (segment == null)
                0
            else
                null
    }

    /**
     * Deletes log files older than [retention] at most once per day.
     *
     * @param dir Log directory to clean.
     * @param today Current calendar date.
     * @see [isOlderThan]
     */
    private fun runRetentionIfNeeded(dir: Path, today: LocalDate) {
        if (retentionRunDate == today)
            return
        retentionRunDate = today

        val cutoff = clock.millis() - retention.toMillis()
        try {
            Files.list(dir)
                .use { stream ->
                    stream.filter { Files.isRegularFile(it) }
                        .filter {
                            it.fileName
                                .toString()
                                .matches(LOG_FILE_NAME)
                        }
                        .filter { isOlderThan(it, cutoff) }
                        .forEach { runCatching { Files.deleteIfExists(it) } }
                }
        } catch (_: IOException) {
            // Ignore scanning errors: file logging must never break the application.
        }
    }

    /**
     * Checks whether [file] was last modified before [cutoff].
     *
     * @param file Candidate log file.
     * @param cutoff Epoch millisecond threshold.
     * @return True when [file] is strictly older than [cutoff].
     * @see [runRetentionIfNeeded]
     */
    private fun isOlderThan(file: Path, cutoff: Long): Boolean =
        try {
            Files.getLastModifiedTime(file)
                .toMillis() < cutoff
        } catch (_: IOException) {
            false
        }

    /**
     * Resolves the log file path for [date] and [segment] inside [dir].
     *
     * @param dir Log directory.
     * @param date Log date.
     * @param segment Zero-based segment number.
     * @return Path to the log segment file.
     * @see [open]
     */
    private fun fileFor(dir: Path, date: LocalDate, segment: Int): Path =
        dir.resolve(
            if (segment == 0)
                "${dateFormatter.format(date)}.$EXTENSION"
            else
                "${dateFormatter.format(date)}.$segment.$EXTENSION"
        )

    /**
     * Resolves and caches the target log directory from constructor, environment, property, or cwd.
     *
     * @return Resolved log directory path.
     * @see [requireLogDirectory]
     */
    private fun resolveLogDirectory(): Path {
        logDirectory?.let { return it }
        val envValue = System.getenv(LOG_DIRECTORY_ENV)
            ?.takeIf(String::isNotBlank)
        val propertyValue = System.getProperty(LOG_DIRECTORY_PROPERTY)
            ?.takeIf(String::isNotBlank)
        val path = configuredLogDirectory
            ?: envValue?.let(Paths::get)
            ?: propertyValue?.let(Paths::get)
            ?: Paths.get(System.getProperty("user.dir"), "logs")
        logDirectory = path
        return path
    }

    /**
     * Returns the previously resolved log directory or throws if uninitialized.
     *
     * @return Resolved log directory path.
     * @see [resolveLogDirectory]
     */
    private fun requireLogDirectory(): Path =
        logDirectory ?: throw IllegalStateException("Log directory not resolved")
}
