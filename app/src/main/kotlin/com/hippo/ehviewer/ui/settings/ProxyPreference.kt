package com.hippo.ehviewer.ui.settings

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.ehviewer.core.i18n.R
import com.hippo.ehviewer.EhApplication
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.asMutableState
import com.hippo.ehviewer.ktor.EhProxy
import com.hippo.ehviewer.ktor.dropConnections
import com.hippo.ehviewer.ui.showRestartDialog
import com.hippo.ehviewer.ui.tools.DialogState
import com.hippo.ehviewer.ui.tools.dialog
import com.hippo.ehviewer.webview.WebViewProxy
import kotlin.coroutines.resume
import kotlinx.coroutines.launch

// HTTP and SOCKS were never translated, not even in the version that had this.
private const val TYPE_HTTP_NAME = "HTTP"
private const val TYPE_SOCKS_NAME = "SOCKS"

@Composable
context(_: Context, _: DialogState)
fun ProxyPreference() {
    val type = Settings.proxyType.asMutableState()
    val host = Settings.proxyIp.asMutableState()
    val port = Settings.proxyPort.asMutableState()
    val scope = rememberCoroutineScope()
    Preference(
        title = stringResource(id = R.string.settings_advanced_proxy),
        summary = proxySummary(type.value, host.value, port.value),
        onClick = {
            scope.launch {
                // The proxy is read per connection, so it applies without a
                // restart. What does not is the engine, and the engine is chosen
                // once: what has to be compared is the one the running client was
                // built on against the one the settings ask for now.
                //
                // The "now" comes from the dialog's own fields. The preferences are
                // DataStore-backed and a read right after a write still sees the
                // snapshot from before it, so asking them here answered about the
                // proxy as it was before the dialog -- "no change", with Cronet
                // still in use and the new proxy silently ignored.
                val wanted = showProxyDialog() ?: return@launch
                // Connections opened under the old setting would keep going the
                // old way until they timed out: OkHttp asks the selector when it
                // opens one and reuses a pooled one without asking. Emptied here
                // rather than in the dialog because closing them is a network
                // write, which the main thread must not do.
                dropConnections()
                val running = EhApplication.runningOnCronet
                if (running != null && running != wanted) showRestartDialog()
            }
        },
    )
}

/**
 * What the settings row says, in the wording it used before the feature was
 * dropped: the type name, plus host and port when the type takes them. A type
 * that takes them but has none yet reads as 系统代理, which is what it then does.
 */
@Composable
private fun proxySummary(type: Int, host: String?, port: Int): String {
    val effectiveType = if (type == EhProxy.TYPE_HTTP || type == EhProxy.TYPE_SOCKS) {
        if (host.isNullOrBlank() || !EhProxy.isValidPort(port)) EhProxy.TYPE_SYSTEM else type
    } else {
        type
    }
    return when (effectiveType) {
        EhProxy.TYPE_DIRECT -> stringResource(
            id = R.string.settings_advanced_proxy_summary_2,
            stringResource(id = R.string.proxy_direct),
        )
        EhProxy.TYPE_HTTP, EhProxy.TYPE_SOCKS -> stringResource(
            id = R.string.settings_advanced_proxy_summary_1,
            if (effectiveType == EhProxy.TYPE_HTTP) TYPE_HTTP_NAME else TYPE_SOCKS_NAME,
            host.orEmpty(),
            port,
        )
        else -> stringResource(
            id = R.string.settings_advanced_proxy_summary_2,
            stringResource(id = R.string.proxy_system),
        )
    }
}

/**
 * Asks for a proxy and saves it, answering whether a client built afterwards
 * would be on Cronet, or null when the dialog was dismissed.
 *
 * The answer is worked out from the fields this dialog is holding rather than
 * from the saved settings: they are DataStore-backed, and a read right after a
 * write still returns the snapshot from before it.
 */
context(_: DialogState)
private suspend fun showProxyDialog(): Boolean? = dialog { cont ->
    var type by remember(cont) { mutableIntStateOf(Settings.proxyType.value) }
    var host by remember(cont) { mutableStateOf(Settings.proxyIp.value.orEmpty()) }
    var port by remember(cont) {
        mutableStateOf(Settings.proxyPort.value.takeIf(EhProxy::isValidPort)?.toString().orEmpty())
    }
    var hostError by remember(cont) { mutableStateOf<Int?>(null) }
    var portError by remember(cont) { mutableStateOf<Int?>(null) }
    var expanded by remember(cont) { mutableStateOf(false) }
    val needsAddress = type == EhProxy.TYPE_HTTP || type == EhProxy.TYPE_SOCKS
    val types = listOf(
        EhProxy.TYPE_DIRECT to stringResource(id = R.string.proxy_direct),
        EhProxy.TYPE_SYSTEM to stringResource(id = R.string.proxy_system),
        EhProxy.TYPE_HTTP to TYPE_HTTP_NAME,
        EhProxy.TYPE_SOCKS to TYPE_SOCKS_NAME,
    )
    AlertDialog(
        onDismissRequest = { cont.resume(null) },
        title = { Text(text = stringResource(id = R.string.settings_advanced_proxy)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ExposedDropdownMenuBox(
                    expanded = expanded,
                    onExpandedChange = { expanded = !expanded },
                ) {
                    OutlinedTextField(
                        value = types.first { (it, _) -> it == type }.second,
                        onValueChange = {},
                        modifier = Modifier
                            .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                            .fillMaxWidth(),
                        readOnly = true,
                        singleLine = true,
                        label = { Text(text = stringResource(id = R.string.proxy_type_name)) },
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                        colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors(),
                    )
                    ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                        types.forEach { (id, name) ->
                            DropdownMenuItem(
                                text = { Text(text = name) },
                                onClick = {
                                    expanded = false
                                    type = id
                                },
                                contentPadding = ExposedDropdownMenuDefaults.ItemContentPadding,
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = host,
                    onValueChange = {
                        host = it
                        hostError = null
                    },
                    label = { Text(text = stringResource(id = R.string.proxy_host_or_ip)) },
                    isError = hostError != null,
                    supportingText = hostError?.let { { Text(text = stringResource(id = it)) } },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = port,
                    onValueChange = {
                        port = it
                        portError = null
                    },
                    label = { Text(text = stringResource(id = R.string.proxy_port)) },
                    isError = portError != null,
                    supportingText = portError?.let { { Text(text = stringResource(id = it)) } },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val trimmedHost = host.trim()
                    val parsedPort = port.trim().toIntOrNull()
                    if (needsAddress) {
                        if (trimmedHost.isEmpty()) {
                            hostError = R.string.text_is_empty
                            return@TextButton
                        }
                        if (port.isBlank()) {
                            portError = R.string.text_is_empty
                            return@TextButton
                        }
                        if (parsedPort == null || !EhProxy.isValidPort(parsedPort)) {
                            portError = R.string.proxy_invalid_port
                            return@TextButton
                        }
                    }
                    val savedHost = trimmedHost.ifEmpty { null }
                    val savedPort = parsedPort ?: -1
                    Settings.proxyType.value = type
                    Settings.proxyIp.value = savedHost
                    Settings.proxyPort.value = savedPort
                    // The WebView has to leave by the same route, or the clearance
                    // it earns is useless to the client. Handed the values just
                    // saved: reading them back here would see the snapshot from
                    // before the write.
                    WebViewProxy.apply(type, savedHost, savedPort)
                    cont.resume(EhApplication.wantsCronet(EhProxy.isConfigured(type, savedHost, savedPort)))
                },
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(text = stringResource(id = android.R.string.ok))
            }
        },
        dismissButton = {
            TextButton(onClick = { cont.resume(null) }, shapes = ButtonDefaults.shapes()) {
                Text(text = stringResource(id = android.R.string.cancel))
            }
        },
    )
}
