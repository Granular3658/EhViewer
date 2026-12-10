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
            // Cheap pre-check on the fd-backed source. It works on most devices
            // and lets us skip the extra mmap for genuinely static images. It
            // used to fail intermittently on the Android 11 test device (~20%
            // false negatives) because the descriptor was handed out with dup(2),
            // which shares the file position, while Android before 15 reads
            // AssetFileDescriptor.AutoCloseInputStream with read(2) -- so a
            // re-decode started from wherever the previous one stopped. Nothing
            // hands out descriptors now: a share's pages arrive as bytes (see
            // `EhPageLoader.openSource`), so the position is not shared and this
            // pre-check has nothing to be wrong about. The mmap fallback below is
            // kept as a safety net for a source that does carry a length.
            if (DecodeUtils.isAnimatedWebP(src)) {
                val mapped = result.source.toByteBufferOrNull() ?: return null
                val (buffer, release) = mapped
                return AnimatedWebPDecoder(buffer, release)
            }
            // Pre-check false. Do NOT trust it: verify against the explicitly
            // sized mmap buffer (sized from the advertised length, not fstat),
            // which always carries the complete bytes — the exact buffer the
            // decoder would use, and the same bytes the static decoder renders
            // the (correct) first frame from. mmap ignores the file position,
            // which is why this re-check was immune to the bug above.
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
        // A descriptor-backed source, mapped through the stream's channel. The
        // SMB reader no longer takes this path -- it hands over the bytes as a
        // `ByteBufferMetadata` (see `EhPageLoader.openSource`) -- but any other
        // content provider still can.
        //
        // A pipe declares no length, and a zero-length mapping throws. The SMB
        // provider serves every file as a pipe now, so the length has to be
        // checked before mapping: without it, every uncached SMB thumbnail and
        // page fails outright instead of falling back to another decoder.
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
 * Detect an animated (extended) WebP directly from the backing bytes, without
 * going through an fd-backed okio Source. The ByteBuffer always holds the whole
 * file, and mmap ignores the file position — unlike the fd-backed stream, which used to
 * read from the wrong offset once the cached descriptor's position had been
 * advanced (see the factory above).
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
