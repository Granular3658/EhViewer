package com.hippo.ehviewer.jni

/**
 * Read-only SMB2/3 bridge. Credentials are supplied only for the duration of
 * the call; they are never encoded into the remote path.
 */
external fun smbTest(
    host: String,
    port: Int,
    share: String,
    sub: String,
    user: String,
    pass: String,
    domain: String,
): Long

/** Returns the disk shares the server offers, admin shares excluded. */
external fun smbShares(
    host: String,
    port: Int,
    user: String,
    pass: String,
    domain: String,
): Array<String>

/**
 * Start a scan of the local network. Returns at once.
 *
 * [address] is the address of the interface to listen on, or empty for any.
 * Naming it matters on a device with more than one: joining the multicast
 * group without one lets the kernel choose, and the choice is not always the
 * interface the answers come back on.
 */
external fun wsdScanStart(address: String): Boolean

/**
 * What the running scan has so far, one `address` + tab + name per host.
 *
 * A host is on the list as soon as it answers, and is named when its name
 * arrives, so the list fills in rather than appearing at the end.
 */
external fun wsdScanPoll(): Array<String>

/** Whether the running scan has finished, whether or not it found anything. */
external fun wsdScanFinished(): Boolean

/** Each entry is "1:name" for a directory and "0:name" for a regular file. */
external fun smbList(
    host: String,
    port: Int,
    share: String,
    sub: String,
    user: String,
    pass: String,
    domain: String,
): Array<String>

/** One boolean per name: whether that entry exists in [sub]. */
external fun smbStatMany(
    host: String,
    port: Int,
    share: String,
    sub: String,
    names: Array<String>,
    user: String,
    pass: String,
    domain: String,
): BooleanArray

/** Returns [isDirectory, size, lastModifiedMillis]. */
external fun smbStat(
    host: String,
    port: Int,
    share: String,
    sub: String,
    user: String,
    pass: String,
    domain: String,
): LongArray

/** Returns [opaqueHandle, size]. */
external fun smbOpen(
    host: String,
    port: Int,
    share: String,
    sub: String,
    user: String,
    pass: String,
    domain: String,
): LongArray

/** Reads [length] bytes at [fileOffset] into the direct buffer at [bufferOffset]. */
external fun smbRead(
    handle: Long,
    buffer: java.nio.ByteBuffer,
    fileOffset: Long,
    bufferOffset: Int,
    length: Int,
): Int

external fun smbClose(handle: Long)

/** Creates (truncating) the remote file and returns an opaque write handle. */
external fun smbCreate(
    host: String,
    port: Int,
    share: String,
    sub: String,
    user: String,
    pass: String,
    domain: String,
): Long

/**
 * Opens the remote file for writing at [offset] without truncating, and returns
 * an opaque write handle. What an earlier attempt wrote stays.
 */
external fun smbCreateAt(
    host: String,
    port: Int,
    share: String,
    sub: String,
    user: String,
    pass: String,
    domain: String,
    offset: Long,
): Long

/** Writes [length] bytes from the direct buffer to the writer opened by [smbCreate]. */
external fun smbWrite(
    handle: Long,
    buffer: java.nio.ByteBuffer,
    length: Int,
): Int

/** Flushes and closes the writer, returning the total bytes written. */
external fun smbWriteClose(handle: Long): Long

external fun smbMkdir(
    host: String,
    port: Int,
    share: String,
    sub: String,
    user: String,
    pass: String,
    domain: String,
)

external fun smbDelete(
    host: String,
    port: Int,
    share: String,
    sub: String,
    user: String,
    pass: String,
    domain: String,
)

external fun smbRename(
    host: String,
    port: Int,
    share: String,
    sub: String,
    user: String,
    pass: String,
    domain: String,
    toSub: String,
)

external fun smbInvalidate()

/**
 * Returns `[ptr, size, key]` for an in-memory cache of the file, or
 * `[-1, 0, 0]` on failure. The caller reads `size` bytes at `ptr` and must call
 * [smbRelease] once done.
 */
external fun smbReadAll(
    host: String,
    port: Int,
    share: String,
    sub: String,
    user: String,
    pass: String,
    domain: String,
): LongArray

/** Release a reference obtained from [smbReadAll]. */
external fun smbRelease(key: Long)

/**
 * Wraps the in-memory region at [ptr] in a direct [java.nio.ByteBuffer] of
 * exactly [size], with no copy: the buffer's backing is the region itself, never
 * the JVM heap.
 *
 * The region is a private allocation whose address does not move, so the buffer
 * needs no unmap and no cleaner — the pin taken by [smbReadAll] is its whole
 * lifetime, and [smbRelease] ends it. Returns null if the wrap fails.
 */
external fun smbDirectBuffer(ptr: Long, size: Long): java.nio.ByteBuffer?

/** Configure the SMB in-memory cache cap, in MiB. */
external fun smbSetCacheLimitMb(mb: Int)

/** Configure how far ahead of the reader the SMB window cache fetches, in MiB. */
external fun smbSetReadaheadMb(mb: Int)
external fun smbClearCache()

/**
 * Drop what the cache holds for one path on a share, and nothing else: the file
 * itself, or everything under it when the path names a folder.
 *
 * What closing a gallery releases. The whole-budget [smbClearCache] is only
 * right when the process is done with the share; while a conversion may still
 * be reading another file, it would take that reader's windows with it.
 */
external fun smbForgetPath(host: String, port: Int, share: String, sub: String)
