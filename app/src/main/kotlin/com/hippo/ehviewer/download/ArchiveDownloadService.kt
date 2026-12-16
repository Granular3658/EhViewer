package com.hippo.ehviewer.download

import android.Manifest
import android.app.ForegroundServiceStartNotAllowedException
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.text.format.Formatter
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.savedstate.serialization.decodeFromSavedState
import androidx.savedstate.serialization.encodeToSavedState
import com.ehviewer.core.files.SystemFileSystem
import com.ehviewer.core.files.append
import com.ehviewer.core.files.delete
import com.ehviewer.core.files.find
import com.ehviewer.core.files.moveTo
import com.ehviewer.core.files.read
import com.ehviewer.core.files.write
import com.ehviewer.core.i18n.R
import com.ehviewer.core.model.GalleryDetail
import com.ehviewer.core.util.isAtLeastS
import com.ehviewer.core.util.logcat
import com.hippo.ehviewer.EhApplication.Companion.ktorClient
import com.hippo.ehviewer.EhDB
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.ArchiveAtHome
import com.hippo.ehviewer.client.ArchiveAtHomeException
import com.hippo.ehviewer.client.EhEngine
import com.hippo.ehviewer.client.EhUrl
import com.hippo.ehviewer.client.EhUtils
import com.hippo.ehviewer.client.applyEhConfig
import com.hippo.ehviewer.client.exception.DownloadLocationNotWritable
import com.hippo.ehviewer.client.parser.Archive
import com.hippo.ehviewer.spider.SpiderDen
import com.hippo.ehviewer.spider.downloadDirname
import com.hippo.ehviewer.util.FileUtils
import com.hippo.ehviewer.util.ensureSuccess
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentLength
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.rethrowCloseCauseIfNeeded
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.Sink
import kotlinx.io.readString
import kotlinx.io.writeString
import okio.IOException
import okio.Path

/**
 * Fetches a gallery's archive into its download directory, in the background,
 * with a notification that shows how far along it is and can stop it.
 *
 * A service rather than a coroutine on the screen, because an archive is tens of
 * megabytes and leaving the gallery detail page must not abandon the transfer.
 *
 * A cut transfer is continued rather than repeated: the archive host honours a
 * range request, so a part file left by the same gallery is asked for from its
 * own length. What the gallery cannot say -- a range the server refuses -- is
 * answered by starting over.
 *
 * One request at a time. Two transfers would share one notification and one
 * `title`, and the first to finish would `stopSelf` the service out from under
 * the other; they are queued instead, which also keeps them out of the page
 * downloader's way.
 */
class ArchiveDownloadService : Service(), CoroutineScope {

    override val coroutineContext = Dispatchers.IO + SupervisorJob()

    private val notifyManager by lazy { NotificationManagerCompat.from(this) }
    private val channelId by lazy { "$packageName.archive" }

    /** Queued requests, drained one at a time; touched from the main thread and the worker. */
    private val queue = ArrayDeque<Request>()
    private var worker: Job? = null

    /** Serializes "create the row, then queue it", so the queue keeps arrival order. */
    private val enqueueMutex = Mutex()

    /** The gallery the worker is on right now, or -1; read from the main thread. */
    @Volatile
    private var currentGid = -1L

    /** Whether this instance has been put in the foreground; only the first request needs it. */
    @Volatile
    private var inForeground = false
    private var title: String = ""
    private var lastNotifiedAt = 0L

    private class Request(
        val galleryDetail: GalleryDetail,
        val gid: Long,
        val res: String,
        val isHath: Boolean,
        val title: String,
        /** The link comes from archive@home instead of the site's archiver. */
        val atHome: Boolean = false,
        /** archive@home: rebuild instead of answering from its cache. */
        val force: Boolean = false,
        /** The location the user picked for this download, if they were asked. */
        val location: String? = null,
    )

    override fun onCreate() {
        notifyManager.createNotificationChannel(
            NotificationChannelCompat.Builder(channelId, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName(getString(R.string.download_service))
                .build(),
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val bundle = intent.getBundleExtra(KEY_GALLERY) ?: return stop()
                val atHome = intent.getBooleanExtra(KEY_AT_HOME, false)
                // A mirror answers one archive per gallery, so there is no `res`
                // to name; the site's own archiver needs one to know which of its
                // two rows was tapped.
                val res = intent.getStringExtra(KEY_RES).orEmpty()
                if (!atHome && res.isEmpty()) return stop()
                val request = Request(
                    galleryDetail = decodeFromSavedState(bundle),
                    gid = bundle.getLong(KEY_GID),
                    res = res,
                    isHath = intent.getBooleanExtra(KEY_HATH, false),
                    title = intent.getStringExtra(KEY_TITLE).orEmpty(),
                    atHome = atHome,
                    force = intent.getBooleanExtra(KEY_FORCE, false),
                    location = intent.getStringExtra(KEY_LOCATION),
                )
                // The notification has to exist before the work starts: a service
                // that takes minutes to reach startForeground is killed. Only the
                // first request does this, though -- a queued one would repaint the
                // notification the running transfer is using, and its progress and
                // speed would vanish until the next buffer arrives.
                if (!inForeground) startForegroundSafely(request.gid, getString(R.string.archive_download_preparing), 0, 0)
                // The same gallery asked for twice is one download. Without this
                // the queue holds it twice, and the second transfer renames onto
                // a name that already exists -- which a document provider answers
                // by inventing "$gid (1).zip" rather than replacing it. The claim
                // is synchronous on purpose: two taps can arrive before either
                // has had a chance to run anything.
                if (!DownloadManager.claimArchiveDownload(request.gid)) return START_NOT_STICKY
                launch { enqueue(request) }
            }
            ACTION_CANCEL -> {
                // Stopping means stopping: the queued requests go too, or the user
                // would see another download start right after cancelling one.
                val dropped = synchronized(queue) {
                    val copy = queue.toList()
                    queue.clear()
                    copy
                }
                dropped.forEach {
                    DownloadManager.abandonArchiveDownload(it.gid)
                    DownloadManager.releaseArchiveDownload(it.gid)
                }
                worker?.cancel()
            }
            ACTION_CANCEL_ONE -> {
                // The stop button on one row: that gallery's request goes, and the
                // running transfer stops if it is the one being asked about. The
                // worker's own unwinding releases the claim, so cancelling it is
                // enough -- the rest of the queue carries on.
                val gid = intent.getLongExtra(KEY_GID, -1L)
                val dropped = synchronized(queue) {
                    val copy = queue.filter { it.gid == gid }
                    queue.removeAll { it.gid == gid }
                    copy
                }
                dropped.forEach {
                    DownloadManager.abandonArchiveDownload(it.gid)
                    DownloadManager.releaseArchiveDownload(it.gid)
                }
                if (currentGid == gid) worker?.cancel()
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent) = null

    private fun stop(): Int {
        stopSelf()
        return START_NOT_STICKY
    }

    /**
     * Creates the row, then queues the request.
     *
     * Both under one lock so the queue keeps the order the requests arrived in,
     * and so a queued gallery is in the download list from the moment it is
     * queued rather than from the moment the one ahead of it finishes.
     */
    private suspend fun enqueue(request: Request) {
        try {
            enqueueMutex.withLock {
                showQueued(request)
                synchronized(queue) {
                    queue.addLast(request)
                    if (worker == null) worker = launch { drain() }
                }
            }
        } catch (e: Throwable) {
            // Nothing will run this request now, so nothing else will release the
            // claim it holds on the gallery.
            logcat(e)
            DownloadManager.abandonArchiveDownload(request.gid)
            DownloadManager.releaseArchiveDownload(request.gid)
            // A request that never reached the queue still deserves a word when
            // the reason is one the user can fix: a location that cannot be
            // written is not going to start working on the next tap either.
            if (e is DownloadLocationNotWritable) finish(request.gid, e)
        }
    }

    /**
     * Puts the gallery in the download list while its request waits its turn.
     *
     * The directory and its marker are written here for the same reason as before
     * the transfer: an attempt that dies leaves something the restore scan can
     * identify.
     */
    private suspend fun showQueued(request: Request) {
        val detail = request.galleryDetail
        // The picked location, written down before the directory exists: the den
        // resolves against this record, so without it an archive lands at the
        // default location and the pick would only have been a dialog. Same
        // record, and same reason, as a page download's.
        request.location?.let { EhDB.putDownloadLocation(request.gid, detail.downloadDirname(), it) }
        SpiderDen(detail).apply {
            initDownloadDir()
            runCatching { writeSpiderInfo(detail.pages) }.onFailure { logcat(it) }
        }
        DownloadManager.restoreDownload(detail.galleryInfo, detail.downloadDirname(), EhDB.getDownloadLocation(request.gid))
        DownloadManager.enqueueArchiveDownload(request.gid)
    }

    private suspend fun drain() {
        try {
            while (true) {
                val request = synchronized(queue) { queue.removeFirstOrNull() } ?: break
                title = request.title
                run(request)
            }
        } finally {
            // Whether the queue emptied or the worker was cancelled, the service
            // only stops once nothing is left to do -- and a request that arrived
            // while this was finishing still gets a worker.
            synchronized(queue) {
                worker = null
                if (queue.isEmpty()) stopSelf() else worker = launch { drain() }
            }
        }
    }

    private suspend fun run(request: Request) {
        val gid = request.gid
        currentGid = gid
        try {
            // The archiver charges GP for the request that builds an archive, so a
            // gallery that already has one -- written by this app or put there by
            // the user -- is already downloaded and must not be asked for again.
            // The check has to sit here, before the request: after it, the GP is
            // already spent and skipping saves nothing.
            val existing = SpiderDen(request.galleryDetail).apply { initDownloadDir() }
                .downloadDir?.findArchive(gid)
            if (existing != null) {
                DownloadManager.markArchiveDownloaded(gid, request.galleryDetail.pages)
                finish(gid, message = getString(R.string.archive_download_exists))
                return
            }
            DownloadManager.beginArchiveDownload(gid)
            // The previous transfer left its own "done" notification in this slot;
            // take it over before the first byte, or a finished download is what the
            // user sees while the next one is starting.
            lastNotifiedAt = 0
            notify(gid, getString(R.string.archive_download_preparing), 0, 0)
            val downloaded = prepare(request)
            downloaded moveTo downloaded.parent!!.resolve("$gid.zip")
            // The archive is the whole gallery, so the download is finished.
            DownloadManager.markArchiveDownloaded(gid, request.galleryDetail.pages)
            SpiderDen(request.galleryDetail).apply {
                initDownloadDir()
                // The archive is the whole gallery, but the archive alone does not
                // identify the directory: the restore scan looks for a marker.
                runCatching { writeSpiderInfo(request.galleryDetail.pages) }.onFailure { logcat(it) }
                if (Settings.archiveMetadata.value) writeComicInfo()
                // Whatever loose images an earlier attempt left are now redundant:
                // the reader prefers the archive and would never open them again.
                removeLooseImages()
            }
            finish(gid)
        } catch (e: CancellationException) {
            // The user stopped it. The part file stays: the next attempt continues
            // from what arrived instead of paying for the same bytes twice.
            DownloadManager.abandonArchiveDownload(gid)
            throw e
        } catch (e: Throwable) {
            logcat(e)
            // Kept on failure too, for the same reason.
            DownloadManager.abandonArchiveDownload(gid)
            finish(gid, e)
        } finally {
            if (currentGid == gid) currentGid = -1L
            DownloadManager.finishArchiveDownload(gid)
        }
    }

    /** Downloads into the part file and returns it. */
    private suspend fun prepare(request: Request): Path {
        val gid = request.gid
        val spiderDen = SpiderDen(request.galleryDetail).apply { initDownloadDir() }
        val dir = spiderDen.downloadDir ?: throw IOException("No download directory for $gid")
        val part = dir.resolve("$gid.zip.part")
        // What the part file is a prefix of is decided by the gallery, not by the
        // link: a forced rebuild of the same gallery answers with a different hash
        // and token and the same bytes, while a gallery that changed gets a new
        // token. So the identity is the gallery's own -- gid, token, and the
        // resolution asked for -- and a part file left by another one is thrown
        // away rather than stitched onto.
        //
        // The length is recorded beside it because the archiver can answer the same
        // gallery with a different variant -- the resampled archive -- and a variant
        // is a different length, which is the one thing a part file cannot tell by
        // itself: a prefix of one variant stitched to the rest of another is a file
        // that is neither, and its own length check would pass.
        val stamp = dir.resolve("$gid.zip.part.src")
        val url = if (request.atHome) {
            ArchiveAtHome.archiveUrl(gid, request.galleryDetail.token, request.force)
        } else {
            EhEngine.downloadArchive(gid, request.galleryDetail.token, request.res, request.isHath)
                ?: throw IOException("No archive link for $gid")
        }
        val identity = "$gid:${request.galleryDetail.token}:${request.res}"
        val recorded = runCatching { stamp.read { readString() } }.getOrNull()?.lines()
        val sameGallery = recorded?.getOrNull(0) == identity
        var knownTotal = if (sameGallery) recorded?.getOrNull(1)?.toLongOrNull() ?: 0L else 0L
        var resumeFrom = if (sameGallery) {
            runCatching { SystemFileSystem.metadataOrNull(part)?.size ?: 0L }.getOrDefault(0L)
        } else {
            0L
        }
        while (true) {
            val restart = ktorClient.prepareRequest(url) {
                // A mirror is a third party: it gets the key that was stored for it
                // and no site referer, origin or cookie.
                if (!request.atHome) {
                    applyEhConfig(EhUrl.getGalleryDetailUrl(gid, request.galleryDetail.token), EhUrl.origin)
                }
                if (resumeFrom > 0) {
                    header(HttpHeaders.Range, "bytes=$resumeFrom-")
                }
                timeout {
                    requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                    socketTimeoutMillis = 60_000
                }
            }.execute { response ->
                // A part file is a prefix of the archive only if the server says
                // so. A range it will not serve -- the file shrank, or the archive
                // was rebuilt under the same link -- is not an error: the part goes
                // and the archive is taken from the start.
                val range = response.headers[HttpHeaders.ContentRange]
                if (resumeFrom > 0 && (response.status != HttpStatusCode.PartialContent || range?.startsWith("bytes $resumeFrom-") != true)) {
                    return@execute true
                }
                response.status.ensureSuccess()
                // A 206 names the whole file in content-range and only the
                // remainder in content-length, so the two have to come from
                // different places depending on what was asked for.
                val total = if (resumeFrom > 0) {
                    range?.substringAfterLast('/')?.toLongOrNull() ?: 0L
                } else {
                    response.contentLength() ?: 0L
                }
                // The same gallery can be answered with a different variant, and a
                // variant is a different length: the bytes the part file holds are
                // then a prefix of something else, and appending to them would build
                // a file that is neither. A length that is not the one the part was
                // written against is a reason to start over, not to trust the range.
                if (resumeFrom > 0 && knownTotal > 0 && total > 0 && total != knownTotal) {
                    return@execute true
                }
                knownTotal = total
                // Written before the bytes are, so an attempt that dies half way
                // leaves both the gallery and the length behind.
                runCatching { stamp.write { write("$identity\n$total".encodeToByteArray()) } }.onFailure { logcat(it) }
                notify(gid, progressText(resumeFrom, total, 0), resumeFrom, total)
                var lastPercent = -1
                var lastSampleAt = SystemClock.elapsedRealtime()
                var lastSampleBytes = resumeFrom
                var speed = 0L
                response.bodyAsChannel().copyTo(part, total, resumeFrom) { written ->
                    // Sampled on a wall clock rather than per chunk: the chunks are as
                    // irregular as the network, and a speed read off one of them says
                    // nothing. Once a second is also as often as a number on screen can
                    // be read.
                    val now = SystemClock.elapsedRealtime()
                    val elapsed = now - lastSampleAt
                    val sampled = elapsed >= SPEED_SAMPLE_MILLIS
                    if (sampled) {
                        speed = ((written - lastSampleBytes) * 1000 / elapsed).coerceAtLeast(0)
                        lastSampleBytes = written
                        lastSampleAt = now
                    }
                    notify(gid, progressText(written, total, speed), written, total)
                    if (total > 0) {
                        val percent = (written * 100 / total).toInt()
                        // The percentage is what moves the bar, the speed is what moves
                        // the text, and on a big archive the bar can sit still for a
                        // while -- so a sample is worth an update on its own.
                        if (percent != lastPercent || sampled) {
                            lastPercent = percent
                            DownloadManager.updateArchiveProgress(gid, percent, speed, written, total)
                        }
                    }
                }
                // A 200 is not enough: while the archive is still being prepared the
                // archiver answers with a page saying so, and that page must not become
                // the gallery's archive.
                val head = SystemFileSystem.read(part) { readByteArray(2) }
                if (head.size != 2 || head[0] != 'P'.code.toByte() || head[1] != 'K'.code.toByte()) {
                    part.delete()
                    throw IllegalStateException("The archiver returned a page instead of an archive")
                }
                // Complete: the link has nothing left to continue.
                runCatching { stamp.delete() }.onFailure { logcat(it) }
                false
            }
            if (!restart) return part
            // The server would not continue this part: drop it and take the whole
            // archive. A second refusal is a failure, not another round.
            resumeFrom = 0
            runCatching { part.delete() }.onFailure { logcat(it) }
        }
    }

    private fun startForegroundSafely(gid: Long, text: String, done: Long, total: Long) {
        val notification = buildNotification(gid, text, done, total)
        runCatching { startForeground(NOTIFICATION_ID, notification) }.onSuccess {
            inForeground = true
        }.onFailure {
            // Android 12 refuses a foreground start from the background; the
            // download still runs, it just has no notification to show.
            if (isAtLeastS && it is ForegroundServiceStartNotAllowedException) logcat(it) else throw it
        }
    }

    private fun buildNotification(gid: Long, text: String, done: Long, total: Long): android.app.Notification {
        val cancelIntent = Intent(this, ArchiveDownloadService::class.java).setAction(ACTION_CANCEL)
        val cancel = PendingIntent.getService(this, 0, cancelIntent, PendingIntent.FLAG_IMMUTABLE)
        val indeterminate = total <= 0
        return NotificationCompat.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title.ifEmpty { getString(R.string.archive_download_title, gid) })
            .setContentText(text)
            // The text is a size, a total and a rate, which is more than one line on
            // a narrow screen holds.
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setShowWhen(false)
            // Repainting a progress notification is not news: without this every
            // update re-runs the alert, and the icon animates along with it.
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setProgress(if (indeterminate) 0 else 100, if (indeterminate) 0 else (done * 100 / total).toInt(), indeterminate)
            .addAction(com.hippo.ehviewer.R.drawable.v_pause_x24, getString(R.string.archive_download_cancel), cancel)
            .build()
    }

    /**
     * Repaint the progress notification, at most a few times a second.
     *
     * The copy reports every buffer it moves, which is a few kilobytes: building
     * a notification per buffer is thousands of binder calls for one archive.
     *
     * Through startForeground, the way the page downloader updates its own: this
     * service's notification is the foreground one, and re-posting it with notify()
     * leaves the system redrawing the icon on some devices -- and, on at least one,
     * with the content text still saying what it said when the service started.
     */
    private fun notify(gid: Long, text: String, done: Long, total: Long) {
        val now = SystemClock.elapsedRealtime()
        val finished = total > 0 && done >= total
        if (!finished && now - lastNotifiedAt < NOTIFY_INTERVAL_MILLIS) return
        lastNotifiedAt = now
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        runCatching { startForeground(NOTIFICATION_ID, buildNotification(gid, text, done, total)) }
    }

    private fun progressText(done: Long, total: Long, speed: Long): String {
        val size = if (total <= 0) {
            Formatter.formatFileSize(this, done)
        } else {
            "${Formatter.formatFileSize(this, done)} / ${Formatter.formatFileSize(this, total)}"
        }
        return if (speed > 0) "$size · ${FileUtils.humanReadableByteCount(speed)}/s" else size
    }

    private fun finish(gid: Long, error: Throwable? = null, message: String? = null) {
        val text = message ?: when {
            error == null -> getString(R.string.archive_download_done)
            // A revoked key is the one refusal the user can act on, and the
            // server's own words for it are English prose in a notification.
            error is ArchiveAtHomeException && error.unauthorized -> getString(R.string.archive_at_home_invalid_key)
            // The message is the path, which on its own does not say what is
            // wrong with it.
            error is DownloadLocationNotWritable -> "${getString(R.string.download_location_not_writable)}: ${error.message}"
            else -> error.message ?: getString(R.string.download_archive_failure)
        }
        val notification = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(if (error == null) android.R.drawable.stat_sys_download_done else com.hippo.ehviewer.R.drawable.ic_baseline_warning_24)
            .setContentTitle(title.ifEmpty { getString(R.string.archive_download_title, gid) })
            .setContentText(text)
            .setOngoing(false)
            .setAutoCancel(true)
            .build()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            runCatching { notifyManager.notify(NOTIFICATION_ID, notification) }
        }
    }

    override fun onDestroy() {
        cancel()
        super.onDestroy()
    }

    companion object {
        private const val ACTION_START = "archive_start"
        private const val ACTION_CANCEL = "archive_cancel"
        private const val ACTION_CANCEL_ONE = "archive_cancel_one"
        private const val KEY_GALLERY = "gallery"
        private const val KEY_GID = "gid"
        private const val KEY_RES = "res"
        private const val KEY_HATH = "hath"
        private const val KEY_AT_HOME = "at_home"
        private const val KEY_FORCE = "force"
        private const val KEY_TITLE = "title"
        private const val KEY_LOCATION = "location"
        private const val NOTIFICATION_ID = 10
        private const val NOTIFY_INTERVAL_MILLIS = 500L
        private const val SPEED_SAMPLE_MILLIS = 1000L

        /**
         * Queues the gallery's archive from archive@home.
         *
         * The link is fetched inside the service, like the site's own: it is the
         * paid call, and it belongs where a failure can be reported on the
         * notification that is already showing.
         */
        fun startAtHome(context: Context, galleryDetail: GalleryDetail, force: Boolean, location: String? = null) {
            val bundle = Bundle().apply {
                putLong(KEY_GID, galleryDetail.gid)
                putAll(encodeToSavedState(galleryDetail))
            }
            val intent = Intent(context, ArchiveDownloadService::class.java)
                .setAction(ACTION_START)
                .putExtra(KEY_GALLERY, bundle)
                .putExtra(KEY_AT_HOME, true)
                .putExtra(KEY_FORCE, force)
                .putExtra(KEY_TITLE, EhUtils.getSuitableTitle(galleryDetail))
            location?.let { intent.putExtra(KEY_LOCATION, it) }
            ContextCompat.startForegroundService(context, intent)
        }

        fun start(context: Context, galleryDetail: GalleryDetail, archive: Archive, location: String? = null) {
            val bundle = Bundle().apply {
                putLong(KEY_GID, galleryDetail.gid)
                putAll(encodeToSavedState(galleryDetail))
            }
            val intent = Intent(context, ArchiveDownloadService::class.java)
                .setAction(ACTION_START)
                .putExtra(KEY_GALLERY, bundle)
                .putExtra(KEY_RES, archive.res)
                .putExtra(KEY_HATH, archive.isHath)
                .putExtra(KEY_TITLE, EhUtils.getSuitableTitle(galleryDetail))
            location?.let { intent.putExtra(KEY_LOCATION, it) }
            ContextCompat.startForegroundService(context, intent)
        }

        /**
         * Stops one gallery's archive transfer, from the stop button on its row.
         *
         * The service is running whenever this is called -- a claim in
         * [DownloadManager] means a request exists -- so a plain start is enough.
         */
        fun cancel(context: Context, gid: Long) {
            val intent = Intent(context, ArchiveDownloadService::class.java)
                .setAction(ACTION_CANCEL_ONE)
                .putExtra(KEY_GID, gid)
            context.startService(intent)
        }
    }
}

/**
 * Copy the body into [file], reporting how many bytes have arrived.
 */
@OptIn(InternalAPI::class)
private suspend fun ByteReadChannel.copyTo(file: Path, total: Long, base: Long, onProgress: (Long) -> Unit) {
    val drain: suspend Sink.() -> Unit = {
        var written = base
        while (!isClosedForRead) {
            written += transferFrom(readBuffer)
            onProgress(written)
            awaitContent()
        }
        rethrowCloseCauseIfNeeded()
        // A body that ends early closes the channel without a cause -- the loop
        // simply finds no more content -- so a dropped transfer looks exactly
        // like a finished one here. Publishing it would put a truncated file
        // under the gallery's name, which is worse than a failed download: the
        // pages after the cut would never be fetched again. Checked against the
        // announced length, which is the only count that means anything.
        if (total > 0 && written != total) {
            throw IOException("Truncated: $written of $total bytes")
        }
    }
    // A part file is a prefix of the archive, so a continued transfer adds to it
    // instead of replacing what an earlier attempt already wrote.
    if (base > 0) file.append { drain() } else file.write { drain() }
}
