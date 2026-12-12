package ru.zinin.frigate.analyzer.core.task

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import ru.zinin.frigate.analyzer.core.config.properties.RecordsWatcherProperties
import ru.zinin.frigate.analyzer.model.dto.RecordingFileDto
import ru.zinin.frigate.analyzer.model.request.CreateRecordingRequest
import ru.zinin.frigate.analyzer.service.helper.RecordingEntityHelper
import ru.zinin.frigate.analyzer.service.helper.RecordingFileHelper
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds
import java.nio.file.WatchEvent
import java.nio.file.WatchKey
import java.nio.file.WatchService
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class WatchRecordsLoopTest {
    private val recordingEntityHelper = mockk<RecordingEntityHelper>()
    private val recordingFileHelper = mockk<RecordingFileHelper>()
    private val properties =
        RecordsWatcherProperties(
            folder = Path.of("/mnt/data/frigate/recordings"),
            watchPeriod = Duration.ofDays(1),
            cleanupInterval = Duration.ofHours(1),
        )
    private val clock = Clock.fixed(Instant.parse("2026-05-23T12:00:00Z"), ZoneOffset.UTC)

    private val loop =
        WatchRecordsLoop(
            recordsWatcherProperties = properties,
            recordingEntityHelper = recordingEntityHelper,
            recordingFileHelper = recordingFileHelper,
            clock = clock,
        )

    @Test
    fun `runIteration returns zero processed events when poll times out`() =
        runTest {
            val watchService = mockk<WatchService>()
            every { watchService.poll(any<Long>(), any<TimeUnit>()) } returns null
            val dirs = ConcurrentHashMap<Path, WatchKey>()
            val lastCleanup = Instant.now(clock)

            val result = loop.runIteration(watchService, dirs, lastCleanup)

            assertEquals(0, result.eventsProcessed)
            assertEquals(lastCleanup, result.lastCleanupAt)
            assertEquals(0, result.eventFailures)
            verify { watchService.poll(any<Long>(), any<TimeUnit>()) }
        }

    @Test
    fun `runIteration creates recording for new mp4 file`() =
        runTest {
            val watchService = mockk<WatchService>()
            val key = mockk<WatchKey>()
            val event = mockk<WatchEvent<Path>>()

            // Use a real tempdir + real file — Files.* statics are otherwise hard to stub.
            val tmpDir = Files.createTempDirectory("wrl-test")
            try {
                val realDir = tmpDir.resolve("2026-05-23/12/cam1")
                Files.createDirectories(realDir)
                val fileName = Path.of("cam1-2026-05-23-12.14.27.mp4")
                val realFile = realDir.resolve(fileName.toString())
                Files.createFile(realFile)

                every { watchService.poll(any<Long>(), any<TimeUnit>()) } returns key
                every { key.watchable() } returns realDir
                every { key.reset() } returns true
                every { event.kind() } returns StandardWatchEventKinds.ENTRY_CREATE
                every { event.context() } returns fileName
                every { key.pollEvents() } returns listOf(event)

                coEvery { recordingEntityHelper.createRecording(any()) } returns UUID.randomUUID()
                // Use a real RecordingFileDto rather than mockk — DTO is a tiny data class.
                every { recordingFileHelper.parse(any()) } returns
                    RecordingFileDto(
                        basePath = realDir.toAbsolutePath().toString(),
                        camId = "cam1",
                        date = LocalDate.of(2026, 5, 23),
                        time = LocalTime.of(12, 14, 27),
                        timestamp = Instant.parse("2026-05-23T12:14:27Z"),
                    )

                val dirs = ConcurrentHashMap<Path, WatchKey>()
                val result = loop.runIteration(watchService, dirs, Instant.now(clock))

                assertEquals(1, result.eventsProcessed)
                assertEquals(0, result.eventFailures)
                coVerify(exactly = 1) { recordingEntityHelper.createRecording(any()) }
                // file path is not a directory -> registerAllDirs not called
                assertEquals(0, dirs.size)
            } finally {
                tmpDir.toFile().deleteRecursively()
            }
        }

    @Test
    fun `runIteration registers new directory and does not call createRecording`() =
        runTest {
            val tmpDir = Files.createTempDirectory("wrl-test-dir")
            val watchService = FileSystems.getDefault().newWatchService()
            try {
                tmpDir.register(watchService, StandardWatchEventKinds.ENTRY_CREATE)
                val loopWithTmpRoot =
                    WatchRecordsLoop(
                        recordsWatcherProperties =
                            RecordsWatcherProperties(
                                folder = tmpDir,
                                watchPeriod = Duration.ofDays(365),
                                cleanupInterval = Duration.ofHours(1),
                            ),
                        recordingEntityHelper = recordingEntityHelper,
                        recordingFileHelper = recordingFileHelper,
                        clock = clock,
                    )
                Files.createDirectory(tmpDir.resolve("2026-05-23"))

                // Retry runIteration up to 5s — OS event delivery is non-deterministic on slow runners
                // (macOS WatchService can lag seconds, CI runners are unpredictable).
                val deadline = System.currentTimeMillis() + 5_000
                var result: IterationResult? = null
                while (System.currentTimeMillis() < deadline) {
                    result = loopWithTmpRoot.runIteration(watchService, ConcurrentHashMap(), Instant.now(clock))
                    if (result.eventsProcessed > 0) break
                }

                coVerify(exactly = 0) { recordingEntityHelper.createRecording(any()) }
                assertEquals(1, result?.eventsProcessed)
                assertEquals(0, result?.eventFailures)
            } finally {
                watchService.close()
                tmpDir.toFile().deleteRecursively()
            }
        }

    @Test
    fun `runIteration counts parse failure in eventFailures and continues`() =
        runTest {
            val watchService = mockk<WatchService>()
            val key = mockk<WatchKey>()
            val event = mockk<WatchEvent<Path>>()
            val tmpDir = Files.createTempDirectory("wrl-test-parse")
            try {
                val realDir = tmpDir.resolve("2026-05-23/12/cam1")
                Files.createDirectories(realDir)
                val realFile = realDir.resolve("bogus.mp4")
                Files.createFile(realFile)
                every { watchService.poll(any<Long>(), any<TimeUnit>()) } returns key
                every { key.watchable() } returns realDir
                every { key.reset() } returns true
                every { event.kind() } returns StandardWatchEventKinds.ENTRY_CREATE
                every { event.context() } returns Path.of("bogus.mp4")
                every { key.pollEvents() } returns listOf(event)
                every { recordingFileHelper.parse(any()) } throws IllegalArgumentException("bogus filename")

                val result = loop.runIteration(watchService, ConcurrentHashMap(), Instant.now(clock))

                assertEquals(0, result.eventsProcessed)
                assertEquals(1, result.eventFailures)
                coVerify(exactly = 0) { recordingEntityHelper.createRecording(any()) }
            } finally {
                tmpDir.toFile().deleteRecursively()
            }
        }

    @Test
    fun `runIteration skips foreign files without counting failures`() =
        runTest {
            val watchService = mockk<WatchService>()
            val key = mockk<WatchKey>()
            val present = mockk<WatchEvent<Path>>()
            val vanished = mockk<WatchEvent<Path>>()
            val tmpDir = Files.createTempDirectory("wrl-test-foreign")
            try {
                val realDir = tmpDir.resolve("2026-05-23/12/cam1")
                Files.createDirectories(realDir)
                // A copier's temporary names: rsync writes ".<name>.<random>" and renames it afterwards
                // (the rename arrives as its own ENTRY_CREATE); a "*.part" may already be renamed away
                // by the time its event is polled. Neither carries anything to index.
                Files.createFile(realDir.resolve(".00.35.mp4.AbC123"))
                every { watchService.poll(any<Long>(), any<TimeUnit>()) } returns key
                every { key.watchable() } returns realDir
                every { key.reset() } returns true
                every { present.kind() } returns StandardWatchEventKinds.ENTRY_CREATE
                every { present.context() } returns Path.of(".00.35.mp4.AbC123")
                every { vanished.kind() } returns StandardWatchEventKinds.ENTRY_CREATE
                every { vanished.context() } returns Path.of("00.45.mp4.part")
                every { key.pollEvents() } returns listOf(present, vanished)
                every { recordingFileHelper.parse(any()) } throws IllegalArgumentException("not a recording name")

                val result = loop.runIteration(watchService, ConcurrentHashMap(), Instant.now(clock))

                assertEquals(0, result.eventsProcessed)
                assertEquals(0, result.eventFailures, "a bulk copy must not flap health with its temporary files")
                verify(exactly = 0) { recordingFileHelper.parse(any()) }
                coVerify(exactly = 0) { recordingEntityHelper.createRecording(any()) }
            } finally {
                tmpDir.toFile().deleteRecursively()
            }
        }

    @Test
    fun `runIteration runs cleanup when interval elapsed`() =
        runTest {
            val watchService = mockk<WatchService>()
            every { watchService.poll(any<Long>(), any<TimeUnit>()) } returns null
            val tmpDir = Files.createTempDirectory("wrl-test-cleanup")
            try {
                val oldDirPath = tmpDir.resolve("2025-01-01") // far outside watchPeriod
                Files.createDirectories(oldDirPath)
                val oldKey = mockk<WatchKey>(relaxed = true)
                val dirs = ConcurrentHashMap<Path, WatchKey>().apply { put(oldDirPath, oldKey) }
                val staleLastCleanup = Instant.parse("2026-05-23T10:00:00Z")
                // clock = 2026-05-23T12:00:00Z, cleanupInterval = 1h -> 2h elapsed -> cleanup fires
                val loopWithTmpRoot =
                    WatchRecordsLoop(
                        recordsWatcherProperties =
                            RecordsWatcherProperties(
                                folder = tmpDir,
                                watchPeriod = Duration.ofDays(1),
                                cleanupInterval = Duration.ofHours(1),
                            ),
                        recordingEntityHelper = recordingEntityHelper,
                        recordingFileHelper = recordingFileHelper,
                        clock = clock,
                    )

                val result = loopWithTmpRoot.runIteration(watchService, dirs, staleLastCleanup)

                assertEquals(0, dirs.size, "Old dir should be cleaned up")
                verify { oldKey.cancel() }
                assertNotEquals(staleLastCleanup, result.lastCleanupAt, "lastCleanupAt should advance")
            } finally {
                tmpDir.toFile().deleteRecursively()
            }
        }

    private fun loopFor(
        root: Path,
        watchPeriod: Duration = Duration.ofDays(1),
    ) = WatchRecordsLoop(
        recordsWatcherProperties =
            RecordsWatcherProperties(
                folder = root,
                watchPeriod = watchPeriod,
                cleanupInterval = Duration.ofHours(1),
            ),
        recordingEntityHelper = recordingEntityHelper,
        recordingFileHelper = recordingFileHelper,
        clock = clock,
    )

    // --- registerAllDirs ---

    @Test
    fun `registerAllDirs registers root in-window dates hours and cameras`() {
        val root = Files.createTempDirectory("rad-registers")
        val watchService = FileSystems.getDefault().newWatchService()
        try {
            buildCanonicalTree(root)
            val dirs = ConcurrentHashMap<Path, WatchKey>()

            val result = loopFor(root).registerAllDirs(root, watchService, dirs)

            assertEquals(15, result.registered)
            assertEquals(canonicalRegisteredDirs(root), dirs.keys.toSet())
        } finally {
            watchService.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `registerAllDirs never enumerates recording files`() {
        val root = Files.createTempDirectory("rad-no-files")
        val watchService = FileSystems.getDefault().newWatchService()
        try {
            buildCanonicalTree(root)
            val dirs = ConcurrentHashMap<Path, WatchKey>()

            val result = loopFor(root).registerAllDirs(root, watchService, dirs)

            // 48 .mp4 files exist on disk. None of them may ever be enumerated: the walk stops at
            // the camera level, and visitedFiles counts non-directory entries seen above it.
            assertEquals(17, result.visitedEntries)
            assertEquals(0, result.visitedFiles, "no recording file may be enumerated during registration")
        } finally {
            watchService.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `registerAllDirs prunes out-of-window date subtrees`() {
        val root = Files.createTempDirectory("rad-prunes")
        val watchService = FileSystems.getDefault().newWatchService()
        try {
            buildCanonicalTree(root)
            val dirs = ConcurrentHashMap<Path, WatchKey>()

            val result = loopFor(root).registerAllDirs(root, watchService, dirs)

            assertEquals(2, result.prunedSubtrees)
            assertTrue(
                dirs.keys.none { key -> CANONICAL_DATES_OUT_OF_WINDOW.any { key.toString().contains(it) } },
                "no directory under an out-of-window date may be registered",
            )
        } finally {
            watchService.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `registerAllDirs does not descend below the camera level`() {
        val root = Files.createTempDirectory("rad-camera-depth")
        val watchService = FileSystems.getDefault().newWatchService()
        try {
            buildCanonicalTree(root)
            val nested = root.resolve("2026-05-23/00/cam1/nested")
            Files.createDirectories(nested)
            val dirs = ConcurrentHashMap<Path, WatchKey>()

            val result = loopFor(root).registerAllDirs(root, watchService, dirs)

            assertFalse(dirs.containsKey(nested))
            assertEquals(17, result.visitedEntries, "the camera directory's contents must not be enumerated")
            assertEquals(0, result.visitedFiles)
        } finally {
            watchService.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `registerAllDirs registers the root even though it carries no date`() {
        val root = Files.createTempDirectory("rad-root")
        val watchService = FileSystems.getDefault().newWatchService()
        try {
            buildCanonicalTree(root)
            val dirs = ConcurrentHashMap<Path, WatchKey>()

            loopFor(root).registerAllDirs(root, watchService, dirs)

            assertTrue(dirs.containsKey(root), "the root must stay watched so new date dirs are noticed")
        } finally {
            watchService.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `registerAllDirs handles a start below the root`() {
        val root = Files.createTempDirectory("rad-substart")
        val watchService = FileSystems.getDefault().newWatchService()
        try {
            buildCanonicalTree(root)
            val dirs = ConcurrentHashMap<Path, WatchKey>()

            // This is the runIteration call-site: a freshly created date directory.
            val result = loopFor(root).registerAllDirs(root.resolve("2026-05-23"), watchService, dirs)

            assertEquals(7, result.registered)
            assertEquals(0, result.prunedSubtrees)
            assertEquals(7, result.visitedEntries)
            assertEquals(0, result.visitedFiles)
            assertFalse(dirs.containsKey(root))
        } finally {
            watchService.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `registerAllDirs is idempotent`() {
        val root = Files.createTempDirectory("rad-idempotent")
        val watchService = FileSystems.getDefault().newWatchService()
        try {
            buildCanonicalTree(root)
            val dirs = ConcurrentHashMap<Path, WatchKey>()
            val loop = loopFor(root)

            loop.registerAllDirs(root, watchService, dirs)
            val second = loop.registerAllDirs(root, watchService, dirs)

            assertEquals(0, second.registered)
            assertEquals(2, second.prunedSubtrees)
            assertEquals(17, second.visitedEntries)
            assertEquals(0, second.visitedFiles)
            assertEquals(15, dirs.size)
        } finally {
            watchService.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `registerAllDirs skips an unreadable directory instead of aborting`() {
        val root = Files.createTempDirectory("rad-unreadable")
        val watchService = FileSystems.getDefault().newWatchService()
        val locked = root.resolve("2026-05-23/00")
        try {
            buildCanonicalTree(root)
            Files.setPosixFilePermissions(locked, emptySet<PosixFilePermission>())
            // Under root (typical CI containers) chmod 000 does not restrict access, the assumption
            // below is always false and the test silently skips — the chmod-000 integration path
            // has coverage only on machines with a regular UID (the per-entry skip logic itself is
            // also covered deterministically via SnapshotOnOpenFileSystem below).
            assumeTrue(
                runCatching { Files.newDirectoryStream(locked).use { it.iterator().hasNext() } }.isFailure,
                "chmod 000 does not restrict this user (running as root?) — cannot simulate an unreadable directory",
            )
            val dirs = ConcurrentHashMap<Path, WatchKey>()

            val result = loopFor(root).registerAllDirs(root, watchService, dirs)

            // 15 expected minus the locked hour directory and its two cameras.
            assertEquals(12, result.registered)
            assertEquals(1, result.failed)
            // 12 registered + 2 pruned + 1 failed; the locked cameras are never reached.
            assertEquals(15, result.visitedEntries)
            assertFalse(dirs.containsKey(locked))
            assertTrue(dirs.containsKey(root.resolve("2026-05-23/01/cam1")))
            assertTrue(dirs.containsKey(root.resolve("2026-05-22/01/cam2")))
        } finally {
            runCatching {
                Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwx------"))
            }
            watchService.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `registerAllDirs visits but does not register a stray file at the date level`() {
        val root = Files.createTempDirectory("rad-stray")
        val watchService = FileSystems.getDefault().newWatchService()
        try {
            buildCanonicalTree(root)
            val stray = root.resolve("2026-05-23/stray.txt")
            Files.createFile(stray)
            val dirs = ConcurrentHashMap<Path, WatchKey>()

            val result = loopFor(root).registerAllDirs(root, watchService, dirs)

            // A foreign file above the camera level is visited (that is unavoidable) but never
            // registered; visitedFiles counts exactly it, keeping the invariant observable.
            assertEquals(15, result.registered)
            assertEquals(18, result.visitedEntries)
            assertEquals(1, result.visitedFiles)
            assertFalse(dirs.containsKey(stray))
        } finally {
            watchService.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `registerAllDirs does not register a start below the camera level`() {
        val root = Files.createTempDirectory("rad-deep-start")
        val watchService = FileSystems.getDefault().newWatchService()
        try {
            buildCanonicalTree(root)
            val nested = root.resolve("2026-05-23/00/cam1/nested")
            Files.createDirectories(nested)
            val dirs = ConcurrentHashMap<Path, WatchKey>()

            // runIteration passes freshly created directories as start. One below the camera level
            // must not acquire a watch key: the startup walk would never restore it after the
            // WatchService is recreated, so it would silently vanish.
            val result = loopFor(root).registerAllDirs(nested, watchService, dirs)

            assertEquals(0, result.registered)
            assertEquals(1, result.visitedEntries)
            assertTrue(dirs.isEmpty())
        } finally {
            watchService.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `registerAllDirs throws when the start does not exist`() {
        val root = Files.createTempDirectory("rad-missing-start")
        val watchService = FileSystems.getDefault().newWatchService()
        try {
            val dirs = ConcurrentHashMap<Path, WatchKey>()

            // A typo in FRIGATE_RECORDS_FOLDER or an unmounted NFS volume must stay retryable:
            // ensureWatchService treats the throw as a registration failure and backs off —
            // a silently "successful" empty registration would leave health stuck DOWN forever.
            assertThrows<NoSuchFileException> {
                loopFor(root).registerAllDirs(root.resolve("gone"), watchService, dirs)
            }
            assertTrue(dirs.isEmpty())
        } finally {
            watchService.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `registerAllDirs throws when the start is a symlink`() {
        val root = Files.createTempDirectory("rad-symlink-start")
        val watchService = FileSystems.getDefault().newWatchService()
        try {
            buildCanonicalTree(root)
            val link = root.resolve("latest")
            Files.createSymbolicLink(link, root.resolve("2026-05-23"))
            val dirs = ConcurrentHashMap<Path, WatchKey>()

            // The walk runs without FOLLOW_LINKS, so a symlinked start is classified as a FILE
            // and the traversal would end after one visit with nothing registered.
            assertThrows<NotDirectoryException> {
                loopFor(root).registerAllDirs(link, watchService, dirs)
            }
            assertTrue(dirs.isEmpty())
        } finally {
            watchService.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `registerAllDirs degrades to a full walk for a start outside the root`() {
        val root = Files.createTempDirectory("rad-outside-root")
        val outside = Files.createTempDirectory("rad-outside-tree")
        val watchService = FileSystems.getDefault().newWatchService()
        try {
            val leaf = outside.resolve("a/b/c/d")
            Files.createDirectories(leaf)
            Files.createFile(leaf.resolve("file.bin"))
            val dirs = ConcurrentHashMap<Path, WatchKey>()

            // depthFromRoot == -1 for every path here: depth rules do not apply and the walk
            // visits everything — today's behaviour, deliberately preserved.
            val result = loopFor(root).registerAllDirs(outside, watchService, dirs)

            assertEquals(5, result.registered)
            assertEquals(6, result.visitedEntries)
            assertEquals(1, result.visitedFiles)
        } finally {
            watchService.close()
            outside.toFile().deleteRecursively()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `registerAllDirs registers a camera directory created right before its hour directory is watched`() {
        val realRoot = Files.createTempDirectory("rad-hour-race")
        val watchService = FileSystems.getDefault().newWatchService()
        try {
            val realHour = Files.createDirectories(realRoot.resolve("2026-05-23/21"))
            lateinit var wrappedHour: Path
            val events = mutableListOf<String>()
            val fs =
                SnapshotOnOpenFileSystem(
                    delegate = realRoot.fileSystem,
                    onBeforeRegister = { dir ->
                        // Models Frigate's os.makedirs("21/cam4") creating cam4 right before 21 acquires
                        // its inotify watch. If registerAllDirs opens DirectoryStream(21) before calling
                        // 21.register(), btrfs/POSIX omits cam4 from the open stream AND inotify misses it.
                        if (dir == wrappedHour) {
                            events += "register:21"
                            Files.createDirectories(realHour.resolve("cam4"))
                        }
                    },
                    onBeforeOpenStream = { dir ->
                        if (dir == wrappedHour) events += "open:21"
                    },
                )
            val wrappedRoot = fs.wrap(realRoot)
            wrappedHour = fs.wrap(realHour)
            val wrappedCam = wrappedHour.resolve("cam4")
            val dirs = ConcurrentHashMap<Path, WatchKey>()

            val result = loopFor(wrappedRoot).registerAllDirs(wrappedHour, watchService, dirs)

            assertEquals(listOf("register:21", "open:21"), events)
            assertEquals(2, result.registered)
            assertTrue(dirs.containsKey(wrappedHour))
            assertTrue(dirs.containsKey(wrappedCam), "cam4 must be registered even when created just before hour watch")
            assertEquals(listOf(wrappedCam), result.newCameraDirs)
        } finally {
            watchService.close()
            realRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun `registerAllDirs registers hour and camera created right before a new date directory is watched`() {
        val realRoot = Files.createTempDirectory("rad-day-race")
        val watchService = FileSystems.getDefault().newWatchService()
        try {
            val realDate = Files.createDirectories(realRoot.resolve("2026-05-23"))
            lateinit var wrappedDate: Path
            lateinit var wrappedHour: Path
            val events = mutableListOf<String>()
            val fs =
                SnapshotOnOpenFileSystem(
                    delegate = realRoot.fileSystem,
                    onBeforeRegister = { dir ->
                        // Day rollover race (00:00 UTC): Frigate's os.makedirs("2026-05-23/00/cam4")
                        // creates 00 right before 2026-05-23 is watched, and cam4 right before 00 is watched.
                        when (dir) {
                            wrappedDate -> {
                                events += "register:date"
                                Files.createDirectories(realDate.resolve("00"))
                            }

                            wrappedHour -> {
                                events += "register:00"
                                Files.createDirectories(realDate.resolve("00/cam4"))
                            }
                        }
                    },
                    onBeforeOpenStream = { dir ->
                        when (dir) {
                            wrappedDate -> events += "open:date"
                            wrappedHour -> events += "open:00"
                        }
                    },
                )
            val wrappedRoot = fs.wrap(realRoot)
            wrappedDate = fs.wrap(realDate)
            wrappedHour = wrappedDate.resolve("00")
            val wrappedCam = wrappedHour.resolve("cam4")
            val dirs = ConcurrentHashMap<Path, WatchKey>()

            val result = loopFor(wrappedRoot).registerAllDirs(wrappedDate, watchService, dirs)

            assertEquals(listOf("register:date", "open:date", "register:00", "open:00"), events)
            assertEquals(3, result.registered)
            assertTrue(dirs.containsKey(wrappedDate))
            assertTrue(dirs.containsKey(wrappedHour), "hour 00 must be registered on day rollover race")
            assertTrue(dirs.containsKey(wrappedCam), "cam4 must be registered on day rollover race")
            assertEquals(listOf(wrappedCam), result.newCameraDirs)
        } finally {
            watchService.close()
            realRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun `registerAllDirs aborts when registering a subdirectory fails with a watch service IOException`() {
        val realRoot = Files.createTempDirectory("rad-enospc")
        val watchService = FileSystems.getDefault().newWatchService()
        try {
            val realHour = Files.createDirectories(realRoot.resolve("2026-05-23/21"))
            lateinit var wrappedHour: Path
            val fs =
                SnapshotOnOpenFileSystem(
                    delegate = realRoot.fileSystem,
                    onBeforeRegister = { dir ->
                        if (dir == wrappedHour) {
                            throw IOException("User limit of inotify watches reached")
                        }
                    },
                )
            val wrappedRoot = fs.wrap(realRoot)
            wrappedHour = fs.wrap(realHour)
            val dirs = ConcurrentHashMap<Path, WatchKey>()

            assertThrows<IOException> {
                loopFor(wrappedRoot).registerAllDirs(wrappedRoot, watchService, dirs)
            }
            assertFalse(dirs.containsKey(wrappedHour))
        } finally {
            watchService.close()
            realRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun `registerAllDirs skips subdirectories whose registration fails with per-entry IOExceptions`() {
        val realRoot = Files.createTempDirectory("rad-per-entry-register")
        val watchService = FileSystems.getDefault().newWatchService()
        try {
            val realDenied = Files.createDirectories(realRoot.resolve("2026-05-23/00"))
            val realGone = Files.createDirectories(realRoot.resolve("2026-05-23/01"))
            val realReplaced = Files.createDirectories(realRoot.resolve("2026-05-23/02"))
            Files.createDirectories(realRoot.resolve("2026-05-23/03/cam1"))
            lateinit var wrappedDenied: Path
            lateinit var wrappedGone: Path
            lateinit var wrappedReplaced: Path
            val fs =
                SnapshotOnOpenFileSystem(
                    delegate = realRoot.fileSystem,
                    onBeforeRegister = { dir ->
                        when (dir) {
                            wrappedDenied -> throw AccessDeniedException(dir.toString())
                            wrappedGone -> throw NoSuchFileException(dir.toString())
                            wrappedReplaced -> throw NotDirectoryException(dir.toString())
                        }
                    },
                )
            val wrappedRoot = fs.wrap(realRoot)
            wrappedDenied = fs.wrap(realDenied)
            wrappedGone = fs.wrap(realGone)
            wrappedReplaced = fs.wrap(realReplaced)
            val dirs = ConcurrentHashMap<Path, WatchKey>()

            val result = loopFor(wrappedRoot).registerAllDirs(wrappedRoot, watchService, dirs)

            assertEquals(3, result.failed)
            // root + 2026-05-23 + 03 + cam1 = 4; all three failing hour dirs skipped without aborting.
            assertEquals(4, result.registered)
            assertFalse(dirs.containsKey(wrappedDenied))
            assertFalse(dirs.containsKey(wrappedGone))
            assertFalse(dirs.containsKey(wrappedReplaced))
            assertTrue(dirs.containsKey(wrappedRoot.resolve("2026-05-23/03/cam1")))
        } finally {
            watchService.close()
            realRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun `registerAllDirs rolls back watch key when opening a newly registered subdirectory fails`() {
        val realRoot = Files.createTempDirectory("rad-open-fail")
        val watchService = FileSystems.getDefault().newWatchService()
        try {
            val realHour = Files.createDirectories(realRoot.resolve("2026-05-23/00"))
            Files.createDirectories(realRoot.resolve("2026-05-23/01/cam1"))
            lateinit var wrappedHour: Path
            var rolledBackKey: WatchKey? = null
            val fs =
                SnapshotOnOpenFileSystem(
                    delegate = realRoot.fileSystem,
                    onAfterRegister = { dir, key ->
                        if (dir == wrappedHour) rolledBackKey = key
                    },
                    onBeforeOpenStream = { dir ->
                        // Models a WatchService where register() succeeds on an unreadable directory
                        // (e.g. PollingWatchService on macOS) and opening its stream then throws.
                        if (dir == wrappedHour) {
                            throw AccessDeniedException(dir.toString())
                        }
                    },
                )
            val wrappedRoot = fs.wrap(realRoot)
            wrappedHour = fs.wrap(realHour)
            val dirs = ConcurrentHashMap<Path, WatchKey>()

            val result = loopFor(wrappedRoot).registerAllDirs(wrappedRoot, watchService, dirs)

            assertFalse(dirs.containsKey(wrappedHour), "failed directory must not stay in registeredDirs")
            assertFalse(requireNotNull(rolledBackKey).isValid, "rolled-back WatchKey must be cancelled")
            assertEquals(1, result.failed)
            // root + 2026-05-23 + 01 + cam1 = 4 (00 was rolled back).
            assertEquals(4, result.registered)
            assertTrue(dirs.containsKey(wrappedRoot.resolve("2026-05-23/01/cam1")))
        } finally {
            watchService.close()
            realRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun `registerAllDirs rolls back watch key when opening start directory fails`() {
        val realRoot = Files.createTempDirectory("rad-start-open-fail")
        val watchService = FileSystems.getDefault().newWatchService()
        try {
            lateinit var wrappedRoot: Path
            var startKey: WatchKey? = null
            val fs =
                SnapshotOnOpenFileSystem(
                    delegate = realRoot.fileSystem,
                    onAfterRegister = { dir, key ->
                        if (dir == wrappedRoot) startKey = key
                    },
                    onBeforeOpenStream = { dir ->
                        if (dir == wrappedRoot) {
                            throw AccessDeniedException(dir.toString())
                        }
                    },
                )
            wrappedRoot = fs.wrap(realRoot)
            val dirs = ConcurrentHashMap<Path, WatchKey>()

            assertThrows<AccessDeniedException> {
                loopFor(wrappedRoot).registerAllDirs(wrappedRoot, watchService, dirs)
            }

            assertTrue(dirs.isEmpty(), "failed start must not leak into registeredDirs")
            assertFalse(requireNotNull(startKey).isValid, "rolled-back start WatchKey must be cancelled")
        } finally {
            watchService.close()
            realRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun `registerAllDirs preserves pre-existing watch key when opening an already registered subdirectory fails`() {
        val realRoot = Files.createTempDirectory("rad-rewalk-open-fail")
        val watchService = FileSystems.getDefault().newWatchService()
        try {
            val realHour = Files.createDirectories(realRoot.resolve("2026-05-23/00"))
            lateinit var wrappedHour: Path
            var failOpen = false
            val fs =
                SnapshotOnOpenFileSystem(
                    delegate = realRoot.fileSystem,
                    onBeforeOpenStream = { dir ->
                        if (failOpen && dir == wrappedHour) {
                            throw AccessDeniedException(dir.toString())
                        }
                    },
                )
            val wrappedRoot = fs.wrap(realRoot)
            wrappedHour = fs.wrap(realHour)
            val dirs = ConcurrentHashMap<Path, WatchKey>()
            val loop = loopFor(wrappedRoot)

            loop.registerAllDirs(wrappedRoot, watchService, dirs)
            val existingKey = requireNotNull(dirs[wrappedHour])
            failOpen = true

            val second = loop.registerAllDirs(wrappedRoot, watchService, dirs)

            assertEquals(0, second.registered)
            assertEquals(1, second.failed)
            assertEquals(existingKey, dirs[wrappedHour], "pre-existing WatchKey must stay in registeredDirs")
            assertTrue(existingKey.isValid, "pre-existing WatchKey must not be cancelled")
        } finally {
            watchService.close()
            realRoot.toFile().deleteRecursively()
        }
    }

    // --- catch-up of recordings already inside a newly registered camera directory ---

    /**
     * Parses every file except `bogus.mp4`, which fails the way an unparseable name does. The
     * database knows none of them yet.
     */
    private fun stubParseAndCreate() {
        coEvery { recordingEntityHelper.findExistingFilePaths(any()) } returns emptySet()
        every { recordingFileHelper.parse(any()) } answers {
            val file = firstArg<Path>()
            if (file.fileName.toString() == "bogus.mp4") throw IllegalArgumentException("bogus filename")
            RecordingFileDto(
                basePath = file.parent.toString(),
                camId = file.parent.fileName.toString(),
                date = LocalDate.of(2026, 5, 23),
                time = LocalTime.of(12, 0, 5),
                timestamp = Instant.parse("2026-05-23T12:00:05Z"),
            )
        }
        coEvery { recordingEntityHelper.createRecording(any()) } returns UUID.randomUUID()
    }

    /** Builds `staging/12/<camera>/<file>` and moves the hour into [date] in one rename, as a bulk copy would. */
    private fun moveHourInto(
        date: Path,
        staging: Path,
        files: Map<String, String>,
    ) {
        files.forEach { (camera, file) ->
            val dir = Files.createDirectories(staging.resolve("12").resolve(camera))
            Files.createFile(dir.resolve(file))
        }
        Files.move(staging.resolve("12"), date.resolve("12"))
    }

    private suspend fun runUntilAnEvent(
        loop: WatchRecordsLoop,
        watchService: WatchService,
        dirs: ConcurrentHashMap<Path, WatchKey>,
    ): IterationResult? {
        // OS event delivery is non-deterministic on slow runners — same retry as the directory test above.
        val deadline = System.currentTimeMillis() + 5_000
        var result: IterationResult? = null
        while (System.currentTimeMillis() < deadline) {
            result = loop.runIteration(watchService, dirs, Instant.now(clock))
            if (result.eventsProcessed > 0) break
        }
        return result
    }

    @Test
    fun `registerAllDirs reports camera directories it registered for the first time`() {
        val root = Files.createTempDirectory("rad-new-cameras")
        val watchService = FileSystems.getDefault().newWatchService()
        try {
            buildCanonicalTree(root)
            val dirs = ConcurrentHashMap<Path, WatchKey>()
            val loop = loopFor(root)

            val first = loop.registerAllDirs(root, watchService, dirs)
            val second = loop.registerAllDirs(root, watchService, dirs)

            val expected =
                CANONICAL_DATES_IN_WINDOW
                    .flatMap { date ->
                        CANONICAL_HOURS.flatMap { hour ->
                            CANONICAL_CAMERAS.map { camera -> root.resolve(date).resolve(hour).resolve(camera) }
                        }
                    }.toSet()
            assertEquals(8, expected.size)
            assertEquals(expected, first.newCameraDirs.toSet())
            assertTrue(second.newCameraDirs.isEmpty(), "a repeat walk registers nothing new")
            coVerify(exactly = 0) { recordingEntityHelper.createRecording(any()) }
        } finally {
            watchService.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `indexExistingRecordings indexes every mp4 and ignores foreign entries`() =
        runTest {
            val root = Files.createTempDirectory("ier-foreign")
            try {
                val camera = Files.createDirectories(root.resolve("2026-05-23/12/cam1"))
                Files.createFile(camera.resolve("00.05.mp4"))
                Files.createFile(camera.resolve("00.15.mp4"))
                Files.createFile(camera.resolve("thumb.jpg"))
                // Temporary names of a copier that writes and then renames (a plain suffix, rsync's).
                Files.createFile(camera.resolve("00.25.mp4.tmp"))
                Files.createFile(camera.resolve(".00.35.mp4.AbC123"))
                // A directory whose name looks like a recording: only regular files count.
                Files.createDirectories(camera.resolve("nested.mp4"))
                stubParseAndCreate()

                val result = loopFor(root).indexExistingRecordings(camera)

                assertEquals(CatchUpResult(indexed = 2, failed = 0), result)
                coVerify(exactly = 2) { recordingEntityHelper.createRecording(any()) }
                coVerify {
                    recordingEntityHelper.createRecording(
                        match { it.filePath == camera.resolve("00.05.mp4").toAbsolutePath().toString() },
                    )
                }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun `indexExistingRecordings keeps going after one file fails`() =
        runTest {
            val root = Files.createTempDirectory("ier-failure")
            try {
                val camera = Files.createDirectories(root.resolve("2026-05-23/12/cam1"))
                // Name order puts the failing file first, so the second one proves the loop went on.
                Files.createFile(camera.resolve("bogus.mp4"))
                Files.createFile(camera.resolve("later.mp4"))
                stubParseAndCreate()

                val result = loopFor(root).indexExistingRecordings(camera)

                assertEquals(CatchUpResult(indexed = 1, failed = 1), result)
                coVerify(exactly = 1) {
                    recordingEntityHelper.createRecording(
                        match { it.filePath == camera.resolve("later.mp4").toAbsolutePath().toString() },
                    )
                }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun `indexExistingRecordings counts a directory that vanished as one failure`() =
        runTest {
            val root = Files.createTempDirectory("ier-gone")
            try {
                val result = loopFor(root).indexExistingRecordings(root.resolve("2026-05-23/12/gone"))

                assertEquals(CatchUpResult(indexed = 0, failed = 1), result)
                coVerify(exactly = 0) { recordingEntityHelper.createRecording(any()) }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun `indexExistingRecordings skips a temporary file that vanished before its stat`() =
        runTest {
            val root = Files.createTempDirectory("ier-vanished-part")
            try {
                val camera = Files.createDirectories(root.resolve("2026-05-23/12/cam1"))
                Files.createFile(camera.resolve("00.05.mp4"))
                val temp = Files.createFile(camera.resolve("00.05.mp4.part"))
                stubParseAndCreate()
                coEvery { recordingEntityHelper.createRecording(any()) } answers {
                    Files.delete(temp)
                    UUID.randomUUID()
                }

                val result = loopFor(root).indexExistingRecordings(camera)

                assertEquals(CatchUpResult(indexed = 1, failed = 0), result)
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun `runIteration indexes recordings already inside a newly created hour directory`() =
        runTest {
            val root = Files.createTempDirectory("wrl-catch-up")
            val staging = Files.createTempDirectory("wrl-catch-up-staging")
            val watchService = FileSystems.getDefault().newWatchService()
            try {
                val date = Files.createDirectories(root.resolve("2026-05-23"))
                date.register(watchService, StandardWatchEventKinds.ENTRY_CREATE)
                // The whole hour appears at once: Frigate creates HH/<camera>/ and drops the first
                // segment in before the directory can be watched; a bulk copy does the same at scale.
                moveHourInto(date, staging, mapOf("cam1" to "00.05.mp4", "cam2" to "00.05.mp4"))
                stubParseAndCreate()
                val dirs = ConcurrentHashMap<Path, WatchKey>()

                val result = runUntilAnEvent(loopFor(root), watchService, dirs)

                assertEquals(1, result?.eventsProcessed)
                assertEquals(0, result?.eventFailures)
                coVerify(exactly = 2) { recordingEntityHelper.createRecording(any()) }
                assertTrue(dirs.containsKey(date.resolve("12/cam1")))
                assertTrue(dirs.containsKey(date.resolve("12/cam2")))
            } finally {
                watchService.close()
                root.toFile().deleteRecursively()
                staging.toFile().deleteRecursively()
            }
        }

    @Test
    fun `runIteration counts a recording that fails during catch-up as an event failure`() =
        runTest {
            val root = Files.createTempDirectory("wrl-catch-up-failure")
            val staging = Files.createTempDirectory("wrl-catch-up-failure-staging")
            val watchService = FileSystems.getDefault().newWatchService()
            try {
                val date = Files.createDirectories(root.resolve("2026-05-23"))
                date.register(watchService, StandardWatchEventKinds.ENTRY_CREATE)
                moveHourInto(date, staging, mapOf("cam1" to "00.05.mp4", "cam2" to "bogus.mp4"))
                stubParseAndCreate()

                val result = runUntilAnEvent(loopFor(root), watchService, ConcurrentHashMap())

                assertEquals(1, result?.eventsProcessed)
                assertEquals(1, result?.eventFailures)
                coVerify(exactly = 1) { recordingEntityHelper.createRecording(any()) }
            } finally {
                watchService.close()
                root.toFile().deleteRecursively()
                staging.toFile().deleteRecursively()
            }
        }

    @Test
    fun `indexExistingRecordings creates only the recordings the database does not know yet`() =
        runTest {
            val root = Files.createTempDirectory("ier-known")
            try {
                val camera = Files.createDirectories(root.resolve("2026-05-23/12/cam1"))
                val known = Files.createFile(camera.resolve("00.05.mp4")).toAbsolutePath().toString()
                val missing = Files.createFile(camera.resolve("00.15.mp4")).toAbsolutePath().toString()
                Files.createFile(camera.resolve("thumb.jpg"))
                stubParseAndCreate()
                coEvery { recordingEntityHelper.findExistingFilePaths(any()) } returns setOf(known)

                val result = loopFor(root).indexExistingRecordings(camera)

                // One lookup for the whole directory, recordings only; no create-or-find, and so no
                // "Recording already exists" WARN, for the file the database already has.
                assertEquals(CatchUpResult(indexed = 1, failed = 0), result)
                coVerify(exactly = 1) { recordingEntityHelper.findExistingFilePaths(listOf(known, missing)) }
                coVerify(exactly = 1) { recordingEntityHelper.createRecording(any()) }
                coVerify(exactly = 1) { recordingEntityHelper.createRecording(match { it.filePath == missing }) }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun `indexExistingRecordings creates or finds every file when the lookup fails`() =
        runTest {
            val root = Files.createTempDirectory("ier-lookup-failure")
            try {
                val camera = Files.createDirectories(root.resolve("2026-05-23/12/cam1"))
                Files.createFile(camera.resolve("00.05.mp4"))
                Files.createFile(camera.resolve("00.15.mp4"))
                stubParseAndCreate()
                coEvery { recordingEntityHelper.findExistingFilePaths(any()) } throws IllegalStateException("database is down")

                val result = loopFor(root).indexExistingRecordings(camera)

                assertEquals(CatchUpResult(indexed = 2, failed = 0), result)
                coVerify(exactly = 1) { recordingEntityHelper.findExistingFilePaths(any()) }
                coVerify(exactly = 2) { recordingEntityHelper.createRecording(any()) }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    /**
     * A key holding one OVERFLOW, the way the JDK delivers it: every event after an overflow is folded
     * into its count, so it always comes alone. context() is deliberately not stubbed — an overflow
     * carries no file, and touching it would throw and surface as an event failure.
     */
    private fun overflowKey(dir: Path): WatchKey {
        val overflow = mockk<WatchEvent<Any>>()
        every { overflow.kind() } returns StandardWatchEventKinds.OVERFLOW
        return mockk<WatchKey> {
            every { watchable() } returns dir
            every { reset() } returns true
            every { pollEvents() } returns listOf(overflow)
        }
    }

    private fun polling(key: WatchKey): WatchService = mockk { every { poll(any<Long>(), any<TimeUnit>()) } returns key }

    @Test
    fun `runIteration re-lists a camera directory whose events were lost`() =
        runTest {
            val root = Files.createTempDirectory("wrl-overflow")
            try {
                val camera = Files.createDirectories(root.resolve("2026-05-23/12/cam1"))
                val known = Files.createFile(camera.resolve("00.05.mp4")).toAbsolutePath().toString()
                val lost = Files.createFile(camera.resolve("00.15.mp4")).toAbsolutePath().toString()
                stubParseAndCreate()
                coEvery { recordingEntityHelper.findExistingFilePaths(any()) } returns setOf(known)

                val result = loopFor(root).runIteration(polling(overflowKey(camera)), ConcurrentHashMap(), Instant.now(clock))

                // The recovered recording counts as processed, as its lost ENTRY_CREATE would have.
                assertEquals(1, result.eventsProcessed)
                assertEquals(0, result.eventFailures)
                coVerify(exactly = 1) { recordingEntityHelper.createRecording(any()) }
                coVerify(exactly = 1) { recordingEntityHelper.createRecording(match { it.filePath == lost }) }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun `runIteration counts what a re-list recovers as processed beside what fails`() =
        runTest {
            val root = Files.createTempDirectory("wrl-overflow-partial")
            try {
                val camera = Files.createDirectories(root.resolve("2026-05-23/12/cam1"))
                Files.createFile(camera.resolve("00.05.mp4"))
                Files.createFile(camera.resolve("bogus.mp4"))
                stubParseAndCreate()

                val result = loopFor(root).runIteration(polling(overflowKey(camera)), ConcurrentHashMap(), Instant.now(clock))

                // (1, 1) rather than (0, 1): the supervisor backs off on an iteration with failures and
                // no success, as if the watcher itself were broken.
                assertEquals(1, result.eventsProcessed)
                assertEquals(1, result.eventFailures)
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun `runIteration counts a re-walk that cannot start as one failure`() =
        runTest {
            val root = Files.createTempDirectory("wrl-overflow-hour-gone")
            try {
                // An hour directory removed after its key overflowed: walking a missing start throws.
                val gone = root.resolve("2026-05-23/12")

                val result = loopFor(root).runIteration(polling(overflowKey(gone)), ConcurrentHashMap(), Instant.now(clock))

                assertEquals(0, result.eventsProcessed)
                assertEquals(1, result.eventFailures)
                coVerify(exactly = 0) { recordingEntityHelper.createRecording(any()) }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun `runIteration recovers every recording of a real overflow`() =
        runTest {
            val root = Files.createTempDirectory("wrl-real-overflow")
            val watchService = FileSystems.getDefault().newWatchService()
            try {
                val camera = Files.createDirectories(root.resolve("2026-05-23/12/cam1"))
                val dirs = ConcurrentHashMap<Path, WatchKey>()
                dirs[camera] = camera.register(watchService, StandardWatchEventKinds.ENTRY_CREATE)
                stubParseAndCreate()
                val created = mutableListOf<String>()
                coEvery { recordingEntityHelper.createRecording(any()) } answers {
                    created += firstArg<CreateRecordingRequest>().filePath
                    UUID.randomUUID()
                }
                coEvery { recordingEntityHelper.findExistingFilePaths(any()) } answers {
                    firstArg<Collection<String>>().filter { it in created }.toSet()
                }
                // More files than the JDK keeps events for (512 per key), all before the first poll.
                val files =
                    (0 until 600).map { i ->
                        Files.createFile(camera.resolve("%05d.mp4".format(i))).toAbsolutePath().toString()
                    }
                // Let the JDK's poller queue every event first, so the key overflows before it is polled.
                Thread.sleep(1_000)

                val loop = loopFor(root)
                var failures = 0
                // A polling WatchService (macOS) delivers seconds later; the deadline covers it.
                val deadline = System.currentTimeMillis() + 15_000
                while (created.size < files.size && System.currentTimeMillis() < deadline) {
                    failures += loop.runIteration(watchService, dirs, Instant.now(clock)).eventFailures
                }

                // Every file exactly once: the listing found those whose events the overflow folded away.
                assertEquals(files.size, created.size)
                assertEquals(files.toSet(), created.toSet())
                assertEquals(0, failures)
                // Only a listing looks the paths up: proof that the batch was an overflow, not events.
                coVerify(atLeast = 1) { recordingEntityHelper.findExistingFilePaths(any()) }
            } finally {
                watchService.close()
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun `recoverLostEvents walks an hour directory again and lists only the camera directories it missed`() =
        runTest {
            val root = Files.createTempDirectory("wrl-overflow-hour")
            val watchService = FileSystems.getDefault().newWatchService()
            try {
                val hour = Files.createDirectories(root.resolve("2026-05-23/12"))
                // cam1's ENTRY_CREATE went with the overflow, so it was never registered. cam2 was: its
                // files come through its own key, and a kernel-wide overflow lists it there, not here.
                val missed = Files.createDirectories(hour.resolve("cam1"))
                val file = Files.createFile(missed.resolve("00.05.mp4")).toAbsolutePath().toString()
                val watched = Files.createDirectories(hour.resolve("cam2"))
                Files.createFile(watched.resolve("00.05.mp4"))
                val dirs = ConcurrentHashMap<Path, WatchKey>()
                dirs[watched] = watched.register(watchService, StandardWatchEventKinds.ENTRY_CREATE)
                stubParseAndCreate()

                val result = loopFor(root).recoverLostEvents(hour, watchService, dirs)

                assertEquals(CatchUpResult(indexed = 1, failed = 0), result)
                assertTrue(dirs.containsKey(missed))
                coVerify(exactly = 1) { recordingEntityHelper.findExistingFilePaths(any()) }
                coVerify(exactly = 1) { recordingEntityHelper.findExistingFilePaths(listOf(file)) }
                coVerify(exactly = 1) { recordingEntityHelper.createRecording(any()) }
                coVerify(exactly = 1) { recordingEntityHelper.createRecording(match { it.filePath == file }) }
            } finally {
                watchService.close()
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun `recoverLostEvents counts a camera directory that cannot be listed as one failure`() =
        runTest {
            val root = Files.createTempDirectory("wrl-overflow-gone")
            val watchService = FileSystems.getDefault().newWatchService()
            try {
                val result =
                    loopFor(root).recoverLostEvents(root.resolve("2026-05-23/12/gone"), watchService, ConcurrentHashMap())

                assertEquals(CatchUpResult(indexed = 0, failed = 1), result)
                coVerify(exactly = 0) { recordingEntityHelper.createRecording(any()) }
            } finally {
                watchService.close()
                root.toFile().deleteRecursively()
            }
        }
}
