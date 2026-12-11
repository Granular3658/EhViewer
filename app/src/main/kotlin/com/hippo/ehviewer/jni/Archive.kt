package com.hippo.ehviewer.jni

import java.nio.ByteBuffer

/**
 * An open archive is `[id, entryCount]`.
 *
 * A zero count means it could not be read. The id is still live in that case,
 * because the reason lives with it ([lastArchiveError]), and the caller closes
 * it either way -- so both paths have the same shape and nothing has to remember
 * which one it is on.
 *
 * The id exists because an archive's state is per open, not per process: a
 * conversion keeps running after the list is left, so it can be reading one
 * archive while a gallery reads another.
 */
external fun openArchive(fd: Int, size: Long, sortEntries: Boolean): LongArray

/**
 * Opens an archive on a share.
 *
 * [stream] says the caller reads the file once and never comes back -- a
 * conversion, which rewrites the whole archive. Those reads go straight to the
 * share instead of into the window cache: every byte is read exactly once, so a
 * cached window would be evicted by the next one and would only push out a page
 * a reader was going to hit.
 */
external fun openArchiveSmb(handle: Long, size: Long, sortEntries: Boolean, stream: Boolean): LongArray

/**
 * Opens the same archive as a container: every regular file, in the archive's own
 * order. A conversion rewrites the file, so it must not decide that some of it is
 * not worth keeping, nor reorder what it keeps.
 */
external fun openArchiveAll(fd: Int, size: Long): LongArray
external fun openArchiveSmbAll(handle: Long, size: Long, stream: Boolean): LongArray

/** The page's bytes, as a direct buffer over the archive's own memory. */
external fun extractToByteBuffer(archive: Long, index: Int): ByteBuffer?
external fun extractToFd(archive: Long, index: Int, fd: Int): Boolean

/** The entry's extension, or an empty string when the archive is gone. */
external fun getExtension(archive: Long, index: Int): String

/** The entry's name, as the archive holds it. */
external fun archiveEntryName(archive: Long, index: Int): String?

/** The entry's uncompressed length, or -1 when the archive did not say. */
external fun archiveEntrySize(archive: Long, index: Int): Long
external fun lastArchiveError(archive: Long): String?
external fun needPassword(archive: Long): Boolean
external fun providePassword(archive: Long, str: String): Boolean
external fun closeArchive(archive: Long)

/**
 * Gives a page buffer back to the archive it came from.
 *
 * A page keeps its bytes until the page cache drops it, which is later than the
 * gallery, so the archive may already be closed: the buffer is freed then rather
 * than pooled.
 */
external fun releaseByteBuffer(archive: Long, buffer: ByteBuffer)

/** Opens a zip writer over [arcFd] and returns its id, or 0 when it cannot. */
external fun archiveWriterOpen(arcFd: Int): Long
external fun archiveWriterAppend(writer: Long, fdBatch: IntArray, sizes: LongArray, names: Array<String>, size: Int): Int
external fun archiveWriterClose(writer: Long): Int
