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

import arrow.autoCloseScope
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.image.ImageSource
import com.hippo.ehviewer.image.PathSource
import com.hippo.ehviewer.smb.SmbLocation
import com.hippo.ehviewer.smb.SmbRepository
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import moe.tarsin.kt.install
import okio.Path

/**
 * Where each gallery of images was left off, by the directory it came from.
 *
 * The listing and the gallery are the same pictures in the same order, so the
 * page a reader was left on is a position in the listing. Keeping it here is
 * what lets the listing go back to it. It is deliberately in memory: it says
 * where the eye was, which is not something to remember across a restart.
 */
val lastPageByDirectory = mutableMapOf<String, Int>()

/**
 * Opens a list of images as a gallery, the way an archive is opened.
 *
 * The pages are the files given, in the order given, and the caller does the
 * listing: a browser already has the entries of the directory on screen, and
 * asking the share for them again would be a second round trip for a list that
 * is already in hand. The order is therefore the order they are shown in, so
 * the page a tap opens is the page that was tapped, and the page the reader is
 * left on is a position the listing can return to -- which is what [directory]
 * is for.
 *
 * A page is read through [PathSource], which is the same route a downloaded
 * gallery's images are read by, so a share is read through the filesystem that
 * understands it rather than through anything this file has to know about.
 *
 * Saving a page is not supported: it would mean copying a file back out of a
 * share through a reader that has no reason to write one, so the save action
 * reports the failure rather than pretending.
 */
suspend inline fun <T> useImagesPageLoader(
    paths: List<Path>,
    directory: String,
    name: String,
    startPage: Int = 0,
    crossinline block: suspend (PageLoader) -> T,
) = autoCloseScope {
    coroutineScope {
        require(paths.isNotEmpty()) { "A gallery of images needs at least one image" }
        val loader = install(
            object : PageLoader(this, null, startPage, paths.size) {
                override val title by lazy { name }

                override val positionKey = directory

                // One entry, the folder: the pages of a loose gallery are one
                // file each, and this is the only thing the loader knows that
                // covers all of them.
                override val cachedSources by lazy {
                    listOfNotNull(paths.first().parent?.let(SmbLocation::parseAny))
                }

                override fun getImageExtension(index: Int) = paths[index].name.substringAfterLast('.', "")

                override fun save(index: Int, file: Path) = false

                override suspend fun openSource(index: Int): ImageSource {
                    val path = paths[index]
                    // A share cannot be handed to Coil as a path: the path
                    // resolves through the provider, which can only offer a
                    // descriptor. Read the bytes into the cache instead and hand
                    // over a buffer over them, the way the archive and DwarFS
                    // loaders do.
                    SmbLocation.parseAny(path)?.let { location ->
                        val handle = SmbRepository.readAllIntoCache(location)
                        if (handle != null) {
                            return com.hippo.ehviewer.image.byteBufferSource(handle.buffer) {
                                SmbRepository.release(handle.key)
                            }
                        }
                    }
                    return object : PathSource {
                        override val source = path
                        override val type by lazy { path.name.substringAfterLast('.', "") }

                        // A path holds nothing to release: the file is opened
                        // when it is read, by the filesystem that understands the
                        // scheme it names.
                        override fun close() = Unit
                    }
                }

                /**
                 * Pages whose bytes are already in the SMB cache.
                 *
                 * Reading the same page again costs a `stat` round trip to learn
                 * what the cache already knows, so a page is asked for once.
                 */
                val prefetched = ConcurrentHashMap.newKeySet<Int>()

                /**
                 * Fetch the bytes of the pages ahead, without decoding any of them.
                 *
                 * A page of a share costs one round trip per 512 KiB window when
                 * it is asked for, which on a wide-area link is the whole of the
                 * wait: a local page is read at memory speed and the decode is
                 * what takes the time, but a page here waits on the wire first.
                 * Reading it into the cache now moves that wait off the swipe.
                 *
                 * The cache is where the bytes go, so the amount that can be
                 * fetched ahead is bounded by it rather than by memory: the
                 * regions are evictable the moment the reference is handed back,
                 * and a prefetch that fills the cache would only throw away the
                 * pages just read. Hence a sixteenth of the budget, at about two
                 * megabytes a page -- 4 pages of the 256 the setting defaults to.
                 *
                 * Only a share is fetched ahead. A local file has no round trip
                 * to hide, and nothing here decodes, so a prefetch would not help
                 * it.
                 */
                override fun prefetchPages(pages: List<Int>, bounds: IntRange) {
                    val cacheMb = Settings.smbCacheSize.value
                    if (cacheMb <= 0) return
                    val budget = (cacheMb / 64).coerceAtLeast(1)
                    val wanted = pages.filter { prefetched.add(it) }.take(budget)
                    if (wanted.isEmpty()) return
                    scope.launch(Dispatchers.IO) {
                        for (index in wanted) {
                            val location = SmbLocation.parseAny(paths[index])
                            val handle = location?.let {
                                runCatching { SmbRepository.readAllIntoCache(it) }.getOrNull()
                            }
                            if (handle == null) {
                                // Nothing was fetched, so let a later request try
                                // again rather than remember a failure.
                                prefetched.remove(index)
                                continue
                            }
                            // Hand the reference straight back: the bytes stay
                            // resident and evictable, and the request for that page
                            // then takes the resident path -- no round trip, no
                            // second read of the same file.
                            SmbRepository.release(handle.key)
                        }
                    }
                }

                override fun onRequest(index: Int, force: Boolean, orgImg: Boolean) = notifySourceReady(index)
            },
        )
        block(loader)
    }
}
