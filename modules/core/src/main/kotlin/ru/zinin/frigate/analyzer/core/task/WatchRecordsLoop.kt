package ru.zinin.frigate.analyzer.core.task

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import org.springframework.stereotype.Component
import ru.zinin.frigate.analyzer.core.config.properties.RecordsWatcherProperties
import ru.zinin.frigate.analyzer.model.request.CreateRecordingRequest
import ru.zinin.frigate.analyzer.service.helper.RecordingEntityHelper
import ru.zinin.frigate.analyzer.service.helper.RecordingFileHelper
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.ClosedWatchServiceException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE
import java.nio.file.StandardWatchEventKinds.OVERFLOW
import java.nio.file.WatchEvent
import java.nio.file.WatchKey
import java.nio.file.WatchService
import java.nio.file.attribute.BasicFileAttributes
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentMap
import java.util.concurrent.TimeUnit
import kotlin.io.path.absolutePathString

private val logger = KotlinLogging.logger {}

/** After this many unreadable entries the per-entry WARNs collapse into one summary line. */
private const val FAILURE_LOG_LIMIT = 100

/**
 * Frigate's recordings are `.mp4`; anything else under a camera directory — a copier's temporary name
 * (`.name.XXXXXX`, `*.part`), a thumbnail — is not a recording. Shared by ENTRY_CREATE and the catch-up,
 * so the two paths agree on the same input.
 */
private fun isRecordingName(file: Path): Boolean = file.fileName.toString().endsWith(".mp4")

// iter-2 CRITICAL-1: 3 fields per design §5.2.1 — eventsProcessed, eventFailures
// (for onPollCompleted), lastCleanupAt. WatchRecordsLoop.runIteration catches per-event
// exceptions internally and counts them in eventFailures.
data class IterationResult(
    val eventsProcessed: Int,
    val eventFailures: Int,
    val lastCleanupAt: Instant,
)

/**
 * Per-entry filesystem failures that degrade only a single subdirectory (unreadable permissions,
 * directory removed or replaced under the walk). Everything else from `Path.register(...)` — notably
 * `ENOSPC` (inotify watch limit) — is a watch-service-level failure and must abort the walk.
 */
private fun isPerEntryFailure(exc: IOException): Boolean =
    exc is AccessDeniedException || exc is NoSuchFileException || exc is NotDirectoryException

/**
 * Outcome of one [WatchRecordsLoop.registerAllDirs] traversal.
 *
 * [visitedFiles] is the load-bearing number: it counts non-directory entries (files and symlinks)
 * seen ABOVE the camera level. On Frigate's tree it is 0 on every call (first walk, re-walk over a
 * populated map, runIteration sub-walks alike): the walk never lists below [CAMERA_DEPTH], so no
 * `.mp4` is ever enumerated — which is exactly the regression this traversal exists to prevent,
 * observable straight from the log line.
 *
 * [registered] counts NEW insertions only; a repeat walk over already-registered directories
 * reports 0 while still visiting them, so no arithmetic identity ties it to [visitedEntries].
 *
 * [failed] counts unreadable or vanished entries below `start` that the walk skipped. Non-zero
 * means partial blindness until the next full re-registration — an accepted, observable degradation
 * (it is printed in the log line). Two things are deliberately outside it: a failure of the START
 * itself is rethrown so the supervisor retries with backoff — missing, non-directory/symlink,
 * unreadable, or broken mid-iteration — and a SUBdirectory whose stream breaks AFTER it opened (a
 * stale NFS handle, a directory Frigate removed mid-iteration) is logged only — the same exclusion
 * `FirstTimeScanTask.ScanResult.failed` names. So `failed == 0` does not by itself prove the walk
 * saw everything; the WARNs do.
 *
 * Every caller DISCARDS [failed]: it reaches neither `/actuator/health` nor the backoff
 * progression, so "observable" above means the log line and nothing else. That is deliberate — the
 * operator-visible consequence of an unwatched camera directory is that its recordings stop being
 * indexed, and the signal-loss monitor already alerts on exactly that, through a louder channel
 * than a health endpoint nobody opens without a reason.
 */
data class RegistrationResult(
    val registered: Int,
    /**
     * Date subtrees skipped by `isPrunableDate` only. Neither the `CAMERA_DEPTH` stop nor an
     * unreadable entry is counted here, so this is narrower than the name alone suggests.
     */
    val prunedSubtrees: Int,
    val visitedEntries: Int,
    val visitedFiles: Int,
    val failed: Int,
    /**
     * Camera directories (depth [CAMERA_DEPTH] under the root) that got their watch key in THIS walk.
     * A file that was already inside one when the key was taken never produces ENTRY_CREATE —
     * Frigate creates `HH/<camera>/` and drops the first segment in before the key exists — so
     * [WatchRecordsLoop.runIteration] indexes their `.mp4` right after a runtime sub-walk. The
     * startup walk and a WatchService re-creation ignore the list: nothing is enumerated there.
     */
    val newCameraDirs: List<Path>,
)

/**
 * Outcome of [WatchRecordsLoop.indexExistingRecordings]: `.mp4` files of one camera directory indexed
 * create-or-find, and the ones that could not be — a failed parse or create, or the directory itself
 * unlistable, which counts once.
 */
internal data class CatchUpResult(
    val indexed: Int,
    val failed: Int,
)

@Component
class WatchRecordsLoop(
    private val recordsWatcherProperties: RecordsWatcherProperties,
    private val recordingEntityHelper: RecordingEntityHelper,
    private val recordingFileHelper: RecordingFileHelper,
    private val clock: Clock,
) {
    suspend fun runIteration(
        watchService: WatchService,
        registeredDirs: ConcurrentMap<Path, WatchKey>,
        lastCleanupAt: Instant,
    ): IterationResult {
        val key = watchService.poll(POLL_PERIOD_MS, TimeUnit.MILLISECONDS)
        var processed = 0
        var eventFailures = 0
        if (key != null) {
            // key.watchable() returns Watchable; for keys produced by Path.register(...) it's always Path.
            // This is the WatchService contract — no ClassCastException is possible here.
            val dir = key.watchable() as Path
            var overflowed = false
            try {
                for (event in key.pollEvents()) {
                    if (event.kind() == OVERFLOW) {
                        // The JDK keeps at most 512 pending events per key; past that it drops ALL
                        // pending events of the key, queues one OVERFLOW and folds every later event into
                        // its count until the key is polled (the kernel's IN_Q_OVERFLOW reaches every key
                        // the same way). So an OVERFLOW comes alone in its batch, and everything created
                        // since the previous poll has to come from a listing. Frigate creates at most 360
                        // files per camera-hour, but a copier that writes under a temporary name and
                        // renames makes two events per file, so a watcher that falls behind such a copy
                        // can overflow. The directory is re-listed once, after the loop.
                        overflowed = true
                        continue
                    }
                    if (event.kind() != ENTRY_CREATE) continue

                    @Suppress("UNCHECKED_CAST")
                    val ev = event as WatchEvent<Path>
                    val fullPath = dir.resolve(ev.context())
                    logger.debug { "New file created: $fullPath" }

                    // iter-2 CRITICAL-1 / D2: per-event exception isolation. Generic Exception is counted
                    // in eventFailures so one bad file doesn't kill the whole batch. ClosedWatchServiceException
                    // and CancellationException are rethrown so the supervisor can react (recreate watcher /
                    // honor cancel). Note: if WatchService.poll() itself throws ClosedWatchServiceException
                    // (the more common case), it propagates from the outer call — supervisor handles it
                    // the same way.
                    try {
                        if (Files.isDirectory(fullPath)) {
                            val withinPeriod =
                                isWithinWatchPeriod(
                                    fullPath,
                                    recordsWatcherProperties.folder,
                                    recordsWatcherProperties.watchPeriod,
                                    clock,
                                )
                            if (withinPeriod) {
                                val registration = registerAllDirs(fullPath, watchService, registeredDirs)
                                // A file that was already inside a camera directory when its key was
                                // taken never produces ENTRY_CREATE; the first segment of every hour
                                // lands that way. The event itself still counts once in `processed`.
                                registration.newCameraDirs.forEach { cameraDir ->
                                    eventFailures += indexExistingRecordings(cameraDir).failed
                                }
                            } else {
                                logger.info { "Skipping old directory: $fullPath" }
                            }
                        } else if (!isRecordingName(fullPath)) {
                            // A copier's temporary name (rsync's ".name.XXXXXX", "*.part") or another
                            // foreign file: the final name arrives as its own ENTRY_CREATE. Skipped as the
                            // catch-up skips it — neither processed nor a failure, so a bulk copy does not
                            // flap health with one WARN and one failure per temporary file.
                            logger.debug { "Skipping non-recording file: $fullPath" }
                            continue
                        } else {
                            val attrs = Files.readAttributes(fullPath, BasicFileAttributes::class.java)
                            val recordingId = indexRecording(fullPath, attrs.creationTime().toInstant())
                            logger.info { "Recording id: $recordingId" }
                        }
                        processed++
                    } catch (e: ClosedWatchServiceException) {
                        throw e // bubble up — supervisor recreates WatchService
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.warn(e) { "Event processing failed for $fullPath; counted as failure" }
                        eventFailures++
                    }
                }
                if (overflowed) {
                    logger.warn { "Watch events lost (OVERFLOW) in $dir: re-listing it" }
                    // Same isolation as an event: a failed re-list is counted, not fatal. A recording the
                    // re-list indexes counts as processed: it stands in for its lost ENTRY_CREATE, and
                    // a re-list that recovers files beside one failure must not read as an iteration
                    // with no success, which the supervisor backs off on.
                    try {
                        val recovered = recoverLostEvents(dir, watchService, registeredDirs)
                        processed += recovered.indexed
                        eventFailures += recovered.failed
                    } catch (e: ClosedWatchServiceException) {
                        throw e
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.warn(e) { "Re-listing $dir after OVERFLOW failed; counted as failure" }
                        eventFailures++
                    }
                }
            } finally {
                if (!key.reset()) {
                    registeredDirs.remove(dir)
                }
            }
        }

        val now = Instant.now(clock)
        val newLastCleanup =
            if (Duration.between(lastCleanupAt, now) >= recordsWatcherProperties.cleanupInterval) {
                cleanupExpiredDirs(registeredDirs)
                now
            } else {
                lastCleanupAt
            }
        return IterationResult(eventsProcessed = processed, eventFailures = eventFailures, lastCleanupAt = newLastCleanup)
    }

    fun registerAllDirs(
        start: Path,
        watchService: WatchService,
        registeredDirs: ConcurrentMap<Path, WatchKey>,
    ): RegistrationResult {
        val root = recordsWatcherProperties.folder
        // Computed once for the whole walk: a traversal that crosses midnight would otherwise
        // apply two different cutoffs to different branches of the same tree. The window check is
        // deliberately duplicated with runIteration's pre-check — registerAllDirs must stay
        // correct for ANY start, whoever calls it.
        val cutoff = watchCutoff(recordsWatcherProperties.watchPeriod, clock)
        var registered = 0
        var pruned = 0
        var visited = 0
        var visitedFiles = 0
        var failed = 0
        val newCameraDirs = mutableListOf<Path>()
        var misplacedDateReported = false
        val startedAt = System.nanoTime()

        fun recordFailure(
            path: Path,
            exc: IOException,
        ) {
            failed++
            if (failed <= FAILURE_LOG_LIMIT) {
                logger.warn { "Registration: skipping unreadable entry $path (${exc.message})" }
                logger.debug(exc) { "Registration: failure details for $path" }
            }
        }

        // Strict start check without FOLLOW_LINKS: a missing, unreadable, plain-file, or symlinked
        // start must fail and remain retryable by ensureWatchService instead of reporting health UP
        // over an empty map.
        val startAttrs = Files.readAttributes(start, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!startAttrs.isDirectory) {
            throw NotDirectoryException(start.toString())
        }

        val pending = ArrayDeque<Path>()
        pending.addLast(start)

        while (pending.isNotEmpty()) {
            val dir = pending.removeLast()
            visited++
            val depth = depthFromRoot(dir, root)

            // Nothing below a camera directory ever holds a watch key, from EITHER call path:
            // runIteration may pass a start deeper than CAMERA_DEPTH, and a key taken there would
            // silently vanish after the WatchService is recreated — the startup walk would never
            // restore it.
            if (depth > CAMERA_DEPTH) {
                continue
            }
            // The date check runs at EVERY level, not just at depth 1: it is pure string work, and
            // that keeps the PRUNE independent of where dates actually sit. Descent is what depth
            // controls — and with it camera registration, which is why the misplaced-root detector
            // below exists.
            if (isPrunableDate(dir, root, cutoff)) {
                pruned++
                continue
            }
            if (!misplacedDateReported && isDateAtUnexpectedDepth(dir, root)) {
                misplacedDateReported = true
                logger.warn {
                    "Registration: date directory at unexpected depth: $dir — " +
                        "check FRIGATE_RECORDS_FOLDER (it probably points one level above the recordings root)"
                }
            }

            // Register the watch key BEFORE opening DirectoryStream(dir).
            // Files.walkFileTree opens DirectoryStream (opendir) before preVisitDirectory runs; on
            // btrfs (and per POSIX readdir(3)) entries created after opendir() are omitted from that
            // stream, so a subdirectory created between opendir() and dir.register() (e.g. Frigate's
            // os.makedirs("HH/cam4") or "YYYY-MM-DD/00/cam4") is missed by BOTH the walk and inotify.
            // Registering first closes the TOCTOU window: anything created before register() already
            // exists when opendir() runs, and anything created after register() emits ENTRY_CREATE.
            var addedKey: WatchKey? = null
            try {
                registeredDirs.computeIfAbsent(dir) {
                    val k = dir.register(watchService, ENTRY_CREATE)
                    registered++
                    // add(), not +=: Path is itself an Iterable<Path>, so += would pick the
                    // collection overload and splice the path's name elements into the list.
                    if (depth == CAMERA_DEPTH) newCameraDirs.add(dir)
                    addedKey = k
                    k
                }
            } catch (e: IOException) {
                if (dir == start || !isPerEntryFailure(e)) throw e
                recordFailure(dir, e)
                continue
            }

            if (depth >= CAMERA_DEPTH) {
                continue
            }

            val stream =
                try {
                    Files.newDirectoryStream(dir)
                } catch (e: IOException) {
                    addedKey?.let { key ->
                        key.cancel()
                        registeredDirs.remove(dir, key)
                        registered--
                    }
                    if (dir == start) throw e
                    recordFailure(dir, e)
                    continue
                }

            val subdirs = mutableListOf<Path>()
            try {
                stream.use { entries ->
                    for (entry in entries) {
                        val attrs =
                            try {
                                Files.readAttributes(entry, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                            } catch (e: IOException) {
                                visited++
                                recordFailure(entry, e)
                                continue
                            }
                        if (attrs.isDirectory) {
                            subdirs.add(entry)
                        } else {
                            visited++
                            visitedFiles++
                        }
                    }
                }
            } catch (e: DirectoryIteratorException) {
                val cause: Throwable = e.cause ?: e
                // Stream broke mid-iteration (stale NFS handle, volume pulled, dir removed): a
                // broken start stays fatal so ensureWatchService retries; a broken subdirectory is
                // logged only, matching FirstTimeScanTask.ScanResult.failed.
                if (dir == start) throw cause
                logger.warn { "Registration: error after visiting $dir (${cause.message})" }
                logger.debug(cause) { "Registration: failure details for $dir" }
            } catch (e: IOException) {
                if (dir == start) throw e
                logger.warn { "Registration: error after visiting $dir (${e.message})" }
                logger.debug(e) { "Registration: failure details for $dir" }
            }

            for (i in subdirs.lastIndex downTo 0) {
                pending.addLast(subdirs[i])
            }
        }

        if (failed > FAILURE_LOG_LIMIT) {
            logger.warn { "Registration: ${failed - FAILURE_LOG_LIMIT} more unreadable entries suppressed" }
        }
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
        logger.info {
            "Registered $registered dirs, pruned $pruned date subtrees, " +
                "visited $visited entries ($visitedFiles files, $failed failed) in ${elapsedMs}ms"
        }
        // Named, not positional: five adjacent Ints in a row means a field swap would compile
        // silently and only the count assertions would catch it.
        return RegistrationResult(
            registered = registered,
            prunedSubtrees = pruned,
            visitedEntries = visited,
            visitedFiles = visitedFiles,
            failed = failed,
            newCameraDirs = newCameraDirs,
        )
    }

    /**
     * Re-lists [dir] after its watch key overflowed, so the recordings whose events the JDK dropped are
     * indexed after all. A camera directory is listed as a new one is ([indexExistingRecordings]); a
     * directory above it — an hour, a date, the root — is walked again ([registerAllDirs]), which
     * registers the subdirectories whose ENTRY_CREATE was lost and lists the camera directories among
     * them. Returns what the listings indexed and what failed, summed over the directories listed.
     *
     * The kernel's IN_Q_OVERFLOW reaches every key: then every camera directory in the window is listed
     * once — a walk lists only the ones it registers for the first time — and the directories above them
     * are walked again. At the default `WATCH_PERIOD` that is two days of recordings, one listing and
     * one database lookup per camera directory.
     */
    internal suspend fun recoverLostEvents(
        dir: Path,
        watchService: WatchService,
        registeredDirs: ConcurrentMap<Path, WatchKey>,
    ): CatchUpResult {
        if (depthFromRoot(dir, recordsWatcherProperties.folder) == CAMERA_DEPTH) {
            return indexExistingRecordings(dir)
        }
        var indexed = 0
        var failed = 0
        for (cameraDir in registerAllDirs(dir, watchService, registeredDirs).newCameraDirs) {
            val result = indexExistingRecordings(cameraDir)
            indexed += result.indexed
            failed += result.failed
        }
        return CatchUpResult(indexed = indexed, failed = failed)
    }

    /**
     * Indexes the `.mp4` files already inside [cameraDir]: a camera directory this process has just
     * taken a watch key on, or one whose events overflowed ([recoverLostEvents]). Direct children only,
     * in name order, regular files only — symlinks, nested directories and foreign files (thumbnails,
     * temp files) are skipped silently. One lookup first finds the paths the database already has, and
     * only the rest go through create-or-find, so a re-list does not log a "Recording already exists"
     * WARN for every file it finds indexed. A file that raced the registration and also arrives as
     * ENTRY_CREATE still ends up as one row and one such WARN.
     *
     * Throws only on cancellation. A file that fails is counted and skipped; a directory that cannot
     * be listed (removed under us) counts as one failure. Per-file WARNs collapse into one summary
     * after [FAILURE_LOG_LIMIT], as in [registerAllDirs]: a database outage during a bulk copy fails
     * every file of every new directory.
     */
    internal suspend fun indexExistingRecordings(cameraDir: Path): CatchUpResult {
        val children =
            try {
                Files.newDirectoryStream(cameraDir).use { entries -> entries.sortedBy { it.fileName.toString() } }
            } catch (e: Exception) {
                // IOException on open, or DirectoryIteratorException (unchecked) mid-iteration. Nothing
                // here suspends, so a CancellationException cannot be swallowed.
                logger.warn { "Catch-up: cannot list $cameraDir (${e.message})" }
                return CatchUpResult(indexed = 0, failed = 1)
            }
        // By name before any stat: a copier's temporary file can be renamed away before its stat.
        val recordings = children.filter { isRecordingName(it) }
        val known = indexedAlready(cameraDir, recordings)
        var indexed = 0
        var failed = 0
        for (file in recordings) {
            if (file.absolutePathString() in known) continue
            try {
                val attrs = Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                if (!attrs.isRegularFile) continue
                indexRecording(file, attrs.creationTime().toInstant())
                indexed++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed++
                if (failed <= FAILURE_LOG_LIMIT) {
                    logger.warn { "Catch-up: skipping $file (${e.message})" }
                    logger.debug(e) { "Catch-up: failure details for $file" }
                }
            }
        }
        if (failed > FAILURE_LOG_LIMIT) {
            logger.warn { "Catch-up: ${failed - FAILURE_LOG_LIMIT} more failures in $cameraDir suppressed" }
        }
        if (indexed > 0) {
            logger.info { "Catch-up: indexed $indexed recordings already present in $cameraDir" }
        }
        return CatchUpResult(indexed = indexed, failed = failed)
    }

    /**
     * The paths among [files] that the database already has, in one query. A failed lookup is logged
     * and taken as "none": create-or-find then decides for every file, as it did before the lookup.
     */
    private suspend fun indexedAlready(
        cameraDir: Path,
        files: List<Path>,
    ): Set<String> {
        if (files.isEmpty()) return emptySet()
        return try {
            recordingEntityHelper.findExistingFilePaths(files.map { it.absolutePathString() })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn {
                "Catch-up: cannot look up the recordings already indexed in $cameraDir (${e.message}); " +
                    "creating or finding each"
            }
            emptySet()
        }
    }

    /** Create-or-find of one recording file; shared by ENTRY_CREATE and [indexExistingRecordings]. */
    private suspend fun indexRecording(
        file: Path,
        createdAt: Instant,
    ): UUID {
        val recordingFile = recordingFileHelper.parse(file)
        return recordingEntityHelper.createRecording(
            CreateRecordingRequest(
                filePath = file.absolutePathString(),
                fileCreationTimestamp = createdAt,
                camId = recordingFile.camId,
                recordDate = recordingFile.date,
                recordTime = recordingFile.time,
                recordTimestamp = recordingFile.timestamp,
            ),
        )
    }

    // Single-writer invariant: cleanupExpiredDirs() and event processing run on the same
    // dedicated dispatcher thread (Dispatchers.IO.limitedParallelism(1)) — ConcurrentHashMap
    // is used only so the HealthIndicator bean can safely read .size from another thread.
    private fun cleanupExpiredDirs(registeredDirs: ConcurrentMap<Path, WatchKey>) {
        var removed = 0
        registeredDirs.entries.removeIf { (dir, watchKey) ->
            if (!isWithinWatchPeriod(dir, recordsWatcherProperties.folder, recordsWatcherProperties.watchPeriod, clock)) {
                watchKey.cancel()
                removed++
                true
            } else {
                false
            }
        }
        if (removed > 0) {
            logger.info { "Cleanup: removed $removed expired watch keys. Active watches: ${registeredDirs.size}" }
        }
    }

    private companion object {
        const val POLL_PERIOD_MS: Long = 500L
    }
}
