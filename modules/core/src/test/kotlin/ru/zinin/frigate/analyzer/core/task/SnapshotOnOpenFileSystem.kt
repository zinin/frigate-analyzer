package ru.zinin.frigate.analyzer.core.task

import java.io.File
import java.net.URI
import java.nio.channels.SeekableByteChannel
import java.nio.file.AccessMode
import java.nio.file.CopyOption
import java.nio.file.DirectoryStream
import java.nio.file.FileStore
import java.nio.file.FileSystem
import java.nio.file.LinkOption
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.PathMatcher
import java.nio.file.WatchEvent
import java.nio.file.WatchKey
import java.nio.file.WatchService
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.FileAttributeView
import java.nio.file.attribute.UserPrincipalLookupService
import java.nio.file.spi.FileSystemProvider

/**
 * Delegating NIO [FileSystem] whose [FileSystemProvider.newDirectoryStream] snapshots entries at
 * open time — matching btrfs (and POSIX `readdir(3)`), where entries created after `opendir()` are
 * invisible to the open stream.
 *
 * Hooks for deterministic race and error tests on any OS or backing filesystem (including tmpfs):
 * - [onBeforeRegister] runs immediately before delegating [Path.register].
 * - [onAfterRegister] receives the newly created [WatchKey] immediately after [Path.register].
 * - [onBeforeOpenStream] runs immediately before opening the underlying directory stream.
 *
 * Note: [SnapshotPath.register] returns the delegate's unwrapped [WatchKey] (whose `watchable()`
 * is an unwrapped [Path]), which is suitable for `registerAllDirs` tests, not for `runIteration`
 * event dispatch unless wrapped.
 */
internal class SnapshotOnOpenFileSystem(
    private val delegate: FileSystem,
    private val onBeforeRegister: (Path) -> Unit = {},
    private val onAfterRegister: (Path, WatchKey) -> Unit = { _, _ -> },
    private val onBeforeOpenStream: (Path) -> Unit = {},
) : FileSystem() {
    private val provider = SnapshotProvider()

    fun wrap(path: Path): Path = if (path is SnapshotPath && path.fileSystem === this) path else SnapshotPath(path)

    private fun unwrap(path: Path): Path = if (path is SnapshotPath && path.fileSystem === this) path.delegate else path

    override fun provider(): FileSystemProvider = provider

    override fun close() = Unit

    override fun isOpen(): Boolean = delegate.isOpen

    override fun isReadOnly(): Boolean = delegate.isReadOnly

    override fun getSeparator(): String = delegate.separator

    override fun getRootDirectories(): Iterable<Path> = delegate.rootDirectories.map(::wrap)

    override fun getFileStores(): Iterable<FileStore> = delegate.fileStores

    override fun supportedFileAttributeViews(): Set<String> = delegate.supportedFileAttributeViews()

    override fun getPath(
        first: String,
        vararg more: String,
    ): Path = wrap(delegate.getPath(first, *more))

    override fun getPathMatcher(syntaxAndPattern: String): PathMatcher = delegate.getPathMatcher(syntaxAndPattern)

    override fun getUserPrincipalLookupService(): UserPrincipalLookupService = delegate.userPrincipalLookupService

    override fun newWatchService(): WatchService = delegate.newWatchService()

    private inner class SnapshotPath(
        val delegate: Path,
    ) : Path {
        override fun getFileSystem(): FileSystem = this@SnapshotOnOpenFileSystem

        override fun isAbsolute(): Boolean = delegate.isAbsolute

        override fun getRoot(): Path? = delegate.root?.let(::wrap)

        override fun getFileName(): Path? = delegate.fileName?.let(::wrap)

        override fun getParent(): Path? = delegate.parent?.let(::wrap)

        override fun getNameCount(): Int = delegate.nameCount

        override fun getName(index: Int): Path = wrap(delegate.getName(index))

        override fun subpath(
            beginIndex: Int,
            endIndex: Int,
        ): Path = wrap(delegate.subpath(beginIndex, endIndex))

        override fun startsWith(other: Path): Boolean = delegate.startsWith(unwrap(other))

        override fun endsWith(other: Path): Boolean = delegate.endsWith(unwrap(other))

        override fun normalize(): Path = wrap(delegate.normalize())

        override fun resolve(other: Path): Path = wrap(delegate.resolve(unwrap(other)))

        override fun relativize(other: Path): Path = wrap(delegate.relativize(unwrap(other)))

        override fun toUri(): URI = delegate.toUri()

        override fun toAbsolutePath(): Path = wrap(delegate.toAbsolutePath())

        override fun toRealPath(vararg options: LinkOption): Path = wrap(delegate.toRealPath(*options))

        override fun toFile(): File = delegate.toFile()

        override fun register(
            watcher: WatchService,
            events: Array<out WatchEvent.Kind<*>>,
            vararg modifiers: WatchEvent.Modifier,
        ): WatchKey {
            onBeforeRegister(this)
            val key = delegate.register(watcher, events, *modifiers)
            onAfterRegister(this, key)
            return key
        }

        override fun compareTo(other: Path): Int = delegate.compareTo(unwrap(other))

        override fun equals(other: Any?): Boolean =
            other is SnapshotPath && other.fileSystem === this@SnapshotOnOpenFileSystem && delegate == other.delegate

        override fun hashCode(): Int = delegate.hashCode()

        override fun toString(): String = delegate.toString()
    }

    private inner class SnapshotProvider : FileSystemProvider() {
        private val delegateProvider: FileSystemProvider = delegate.provider()

        override fun getScheme(): String = delegateProvider.scheme

        override fun newFileSystem(
            uri: URI,
            env: MutableMap<String, *>,
        ): FileSystem = throw UnsupportedOperationException()

        override fun getFileSystem(uri: URI): FileSystem = this@SnapshotOnOpenFileSystem

        override fun getPath(uri: URI): Path = wrap(delegateProvider.getPath(uri))

        override fun newByteChannel(
            path: Path,
            options: MutableSet<out OpenOption>,
            vararg attrs: FileAttribute<*>,
        ): SeekableByteChannel = delegateProvider.newByteChannel(unwrap(path), options, *attrs)

        override fun newDirectoryStream(
            dir: Path,
            filter: DirectoryStream.Filter<in Path>,
        ): DirectoryStream<Path> {
            onBeforeOpenStream(dir)
            val snapshot =
                delegateProvider.newDirectoryStream(unwrap(dir)) { true }.use { stream ->
                    stream.map(::wrap).filter { filter.accept(it) }
                }
            return object : DirectoryStream<Path> {
                override fun iterator(): MutableIterator<Path> = snapshot.toMutableList().iterator()

                override fun close() = Unit
            }
        }

        override fun createDirectory(
            dir: Path,
            vararg attrs: FileAttribute<*>,
        ) = delegateProvider.createDirectory(unwrap(dir), *attrs)

        override fun delete(path: Path) = delegateProvider.delete(unwrap(path))

        override fun copy(
            source: Path,
            target: Path,
            vararg options: CopyOption,
        ) = delegateProvider.copy(unwrap(source), unwrap(target), *options)

        override fun move(
            source: Path,
            target: Path,
            vararg options: CopyOption,
        ) = delegateProvider.move(unwrap(source), unwrap(target), *options)

        override fun isSameFile(
            path: Path,
            path2: Path,
        ): Boolean = delegateProvider.isSameFile(unwrap(path), unwrap(path2))

        override fun isHidden(path: Path): Boolean = delegateProvider.isHidden(unwrap(path))

        override fun getFileStore(path: Path): FileStore = delegateProvider.getFileStore(unwrap(path))

        override fun checkAccess(
            path: Path,
            vararg modes: AccessMode,
        ) = delegateProvider.checkAccess(unwrap(path), *modes)

        override fun <V : FileAttributeView?> getFileAttributeView(
            path: Path,
            type: Class<V>,
            vararg options: LinkOption,
        ): V? = delegateProvider.getFileAttributeView(unwrap(path), type, *options)

        override fun <A : BasicFileAttributes?> readAttributes(
            path: Path,
            type: Class<A>,
            vararg options: LinkOption,
        ): A = delegateProvider.readAttributes(unwrap(path), type, *options)

        override fun readAttributes(
            path: Path,
            attributes: String,
            vararg options: LinkOption,
        ): MutableMap<String, Any> = delegateProvider.readAttributes(unwrap(path), attributes, *options)

        override fun setAttribute(
            path: Path,
            attribute: String,
            value: Any,
            vararg options: LinkOption,
        ) = delegateProvider.setAttribute(unwrap(path), attribute, value, *options)
    }
}
