package com.hippo.ehviewer.coil

import coil3.ImageLoader
import coil3.asImage
import coil3.decode.ByteBufferMetadata
import coil3.decode.ContentMetadata
import coil3.decode.DecodeResult
import coil3.decode.DecodeUtils
import coil3.decode.Decoder
import coil3.decode.ImageSource
import coil3.fetch.SourceFetchResult
import coil3.gif.isAnimatedWebP
import coil3.request.Options
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import okio.FileSystem

class AnimatedWebPDecoder(
    private val source: ByteBuffer,
    private val release: (() -> Unit)? = null,
) : Decoder {
    override suspend fun decode() = DecodeResult(AnimatedWebPDrawable(source, release).asImage(), false)

    object Factory : Decoder.Factory {
        override fun create(
            result: SourceFetchResult,
            options: Options,
            imageLoader: ImageLoader,
        ): Decoder? {
            val src = result.source.source()
            // Cheap pre-check on the source. A share's pages, an archive's and a
            // DwarFS image arrive as a ByteBuffer the loader already holds (see
            // `EhPageLoader.openSource`), so there is no descriptor in the way
            // here; a local file is still opened by path, and that is what the
            // second look below covers.
            if (DecodeUtils.isAnimatedWebP(src)) {
                val mapped = result.source.toByteBufferOrNull() ?: return null
                val (buffer, release) = mapped
                return AnimatedWebPDecoder(buffer, release)
            }
            // Pre-check false. Do NOT trust it: verify against the buffer itself,
            // which holds the whole page and is the buffer the decoder would read
            // -- the same bytes the static decoder renders the first frame from.
            val mapped = result.source.toByteBufferOrNull() ?: return null
            val (buffer, release) = mapped
            return if (isAnimatedWebPBuffer(buffer)) {
                AnimatedWebPDecoder(buffer, release)
            } else {
                release?.invoke()
                null
            }
        }
    }
}

private fun ImageSource.toByteBufferOrNull(): Pair<ByteBuffer, (() -> Unit)?>? {
    if (fileSystem === FileSystem.SYSTEM) {
        val file = fileOrNull()
        if (file != null) {
            return file.toFile().inputStream().mapReadOnly() to null
        }
    }
    return when (val metadata = metadata) {
        // A descriptor-backed source: the file is mapped through the stream's
        // channel. Nothing a gallery loads comes this way any more -- a share, an
        // archive and DwarFS all hand over bytes (see `EhPageLoader.openSource`)
        // -- but another content provider still can.
        //
        // A pipe declares no length, and a zero-length mapping throws. A provider
        // that serves a file as a pipe is why the length is checked before
        // mapping: without it, every uncached thumbnail and page would fail
        // outright instead of falling back to another decoder.
        is ContentMetadata -> {
            val afd = metadata.assetFileDescriptor
            if (afd.length <= 0) null else afd.createInputStream().mapReadOnly() to null
        }
        is ByteBufferMetadata -> {
            metadata.byteBuffer to null
        }
        else -> null
    }
}

private fun FileInputStream.mapReadOnly(): ByteBuffer {
    val channel = this.channel
    val size = channel.size()
    if (size == 0L) throw IOException("cannot mmap zero-length source (pipe?)")
    return channel.map(FileChannel.MapMode.READ_ONLY, 0, size)
}

/**
 * Detect an animated (extended) WebP from the bytes themselves. The buffer holds
 * the whole page and is the one the decoder reads, so the answer is about the
 * same bytes that get decoded.
 *
 * Layout check (big-endian int reads):
 *   bytes  0-3  = "RIFF" (0x52494646)
 *   bytes  8-11 = "WEBP" (0x57454250)
 *   bytes 12-15 = "VP8X" (0x56503858)
 *   byte     20 = flags; animation flag is bit 1 (0x02)
 */
private fun isAnimatedWebPBuffer(buffer: ByteBuffer): Boolean {
    val b = buffer.asReadOnlyBuffer()
    if (b.remaining() < 21) return false
    if (b.getInt(0) != 0x52494646 || b.getInt(8) != 0x57454250) return false
    if (b.getInt(12) != 0x56503858) return false
    return (b.get(20).toInt() and 0xFF and 0x02) != 0
}
