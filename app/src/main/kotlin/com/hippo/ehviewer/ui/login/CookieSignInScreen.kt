package com.hippo.ehviewer.ui.login

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cookie
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.ehviewer.core.i18n.R
import com.ehviewer.core.network.EhCookieStore
import com.ehviewer.core.ui.util.LocalWindowSizeClass
import com.ehviewer.core.ui.util.ifTrueThen
import com.ehviewer.core.ui.util.isExpanded
import com.ehviewer.core.ui.util.thenIf
import com.ehviewer.core.util.launchIO
import com.ehviewer.core.util.withUIContext
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.EhEngine
import com.hippo.ehviewer.client.EhUrl
import com.hippo.ehviewer.client.EhUtils
import com.hippo.ehviewer.client.exception.CloudflareBypassException
import com.hippo.ehviewer.client.exception.NotLoggedInException
import com.hippo.ehviewer.ui.Screen
import com.hippo.ehviewer.ui.tools.awaitConfirmationOrCancel
import com.hippo.ehviewer.util.displayString
import com.ramcosta.composedestinations.annotation.Destination
import com.ramcosta.composedestinations.annotation.RootGraph
import com.ramcosta.composedestinations.navigation.DestinationsNavigator
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import moe.tarsin.snackbar
import moe.tarsin.string
import splitties.init.appCtx
import splitties.systemservices.clipboardManager

/**
 * Signing in by pasting the identity cookies, as this screen did before
 * 850267120 dropped it. The site's cookie policy changed since, which is what
 * that commit meant by calling it useless; it is kept for the cases where a
 * pasted pair still works and the WebView does not.
 *
 * The forum issues `ipb_member_id` and `ipb_pass_hash`, and nothing else. `igneous`
 * belongs to exhentai.org alone, so it stays optional: without it the account is
 * signed in on e-hentai.org and `postLogin()` settles for that site, which is the
 * same decision the sad panda check makes for a browser session.
 */
@Destination<RootGraph>
@Composable
fun AnimatedVisibilityScope.CookieSignInScreen(navigator: DestinationsNavigator) = Screen(navigator) {
    val windowSizeClass = LocalWindowSizeClass.current
    val focusManager = LocalFocusManager.current
    val coroutineScope = rememberCoroutineScope()
    val memberId = rememberTextFieldState()
    val passHash = rememberTextFieldState()
    val igneous = rememberTextFieldState()
    var showMemberIdError by rememberSaveable { mutableStateOf(false) }
    var showPassHashError by rememberSaveable { mutableStateOf(false) }
    var isProgressIndicatorVisible by rememberSaveable { mutableStateOf(false) }
    var signInJob by remember { mutableStateOf<Job?>(null) }
    // Set once a browser has been given a go at the challenge. If the client is
    // still turned away after that, another round will not change anything.
    var verifyAttempted by rememberSaveable { mutableStateOf(false) }

    suspend fun storeCookies() {
        // Only the identity is replaced. Signing out here would delete the
        // Cloudflare clearance as well, and the verification below needs exactly
        // that: it is a cookie only a browser can earn, so nothing this screen
        // does can put it back.
        EhCookieStore.clearIdentityCookies()
        EhCookieStore.addIdentityCookie(EhCookieStore.KEY_IPB_MEMBER_ID, memberId.text.toString())
        EhCookieStore.addIdentityCookie(EhCookieStore.KEY_IPB_PASS_HASH, passHash.text.toString())
        val igneousValue = igneous.text.toString()
        // "mystery" is what the site hands out when it will not say; it is not a
        // login, so it is not written.
        if (igneousValue.isNotBlank() && igneousValue != "mystery") {
            EhCookieStore.addIdentityCookie(EhCookieStore.KEY_IGNEOUS, igneousValue, exhentai = true)
        }
    }

    fun signIn() {
        if (signInJob?.isActive == true) return
        if (memberId.text.isEmpty()) {
            showMemberIdError = true
            return
        } else {
            showMemberIdError = false
        }
        if (passHash.text.isEmpty()) {
            showPassHashError = true
            return
        } else {
            showPassHashError = false
        }
        focusManager.clearFocus()
        isProgressIndicatorVisible = true

        signInJob = launchIO {
            runCatching {
                storeCookies()
                // The forum is not the site this app uses, and it does not take
                // the identity the main site goes by: ask the site that matters.
                if (!EhEngine.isSignedInOnSite()) throw NotLoggedInException()
            }.onFailure { e ->
                // A Cloudflare challenge says nothing about the cookies: the
                // request never reached the site to be judged. Signing out would
                // throw away cookies that may well be right, and blaming them
                // sends the user looking in the wrong place.
                if (e is CloudflareBypassException) {
                    withUIContext {
                        isProgressIndicatorVisible = false
                        // Cloudflare judges the user agent together with the
                        // clearance, and the two halves of this app do not agree
                        // on one: the WebView always sends the mobile agent, the
                        // client sends the desktop one unless told otherwise. So
                        // the clearance the WebView earned is sitting right there
                        // and being ignored -- retry with the agent it was earned
                        // with before bothering the user at all.
                        if (Settings.desktopSite.value) {
                            Settings.desktopSite.value = false
                            signInJob = null
                            signIn()
                            return@withUIContext
                        }
                        if (verifyAttempted) {
                            // A browser has already been through the challenge and
                            // the client is still being turned away: repeating it
                            // only wastes the user's time.
                            awaitConfirmationOrCancel(
                                confirmText = R.string.get_it,
                                title = R.string.sign_in_failed,
                                showCancelButton = false,
                                text = { Text(stringResource(R.string.cloudflare_still_blocked)) },
                            )
                            return@withUIContext
                        }
                        awaitConfirmationOrCancel(
                            confirmText = R.string.cloudflare_verify_action,
                            dismissText = android.R.string.cancel,
                            title = R.string.sign_in_failed,
                            text = { Text(stringResource(R.string.cloudflare_bypass_failed)) },
                        )
                        // The clearance can only come from a browser, so the only
                        // way on is to let one have a go and then retry.
                        verifyAttempted = true
                        if (awaitCloudflareClearance(EhUrl.HOST_E)) {
                            signInJob = null
                            signIn()
                        }
                    }
                } else {
                    EhUtils.signOut()
                    withUIContext {
                        focusManager.clearFocus()
                        isProgressIndicatorVisible = false
                        awaitConfirmationOrCancel(
                            confirmText = R.string.get_it,
                            title = R.string.sign_in_failed,
                            showCancelButton = false,
                            text = {
                                Text(
                                    """
                                    ${e.displayString()}
                                    ${stringResource(R.string.wrong_cookie_warning)}
                                    """.trimIndent(),
                                )
                            },
                        )
                    }
                }
            }.onSuccess {
                // This path can never fetch a display name: the forum keeps a
                // session of its own and does not take the identity the main site
                // goes by. The id is what the account is called here, and it is
                // written now rather than left to the profile fetch, which has no
                // business deciding it.
                Settings.displayName.value = EhCookieStore.getUserId()?.let {
                    appCtx.getString(R.string.account_uid, it)
                }
                postLogin()
            }
        }
    }

    fun fillFromClipboard() {
        focusManager.clearFocus()
        val text = clipboardManager.primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)
            ?.coerceToText(appCtx)
            ?.toString()
        val cookies = text?.let(::parseCookies).orEmpty()
        if (cookies.isEmpty()) {
            coroutineScope.launch { snackbar(string(R.string.from_clipboard_error)) }
            return
        }
        cookies[EhCookieStore.KEY_IPB_MEMBER_ID]?.let { memberId.setTextAndPlaceCursorAtEnd(it) }
        cookies[EhCookieStore.KEY_IPB_PASS_HASH]?.let { passHash.setTextAndPlaceCursorAtEnd(it) }
        cookies[EhCookieStore.KEY_IGNEOUS]?.let { igneous.setTextAndPlaceCursorAtEnd(it) }
        signIn()
    }

    @Composable
    fun CookieTextField(
        state: TextFieldState,
        label: String,
        isError: Boolean,
        imeAction: ImeAction = ImeAction.Next,
    ) {
        OutlinedTextField(
            state = state,
            modifier = Modifier.width(dimensionResource(id = com.hippo.ehviewer.R.dimen.single_max_width))
                .thenIf(!isError) { padding(bottom = 16.dp) },
            label = { Text(label) },
            supportingText = isError.ifTrueThen { Text(stringResource(R.string.text_is_empty)) },
            trailingIcon = isError.ifTrueThen { Icon(imageVector = Icons.Filled.Info, contentDescription = null) },
            keyboardOptions = KeyboardOptions(imeAction = imeAction),
            lineLimits = TextFieldLineLimits.SingleLine,
            isError = isError,
        )
    }

    @Composable
    fun CookieTextFields() {
        CookieTextField(memberId, EhCookieStore.KEY_IPB_MEMBER_ID, showMemberIdError)
        CookieTextField(passHash, EhCookieStore.KEY_IPB_PASS_HASH, showPassHashError)
        // The last one submits, as it did before.
        OutlinedTextField(
            state = igneous,
            modifier = Modifier.width(dimensionResource(id = com.hippo.ehviewer.R.dimen.single_max_width)),
            label = { Text(EhCookieStore.KEY_IGNEOUS) },
            onKeyboardAction = { signIn() },
            lineLimits = TextFieldLineLimits.SingleLine,
        )
    }

    @Composable
    fun FromClipboardButton(modifier: Modifier) = TextButton(
        onClick = ::fillFromClipboard,
        shapes = ButtonDefaults.shapes(),
        modifier = modifier,
    ) {
        Text(
            text = buildAnnotatedString {
                withStyle(style = SpanStyle(textDecoration = TextDecoration.Underline)) {
                    append(stringResource(id = R.string.from_clipboard))
                }
            },
        )
    }

    @Composable
    fun CookieIcon() = Icon(
        imageVector = Icons.Filled.Cookie,
        contentDescription = null,
        modifier = Modifier.padding(dimensionResource(id = com.hippo.ehviewer.R.dimen.keyline_margin)),
        tint = Color(0xff795548),
    )

    Box(contentAlignment = Alignment.Center) {
        when {
            !windowSizeClass.isExpanded -> {
                Column(
                    modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).systemBarsPadding().padding(dimensionResource(id = com.hippo.ehviewer.R.dimen.keyline_margin)),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    CookieIcon()
                    Text(
                        text = stringResource(id = R.string.cookie_explain),
                        modifier = Modifier.widthIn(max = dimensionResource(id = com.hippo.ehviewer.R.dimen.single_max_width))
                            .padding(bottom = dimensionResource(id = com.hippo.ehviewer.R.dimen.keyline_margin)),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    CookieTextFields()
                    Spacer(modifier = Modifier.height(dimensionResource(id = com.hippo.ehviewer.R.dimen.keyline_margin)))
                    Button(
                        onClick = ::signIn,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.widthIn(max = dimensionResource(id = com.hippo.ehviewer.R.dimen.single_max_width)).fillMaxWidth(),
                    ) {
                        Text(text = stringResource(id = R.string.sign_in))
                    }
                    FromClipboardButton(modifier = Modifier.padding(horizontal = 8.dp))
                }
            }
            else -> {
                Row(
                    modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).systemBarsPadding().padding(dimensionResource(id = com.hippo.ehviewer.R.dimen.keyline_margin)),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier.width(dimensionResource(id = com.hippo.ehviewer.R.dimen.signinscreen_landscape_caption_frame_width)).padding(dimensionResource(id = com.hippo.ehviewer.R.dimen.keyline_margin)),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        CookieIcon()
                        Text(
                            text = stringResource(id = R.string.cookie_explain),
                            modifier = Modifier.widthIn(max = 360.dp).padding(top = 24.dp),
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        CookieTextFields()
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.Center) {
                            Button(
                                onClick = ::signIn,
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier.padding(horizontal = 4.dp).width(128.dp),
                            ) {
                                Text(text = stringResource(id = R.string.sign_in))
                            }
                            FromClipboardButton(modifier = Modifier.padding(horizontal = 4.dp))
                        }
                    }
                }
            }
        }
        if (isProgressIndicatorVisible) {
            CircularWavyProgressIndicator()
        }
    }
}

/**
 * Pulls the identity cookies out of pasted text: `ipb_member_id=1;
 * ipb_pass_hash=2`, one per line, or with `:` instead of `=`. Anything else in
 * there is ignored, so a whole request header can be pasted.
 */
private fun parseCookies(text: String): Map<String, String> {
    val separator = when {
        ';' in text -> ";"
        '\n' in text -> "\n"
        else -> return emptyMap()
    }
    return text.split(separator).mapNotNull { entry ->
        val pair = entry.split('=', limit = 2).takeIf { it.size == 2 }
            ?: entry.split(':', limit = 2).takeIf { it.size == 2 }
            ?: return@mapNotNull null
        val name = pair[0].trim().lowercase()
        if (name == EhCookieStore.KEY_IPB_MEMBER_ID || name == EhCookieStore.KEY_IPB_PASS_HASH || name == EhCookieStore.KEY_IGNEOUS) {
            name to pair[1].trim()
        } else {
            null
        }
    }.toMap()
}
