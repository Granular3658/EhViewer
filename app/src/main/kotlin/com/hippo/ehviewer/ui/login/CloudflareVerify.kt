package com.hippo.ehviewer.ui.login

import android.content.Context
import android.webkit.WebView
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.ehviewer.core.i18n.R
import com.ehviewer.core.network.EhCookieStore
import com.google.accompanist.web.WebView
import com.google.accompanist.web.rememberWebViewState
import com.hippo.ehviewer.ui.tools.DialogState
import com.hippo.ehviewer.ui.tools.dialog
import com.hippo.ehviewer.util.setDefaultSettings
import kotlin.coroutines.resume
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * What the page in the WebView currently is, asked of the page itself.
 *
 * Cloudflare's interstitial and its block page announce themselves; anything else
 * that has finished loading and has content is the site. This has to hold for any
 * host the app talks to, so it looks for those markers rather than for one site's
 * markup.
 */
private const val PAGE_STATE_JS = """
(function () {
  var d = document, t = d.title || '', b = d.body ? (d.body.innerText || '') : '';
  if (t.indexOf('Just a moment') >= 0 || t.indexOf('Attention Required') >= 0) return 'challenge';
  if (d.querySelector('#challenge-running, #challenge-form, #challenge-body-text, #cf-challenge, #cf-error-details')) return 'challenge';
  if (d.querySelector('script[src*="/cdn-cgi/challenge-platform"]')) return 'challenge';
  if (d.readyState !== 'complete') return 'other';
  return b.length > 200 ? 'page' : 'other';
})()
"""

private suspend fun WebView.evaluate(script: String): String? = suspendCancellableCoroutine { cont ->
    evaluateJavascript(script) { value -> if (cont.isActive) cont.resume(value) }
}

/**
 * Opens a WebView on [url] and waits until the challenge in it is over, returning
 * true when it is.
 *
 * The waiting is done by looking at the page, not by asking the site. A request
 * every couple of seconds is exactly the traffic a WAF watches for, and it would
 * be asking the wrong question anyway: whether this client gets through is
 * answered by the attempt that follows, which is the only request worth making.
 *
 * The jar is not cleared on the way in -- that is what made every visit start
 * over -- and a browser is the only thing that can get past the challenge.
 */
context(_: Context, _: DialogState)
suspend fun awaitCloudflareClearance(url: String): Boolean = dialog { cont ->
    val state = rememberWebViewState(url = url)
    LaunchedEffect(state) {
        while (isActive) {
            delay(500)
            val webView = state.webView ?: continue
            if (webView.evaluate(PAGE_STATE_JS)?.trim('"') == "page") {
                EhCookieStore.flush()
                cont.resume(true)
                break
            }
        }
    }
    // The WebView is ours to dispose of; nothing else will.
    DisposableEffect(state) {
        onDispose { state.webView?.destroy() }
    }
    Dialog(
        onDismissRequest = { cont.resume(false) },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = stringResource(id = R.string.cloudflare_verify_hint),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    TextButton(onClick = { cont.resume(true) }) {
                        Text(text = stringResource(id = android.R.string.ok))
                    }
                    TextButton(onClick = { cont.resume(false) }) {
                        Text(text = stringResource(id = android.R.string.cancel))
                    }
                }
                WebView(
                    state = state,
                    modifier = Modifier.fillMaxSize(),
                    onCreated = { it.setDefaultSettings() },
                )
            }
        }
    }
}
