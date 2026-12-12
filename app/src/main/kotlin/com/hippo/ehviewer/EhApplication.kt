/*
 * Copyright 2016 Hippo Seven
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

package com.hippo.ehviewer

import android.app.Application
import android.content.Context
import android.os.StrictMode
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.content.res.AppCompatResources
import androidx.compose.runtime.Composer
import androidx.compose.runtime.tooling.ComposeStackTraceMode
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.coroutineScope
import coil3.EventListener
import coil3.SingletonImageLoader
import coil3.asImage
import coil3.gif.AnimatedImageDecoder
import coil3.gif.GifDecoder
import coil3.network.ConnectivityChecker
import coil3.network.ktor3.KtorNetworkFetcherFactory
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.allowRgb565
import coil3.request.crossfade
import coil3.serviceLoaderEnabled
import coil3.util.DebugLogger
import com.ehviewer.core.database.SearchDatabase
import com.ehviewer.core.database.roomDb
import com.ehviewer.core.files.deleteContent
import com.ehviewer.core.files.toUri
import com.ehviewer.core.ui.util.initSETConnection
import com.ehviewer.core.util.isAtLeastO
import com.ehviewer.core.util.isAtLeastP
import com.ehviewer.core.util.isAtLeastS
import com.ehviewer.core.util.launchIO
import com.ehviewer.core.util.logcat
import com.ehviewer.core.util.withUIContext
import com.hippo.ehviewer.client.EhTagDatabase
import com.hippo.ehviewer.coil.AnimatedWebPDecoder
import com.hippo.ehviewer.coil.CropBorderInterceptor
import com.hippo.ehviewer.coil.DetectBorderInterceptor
import com.hippo.ehviewer.coil.DownloadThumbInterceptor
import com.hippo.ehviewer.coil.HardwareBitmapInterceptor
import com.hippo.ehviewer.coil.MapExtraInfoInterceptor
import com.hippo.ehviewer.coil.MergeInterceptor
import com.hippo.ehviewer.coil.QrCodeInterceptor
import com.hippo.ehviewer.dailycheck.checkDawn
import com.hippo.ehviewer.download.DownloadManager
import com.hippo.ehviewer.download.DownloadsFilterMode
import com.hippo.ehviewer.download.foldLegacyDownloadLocation
import com.hippo.ehviewer.ktbuilder.diskCache
import com.hippo.ehviewer.ktbuilder.imageLoader
import com.hippo.ehviewer.ktor.Cronet
import com.hippo.ehviewer.ktor.EhProxy
import com.hippo.ehviewer.ktor.configureClient
import com.hippo.ehviewer.ktor.configureCommon
import com.hippo.ehviewer.ktor.isCronetAvailable
import com.hippo.ehviewer.smb.SmbRepository
import com.hippo.ehviewer.ui.keepNoMediaFileStatus
import com.hippo.ehviewer.ui.screen.detailCache
import com.hippo.ehviewer.ui.tools.dataStateFlow
import com.hippo.ehviewer.util.AppConfig
import com.hippo.ehviewer.util.CrashHandler
import com.hippo.ehviewer.util.FavouriteStatusRouter
import com.hippo.ehviewer.util.FileUtils
import com.hippo.ehviewer.util.OSUtils
import com.hippo.ehviewer.webview.WebViewProxy
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import logcat.AndroidLogcatLogger
import logcat.LogPriority
import logcat.LogcatLogger
import logcat.asLog
import okio.Path.Companion.toOkioPath
import splitties.init.appCtx

private val lifecycle = ProcessLifecycleOwner.get().lifecycle
private val lifecycleScope = lifecycle.coroutineScope

class EhApplication : Application(), SingletonImageLoader.Factory {
    override fun onCreate() = with(lifecycleScope) {
        initSETConnection()
        // Initialize Settings on first access
        launchIO {
            val mode = Settings.theme.value
            if (!isAtLeastS) {
                withUIContext {
                    AppCompatDelegate.setDefaultNightMode(mode)
                }
            }
            LogcatLogger.loggers += AndroidLogcatLogger(LogPriority.VERBOSE)
            Settings.saveCrashLog.valueFlow().collect {
                if (it) {
                    LogcatLogger.install()
                } else {
                    LogcatLogger.uninstall()
                }
            }
        }
        CrashHandler.install()
        super.onCreate()
        System.loadLibrary("ehviewer")
        // The WebView's proxy override belongs to the process, so it is gone by
        // the time the next start gets here: written from the saved setting every
        // time, before any WebView exists. Signing in through a WebView that
        // leaves by a different route than the client is what leaves the account
        // name unfetchable -- see `WebViewProxy`.
        WebViewProxy.apply()
        // Push the SMB in-memory (memfd) cache cap into the Rust LRU. The symbol
        // only exists in builds with the android-26 feature, so swallow a missing-link
        // error the same way the provider's fallback path does.
        runCatching { SmbRepository.setCacheLimitMb(Settings.smbCacheSize.value) }
        runCatching { SmbRepository.setReadaheadMb(Settings.smbReadahead.value) }
        // Keep the cap in sync while the app runs. This belongs here rather than
        // in the settings screen: a LaunchedEffect there only lives while that
        // screen is composed, and it used to sit inside the Cronet branch, so on
        // builds without Cronet the setting never reached Rust at all.
        launch {
            Settings.smbCacheSize.changesFlow().collect {
                runCatching { SmbRepository.setCacheLimitMb(Settings.smbCacheSize.value) }
            }
        }
        launch {
            Settings.smbReadahead.changesFlow().collect {
                runCatching { SmbRepository.setReadaheadMb(Settings.smbReadahead.value) }
            }
        }
        launch {
            FavouriteStatusRouter.collect { info ->
                detailCache[info.gid]?.apply {
                    favoriteSlot = info.favoriteSlot
                    favoriteName = info.favoriteName
                    favoriteNote = info.favoriteNote
                }
            }
        }
        launchIO {
            // One-shot: fold the legacy single download location into the
            // multi-location set. Guarded by downloadLocationsMigrated so that
            // clearing every configured location later does not resurrect the
            // legacy one on the next launch.
            //
            // This runs whether or not a location was ever configured by hand: on
            // a fresh install there is none, and the private directory the
            // downloader writes to is only a row in the settings list while the
            // set is empty. Folding it in on the first launch makes it a location
            // like any other, so no screen that adds one can take it away -- which
            // is what happened when the set was left empty until the first share
            // arrived.
            if (!Settings.downloadLocationsMigrated.value) {
                runCatching { foldLegacyDownloadLocation() }.onFailure { logcat(it) }
                Settings.downloadLocationsMigrated.value = true
            }
            EhTagDatabase.launchUpdate()
            @Suppress("UNUSED_EXPRESSION")
            // Its own coroutine: resolving this can block on the storage
            // provider, and the splash screen waits for `initialized`, which is
            // set further down this block.
            launch { AppConfig.warmDefaultDownloadDir() }
            launch { EhDB }
            launch { dataStateFlow.value }
            launch { OSUtils.totalMemory }
            launch {
                if (DownloadManager.labelList.isNotEmpty() && Settings.downloadFilterMode !in Settings.snapshot()) {
                    Settings.downloadFilterMode.value = DownloadsFilterMode.CUSTOM.flag
                }
                initialized = true
                DownloadManager.readMetadataFromLocal()
            }
            launch {
                FileUtils.cleanupDirectory(AppConfig.externalCrashDir)
                FileUtils.cleanupDirectory(AppConfig.externalParseErrorDir)
            }
            launch { cleanupDownload() }
            if (Settings.requestNews.value) {
                launch { checkDawn() }
            }
        }
        if (BuildConfig.DEBUG) {
            StrictMode.enableDefaults()
            Composer.setDiagnosticStackTraceMode(ComposeStackTraceMode.SourceInformation)
        } else {
            Composer.setDiagnosticStackTraceMode(ComposeStackTraceMode.Auto)
        }
    }

    private suspend fun cleanupDownload() {
        runCatching {
            keepNoMediaFileStatus()
        }.onFailure {
            logcat(it)
        }
        runCatching {
            clearTempDir()
        }.onFailure {
            logcat(it)
        }
    }

    private fun clearTempDir() {
        AppConfig.tempDir.deleteContent()
        AppConfig.externalTempDir?.deleteContent()
    }

    override fun newImageLoader(context: Context) = context.imageLoader {
        interceptorCoroutineContext(Dispatchers.Default)
        components {
            serviceLoaderEnabled(false)
            add(
                KtorNetworkFetcherFactory(
                    httpClient = { ktorClient },
                    connectivityChecker = { ConnectivityChecker.ONLINE },
                ),
            )
            add(MergeInterceptor)
            add(DownloadThumbInterceptor)
            if (isAtLeastO) {
                add(HardwareBitmapInterceptor)
            } else {
                allowRgb565(true)
            }
            add(CropBorderInterceptor)
            add(DetectBorderInterceptor)
            add(QrCodeInterceptor)
            add(MapExtraInfoInterceptor)
            add(AnimatedWebPDecoder.Factory)
            if (isAtLeastP) {
                add(AnimatedImageDecoder.Factory(false))
            } else {
                add(GifDecoder.Factory())
            }
        }
        diskCache { thumbCache }
        crossfade(300)
        val drawable = AppCompatResources.getDrawable(appCtx, R.drawable.image_failed)
        if (drawable != null) error(drawable.asImage(true))
        if (BuildConfig.DEBUG) {
            logger(DebugLogger())
        } else {
            eventListener(object : EventListener() {
                override fun onError(request: ImageRequest, result: ErrorResult) {
                    logcat("ImageLoader", LogPriority.ERROR) {
                        "🚨 Failed - ${request.data}\n${result.throwable.asLog()}"
                    }
                }
            })
        }
    }

    companion object {
        @Volatile
        var initialized = false
            private set

        /**
         * The engine the running client was built on, or null before one exists.
         *
         * Null is not "OkHttp": a client that has not been built will be built
         * from the settings as they are now, so there is nothing to restart for.
         *
         * Declared before [ktorClient] on purpose: the lazy body assigns it, and a
         * property declared after that one could have its own initializer run
         * afterwards and wipe what the body wrote.
         */
        @Volatile
        var runningOnCronet: Boolean? = null
            private set

        /**
         * Whether a client built with [proxyConfigured] would be on Cronet.
         *
         * The engine is chosen once, when [ktorClient] is built, so this is what
         * the settings ask for -- not what the running client is. Comparing the
         * two is what says whether a restart would change anything.
         *
         * [proxyConfigured] is a parameter because a caller that has just saved a
         * proxy cannot read it back from the store yet; the default reads the
         * settings, which is right everywhere else.
         */
        fun wantsCronet(proxyConfigured: Boolean = EhProxy.isConfigured) = isCronetAvailable && Settings.enableCronet.value && !proxyConfigured

        val ktorClient by lazy {
            // A configured proxy rules Cronet out: its HTTP proxy API is not what
            // we use, and it cannot do SOCKS at all. OkHttp can do both, at the
            // cost of QUIC, which only Cronet has.
            val cronet = wantsCronet()
            runningOnCronet = cronet
            if (cronet) {
                HttpClient(Cronet) {
                    engine { configureClient(Settings.enableQuic.value) }
                    configureCommon()
                }
            } else {
                HttpClient(OkHttp) {
                    engine { configureClient() }
                    configureCommon()
                }
            }
        }

        val noRedirectKtorClient by lazy {
            HttpClient(ktorClient.engine) {
                configureCommon(redirect = false)
            }
        }

        val thumbCache by lazy {
            diskCache {
                directory(appCtx.cacheDir.toOkioPath() / "thumb")
                maxSizeBytes(80L * 1024 * 1024)
            }
        }

        val searchDatabase by lazy { roomDb<SearchDatabase>("search_database.db") }
    }
}
