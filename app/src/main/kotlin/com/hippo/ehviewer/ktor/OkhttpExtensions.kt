package com.hippo.ehviewer.ktor

import com.ehviewer.core.util.isAtLeastQ
import io.ktor.client.engine.okhttp.OkHttpConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.android.AndroidDns

/**
 * The OkHttp client the engine is built from, kept so that its pool can be
 * emptied when the proxy changes.
 */
@Volatile
private var okhttp: OkHttpClient? = null

fun OkHttpConfig.configureClient() {
    // Built here rather than from `config {}` only so that the pool is within
    // reach: Ktor clones whatever it is given with `newBuilder()`, which copies
    // the pool by reference, so this client's pool is the one every request uses.
    val client = OkHttpClient.Builder().apply {
        if (isAtLeastQ) {
            dns(AndroidDns())
        }
        // EhProxy is the selector itself, so a change to the proxy is picked up
        // when a connection is opened: 系统代理 delegates to the platform,
        // 直接连接 answers NO_PROXY.
        proxySelector(EhProxy)
    }.build()
    okhttp = client
    preconfigured = client
}

/**
 * Drops pooled connections so that the next request asks [EhProxy] again.
 *
 * OkHttp asks the selector when it opens a connection, and reuses a pooled one
 * without asking: with a selector rather than a fixed proxy, `Address.proxy` is
 * null and the selector is the same object either way, so a connection opened
 * under the old setting stays eligible for reuse. The new proxy would then take
 * effect only once that connection timed out -- minutes, or a restart -- which is
 * why switching between 系统代理 and a proxy of one's own looked like it did
 * nothing at all.
 *
 * Closing a connection is not bookkeeping: a TLS one sends its close_notify
 * before it goes, which is a write on a socket and trips StrictMode on the main
 * thread. Hence [Dispatchers.IO] rather than wherever the setting was saved.
 */
suspend fun dropConnections() {
    val client = okhttp ?: return
    withContext(Dispatchers.IO) { client.connectionPool.evictAll() }
}
