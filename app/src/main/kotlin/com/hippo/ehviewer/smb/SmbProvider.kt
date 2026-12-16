package com.hippo.ehviewer.smb

import android.content.ContentProvider
import android.content.ContentValues
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.util.Log
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking

/**
 * Private provider used to make a read-only SMB stream consumable by Coil and
 * ContentResolver. The write side of the pipe is driven by a worker so binder
 * and image-decoder threads never block while waiting for the network.
 */
class SmbProvider : ContentProvider() {
    /**
     * One slot per stream that may be open at once.
     *
     * A stream holds a thread blocked on the network plus a 64 KiB buffer, so
     * without a limit a burst of opens -- or one leaked descriptor -- grows both
     * without bound. A caller that finds every slot taken waits rather than
     * fails, so this throttles instead of refusing, and the queue is fair so the
     * order opens arrive in is kept.
     */
    private val streamSlots = Semaphore(MAX_STREAMS, true)

    /**
     * One worker per stream, and no more. The pool and [streamSlots] are the same
     * size deliberately: the slots bound how many streams may exist, the pool
     * bounds how many threads they can occupy, and neither is any use without the
     * other.
     */
    private val executor = Executors.newFixedThreadPool(MAX_STREAMS)

    /**
     * `.../smb/<location>` lists the children of a directory,
     * `.../stat/<location>` describes the location itself,
     * `.../pipe/<location>` forces the streaming pipe instead of the cache.
     *
     * The location is taken as the whole remainder of the path rather than as a
     * fixed number of segments: it contains slashes itself, and whether a
     * builder encodes them depends on the platform.
     */
    private fun location(uri: Uri): SmbLocation {
        // Built with `appendEncodedPath(Uri.encode(...))`, so read the encoded
        // form and decode exactly once. `Uri.path` is already decoded, so a
        // second decode would corrupt paths that contain a literal '%'.
        val encoded = uri.encodedPath.orEmpty().trimStart('/')
        val kind = encoded.substringBefore('/')
        require(kind == "smb" || kind == "stat" || kind == "pipe") { "Invalid SMB URI: $uri" }
        val location = encoded.removePrefix("$kind/")
        return requireNotNull(SmbLocation.parse(Uri.decode(location))) { "Invalid SMB location: $uri" }
    }

    private fun Uri.kind() = encodedPath.orEmpty().trimStart('/').substringBefore('/')

    private fun Uri.isStatRequest() = kind() == "stat"

    private fun Uri.isPipeRequest() = kind() == "pipe"

    override fun onCreate() = true

    override fun getType(uri: Uri): String {
        val name = location(uri).subPath.substringAfterLast('/', "")
        return android.webkit.MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val location = location(uri)
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val row = MatrixCursor(columns)
        // An unreachable share or a missing path is "no metadata", not a crash:
        // callers use this to test existence.
        val stat = runCatching { runBlocking { SmbRepository.stat(location) } }.getOrNull()
            ?: return row
        if (stat.isDirectory && !uri.isStatRequest()) {
            runCatching { runBlocking { SmbRepository.list(location) } }.getOrDefault(emptyList()).forEach { entry ->
                row.addRow(
                    columns.map { column ->
                        when (column) {
                            OpenableColumns.DISPLAY_NAME, DocumentsContract.Document.COLUMN_DISPLAY_NAME -> entry.name
                            OpenableColumns.SIZE, DocumentsContract.Document.COLUMN_SIZE -> entry.size
                            DocumentsContract.Document.COLUMN_MIME_TYPE -> if (entry.isDirectory) DocumentsContract.Document.MIME_TYPE_DIR else "application/octet-stream"
                            else -> null
                        }
                    }.map { it as Any? }.toTypedArray(),
                )
            }
        } else {
            row.addRow(
                columns.map { column ->
                    when (column) {
                        OpenableColumns.DISPLAY_NAME, DocumentsContract.Document.COLUMN_DISPLAY_NAME -> location.subPath.substringAfterLast('/').ifEmpty { location.share }
                        OpenableColumns.SIZE, DocumentsContract.Document.COLUMN_SIZE -> stat.size
                        DocumentsContract.Document.COLUMN_MIME_TYPE -> if (stat.isDirectory) DocumentsContract.Document.MIME_TYPE_DIR else getType(uri)
                        DocumentsContract.Document.COLUMN_LAST_MODIFIED -> stat.modifiedMillis
                        else -> null
                    }
                }.map { it as Any? }.toTypedArray(),
            )
        }
        return row
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = openSmb(uri, mode)

    /**
     * Like [openFile], but wrapped in an [AssetFileDescriptor].
     *
     * The length is always -1: everything comes from the streaming pipe, whose
     * length is known only once it is fully read. That is also what a consumer
     * asking for a whole file requires — `ContentResolver.openFileDescriptor`,
     * which AndroidFileSystem uses for every SMB read, throws
     * `FileNotFoundException("Not a whole file")` unless the descriptor it gets
     * back declares a length < 0. Images no longer need a real length because
     * the reader and the decode layer now take the bytes as a buffer (see
     * `SmbRepository.readAll`), not as a descriptor to `mmap`.
     */
    override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor = AssetFileDescriptor(openSmb(uri, mode), 0, -1L)

    /**
     * Opens a pipe with a stream slot held, giving the slot back if the pipe
     * cannot be created. Taking the slot before the pipe is what bounds
     * descriptors as well as threads: a stream waiting for a worker owns nothing.
     */
    private fun <T> withStreamSlot(open: () -> T): T {
        streamSlots.acquire()
        return try {
            open()
        } catch (t: Throwable) {
            streamSlots.release()
            throw t
        }
    }

    /**
     * Opens an SMB location as a streaming pipe.
     *
     * There is no in-memory variant: a consumer that wants the bytes without a
     * round trip per chunk asks the cache for them directly (see
     * `SmbRepository.readAll`), which needs no descriptor at all.
     */
    private fun openSmb(uri: Uri, mode: String): ParcelFileDescriptor {
        val location = location(uri)
        if (mode == "r" || mode == "rt") {
            val (readSide, writeSide) = withStreamSlot { ParcelFileDescriptor.createPipe() }
            executor.execute {
                var handle: SmbHandle? = null
                try {
                    val opened = runBlocking { SmbRepository.open(location) }
                    handle = opened
                    ParcelFileDescriptor.AutoCloseOutputStream(writeSide).use { output ->
                        val buffer = java.nio.ByteBuffer.allocateDirect(64 * 1024)
                        var offset = 0L
                        while (offset < opened.size) {
                            val requested = minOf(buffer.capacity().toLong(), opened.size - offset).toInt()
                            buffer.clear()
                            val read = SmbRepository.read(opened.value, buffer, offset, 0, requested)
                            if (read <= 0) break
                            val bytes = ByteArray(read)
                            buffer.position(0)
                            buffer.get(bytes)
                            output.write(bytes)
                            offset += read
                        }
                    }
                } catch (t: Throwable) {
                    // A caller that reads only the head of a file and closes --
                    // the archive service reads two bytes to check the format --
                    // leaves the next write to this pipe with a broken pipe. That
                    // is the caller having what it came for, not a stream that
                    // failed, and it used to print a stack trace on every archive
                    // download.
                    if (t.isBrokenPipe()) {
                        Log.d(TAG, "reader closed early: $uri")
                    } else {
                        Log.e(TAG, "SMB stream failed: $uri", t)
                    }
                } finally {
                    handle?.let { smbHandle ->
                        runCatching { SmbRepository.close(smbHandle.value) }
                            .onFailure { Log.e(TAG, "Failed to close SMB handle: $uri", it) }
                    }
                    runCatching { writeSide.close() }
                    streamSlots.release()
                }
            }
            return readSide
        } else if (mode.contains('w', ignoreCase = true) || mode.contains('a', ignoreCase = true)) {
            // Append is the same pipe with a different starting point: the writer
            // opens the file at its current size instead of truncating it, so what
            // an earlier attempt wrote stays. A file that is not there starts at
            // zero, which is what an append onto nothing means.
            val append = mode.contains('a', ignoreCase = true)
            val (readSide, writeSide) = withStreamSlot { ParcelFileDescriptor.createPipe() }
            // Write mode: the caller writes into `writeSide`; we drain `readSide`
            // on a worker thread and forward the bytes to the Rust SMB writer.
            // That forwarding is asynchronous, so a caller that closes the
            // descriptor normally returns *before* the bytes are flushed to the
            // server. Wrap the descriptor so closing it blocks until the SMB
            // write has truly finished — otherwise an immediate read (hash
            // check), rename, or decode would see an empty file or hit
            // STATUS_SHARING_VIOLATION, since the underlying SMB handle is opened
            // with exclusive share access until it is closed.
            val finished = CountDownLatch(1)
            val failure = AtomicReference<Throwable?>(null)
            executor.execute {
                var handle: SmbWriteHandle? = null
                try {
                    handle = runBlocking {
                        if (append) {
                            val offset = SmbRepository.statOrNull(location)?.takeIf { !it.isDirectory }?.size ?: 0L
                            SmbRepository.createAt(location, offset)
                        } else {
                            SmbRepository.create(location)
                        }
                    }
                    ParcelFileDescriptor.AutoCloseInputStream(readSide).use { input ->
                        val buffer = ByteArray(64 * 1024)
                        // One direct buffer for the whole stream, the way the read
                        // path above reuses its own.
                        val direct = java.nio.ByteBuffer.allocateDirect(buffer.size)
                        var n: Int
                        while (input.read(buffer).also { n = it } != -1) {
                            if (n > 0) SmbRepository.write(handle.value, buffer, n, direct)
                        }
                    }
                    runBlocking { SmbRepository.writeClose(handle.value) }
                } catch (t: Throwable) {
                    failure.set(t)
                    Log.e(TAG, "SMB write failed: $uri", t)
                } finally {
                    handle?.let { smbHandle ->
                        runCatching { runBlocking { SmbRepository.writeClose(smbHandle.value) } }
                    }
                    // Only this end is ours. The write side is the descriptor the
                    // caller is writing into: closing it here closes it under the
                    // caller, whose next write then lands on EBADF or, worse, on
                    // whatever has taken the descriptor number since. Closing this
                    // end is what the caller needs anyway -- its writes get a
                    // broken pipe, which is how it learns the share refused them.
                    runCatching { readSide.close() }
                    finished.countDown()
                    streamSlots.release()
                }
            }
            val pfd = object : ParcelFileDescriptor(writeSide) {
                // The failure is reported once. `AutoCloseOutputStream.close()`
                // calls the descriptor first and only then marks its own stream
                // closed, so a throw from here leaves that stream open -- and its
                // finalizer closes it again, which threw a second time from the
                // finalizer thread (`Uncaught exception thrown by finalizer` plus
                // a `LeakedClosableViolation`) instead of releasing the fd.
                private var reported = false

                override fun close() {
                    try {
                        super.close()
                    } finally {
                        finished.await(120, TimeUnit.SECONDS)
                        if (!reported) {
                            reported = true
                            // The server's own refusal, not just the descriptor
                            // that broke: "SMB write failed" alone does not say
                            // whether the share is read-only, full or gone.
                            failure.get()?.let { throw IOException("SMB write failed: $uri: ${it.message}", it) }
                        }
                    }
                }
            }
            return pfd
        } else {
            throw IOException("Unsupported SMB open mode: $mode")
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw IOException("SMB locations are read-only")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw IOException("SMB locations are read-only")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw IOException("SMB locations are read-only")

    /**
     * Runs a native call, reporting a server refusal as a missing path.
     *
     * Every failure from the SMB client arrives as a plain `RuntimeException`
     * (`jni_throwing` formats the error and throws `java/lang/RuntimeException`),
     * and crossing `ContentResolver.call` it stays unchecked -- so a caller that
     * does not guard a delete takes the whole process down with it, which is
     * exactly what `Protocol error: STATUS_NOT_A_DIRECTORY during delete` did on
     * a `DefaultDispatcher` worker. A path the server will not act on is the
     * document API's `FileNotFoundException`, which callers already expect.
     *
     * `SmbAuthRequired` is not a `RuntimeException`, so a credentials problem
     * still reaches the caller as itself.
     */
    private inline fun <T> smbCall(what: String, block: () -> T): T = try {
        block()
    } catch (e: RuntimeException) {
        throw FileNotFoundException("$what failed: ${e.message}").apply { initCause(e) }
    }

    /**
     * Filesystem-level SMB operations routed here from [AndroidFileSystem] so the
     * core module can stay free of the app's Rust bindings. `mkdir`/`delete`
     * take the location as `arg`; `rename` takes `from`/`to` in [extras] (the
     * same share, so only the destination sub-path differs).
     */
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? = when (method) {
        "mkdir" -> {
            val location = SmbLocation.parse(arg!!)
            checkNotNull(location) { "Invalid SMB location: $arg" }
            smbCall("mkdir $location") { runBlocking { SmbRepository.mkdir(location) } }
            Bundle.EMPTY
        }
        "delete" -> {
            val location = SmbLocation.parse(arg!!)
            checkNotNull(location) { "Invalid SMB location: $arg" }
            smbCall("delete $location") { runBlocking { SmbRepository.delete(location) } }
            Bundle.EMPTY
        }
        "rename" -> {
            val e = extras!!
            val from = SmbLocation.parse(e.getString("from")!!)
            val to = SmbLocation.parse(e.getString("to")!!)
            checkNotNull(from) { "Invalid SMB location: ${e.getString("from")}" }
            checkNotNull(to) { "Invalid SMB location: ${e.getString("to")}" }
            smbCall("rename $from -> $to") { runBlocking { SmbRepository.rename(from, to) } }
            Bundle.EMPTY
        }
        else -> super.call(method, arg, extras)
    }

    private companion object {
        const val TAG = "SmbProvider"

        /**
         * How many streams may be open at once.
         *
         * Must stay comfortably above the widest fan-out in the app: the archive
         * writer opens one stream per page in a chunk (`ARCHIVE_CHUNK`, 32) and
         * the native side drains those descriptors **in order**, so a limit below
         * that would leave it waiting on a stream that cannot start until the ones
         * it is not reading have finished -- a deadlock, not a slow path.
         */
        const val MAX_STREAMS = 64
    }
}

/**
 * Whether this is a pipe whose reader has gone away.
 *
 * The pipe is how a stream reaches the caller, so a write to it fails with
 * `EPIPE` exactly when the caller closed its end -- which a caller that only
 * wanted the first bytes does on purpose. The cause is an `ErrnoException`, and
 * the message is the only stable way to it: the wrapper type differs between the
 * file descriptor subclasses.
 */
private fun Throwable.isBrokenPipe(): Boolean = generateSequence(this) { it.cause }.any { cause ->
    (cause as? android.system.ErrnoException)?.errno == android.system.OsConstants.EPIPE ||
        cause.message?.contains("EPIPE") == true
}
