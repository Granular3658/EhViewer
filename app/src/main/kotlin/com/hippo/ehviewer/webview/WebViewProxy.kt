package com.hippo.ehviewer.webview

import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import com.ehviewer.core.util.logcat
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.ktor.EhProxy
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * Points the WebView at the same proxy the app's own client uses.
 *
 * A WebView has no proxy of its own, and this is the only way to give it one.
 * Without it the WebView leaves from the platform's route while the client leaves
 * from the proxy's, and Cloudflare ties a `cf_clearance` to the address that earned
 * it: signing in through a WebView on one route and then asking the site from
 * another is answered with a challenge, which is what left the account name
 * unfetchable.
 *
 * The override is not something the platform keeps. It belongs to the process, so
 * it is written on every start -- see `EhApplication.onCreate` -- and rewritten
 * whenever the proxy is saved.
 *
 * A rule is `[scheme://]host[:port]`, and the scheme may be `http`, `https` or
 * `socks` -- the string goes to the WebView untouched and is parsed by the same
 * Chromium proxy rules the command line uses, so `socks5://` is a rule like any
 * other. Java's `Proxy.Type.SOCKS` is SOCKS5, which is what our own client speaks,
 * so that is the spelling used here. 系统代理 means the same route for both, which
 * is why it clears the override rather than setting one.
 */
object WebViewProxy {
    private val executor: Executor by lazy { Executors.newSingleThreadExecutor() }

    /**
     * [type], [host] and [port] are parameters because a caller that has just saved
     * a proxy cannot read it back from the store yet -- the preferences are
     * DataStore-backed, and a read right after a write still sees the snapshot from
     * before it. The defaults read the settings, which is right everywhere else.
     */
    fun apply(
        type: Int = Settings.proxyType.value,
        host: String? = Settings.proxyIp.value,
        port: Int = Settings.proxyPort.value,
    ) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) return
        val config = config(type, host, port)
        if (config == null) {
            clear()
            return
        }
        runCatching {
            ProxyController.getInstance().setProxyOverride(config, executor) {}
        }.onFailure { logcat(it) }
    }

    private fun clear() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) return
        runCatching {
            ProxyController.getInstance().clearProxyOverride(executor) {}
        }.onFailure { logcat(it) }
    }

    /** What to hand the WebView, or null when it should follow the platform. */
    private fun config(type: Int, host: String?, port: Int): ProxyConfig? = when (type) {
        EhProxy.TYPE_HTTP, EhProxy.TYPE_SOCKS -> {
            if (host.isNullOrBlank() || !EhProxy.isValidPort(port)) {
                // The client treats an address it cannot use as 系统代理, and so
                // does the settings row; the WebView follows the same rule.
                null
            } else {
                // The scheme is the proxy's, not the request's: Chromium reads
                // `socks5` here and speaks SOCKS5 to that host, which is what
                // OkHttp's Proxy.Type.SOCKS does on the other side.
                val scheme = if (type == EhProxy.TYPE_SOCKS) "socks5" else "http"
                ProxyConfig.Builder().addProxyRule("$scheme://$host:$port").build()
            }
        }
        // Nothing of ours to follow. Direct has to be said explicitly: clearing
        // would hand the WebView the platform's proxy, which the client is not
        // using.
        EhProxy.TYPE_DIRECT -> ProxyConfig.Builder().addDirect().build()
        else -> null
    }
}
