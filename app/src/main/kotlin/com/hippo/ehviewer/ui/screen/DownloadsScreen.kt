package com.hippo.ehviewer.ui.screen

import android.content.Context
import android.view.ViewConfiguration
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.plus
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.automirrored.filled.ViewList
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.NewLabel
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Reorder
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.Transform
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SwipeToDismissBoxDefaults
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.fork.SwipeToDismissBox
import androidx.compose.material3.fork.SwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSerializable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import arrow.core.partially1
import com.ehviewer.core.database.model.DownloadInfo
import com.ehviewer.core.i18n.R
import com.ehviewer.core.model.TagNamespace
import com.ehviewer.core.ui.component.FAB_ANIMATE_TIME
import com.ehviewer.core.ui.component.FabLayout
import com.ehviewer.core.ui.component.FastScrollLazyColumn
import com.ehviewer.core.ui.component.FastScrollLazyVerticalStaggeredGrid
import com.ehviewer.core.ui.component.LocalSideSheetState
import com.ehviewer.core.ui.component.ProvideSideSheetContent
import com.ehviewer.core.ui.icons.EhIcons
import com.ehviewer.core.ui.icons.big.Download
import com.ehviewer.core.ui.util.HapticFeedbackType
import com.ehviewer.core.ui.util.asyncState
import com.ehviewer.core.ui.util.ifTrueThen
import com.ehviewer.core.ui.util.rememberHapticFeedback
import com.ehviewer.core.ui.util.rememberInVM
import com.ehviewer.core.ui.util.takeAndClear
import com.ehviewer.core.ui.util.thenIf
import com.ehviewer.core.util.launch
import com.ehviewer.core.util.launchIO
import com.ehviewer.core.util.mapToLongArray
import com.ehviewer.core.util.onEachLatest
import com.ehviewer.core.util.withNonCancellableContext
import com.ehviewer.core.util.withUIContext
import com.hippo.ehviewer.EhDB
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.asMutableState
import com.hippo.ehviewer.client.EhTagDatabase
import com.hippo.ehviewer.client.EhUtils
import com.hippo.ehviewer.collectAsState
import com.hippo.ehviewer.download.ArchiveDownloadService
import com.hippo.ehviewer.download.DownloadCompletions
import com.hippo.ehviewer.download.DownloadManager
import com.hippo.ehviewer.download.DownloadService
import com.hippo.ehviewer.download.DownloadsFilterMode
import com.hippo.ehviewer.download.GalleryConvertService
import com.hippo.ehviewer.download.SortMode
import com.hippo.ehviewer.download.allDownloadLocations
import com.hippo.ehviewer.download.downloadDir
import com.hippo.ehviewer.ui.DrawerHandle
import com.hippo.ehviewer.ui.Screen
import com.hippo.ehviewer.ui.confirmRemoveDownloadRange
import com.hippo.ehviewer.ui.main.DownloadCard
import com.hippo.ehviewer.ui.main.GalleryInfoGridItem
import com.hippo.ehviewer.ui.navToReader
import com.hippo.ehviewer.ui.showMoveDownloadLabelList
import com.hippo.ehviewer.ui.tools.DialogState
import com.hippo.ehviewer.ui.tools.awaitConfirmationOrCancel
import com.hippo.ehviewer.ui.tools.awaitInputText
import com.hippo.ehviewer.ui.tools.awaitSelectAction
import com.hippo.ehviewer.ui.tools.awaitSelectItemWithCheckBox
import com.hippo.ehviewer.ui.tools.awaitSingleChoice
import com.hippo.ehviewer.util.downloadSourceLabel
import com.ramcosta.composedestinations.annotation.Destination
import com.ramcosta.composedestinations.annotation.RootGraph
import com.ramcosta.composedestinations.navigation.DestinationsNavigator
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import moe.tarsin.navigate
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

@Destination<RootGraph>
@Composable
fun AnimatedVisibilityScope.DownloadsScreen(navigator: DestinationsNavigator) = Screen(navigator) {
    var gridView by Settings.gridView.asMutableState()
    var sortMode by Settings.downloadSortMode.asMutableState()
    val filterMode by Settings.downloadFilterMode.collectAsState { DownloadsFilterMode.from(it) }
    val showProgress by Settings.showReadingProgress.collectAsState()
    val showSource by Settings.showDownloadSource.collectAsState()
    var filterState by rememberSerializable { mutableStateOf(DownloadsFilterState(filterMode, Settings.recentDownloadLabel.value)) }
    var invalidateKey by rememberSaveable { mutableStateOf(false) }
    var isLoading by rememberSaveable { mutableStateOf(true) }
    var searchBarExpanded by rememberSaveable { mutableStateOf(false) }
    var searchBarOffsetY by remember { mutableIntStateOf(0) }
    val animateItems by Settings.animateItems.collectAsState()

    var fabExpanded by remember { mutableStateOf(false) }
    var fabHidden by remember { mutableStateOf(false) }
    val checkedInfoMap = remember { mutableStateMapOf<Long, DownloadInfo>() }
    // The galleries a conversion was asked for, while the format is being chosen.
    var converting by remember { mutableStateOf<Collection<DownloadInfo>?>(null) }
    val selectMode by rememberUpdatedState(checkedInfoMap.isNotEmpty())
    // What the last conversion did to a gallery is worth seeing once: opening the
    // list again retires the numbers a row has already drawn.
    LaunchedEffect(Unit) { DownloadManager.clearSeenConvertResults() }
    DrawerHandle(!selectMode && !searchBarExpanded)

    val density = LocalDensity.current
    val canTranslate = Settings.showTagTranslations.value && EhTagDatabase.translatable && EhTagDatabase.initialized
    val ehTags = EhTagDatabase.takeIf { canTranslate }
    fun getTranslation(tag: String) = ehTags?.run {
        getTranslation(TagNamespace.Artist.prefix, tag) ?: getTranslation(TagNamespace.Cosplayer.prefix, tag)
    } ?: tag
    val positionalThreshold = SwipeToDismissBoxDefaults.positionalThreshold
    val allName = stringResource(R.string.download_all)
    val defaultName = stringResource(R.string.default_download_label_name)
    val unknownName = stringResource(R.string.unknown_artists)
    val otherLocationName = stringResource(R.string.unknown_location)
    val emptyLabelName = when (filterMode) {
        DownloadsFilterMode.ARTIST -> unknownName
        DownloadsFilterMode.CUSTOM -> defaultName
        DownloadsFilterMode.LOCATION -> otherLocationName
    }
    // A location is identified by its path but shown by its short label, so the
    // title needs the same mapping the list below is built from. Both are keyed
    // on the configured locations rather than on `invalidateKey`: `allDownloadLocations`
    // is a plain getter, so adding a location in settings would otherwise leave
    // these stale until something else happened to touch the list.
    val configuredLocations by Settings.downloadLocations.collectAsState()
    val locationNames = remember(configuredLocations) {
        allDownloadLocations.associate { it.toString() to downloadSourceLabel(it) }
    }
    val title = stringResource(
        R.string.scene_download_title,
        with(filterState) {
            when (label) {
                "" -> allName
                null -> emptyLabelName
                else -> when (mode) {
                    DownloadsFilterMode.ARTIST -> getTranslation(label)
                    DownloadsFilterMode.LOCATION -> locationNames[label] ?: label
                    DownloadsFilterMode.CUSTOM -> label
                }
            }
        },
    )
    val hint = stringResource(R.string.search_bar_hint, title)
    // Collected rather than read: the flag is set on the worker that builds the
    // manager, and a snapshot state written there cannot be read from a
    // composition that started before it existed.
    val initialized by DownloadManager.isInitialized.collectAsState()
    val list = if (initialized) {
        // The list handed to the Lazy layout has to keep its identity. `items(list, …)`
        // captures it and indexes it from the interval content, while the layout's
        // measured items come from the previous composition: replacing the list object
        // leaves the two out of step for a frame, and the query then indexes the new,
        // shorter list with an old index. Deleting every download made the list empty
        // and that query threw `IndexOutOfBoundsException: index: 1, size: 0`. Updating
        // one snapshot list in place keeps the measurements and the content it queries
        // in step, whatever the filter and the sort change.
        val filtered = remember { mutableStateListOf<DownloadInfo>() }
        remember(filterState, invalidateKey) {
            filtered.apply {
                clear()
                addAll(DownloadManager.downloadInfoList.filter { info -> filterState.take(info) })
            }.also {
                launch {
                    delay(200)
                    isLoading = false
                }
            }
        }
    } else {
        remember { mutableStateListOf() }
    }

    val newLabel = stringResource(R.string.new_label_title)
    val renameLabel = stringResource(R.string.rename_label_title)
    val labelsStr = stringResource(R.string.download_labels)
    val labelEmpty = stringResource(R.string.label_text_is_empty)
    val defaultInvalid = stringResource(R.string.label_text_is_invalid)
    val labelExists = stringResource(R.string.label_text_exist)
    val downloadsCountGroupByArtist by rememberInVM { EhDB.downloadsCountByArtist }.collectAsState(emptyMap())
    val downloadsCountGroupByLabel by rememberInVM { EhDB.downloadsCountByLabel }.collectAsState(emptyMap())
    // A query like the other two, but over a column that is written by the places
    // that resolve a directory rather than by the download itself: the key is
    // whichever location was recorded, and `null` is a download nothing has been
    // written down for.
    val downloadsCountGroupByLocation by rememberInVM { EhDB.downloadsCountByLocation }.collectAsState(emptyMap())
    // The locations a recorded value can name. A row saved to one that has since
    // been taken off the list is counted with the unknown ones -- the same rule
    // `take` applies, so a count matches what tapping it shows.
    val knownLocations = remember(configuredLocations) {
        allDownloadLocations.mapTo(HashSet()) { it.toString() }
    }
    val downloadsCount = when (filterMode) {
        DownloadsFilterMode.CUSTOM -> downloadsCountGroupByLabel
        DownloadsFilterMode.ARTIST -> downloadsCountGroupByArtist
        DownloadsFilterMode.LOCATION -> buildMap {
            downloadsCountGroupByLocation.forEach { (location, count) ->
                merge(location?.takeIf { it in knownLocations }, count, Int::plus)
            }
        }
    }
    val artistList = remember(downloadsCountGroupByArtist) {
        downloadsCountGroupByArtist.keys.mapNotNull { artist -> artist?.let { it to it } }
    }
    val labelList by remember {
        derivedStateOf {
            DownloadManager.labelList.map { it.id!! to it.label }
        }
    }
    // Every configured location, including the ones nothing has been saved to
    // yet: a location is a thing the user set up, so it should not vanish from
    // the list just because it is empty.
    //
    // Both halves are the path, not the short name: the second half is what the
    // row hands to the filter and what the count is looked up by, and for the
    // other two modes the name and the key happen to be the same string. A
    // location's short name is only a display name -- two of them can collide --
    // so it is applied where the row is drawn, from `locationNames`.
    val locationList = remember(configuredLocations) {
        allDownloadLocations.map { it.toString() to it.toString() }
    }
    val groupList = when (filterMode) {
        DownloadsFilterMode.CUSTOM -> labelList
        DownloadsFilterMode.ARTIST -> artistList
        DownloadsFilterMode.LOCATION -> locationList
    }
    val totalCount = remember(downloadsCountGroupByLabel) { downloadsCountGroupByLabel.values.sum() }

    fun switchLabel(label: String?) {
        Settings.recentDownloadLabel.value = label
        filterState = filterState.copy(label = label)
        fabHidden = false
    }

    LaunchedEffect(filterState) {
        searchBarOffsetY = 0
    }

    ProvideSideSheetContent { drawerState ->
        fun closeSheet() = launch { drawerState.close() }
        TopAppBar(
            title = { Text(text = labelsStr) },
            windowInsets = WindowInsets(),
            colors = topBarOnDrawerColor(),
            actions = {
                if (DownloadsFilterMode.CUSTOM == filterMode) {
                    IconButton(
                        onClick = {
                            launch {
                                val text = awaitInputText(title = newLabel, hint = labelsStr) { text ->
                                    when {
                                        text.isBlank() -> raise(labelEmpty)
                                        text == defaultName -> raise(defaultInvalid)
                                        DownloadManager.containLabel(text) -> raise(labelExists)
                                    }
                                }
                                DownloadManager.addLabel(text)
                            }
                        },
                        shapes = IconButtonDefaults.shapes(),
                    ) {
                        Icon(imageVector = Icons.Default.NewLabel, contentDescription = null)
                    }
                    val letMeSelect = stringResource(R.string.let_me_select)
                    IconButton(
                        onClick = {
                            launch {
                                val selected = if (!Settings.hasDefaultDownloadLabel) {
                                    0
                                } else {
                                    DownloadManager.labelList.indexOfFirst { it.label == Settings.defaultDownloadLabel } + 2
                                }
                                awaitSelectAction(R.string.default_download_label, selected) {
                                    onSelect(letMeSelect) {
                                        Settings.hasDefaultDownloadLabel = false
                                    }
                                    onSelect(defaultName) {
                                        Settings.hasDefaultDownloadLabel = true
                                        Settings.defaultDownloadLabel = null
                                    }
                                    DownloadManager.labelList.forEach { (label) ->
                                        onSelect(label) {
                                            Settings.hasDefaultDownloadLabel = true
                                            Settings.defaultDownloadLabel = label
                                        }
                                    }
                                }()
                            }
                        },
                        shapes = IconButtonDefaults.shapes(),
                    ) {
                        Icon(imageVector = Icons.Default.Download, contentDescription = null)
                    }
                }
                val custom = stringResource(R.string.select_grouping_mode_custom)
                val artist = stringResource(R.string.select_grouping_mode_artist)
                val location = stringResource(R.string.select_grouping_mode_location)
                IconButton(
                    onClick = {
                        launch {
                            awaitSelectAction(R.string.select_grouping_mode) {
                                val select = { mode: DownloadsFilterMode ->
                                    filterState = filterState.copy(mode = mode, label = "")
                                    Settings.downloadFilterMode.value = mode.flag
                                    Settings.recentDownloadLabel.value = ""
                                }
                                onSelect(custom) { select(DownloadsFilterMode.CUSTOM) }
                                onSelect(artist) { select(DownloadsFilterMode.ARTIST) }
                                onSelect(location) { select(DownloadsFilterMode.LOCATION) }
                            }()
                        }
                    },
                    shapes = IconButtonDefaults.shapes(),
                ) {
                    Icon(imageVector = Icons.Default.Settings, contentDescription = null)
                }
            },
        )

        val dialogState by rememberUpdatedState(contextOf<DialogState>())
        val labelsListState = rememberLazyListState()
        val editEnable = DownloadsFilterMode.CUSTOM == filterMode
        val hapticFeedback = rememberHapticFeedback()
        val reorderableLabelState = rememberReorderableLazyListState(labelsListState) { from, to ->
            val fromPosition = from.index - 2
            val toPosition = to.index - 2
            DownloadManager.labelList.apply { add(toPosition, removeAt(fromPosition)) }
            hapticFeedback.performHapticFeedback(HapticFeedbackType.MOVE)
        }
        var fromIndex by remember { mutableIntStateOf(-1) }
        FastScrollLazyColumn(
            modifier = Modifier.fillMaxSize().padding(horizontal = 4.dp),
            state = labelsListState,
            contentPadding = WindowInsets.systemBars.only(WindowInsetsSides.Bottom).asPaddingValues(),
        ) {
            item {
                ListItem(
                    modifier = Modifier.clip(CardDefaults.shape).clickable {
                        switchLabel("")
                        closeSheet()
                    },
                    shadowElevation = 1.dp,
                    headlineContent = {
                        Text("$allName [$totalCount]")
                    },
                    colors = listItemOnDrawerColor(filterState.label == ""),
                )
            }
            item {
                ListItem(
                    modifier = Modifier.clip(CardDefaults.shape).clickable {
                        switchLabel(null)
                        closeSheet()
                    },
                    shadowElevation = 1.dp,
                    headlineContent = {
                        Text("$emptyLabelName [${downloadsCount.getOrDefault(null, 0)}]")
                    },
                    colors = listItemOnDrawerColor(filterState.label == null),
                )
            }

            itemsIndexed(groupList, key = { _, (id) -> id }) { itemIndex, (id, label) ->
                val index by rememberUpdatedState(itemIndex)
                val item by rememberUpdatedState(label)
                ReorderableItem(
                    reorderableLabelState,
                    id,
                    enabled = editEnable,
                    animateItemModifier = Modifier.thenIf(animateItems) { animateItem() },
                ) { isDragging ->
                    // Not using rememberSwipeToDismissBoxState to prevent LazyColumn from reusing it
                    // SQLite may reuse ROWIDs from previously deleted rows so they'll have the same key
                    val dismissState = remember { SwipeToDismissBoxState(SwipeToDismissBoxValue.Settled, positionalThreshold) }
                    SwipeToDismissBox(
                        state = dismissState,
                        backgroundContent = {},
                        enableDismissFromStartToEnd = false,
                        gesturesEnabled = editEnable,
                        onDismiss = {
                            dialogState.runCatching {
                                awaitConfirmationOrCancel(confirmText = R.string.delete) {
                                    Text(text = stringResource(R.string.delete_label, item))
                                }
                            }.onSuccess {
                                DownloadManager.deleteLabel(item)
                                when (filterState.label) {
                                    item -> switchLabel("")
                                    null -> invalidateKey = !invalidateKey
                                }
                            }.onFailure {
                                dismissState.reset()
                            }
                        },
                    ) {
                        val elevation by animateDpAsState(
                            if (isDragging) {
                                8.dp // md.sys.elevation.level4
                            } else {
                                1.dp // md.sys.elevation.level1
                            },
                            label = "elevation",
                        )
                        ListItem(
                            modifier = Modifier.clip(CardDefaults.shape).clickable {
                                switchLabel(item)
                                closeSheet()
                            },
                            shadowElevation = elevation,
                            headlineContent = {
                                val name = when (filterMode) {
                                    DownloadsFilterMode.ARTIST -> getTranslation(label)
                                    DownloadsFilterMode.LOCATION -> locationNames[label] ?: label
                                    DownloadsFilterMode.CUSTOM -> label
                                }
                                Text("$name [${downloadsCount.getOrDefault(item, 0)}]")
                            },
                            trailingContent = editEnable.ifTrueThen {
                                Row {
                                    IconButton(
                                        onClick = {
                                            launch {
                                                val new = awaitInputText(initial = item, title = renameLabel, hint = labelsStr) { text ->
                                                    when {
                                                        text.isBlank() -> raise(labelEmpty)
                                                        text == defaultName -> raise(defaultInvalid)
                                                        DownloadManager.containLabel(text) -> raise(labelExists)
                                                    }
                                                }
                                                DownloadManager.renameLabel(item, new)
                                                if (filterState.label == item) {
                                                    switchLabel(new)
                                                }
                                            }
                                        },
                                        shapes = IconButtonDefaults.shapes(),
                                    ) {
                                        Icon(imageVector = Icons.Default.Edit, contentDescription = null)
                                    }
                                    IconButton(
                                        onClick = {},
                                        shapes = IconButtonDefaults.shapes(),
                                        modifier = Modifier.draggableHandle(
                                            onDragStarted = {
                                                hapticFeedback.performHapticFeedback(HapticFeedbackType.START)
                                                fromIndex = index
                                            },
                                            onDragStopped = {
                                                hapticFeedback.performHapticFeedback(HapticFeedbackType.END)
                                                if (fromIndex != -1) {
                                                    if (fromIndex != index) {
                                                        val range = if (fromIndex < index) fromIndex..index else index..fromIndex
                                                        val toUpdate = DownloadManager.labelList.slice(range)
                                                        toUpdate.zip(range).forEach { it.first.position = it.second }
                                                        launchIO { EhDB.updateDownloadLabel(toUpdate) }
                                                    }
                                                    fromIndex = -1
                                                }
                                            },
                                        ),
                                    ) {
                                        Icon(imageVector = Icons.Default.Reorder, contentDescription = null)
                                    }
                                }
                            },
                            colors = listItemOnDrawerColor(filterState.label == item),
                        )
                    }
                }
            }
        }
    }

    val searchFieldState = rememberTextFieldState()
    class DownloadLabelSuggestion(private val label: String) : Suggestion() {
        override val keyword = LABEL_PREFIX + label
        override fun onClick() {
            searchFieldState.setTextAndPlaceCursorAtEnd(keyword)
            searchBarExpanded = false
            switchLabel(label)
        }
    }

    /** Replaces the word being typed, keeping whatever came before it. */
    fun complete(word: String, trailing: String = "") {
        val query = searchFieldState.text.toString()
        val head = query.substring(0, query.lastIndexOf(' ') + 1)
        searchFieldState.setTextAndPlaceCursorAtEnd(head + word + trailing)
    }

    /** A qualifier, offered while its name is being typed: `ti` -> `title:`. */
    class QualifierSuggestion(override val keyword: String, private val complete: (String) -> Unit) : Suggestion() {
        override fun onClick() = complete(keyword)
    }

    /** A whole term, for a qualifier whose values are known: `class:` -> `class:misc`. */
    class TermSuggestion(override val keyword: String, private val complete: (String) -> Unit) : Suggestion() {
        // Written the way this screen's search reads it -- `artist:"some artist$"` --
        // so that a value of two words stays one term and one that is a part of a
        // longer one does not match it.
        override fun onClick() = complete("${wrapTagKeyword(keyword)} ")
    }
    SearchBarScreen(
        onApplySearch = { filterState = filterState.copy(keyword = it) },
        expanded = searchBarExpanded,
        onExpandedChange = {
            searchBarExpanded = it
            fabHidden = it
            if (it) checkedInfoMap.clear()
        },
        title = title,
        searchFieldHint = hint,
        searchFieldState = searchFieldState,
        // The search stays in the app, but what is typed into it is the site's
        // syntax: a suggested tag is inserted as `f:"multiple tails$"`.
        siteSyntax = true,
        suggestionProvider = { query ->
            // What the word being typed asks for: a qualifier's name, one of the
            // values a qualifier can take, or -- for a word on its own -- a value
            // that a qualifier makes explicit. The tags and the namespaces the tag
            // database knows are offered by the bar itself.
            val word = query.substringAfterLast(' ')
            val prefix = DownloadCompletions.prefixOf(word)
            val rest = if (prefix == null) word else word.drop(prefix.length)
            val values = when {
                prefix == null -> emptyList()
                DownloadCompletions.isClass(prefix) -> EhUtils.categoryNames.filter { it.contains(rest, ignoreCase = true) }
                DownloadCompletions.isUploader(prefix) -> EhDB.searchDownloadUploader(rest, 10)
                DownloadCompletions.isArtist(prefix) -> localTagNames(rest, artist = true)
                DownloadCompletions.isGroup(prefix) -> localTagNames(rest, artist = false)
                else -> emptyList()
            }
            // The labels the drawer groups by, either named by the qualifier or
            // typed on their own.
            val labels = when {
                prefix == null -> if (word.isEmpty()) emptyList() else EhDB.searchDownloadLabel(word, 10)
                DownloadCompletions.isLabel(prefix) -> EhDB.searchDownloadLabel(rest, 10)
                else -> emptyList()
            }
            buildList {
                if (prefix == null) {
                    if (word.isEmpty()) return@buildList
                    DownloadCompletions.prefixes
                        .filter { it.startsWith(word, ignoreCase = true) }
                        .take(12)
                        .mapTo(this) { QualifierSuggestion(it) { text -> complete(text) } }
                    // A value said on its own, offered with the qualifier that makes
                    // it one -- `misc` -> `class:misc`, the way the tag database
                    // offers `f:maid` for `maid`.
                    EhUtils.categoryNames
                        .filter { it.contains(word, ignoreCase = true) }
                        .take(6)
                        .mapTo(this) { TermSuggestion(CLASS_PREFIX + it) { text -> complete(text) } }
                    labels.mapTo(this) { TermSuggestion(LABEL_PREFIX + it) { text -> complete(text) } }
                } else {
                    values.mapTo(this) { value -> TermSuggestion(prefix + value) { text -> complete(text) } }
                    if (DownloadCompletions.isLabel(prefix)) labels.mapTo(this) { DownloadLabelSuggestion(it) }
                }
            }
        },
        searchBarOffsetY = { searchBarOffsetY },
        trailingIcon = {
            var expanded by remember { mutableStateOf(false) }
            val sideSheetState = LocalSideSheetState.current
            IconButton(onClick = { gridView = !gridView }, shapes = IconButtonDefaults.shapes()) {
                val icon = if (gridView) Icons.AutoMirrored.Default.ViewList else Icons.Default.GridView
                Icon(imageVector = icon, contentDescription = null)
            }
            IconButton(onClick = { expanded = !expanded }, shapes = IconButtonDefaults.shapes()) {
                Icon(imageVector = Icons.Default.MoreVert, contentDescription = null)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                DropdownMenuItem(
                    text = { Text(text = stringResource(id = R.string.download_labels)) },
                    onClick = {
                        expanded = false
                        launch { sideSheetState.open() }
                    },
                )
                DropdownMenuItem(
                    text = { Text(text = stringResource(id = R.string.download_start_all)) },
                    onClick = {
                        expanded = false
                        DownloadService.startService(DownloadService.ACTION_START_ALL)
                    },
                )
                DropdownMenuItem(
                    text = { Text(text = stringResource(id = R.string.download_stop_all)) },
                    onClick = {
                        expanded = false
                        launchIO { DownloadManager.stopAllDownload() }
                    },
                )
                DropdownMenuItem(
                    text = { Text(text = stringResource(id = R.string.download_reset_reading_progress)) },
                    onClick = {
                        expanded = false
                        launchIO {
                            awaitConfirmationOrCancel(
                                confirmText = android.R.string.ok,
                                dismissText = android.R.string.cancel,
                            ) {
                                Text(text = stringResource(id = R.string.reset_reading_progress_message))
                            }
                            withNonCancellableContext {
                                DownloadManager.resetAllReadingProgress()
                            }
                        }
                    },
                )
                DropdownMenuItem(
                    text = { Text(text = stringResource(id = R.string.download_start_all_reversed)) },
                    onClick = {
                        expanded = false
                        val gidList = list.filter { it.state != DownloadInfo.STATE_FINISH }.asReversed().mapToLongArray(DownloadInfo::gid)
                        DownloadService.startRangeDownload(gidList)
                    },
                )
            }
        },
    ) { contentPadding ->
        val height by collectListThumbSizeAsState()
        val realPadding = contentPadding + PaddingValues(dimensionResource(id = com.hippo.ehviewer.R.dimen.gallery_list_margin_h), dimensionResource(id = com.hippo.ehviewer.R.dimen.gallery_list_margin_v))
        val searchBarConnection = remember {
            val slop = ViewConfiguration.get(contextOf<Context>()).scaledTouchSlop
            val topPaddingPx = with(density) { contentPadding.calculateTopPadding().roundToPx() }
            object : NestedScrollConnection {
                override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                    val dy = -consumed.y
                    if (dy >= slop) {
                        fabHidden = true
                    } else if (dy <= -slop / 2) {
                        fabHidden = false
                    }
                    searchBarOffsetY = (searchBarOffsetY - dy).roundToInt().coerceIn(-topPaddingPx, 0)
                    return Offset.Zero // We never consume it
                }
            }
        }

        fun onItemClick(info: DownloadInfo) {
            launchIO { EhDB.putHistoryInfo(info) }
            navToReader(info.galleryInfo)
        }

        Crossfade(targetState = gridView, label = "Downloads") { showGridView ->
            if (showGridView) {
                val gridInterval = dimensionResource(com.hippo.ehviewer.R.dimen.gallery_grid_interval)
                val thumbColumns by Settings.thumbColumns.collectAsState()
                FastScrollLazyVerticalStaggeredGrid(
                    columns = StaggeredGridCells.Fixed(thumbColumns),
                    modifier = Modifier.nestedScroll(searchBarConnection).fillMaxSize(),
                    contentPadding = realPadding,
                    verticalItemSpacing = gridInterval,
                    horizontalArrangement = Arrangement.spacedBy(gridInterval),
                ) {
                    items(list, key = { it.gid }) { info ->
                        // A gallery row rewritten while this list is up -- the
                        // detail of a gallery restored without a network, fetched
                        // the first time it is opened -- reaches this entry, and
                        // this is what redraws that one card for it. Only this
                        // item, and nothing about the list is rebuilt.
                        DownloadManager.collectInfoRevision(info.gid)
                        GalleryInfoGridItem(
                            onClick = ::onItemClick.partially1(info),
                            onLongClick = { navigate(info.galleryInfo.asDst()) },
                            info = info,
                            modifier = Modifier.thenIf(animateItems) { animateItem() },
                            showLanguage = false,
                            showProgress = showProgress,
                        )
                    }
                }
            } else {
                FastScrollLazyColumn(
                    modifier = Modifier.nestedScroll(searchBarConnection).fillMaxSize(),
                    contentPadding = realPadding,
                    verticalArrangement = Arrangement.spacedBy(dimensionResource(com.hippo.ehviewer.R.dimen.gallery_list_interval)),
                ) {
                    items(list, key = { it.gid }) { info ->
                        // See the grid above: one card redraws when its gallery row
                        // is rewritten, and the list is left alone.
                        DownloadManager.collectInfoRevision(info.gid)
                        val checked = info.gid in checkedInfoMap
                        val source = if (showSource) info.downloadDir?.parent?.let(::downloadSourceLabel) else null
                        CheckableItem(
                            checked = checked,
                            modifier = Modifier.thenIf(animateItems) { animateItem() },
                        ) { interactionSource ->
                            DownloadCard(
                                onClick = {
                                    if (selectMode) {
                                        if (checked) {
                                            checkedInfoMap.remove(info.gid)
                                        } else {
                                            checkedInfoMap[info.gid] = info
                                        }
                                    } else {
                                        onItemClick(info)
                                    }
                                },
                                onThumbClick = {
                                    navigate(info.galleryInfo.asDst())
                                },
                                onLongClick = {
                                    checkedInfoMap[info.gid] = info
                                },
                                onStart = {
                                    DownloadService.startDownload(info.galleryInfo)
                                },
                                onStop = {
                                    // An archive transfer is not the page downloader's
                                    // task: stopping it means telling its own service,
                                    // or the row would go quiet while the transfer kept
                                    // running and kept spending GP. A conversion is the
                                    // same, one service further along.
                                    when {
                                        DownloadManager.isArchiveDownloading(info.gid) ->
                                            ArchiveDownloadService.cancel(contextOf<Context>(), info.gid)
                                        DownloadManager.isConverting(info.gid) ->
                                            GalleryConvertService.cancel(contextOf<Context>(), info.gid)
                                        else -> launchIO { DownloadManager.stopDownload(info.gid) }
                                    }
                                },
                                info = info,
                                selectMode = selectMode,
                                showProgress = showProgress,
                                source = source,
                                modifier = Modifier.height(height),
                                interactionSource = interactionSource,
                            )
                        }
                    }
                }
            }
        }

        if (isLoading) {
            Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface), contentAlignment = Alignment.Center) {
                CircularWavyProgressIndicator()
            }
        } else if (list.isEmpty()) {
            Column(
                modifier = Modifier.padding(realPadding).fillMaxSize(),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(
                    imageVector = EhIcons.Big.Default.Download,
                    contentDescription = null,
                    modifier = Modifier.padding(16.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = stringResource(id = R.string.no_download_info),
                    style = MaterialTheme.typography.headlineMedium,
                )
            }
        }
    }

    val hideFab by asyncState(
        produce = { fabHidden },
        transform = {
            onEachLatest { hide ->
                if (!hide) delay(FAB_ANIMATE_TIME.toLong())
            }
        },
    )

    FabLayout(
        hidden = hideFab && !selectMode,
        expanded = fabExpanded || selectMode,
        onExpandChanged = {
            fabExpanded = it
            checkedInfoMap.clear()
        },
        autoCancel = !selectMode,
    ) {
        if (!selectMode) {
            onClick(Icons.Default.Shuffle) {
                if (list.isNotEmpty()) {
                    withUIContext { navToReader(list.random().galleryInfo) }
                }
            }
            onClick(Icons.AutoMirrored.Default.Sort) {
                val oldMode = SortMode.from(sortMode)
                val sortModes = contextOf<Context>().resources.getStringArray(com.hippo.ehviewer.R.array.download_sort_modes).toList()
                val (selected, checked) = awaitSelectItemWithCheckBox(
                    sortModes,
                    R.string.sort_by,
                    R.string.group_by_download_label,
                    SortMode.All.indexOfFirst { it.field == oldMode.field && it.order == oldMode.order },
                    oldMode.groupByDownloadLabel,
                )
                val mode = SortMode.All[selected].copy(groupByDownloadLabel = checked)
                if (mode != oldMode) {
                    sortMode = mode.flag
                    isLoading = true
                    DownloadManager.sortDownloads(mode)
                    invalidateKey = !invalidateKey
                }
            }
            onClick(Icons.Default.FilterList) {
                val downloadStates = contextOf<Context>().resources.getStringArray(com.hippo.ehviewer.R.array.download_state).toList()
                val state = awaitSingleChoice(
                    downloadStates,
                    filterState.state + 1,
                    R.string.download_filter,
                ) - 1
                filterState = filterState.copy(state = state)
            }
        } else {
            onClick(Icons.Default.DoneAll, autoClose = false) {
                val info = list.associateBy { it.gid }
                checkedInfoMap.putAll(info)
            }
            onClick(Icons.Default.PlayArrow) {
                val gidList = checkedInfoMap.takeAndClear().mapToLongArray(DownloadInfo::gid)
                DownloadService.startRangeDownload(gidList)
            }
            onClick(Icons.Default.Pause) {
                val gidList = checkedInfoMap.takeAndClear().mapToLongArray(DownloadInfo::gid)
                DownloadManager.stopRangeDownload(gidList)
            }
            onClick(Icons.Default.Transform) {
                val infoList = checkedInfoMap.takeAndClear()
                if (infoList.isNotEmpty()) converting = infoList
            }
            onClick(Icons.Default.Delete) {
                val infoList = checkedInfoMap.takeAndClear()
                confirmRemoveDownloadRange(infoList)
                list.removeAll(infoList)
            }
            onClick(Icons.AutoMirrored.Default.DriveFileMove) {
                val infoList = checkedInfoMap.takeAndClear()
                val toLabel = showMoveDownloadLabelList(infoList)
                with(filterState) {
                    if (label != "" && label != toLabel) {
                        list.removeAll(infoList)
                    }
                }
            }
        }
    }

    // One dialog for the whole selection: the work is a queue, and where each
    // gallery got to is the notification's business.
    converting?.let { targets ->
        GalleryConvertDialog(
            count = targets.size,
            onDismiss = { converting = null },
            onStart = { format ->
                GalleryConvertService.start(
                    contextOf<Context>(),
                    targets.mapToLongArray(DownloadInfo::gid),
                    targets.map { EhUtils.getSuitableTitle(it.galleryInfo) }.toTypedArray(),
                    format,
                )
                converting = null
            },
        )
    }
}

private const val LABEL_PREFIX = "label:"
private const val CLASS_PREFIX = "class:"

/**
 * The names the library already holds for one namespace, for the search bar to
 * offer while an `artist:` or `group:` term is being typed.
 *
 * Artists come from the same table the drawer groups by -- the artists and
 * cosplayers read out of a downloaded gallery's `ComicInfo.xml` -- and from the
 * artist tags the site returned, which is all a gallery restored without a network
 * has. Groups only ever come from those tags: nothing else records one.
 */
private fun localTagNames(rest: String, artist: Boolean): List<String> = DownloadManager.downloadInfoList
    .asSequence()
    .flatMap { info ->
        if (artist) {
            info.artistInfoList.asSequence().map { it.artist } +
                info.simpleTags.orEmpty().asSequence().mapNotNull { it.substringAfter("artist:", "").ifEmpty { null } }
        } else {
            info.simpleTags.orEmpty().asSequence().mapNotNull { it.substringAfter("group:", "").ifEmpty { null } }
        }
    }
    .filter { it.contains(rest, ignoreCase = true) }
    .distinct()
    .take(10)
    .toList()
