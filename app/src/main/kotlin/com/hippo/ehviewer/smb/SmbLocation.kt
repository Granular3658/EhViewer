package com.hippo.ehviewer.smb

import android.net.Uri
import com.ehviewer.core.files.normalizeSmbUrl
import com.ehviewer.core.files.toUri
import okio.Path
import okio.Path.Companion.toPath

/** A read-only SMB location. Credentials are deliberately absent. */
data class SmbLocation(
    val host: String,
    val port: Int,
    val share: String,
    val subPath: String,
) {
    val credentialKey: String
        get() = "smb://$host:$port/$share"

    val uriString: String
        get() = buildString {
            append(credentialKey)
            if (subPath.isNotEmpty()) append('/').append(subPath)
        }

    val path: Path
        get() = uriString.toPath()

    fun child(relativePath: String): SmbLocation = copy(
        subPath = listOf(subPath, relativePath.trim('/'))
            .filter(String::isNotEmpty)
            .joinToString("/"),
    )

    companion object {
        fun parse(path: Path): SmbLocation? = parse(path.toString())

        /**
         * The location a path names, whether it is an `smb://` URL or one of
         * this provider's own `content://` URIs.
         *
         * A downloaded gallery's pages are named by the provider's URI, not by
         * `smb://`: the download directory is a content URI, so every page path
         * derived from it has already been wrapped. Reading that path directly
         * gives the provider, which can only offer a pipe -- and a pipe cannot
         * be mapped, so the page would be copied into the JVM heap to decode.
         * Unwrapping it here is what lets a page be read as bytes instead.
         */
        fun parseAny(path: Path): SmbLocation? = parse(path.toUri().toString()) ?: parseAny(path.toUri().toString())

        fun parseAny(value: String): SmbLocation? = parse(value) ?: runCatching {
            val uri = Uri.parse(value)
            require(uri.scheme.equals("content", ignoreCase = true))
            val encoded = uri.encodedPath.orEmpty().trimStart('/')
            val kind = encoded.substringBefore('/')
            require(kind == "smb" || kind == "stat" || kind == "pipe")
            requireNotNull(parse(Uri.decode(encoded.removePrefix("$kind/"))))
        }.getOrNull()

        fun parse(value: String): SmbLocation? = runCatching {
            val normalized = value.normalizeSmbUrl()
            val uri = Uri.parse(normalized)
            check(uri.scheme.equals("smb", ignoreCase = true))
            val host = requireNotNull(uri.host)
            val port = if (uri.port == -1) 445 else uri.port
            require(port in 1..65535)
            val segments = uri.pathSegments
            require(segments.isNotEmpty())
            val share = segments.first()
            require(share.isNotEmpty())
            val subPath = segments.drop(1).joinToString("/")
            SmbLocation(host, port, share, subPath)
        }.getOrNull()
    }
}
