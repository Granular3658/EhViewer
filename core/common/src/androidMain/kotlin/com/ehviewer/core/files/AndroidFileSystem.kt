package com.ehviewer.core.files

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.MediaStore
import android.system.ErrnoException
import android.system.Int64Ref
import android.system.Os
import android.webkit.MimeTypeMap
import androidx.core.database.getLongOrNull
import java.io.FileOutputStream
import kotlinx.io.RawSink
import kotlinx.io.RawSource
import kotlinx.io.asSink
import kotlinx.io.asSource
import okio.Buffer
import okio.FileHandle
import okio.FileMetadata
import okio.FileNotFoundException
import okio.FileSystem
import okio.IOException
import okio.Path
import okio.Sink
import okio.Source
import okio.sink
import okio.source

class AndroidFileSystem(context: Context) : FileSystem() {
    private val contentResolver = context.contentResolver
    private val physicalFileSystem = SYSTEM

    override fun appendingSink(file: Path, mustExist: Boolean): Sink {
        if (file.isSmb) throw IOException("SMB locations are read-only: $file")
        TODO("Not yet implemented")
    }

    override fun atomicMove(source: Path, target: Path) {
        if (source.isSmb || target.isSmb) {
            // A provider renames by name, and this one is no different: it will not
            // replace. The caller is moving a finished transfer into place, so the
            // old copy has to go first.
            if (target.exists()) target.delete()
            val extras = android.os.Bundle().apply {
                putString("from", source.toString())
                putString("to", target.toString())
            }
            contentResolver.call(source.toUri(), "rename", null, extras)
            return
        }
        if (source.isPhysicalFile()) {
            return physicalFileSystem.atomicMove(source, target)
        }

        // A document provider answers a rename onto a name that already exists by
        // inventing another one -- "gid.zip" becomes "gid (1).zip" -- where a file
        // system would replace. The caller is moving a completed temporary file
        // into place, and a stray second copy is worse than the moment where the
        // old file is gone and the new one is not yet named.
        if (target.exists()) target.delete()
        source.runCatching {
            DocumentsContract.renameDocument(contentResolver, toUri(), target.name)
        }.onFailure {
            // ExternalStorageProvider always throw exception when renameDocument on API 28
            // https://android.googlesource.com/platform/frameworks/base/+/7bf90408e36613a84dc2a665905fde2c83cfa797
            if (Build.VERSION.SDK_INT != Build.VERSION_CODES.P) {
                throw FileNotFoundException("Failed to move $source to $target")
            }
        }
    }

    override fun canonicalize(path: Path): Path = path

    override fun copy(source: Path, target: Path) {
        if (target.isSmb) {
            // Route the write through the SMB content provider's write pipe.
            // The source is a local cache file, so read it via openFileDescriptor
            // rather than this.source() (which only knows how to read SMB files).
            source.inputStream().use { srcStream ->
                sink(target).use { dst ->
                    val src = srcStream.source()
                    val buffer = Buffer()
                    while (src.read(buffer, 8192) != -1L) {
                        dst.write(buffer, buffer.size)
                    }
                }
            }
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            source.openFileDescriptor("r").use { src ->
                target.openFileDescriptor("wt").use { dst ->
                    try {
                        Os.sendfile(dst.fileDescriptor, src.fileDescriptor, Int64Ref(0), Long.MAX_VALUE)
                        return
                    } catch (_: ErrnoException) {}
                }
            }
        }

        // Fallback to transferTo if sendfile is not available or fails
        source.inputStream().use { src ->
            target.outputStream().use { dst ->
                src.channel.transferTo(0, Long.MAX_VALUE, dst.channel)
            }
        }
    }

    override fun createDirectory(dir: Path, mustCreate: Boolean) {
        if (dir.isSmb) {
            if (metadataOrNull(dir)?.isDirectory == true) {
                if (mustCreate) throw IOException("$dir already exist")
                return
            }
            contentResolver.call(dir.toUri(), "mkdir", dir.toString(), null)
            return
        }
        if (dir.isPhysicalFile()) {
            return physicalFileSystem.createDirectory(dir, mustCreate)
        }

        val alreadyExist = metadataOrNull(dir)?.isDirectory == true
        if (alreadyExist) {
            if (mustCreate) {
                throw IOException("$dir already exist")
            } else {
                return
            }
        }

        dir.parent?.runCatching {
            DocumentsContract.createDocument(contentResolver, toUri(), Document.MIME_TYPE_DIR, dir.name)
        }?.getOrNull() ?: throw IOException("Failed to create directory: $dir")
    }

    override fun createSymlink(source: Path, target: Path) {
        if (source.isSmb || target.isSmb) throw IOException("SMB locations are read-only")
        TODO("Not yet implemented")
    }

    override fun delete(path: Path, mustExist: Boolean) {
        if (path.isSmb) {
            val metadata = metadataOrNull(path)
            if (metadata == null) {
                if (mustExist) throw FileNotFoundException("$path does not exist")
                return
            }
            contentResolver.call(path.toUri(), "delete", path.toString(), null)
            return
        }
        if (path.isPhysicalFile()) {
            return physicalFileSystem.delete(path, mustExist)
        }

        val metadata = metadataOrNull(path)

        if (metadata != null) {
            var uri = path.toUri()
            if (uri.isCifsDocument() && metadata.isDirectory) {
                uri = DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getDocumentId(uri) + '/')
            }

            val deleted = runCatching {
                DocumentsContract.deleteDocument(contentResolver, uri)
            }.getOrDefault(false)
            if (!deleted) {
                throw IOException("Failed to delete $path")
            }
        } else if (mustExist) {
            throw FileNotFoundException("$path does not exist")
        }
    }

    override fun deleteRecursively(fileOrDirectory: Path, mustExist: Boolean) {
        if (fileOrDirectory.isSmb) {
            val meta = metadataOrNull(fileOrDirectory)
            if (meta == null) {
                if (mustExist) throw FileNotFoundException("$fileOrDirectory does not exist")
                return
            }
            if (meta.isDirectory) {
                list(fileOrDirectory).forEach { child -> deleteRecursively(child, mustExist = false) }
            }
            contentResolver.call(fileOrDirectory.toUri(), "delete", fileOrDirectory.toString(), null)
            return
        }
        if (fileOrDirectory.isPhysicalFile()) {
            if (metadataOrNull(fileOrDirectory)?.isDirectory == true) {
                physicalFileSystem.deleteRecursively(fileOrDirectory, mustExist)
            } else {
                physicalFileSystem.delete(fileOrDirectory, mustExist)
            }
        } else {
            delete(fileOrDirectory, mustExist)
        }
    }

    override fun list(dir: Path): List<Path> = list(dir, throwOnFailure = true)!!

    override fun listOrNull(dir: Path): List<Path>? = list(dir, throwOnFailure = false)

    private fun list(dir: Path, throwOnFailure: Boolean): List<Path>? {
        if (dir.isSmb) {
            return runCatching {
                contentResolver.query(dir.toUri(), arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
                    List(c.count) {
                        c.moveToNext()
                        dir / c.getString(0)
                    }
                }.orEmpty()
            }.getOrElse { if (throwOnFailure) throw FileNotFoundException("Failed to list $dir") else null }
        }
        if (dir.isPhysicalFile()) {
            return if (throwOnFailure) {
                physicalFileSystem.list(dir)
            } else {
                physicalFileSystem.listOrNull(dir)
            }
        }

        return runCatching {
            val uri = dir.toUri()
            var documentId = DocumentsContract.getDocumentId(uri)
            if (uri.isCifsDocument()) {
                documentId += '/'
            }
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(uri, documentId)

            contentResolver.query(childrenUri, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
                List(c.count) {
                    c.moveToNext()
                    val displayName = c.getString(0)
                    dir / displayName
                }
            }
        }.getOrElse { if (throwOnFailure) throw FileNotFoundException("Failed to list $dir") else null }
    }

    override fun metadataOrNull(path: Path): FileMetadata? {
        if (path.isPhysicalFile()) {
            return physicalFileSystem.metadataOrNull(path)
        }

        return runCatching {
            // SMB: ask the provider for the entry itself. The plain URI answers
            // with the children of a directory, which is not metadata.
            val uri = if (path.isSmb) path.toStatUri() else path.toUri()
            val isMediaUri = uri.authority == MediaStore.AUTHORITY
            val projection = if (isMediaUri) {
                arrayOf(MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.SIZE)
            } else {
                arrayOf(Document.COLUMN_MIME_TYPE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_SIZE)
            }

            contentResolver.query(uri, projection, null, null, null)?.use { c ->
                if (!c.moveToNext()) return null

                val mimeType = c.getString(0)
                val lastModified = c.getLongOrNull(1)?.let { if (isMediaUri) it * 1000 else it }
                val isDirectory = mimeType == Document.MIME_TYPE_DIR
                // The length matters: a consumer that archives an SMB file gets a
                // pipe, and a pipe's own stat reports a FIFO of size 0, which the
                // zip writer refuses outright. Only the provider knows the real size.
                val size = c.getLongOrNull(2)?.takeIf { !isDirectory && it >= 0 }

                FileMetadata(
                    isRegularFile = !isDirectory,
                    isDirectory = isDirectory,
                    size = size,
                    lastModifiedAtMillis = lastModified,
                )
            }
        }.getOrNull()
    }

    override fun openReadOnly(file: Path): FileHandle {
        if (file.isSmb) throw IOException("SMB locations do not expose seekable FileHandle: $file")
        TODO("Not yet implemented")
    }

    override fun openReadWrite(file: Path, mustCreate: Boolean, mustExist: Boolean): FileHandle {
        if (file.isSmb) throw IOException("SMB locations are read-only: $file")
        TODO("Not yet implemented")
    }

    override fun sink(file: Path, mustCreate: Boolean): Sink = when {
        file.isSmb || file.isPhysicalFile() -> file.outputStream().sink()
        else -> (
            contentResolver.openOutputStream(ensureDocument(file), "wt")
                ?: throw FileNotFoundException("Failed to open $file for writing")
            ).sink()
    }

    override fun source(file: Path): Source = when {
        file.isSmb || file.isPhysicalFile() -> file.inputStream().source()
        else -> (
            contentResolver.openInputStream(file.toUri())
                ?: throw FileNotFoundException("Failed to open $file for reading")
            ).source()
    }

    /**
     * A sink for a path that may not be a file on this device.
     *
     * `Path.outputStream()` only understands files. A download location chosen
     * through the document picker is a content URI, so the provider has to be
     * asked for the descriptor instead.
     */
    fun rawSink(file: Path): RawSink {
        if (file.isSmb) {
            val stream = contentResolver.openOutputStream(file.toUri(), "w")
                ?: throw FileNotFoundException("Failed to open SMB file for writing: $file")
            return stream.asSink()
        }
        if (file.isPhysicalFile()) {
            return FileOutputStream(file.toFile()).asSink()
        }
        // Ask the provider for the stream rather than for a descriptor: a
        // ParcelFileDescriptor handed to FileOutputStream is not owned by it, and
        // when the descriptor is collected its finalizer closes the fd under the
        // stream -- which is an EBADF part way through a long transfer.
        val stream = contentResolver.openOutputStream(ensureDocument(file), "wt")
            ?: throw FileNotFoundException("Failed to open $file for writing")
        return stream.asSink()
    }

    /**
     * The same stream as [rawSink], starting at the end of what is already there
     * instead of replacing it.
     *
     * The difference reaches the share: the provider turns an append into a write
     * at the file's current size rather than a create that truncates, which is
     * what lets a cut transfer be continued.
     */
    fun rawAppendingSink(file: Path): RawSink {
        if (file.isSmb) {
            val stream = contentResolver.openOutputStream(file.toUri(), "wa")
                ?: throw FileNotFoundException("Failed to open SMB file for writing: $file")
            return stream.asSink()
        }
        if (file.isPhysicalFile()) {
            return FileOutputStream(file.toFile(), true).asSink()
        }
        val stream = contentResolver.openOutputStream(ensureDocument(file), "wa")
            ?: throw FileNotFoundException("Failed to open $file for writing")
        return stream.asSink()
    }

    /**
     * The URI of a document that exists, creating it if it does not.
     *
     * Opening a content URI does not create the document behind it. The provider
     * first checks that the document belongs to the tree, and for one that does
     * not exist yet that check throws `Failed to determine if ... is child of ...`
     * rather than answering false. A directory is created the same way, and a new
     * file has to be as well.
     */
    private fun ensureDocument(file: Path): Uri {
        if (metadataOrNull(file) != null) return file.toUri()
        val parent = file.parent ?: throw FileNotFoundException("No parent for $file")
        return DocumentsContract.createDocument(contentResolver, parent.toUri(), "application/octet-stream", file.name)
            ?: throw FileNotFoundException("Failed to create $file")
    }

    /**
     * A source for a path that may not be a file on this device.
     *
     * The same reason as [rawSink]: a content URI has no file behind it, so the
     * provider has to be asked for the descriptor.
     */
    fun rawSource(file: Path): RawSource {
        if (file.isSmb || file.isPhysicalFile()) {
            return file.inputStream().asSource()
        }
        val stream = contentResolver.openInputStream(file.toUri())
            ?: throw FileNotFoundException("Failed to open $file for reading")
        return stream.asSource()
    }
    fun openFileDescriptor(path: Path, mode: String): ParcelFileDescriptor {
        if (path.isSmb) {
            // The provider serves writes through a pipe, so any write-capable mode
            // maps to "w" on its side. Reads must use the pipe as well: this call is
            // how a consumer asks for the whole file, and the platform rejects a
            // descriptor that declares a length ("Not a whole file"), which the
            // cached one does. The mmap-able cached descriptor is for the
            // openAssetFileDescriptor consumers that want that length.
            val smbMode = if ('w' in mode || '+' in mode) "w" else "r"
            val uri = if (smbMode == "r") path.toPipeUri() else path.toUri()
            return contentResolver.openFileDescriptor(uri, smbMode)
                ?: throw FileNotFoundException("Failed to open SMB file: $path")
        }
        if (path.isPhysicalFile()) {
            return ParcelFileDescriptor.open(path.toFile(), ParcelFileDescriptor.parseMode(mode))
        }

        return runCatching {
            if ('w' in mode && !exists(path)) {
                val parent = path.parent ?: return@runCatching null
                val displayName = path.name
                val extension = displayName.substringAfterLast('.', "").ifEmpty { null }?.lowercase()
                val mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
                DocumentsContract.createDocument(contentResolver, parent.toUri(), mimeType, displayName)
            }
            contentResolver.openFileDescriptor(path.toUri(), mode)
        }.getOrNull() ?: throw FileNotFoundException("Failed to open file: $path")
    }

    private fun Path.inputStream() = ParcelFileDescriptor.AutoCloseInputStream(openFileDescriptor(this, "r"))

    private fun Path.outputStream() = ParcelFileDescriptor.AutoCloseOutputStream(openFileDescriptor(this, "wt"))
}

private fun Path.isPhysicalFile() = toString().startsWith('/')

private fun Uri.isCifsDocument() = authority == "com.wa2c.android.cifsdocumentsprovider.documents"
