/*
 * Copyright 2023-2024 Tarsin Norbin
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.hippo.ehviewer.gallery

import android.os.Handler
import android.os.Looper
import android.widget.Toast
import arrow.autoCloseScope
import com.ehviewer.core.files.isSmb
import com.ehviewer.core.files.openFileDescriptor
import com.ehviewer.core.model.GalleryInfo
import com.ehviewer.core.util.logcat
import com.hippo.ehviewer.Settings.archivePasswds
import com.hippo.ehviewer.client.EhUtils
import com.hippo.ehviewer.image.ImageSource
import com.hippo.ehviewer.image.byteBufferSource
import com.hippo.ehviewer.jni.closeArchive
import com.hippo.ehviewer.jni.extractToByteBuffer
import com.hippo.ehviewer.jni.extractToFd
import com.hippo.ehviewer.jni.getExtension
import com.hippo.ehviewer.jni.lastArchiveError
import com.hippo.ehviewer.jni.needPassword
import com.hippo.ehviewer.jni.openArchive
import com.hippo.ehviewer.jni.openArchiveSmb
import com.hippo.ehviewer.jni.providePassword
import com.hippo.ehviewer.jni.releaseByteBuffer
import com.hippo.ehviewer.smb.SmbLocation
import com.hippo.ehviewer.smb.SmbRepository
import com.hippo.ehviewer.util.FileUtils
import com.hippo.ehviewer.util.displayName
import kotlinx.coroutines.coroutineScope
import moe.tarsin.kt.install
import okio.Path
import splitties.init.appCtx

typealias PasswdInvalidator = (String) -> Boolean
typealias PasswdProvider = suspend (PasswdInvalidator) -> String

suspend inline fun <T> useArchivePageLoader(
    file: Path,
    info: GalleryInfo? = null,
    startPage: Int = 0,
    hasAds: Boolean = false,
    crossinline passwdProvider: PasswdProvider,
    crossinline block: suspend (PageLoader) -> T,
) = autoCloseScope {
    coroutineScope {
        val sortEntries = info == null || file.name.endsWith(".zip")
        // An archive on a share is read through an SMB handle, not a descriptor:
        // the descriptor for a remote file is a pipe, and a pipe can neither be
        // mapped nor seeked, which reading an archive needs both of.
        val location = if (file.isSmb) SmbLocation.parse(file) else null
        val opened = if (location != null) {
            val handle = SmbRepository.open(location)
            install(
                { openArchiveSmb(handle.value, handle.size, sortEntries, false) },
                { opened, _ ->
                    closeArchive(opened[0])
                    SmbRepository.close(handle.value)
                },
            )
        } else {
            val pfd = install(file.openFileDescriptor("r"))
            install(
                { openArchive(pfd.fd, pfd.statSize, sortEntries) },
                { opened, _ -> closeArchive(opened[0]) },
            )
        }
        // A zero count is a failed open, and the handle is live either way so the
        // reason can be read off it before the scope closes it.
        val archive = opened[0]
        val size = opened[1].toInt()
        check(size > 0) { lastArchiveError(archive) ?: "Archive have no content!" }
        // An archive that opened with fewer entries than it holds says why here:
        // a solid RAR4 stops at the first one, and "1 page" with no reason reads
        // as the file being wrong rather than the format being unreadable.
        lastArchiveError(archive)?.let { reason ->
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(appCtx, reason, Toast.LENGTH_LONG).show()
            }
        }
        if (needPassword(archive) && archivePasswds.none { providePassword(archive, it) }) {
            archivePasswds += passwdProvider { providePassword(archive, it) }
        }
        val loader = install(
            object : PageLoader(this, info, startPage, size, hasAds) {
                override val title by lazy {
                    if (info != null) {
                        EhUtils.getSuitableTitle(info)
                    } else {
                        FileUtils.getNameFromFilename(file.displayName)!!
                    }
                }

                override fun getImageExtension(index: Int) = getExtension(archive, index)

                override val cachedSources = listOfNotNull(location)

                override fun save(index: Int, file: Path) = runCatching {
                    file.openFileDescriptor("w").use {
                        extractToFd(archive, index, it.fd)
                    }
                }.getOrElse {
                    logcat(it)
                    false
                }

                override suspend fun openSource(index: Int): ImageSource {
                    val buffer = extractToByteBuffer(archive, index)
                    checkNotNull(buffer) { "Extract archive content $index failed!" }
                    check(buffer.isDirect)
                    return byteBufferSource(buffer) { releaseByteBuffer(archive, buffer) }
                }

                override fun prefetchPages(pages: List<Int>, bounds: IntRange) = Unit

                override fun onRequest(index: Int, force: Boolean, orgImg: Boolean) = notifySourceReady(index)
            },
        )
        block(loader)
    }
}
