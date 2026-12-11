package com.hippo.ehviewer.ktor

import com.ehviewer.core.util.isAtLeastQ
import io.ktor.client.engine.okhttp.OkHttpConfig
import okhttp3.android.AndroidDns

fun OkHttpConfig.configureClient() {
    config {
        if (isAtLeastQ) {
            dns(AndroidDns())
        }
        // EhProxy is the selector itself, so a change to the proxy is picked up
        // on the next connection: 系统代理 delegates to the platform, 直接连接
        // answers NO_PROXY.
        proxySelector(EhProxy)
    }
}
