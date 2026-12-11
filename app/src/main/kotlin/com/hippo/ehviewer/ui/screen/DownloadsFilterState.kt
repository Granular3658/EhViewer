package com.hippo.ehviewer.ui.screen

import com.ehviewer.core.database.model.DownloadInfo
import com.hippo.ehviewer.client.EhUtils
import com.hippo.ehviewer.download.DownloadQuery
import com.hippo.ehviewer.download.DownloadsFilterMode
import com.hippo.ehviewer.download.SearchTarget
import kotlinx.serialization.Serializable

@Serializable
data class DownloadsFilterState(
    val mode: DownloadsFilterMode,
    val label: String?,
    val state: Int = -1,
    val keyword: String = "",
) {
    /**
     * The keyword, parsed the way the site's search box takes it.
     *
     * Parsed once per state, not per entry: `take` runs over the whole list every
     * time the screen rebuilds it.
     */
    private val query by lazy { DownloadQuery.parse(keyword) }

    /**
     * Whether this entry answers the keyword.
     *
     * An empty keyword -- what the screen starts with -- short-circuits before the
     * entry's fields are normalized, so an unfiltered list pays nothing for this.
     */
    internal fun matches(info: DownloadInfo) = query.isEmpty || query.matches(
        SearchTarget(
            gid = info.gid,
            title = info.title,
            titleJpn = info.titleJpn,
            uploader = info.uploader,
            categories = EhUtils.getCategoryAliases(info.category),
            tags = info.simpleTags.orEmpty(),
            label = info.label,
        ),
    )
}

fun DownloadsFilterState.take(info: DownloadInfo) = mode.take(info, label) &&
    (state == -1 || info.state == state) &&
    matches(info)
