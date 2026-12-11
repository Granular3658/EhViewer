package com.hippo.ehviewer.ui.login

import arrow.core.Either.Companion.catch
import com.ehviewer.core.i18n.R
import com.ehviewer.core.network.EhCookieStore
import com.ehviewer.core.util.logcat
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.EhEngine
import com.hippo.ehviewer.client.EhUrl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import splitties.init.appCtx

suspend fun CoroutineScope.refreshAccountInfo() = catch {
    with(EhEngine.getProfile()) {
        Settings.displayName.value = displayName
        Settings.avatar.value = avatar
    }
}.onLeft {
    logcat(it)
    // The forum keeps a session of its own and does not take the identity the main
    // site goes by, so the profile can be out of reach while the account itself is
    // signed in. Show the one name we do have rather than nothing.
    Settings.displayName.value = EhCookieStore.getUserId()?.let { appCtx.getString(R.string.account_uid, it) }
}

@OptIn(DelicateCoroutinesApi::class)
fun postLogin() = GlobalScope.async(Dispatchers.IO) {
    launch { refreshAccountInfo() }

    // For the `star` cookie
    catch {
        EhEngine.getNews(false)
    }.onLeft {
        logcat(it)
    }
    // exhentai.org is a separate domain with a separate cookie jar, and the pair
    // that was just written went to e-hentai.org: carry it across so the sad panda
    // check below is asking about the account rather than about a missing cookie.
    EhCookieStore.copyIdentityToEx()

    // Get cookies for image limits
    launch {
        catch {
            EhEngine.getUConfig(EhUrl.SITE_E)
            EhCookieStore.flush()
        }.onLeft {
            logcat(it)
        }
    }

    // Sad panda check
    catch {
        EhEngine.getUConfig(EhUrl.SITE_EX)
        EhCookieStore.flush()
        Settings.gallerySite.value = EhUrl.SITE_EX
    }.onLeft {
        Settings.gallerySite.value = EhUrl.SITE_E
    }

    Settings.hasSignedIn.value = true
    Settings.needSignIn.value = false
}
