package com.hippo.ehviewer.ktor

import com.hippo.ehviewer.Settings
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

/**
 * The in-app proxy setting, brought back from the version that dropped it in
 * 53bbabab75 ("Drop in-app proxy support").
 *
 * It is a [ProxySelector] rather than a fixed [Proxy] so that a change takes
 * effect on the next connection instead of on the next launch: the OkHttp engine
 * asks this for every route it needs.
 *
 * Only the OkHttp engine can honour one: the Cronet engine takes an HTTP proxy
 * at most and knows no SOCKS at all, so a proxy that is set sends every request
 * through OkHttp instead -- see `EhApplication.ktorClient`. QUIC only exists in
 * the Cronet engine, so a proxy also means no QUIC, and switching engines that
 * way is the one change that still needs a restart.
 */
object EhProxy : ProxySelector() {
    const val TYPE_DIRECT = 0
    const val TYPE_SYSTEM = 1
    const val TYPE_HTTP = 2
    const val TYPE_SOCKS = 3

    fun isValidPort(port: Int) = port in 1..65535

    /** Whether requests have to go through OkHttp to honour the setting. */
    val isConfigured: Boolean
        get() = isConfigured(Settings.proxyType.value, Settings.proxyIp.value, Settings.proxyPort.value)

    /**
     * Whether a proxy is configured, given the settings rather than reading them.
     *
     * The preferences are DataStore-backed, so a read right after a write still
     * sees the snapshot from before it. A caller that has just saved a proxy has
     * to ask this with the values it saved -- asking [isConfigured] there answers
     * about the settings as they were, which is how saving a proxy came to look
     * like no change at all.
     */
    fun isConfigured(type: Int, host: String?, port: Int): Boolean = when (type) {
        TYPE_HTTP, TYPE_SOCKS -> !host.isNullOrBlank() && isValidPort(port)
        else -> false
    }

    override fun select(uri: URI): List<Proxy> = when (val proxy = current) {
        // 系统代理: whatever the platform says, which is what OkHttp would have
        // used had we not installed a selector at all.
        null -> ProxySelector.getDefault()?.select(uri) ?: listOf(Proxy.NO_PROXY)
        else -> listOf(proxy)
    }

    override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) {
        ProxySelector.getDefault()?.connectFailed(uri, sa, ioe)
    }

    /**
     * The proxy to use, or `null` to leave the choice to the platform. A type
     * that takes an address but has none that can be used means the same as
     * 系统代理, which is also what the settings row shows in that case.
     */
    private val current: Proxy?
        get() = when (Settings.proxyType.value) {
            TYPE_DIRECT -> Proxy.NO_PROXY
            TYPE_HTTP -> address(Proxy.Type.HTTP)
            TYPE_SOCKS -> address(Proxy.Type.SOCKS)
            else -> null
        }

    private fun address(type: Proxy.Type): Proxy? {
        val host = Settings.proxyIp.value
        val port = Settings.proxyPort.value
        if (host.isNullOrBlank() || !isValidPort(port)) return null
        // Unresolved on purpose. `select` is asked for a route on every
        // connection, and resolving here would be a DNS lookup on the thread that
        // is opening one -- and a name that does not resolve would make the proxy
        // vanish, silently, as if 直接连接 had been chosen. OkHttp resolves the
        // address when it connects, and a SOCKS proxy is handed the name anyway.
        return Proxy(type, InetSocketAddress.createUnresolved(host, port))
    }
}
