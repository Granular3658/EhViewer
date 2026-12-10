package com.hippo.ehviewer.gallery

import androidx.collection.SieveCache
import androidx.collection.mutableIntObjectMapOf
import arrow.fx.coroutines.ExitCase
import arrow.fx.coroutines.bracketCase
import com.ehviewer.core.model.GalleryInfo
import com.ehviewer.core.util.isAtLeastO
import com.ehviewer.core.util.logcat
import com.ehviewer.core.util.withNonCancellableContext
import com.hippo.ehviewer.EhDB
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.image.Image
import com.hippo.ehviewer.image.ImageSource
import com.hippo.ehviewer.smb.SmbLocation
import com.hippo.ehviewer.smb.SmbRepository
import com.hippo.ehviewer.util.FileUtils
import com.hippo.ehviewer.util.OSUtils
import com.hippo.ehviewer.util.detectAds
import com.hippo.ehviewer.util.displayString
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.read
import kotlin.concurrent.write
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import moe.tarsin.coroutines.NamedMutex
import moe.tarsin.coroutines.withLock
import okio.Path

private val progressScope = CoroutineScope(Dispatchers.IO)
private const val MAX_CACHE_SIZE = 512 * 1024 * 1024
private const val MIN_CACHE_SIZE = 256 * 1024 * 1024

abstract class PageLoader(val scope: CoroutineScope, val info: GalleryInfo?, startPage: Int, val size: Int, val hasAds: Boolean = false) : AutoCloseable {
    var startPage = startPage.coerceIn(0, size - 1)

    private val jobs = mutableIntObjectMapOf<Job>()
    private val mutex = NamedMutex<Int>()
    private val semaphore = Semaphore(4)

    private val cacheMaxSize = if (isAtLeastO) {
        (OSUtils.totalMemory / 8).toInt().coerceIn(MIN_CACHE_SIZE, MAX_CACHE_SIZE)
    } else {
        (OSUtils.appMaxMemory / 3 * 2).toInt()
    }

    private val cache = SieveCache<Int, Image>(
        maxSize = cacheMaxSize,
        // A size larger than `maxSize` is the one thing this cache cannot take.
        // `SieveCache.put` trims before it links the entry it has just added, so an
        // entry bigger than the whole budget leaves `trimToSize` with a size to
        // bring down and an empty node list to bring it down from -- and its
        // `findEvictionCandidate` then reads that list through its "no node"
        // sentinel, `nodes[0x7fffffff]`, which throws
        // ArrayIndexOutOfBoundsException (index 2147483647) and takes the page
        // with it. A page can be that big: the budget is a fraction of device
        // memory, and a long strip decodes to more than it. The sum is taken in
        // Long and capped at the budget, so the page is reported as one budget's
        // worth: it is kept (it is the page on screen) and the cache goes on
        // evicting around it.
        sizeOf = { _, v ->
            val size = v.allocationSize + v.sourceBufferSize
            size.coerceIn(1L, cacheMaxSize.toLong()).toInt()
        },
        onEntryRemoved = { k, o, n, _ -> if (o.unpin()) n ?: notifyPageWait(k) },
    )

    private suspend fun atomicallyDecodeAndUpdate(index: Int) {
        bracketCase(
            { openSource(index) },
            { src ->
                withNonCancellableContext {
                    notifyPageSucceed(index, Image.decode(src, hasAds && detectAds(index, size)))
                }
            },
            { src, case -> if (case !is ExitCase.Completed) src.close() },
        )
    }

    private val lock = ReentrantReadWriteLock()

    val pages = (0 until size).map { Page(it) }

    private val prefetchPageCount = Settings.preloadImage.value

    fun restart() {
        lock.write { cache.evictAll() }
        pages.forEach(Page::reset)
    }

    private val prevIndex = AtomicInt(-1)

    fun retryPage(index: Int, orgImg: Boolean = false) {
        notifyPageWait(index)
        lock.write { cache.remove(index) }
        onRequest(index, true, orgImg)
    }

    protected abstract fun prefetchPages(pages: List<Int>, bounds: IntRange)

    protected abstract fun onRequest(index: Int, force: Boolean = false, orgImg: Boolean = false)

    fun notifyPageWait(index: Int) {
        pages[index].reset()
    }

    fun notifyPagePercent(index: Int, percent: Float) {
        pages[index].statusFlow.update {
            when (it) {
                is PageStatus.Loading -> it.apply { progress.update { percent } }
                else -> PageStatus.Loading(MutableStateFlow(percent))
            }
        }
    }

    fun notifyPageSucceed(index: Int, image: Image, replaceCache: Boolean = true) {
        if (replaceCache) lock.write { cache[index] = image }
        pages[index].statusFlow.update { if (image.hasQrCode) PageStatus.Blocked(image) else PageStatus.Ready(image) }
    }

    fun notifyPageFailed(index: Int, error: String?) {
        pages[index].statusFlow.update { PageStatus.Error(error) }
    }

    override fun close() {
        lock.write { cache.evictAll() }
        // Release what this gallery read, and only that. The whole budget is not
        // ours to drop: a conversion keeps running after the list is left, and it
        // reads its source through the same cache, so clearing everything would
        // take another reader's windows with it. The scope of a release is the
        // scope of what was read.
        if (Settings.smbCacheClearOnExit.value) {
            runCatching { cachedSources.forEach(SmbRepository::forget) }.onFailure { logcat(it) }
        }
        info?.run {
            progressScope.launch {
                EhDB.putReadProgress(gid, startPage)
            }
        }
    }

    abstract val title: String

    /**
     * What a position in this loader should be remembered under, or null when
     * there is nowhere to remember it.
     *
     * A loader made of a directory's images is the same pictures, in the same
     * order, as the listing it was opened from, so a page is a position in that
     * listing; the key says which listing. It is null for the loaders that have
     * no listing behind them, such as a gallery read from a server.
     */
    open val positionKey: String? get() = null

    /**
     * The files on a share this gallery read, if any.
     *
     * Closing releases exactly these from the SMB cache, so this is what decides
     * the scope of a release: a file for an archive or an image, the folder for
     * a gallery of loose pages. A loader that reads nothing remote leaves it
     * empty, and closing it releases nothing.
     */
    open val cachedSources: List<SmbLocation> get() = emptyList()

    protected abstract fun getImageExtension(index: Int): String?

    /**
     * The extension a page would be saved under.
     *
     * Public because a caller that copies pages back out of the loader has to
     * name them the way the loader itself would.
     */
    fun imageExtension(index: Int): String? = getImageExtension(index)

    fun getImageFilename(index: Int): String? = getImageExtension(index)?.let {
        FileUtils.sanitizeFilename("$title - ${index + 1}.${it.lowercase()}")
    }

    fun request(index: Int) {
        val prefetchRange = if (index >= prevIndex.load()) {
            index + 1..(index + prefetchPageCount).coerceAtMost(size - 1)
        } else {
            index - 1 downTo (index - prefetchPageCount).coerceAtLeast(0)
        }
        prevIndex.store(index)
        val image = lock.read { cache[index] }
        if (image != null) {
            notifyPageSucceed(index, image, false)
        } else {
            notifyPageWait(index)
            onRequest(index)
        }

        // Prefetch to disk
        val pagesAbsent = prefetchRange.filter {
            when (pages[it].status) {
                PageStatus.Queued, is PageStatus.Error -> true
                else -> false
            }
        }
        val start = if (prefetchRange.step > 0) prefetchRange.first else prefetchRange.last
        val end = if (prefetchRange.step > 0) prefetchRange.last else prefetchRange.first
        prefetchPages(pagesAbsent, start - 5..end + 5)
    }

    fun cancelRequest(index: Int) {
        jobs[index]?.cancel()
    }

    abstract fun save(index: Int, file: Path): Boolean

    fun notifySourceReady(index: Int) = synchronized(jobs) {
        if (jobs[index]?.isActive != true) {
            jobs[index] = scope.launch {
                try {
                    mutex.withLock(index) {
                        semaphore.withPermit {
                            atomicallyDecodeAndUpdate(index)
                        }
                    }
                } catch (e: Throwable) {
                    if (e is CancellationException) {
                        notifyPageFailed(index, null)
                        throw e
                    } else {
                        notifyPageFailed(index, e.displayString())
                    }
                }
            }
        }
    }

    abstract suspend fun openSource(index: Int): ImageSource
}
