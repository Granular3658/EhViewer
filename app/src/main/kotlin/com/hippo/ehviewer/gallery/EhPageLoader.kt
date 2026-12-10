package com.hippo.ehviewer.gallery

import arrow.autoCloseScope
import com.ehviewer.core.files.toUri
import com.ehviewer.core.model.GalleryInfo
import com.hippo.ehviewer.client.EhUtils
import com.hippo.ehviewer.image.ImageSource
import com.hippo.ehviewer.spider.SpiderQueen
import com.hippo.ehviewer.spider.SpiderQueen.Companion.obtainSpiderQueen
import com.hippo.ehviewer.spider.SpiderQueen.Companion.releaseSpiderQueen
import com.hippo.ehviewer.spider.SpiderQueen.OnSpiderListener
import com.hippo.ehviewer.util.hasAds
import kotlinx.coroutines.coroutineScope
import moe.tarsin.kt.install
import okio.Path

suspend inline fun <T> useEhPageLoader(
    info: GalleryInfo,
    startPage: Int,
    crossinline block: suspend (PageLoader) -> T,
) = autoCloseScope {
    coroutineScope {
        val queen = install(
            { obtainSpiderQueen(info, SpiderQueen.MODE_READ) },
            { queen, _ -> releaseSpiderQueen(queen, SpiderQueen.MODE_READ) },
        )
        queen.awaitReady()
        val loader = install(
            object : PageLoader(this, info, startPage, queen.size, info.hasAds) {
                override val title by lazy { EhUtils.getSuitableTitle(info) }

                override fun getImageExtension(index: Int) = queen.getExtension(index)

                override fun save(index: Int, file: Path) = queen.save(index, file)

                override suspend fun openSource(index: Int): ImageSource {
                    val pathSource = queen.spiderDen.getImageSource(index)
                    // A share cannot be handed to Coil as a path: the path
                    // resolves through the provider, which can only offer a pipe,
                    // and a pipe cannot be mapped -- so the animated decoder would
                    // have to copy the whole page into the JVM heap to read it.
                    // Read the bytes into the cache instead and hand over a buffer
                    // over them, the way the archive and DwarFS loaders do.
                    com.hippo.ehviewer.smb.SmbLocation.parseAny(pathSource.source)?.let { location ->
                        val handle = com.hippo.ehviewer.smb.SmbRepository.readAllIntoCache(location)
                        if (handle != null) {
                            pathSource.close()
                            return com.hippo.ehviewer.image.byteBufferSource(handle.buffer) {
                                com.hippo.ehviewer.smb.SmbRepository.release(handle.key)
                            }
                        }
                    }
                    return pathSource
                }

                override fun prefetchPages(pages: List<Int>, bounds: IntRange) = queen.preloadPages(pages, bounds)

                override fun onRequest(index: Int, force: Boolean, orgImg: Boolean) = queen.request(index, force, orgImg)
            },
        ).apply {
            val listener = object : OnSpiderListener {
                override fun onPageDownload(index: Int, contentLength: Long, receivedSize: Long, bytesRead: Int) {
                    if (contentLength > 0) {
                        notifyPagePercent(index, receivedSize.toFloat() / contentLength)
                    }
                }

                override fun onPageReady(index: Int) = notifySourceReady(index)

                override fun onPageFailure(index: Int, error: String?, finished: Int, downloaded: Int, total: Int) = notifyPageFailed(index, error)
            }
            install(
                { queen.addOnSpiderListener(listener) },
                { _, _ -> queen.removeOnSpiderListener(listener) },
            )
        }
        block(loader)
    }
}
