/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.viewmodels

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.metrolist.innertube.YouTube
import com.metrolist.innertube.YouTubeConstants
import com.metrolist.innertube.models.SongItem
import com.metrolist.innertube.models.YTItem
import com.metrolist.innertube.models.filterExplicit
import com.metrolist.innertube.models.filterVideoSongs
import com.metrolist.innertube.models.filterYoutubeShorts
import com.metrolist.innertube.pages.SearchSummary
import com.metrolist.innertube.pages.SearchSummaryPage
import com.metrolist.innertube.pages.SearchTextNormalization
import com.metrolist.music.constants.HideExplicitKey
import com.metrolist.music.constants.HideVideoSongsKey
import com.metrolist.music.constants.HideYoutubeShortsKey
import com.metrolist.music.models.ItemsPage
import com.metrolist.music.utils.SearchRoutes
import com.metrolist.music.utils.dataStore
import com.metrolist.music.utils.get
import com.metrolist.music.utils.reportException
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import javax.inject.Inject

@HiltViewModel
class OnlineSearchViewModel
@Inject
constructor(
    @ApplicationContext val context: Context,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {
    val query = SearchRoutes.decodeQuery(savedStateHandle.get<String>("query").orEmpty())
    val filter = MutableStateFlow<YouTube.SearchFilter?>(null)
    var summaryPage by mutableStateOf<SearchSummaryPage?>(null)
    var summaryError by mutableStateOf<Throwable?>(null)

    // The Episodes chip reuses the summary page, and a deliberate filter must not be relevance-gated.
    private var ungatedSummaryPage: SearchSummaryPage? = null
    val viewStateMap = mutableStateMapOf<String, ItemsPage?>()
    val filterErrors = mutableStateMapOf<String, Throwable?>()

    private var metadataEnrichmentJob: Job? = null

    private suspend fun resolveSearchMetadata(items: List<YTItem>): List<YTItem> =
        coroutineScope {
            val knownDurations =
                items
                    .filterIsInstance<SongItem>()
                    .mapNotNull { song -> song.duration?.let { song.id to it } }
                    .toMap()
            val missingDurationIds =
                items
                    .filterIsInstance<SongItem>()
                    .filter { it.duration == null && it.id !in knownDurations }
                    .map { it.id }
                    .distinct()
            val resolvedArtists = async { YouTube.resolveArtistIds(items) }
            val fetchedDurations =
                async {
                    if (missingDurationIds.isEmpty()) {
                        emptyMap()
                    } else {
                        YouTube
                            .queue(videoIds = missingDurationIds)
                            .getOrDefault(emptyList())
                            .mapNotNull { song -> song.duration?.let { song.id to it } }
                            .toMap()
                    }
                }
            val durations = knownDurations + fetchedDurations.await()

            resolvedArtists.await().map { item ->
                if (item is SongItem && item.duration == null) {
                    item.copy(duration = durations[item.id])
                } else {
                    item
                }
            }
        }

    private fun applySummaryFilters(page: SearchSummaryPage): SearchSummaryPage {
        val hideExplicit = context.dataStore.get(HideExplicitKey, false)
        val hideVideoSongs = context.dataStore.get(HideVideoSongsKey, false)
        val hideYoutubeShorts = context.dataStore.get(HideYoutubeShortsKey, false)
        return page
            .filterRelevance(query)
            .filterExplicit(hideExplicit)
            .filterVideoSongs(hideVideoSongs)
            .filterYoutubeShorts(hideYoutubeShorts)
    }

    private fun applyListFilters(items: List<YTItem>): List<YTItem> {
        val hideExplicit = context.dataStore.get(HideExplicitKey, false)
        val hideVideoSongs = context.dataStore.get(HideVideoSongsKey, false)
        val hideYoutubeShorts = context.dataStore.get(HideYoutubeShortsKey, false)
        return items
            .distinctBy { it.id }
            .filterExplicit(hideExplicit)
            .filterVideoSongs(hideVideoSongs)
            .filterYoutubeShorts(hideYoutubeShorts)
    }

    /**
     * 按相关性分数微调单曲列表，确保与搜索词精准匹配（含繁简等价与“歌名 歌手”）的原曲排在靠前位置。
     */
    private fun rankSongsByRelevance(items: List<YTItem>): List<YTItem> {
        if (items.size <= 1) return items
        return items
            .withIndex()
            .sortedWith(
                compareByDescending<IndexedValue<YTItem>> { (_, item) ->
                    if (item is SongItem) {
                        SearchTextNormalization.scoreSongMatch(
                            query = query,
                            title = item.title,
                            artistNames = item.artists.map { it.name },
                        )
                    } else {
                        0
                    }
                }.thenBy { it.index },
            ).map { it.value }
    }

    /**
     * 将纯单曲搜索召回（FILTER_SONG）合并补充进综合搜索页，避免 Top Result/Summary 漏掉主歌曲。
     */
    private fun mergeSongRecallIntoSummary(
        summary: SearchSummaryPage?,
        songItems: List<YTItem>,
    ): SearchSummaryPage? {
        val songs = songItems.filterIsInstance<SongItem>()
        if (summary == null) {
            return if (songs.isEmpty()) {
                null
            } else {
                SearchSummaryPage(
                    summaries = listOf(SearchSummary(title = "Songs", items = rankSongsByRelevance(songs))),
                )
            }
        }
        if (songs.isEmpty()) return summary

        val existingIds = summary.summaries.flatMap { it.items }.map { it.id }.toHashSet()
        val extraSongs = songs.filterNot { it.id in existingIds }

        val songSectionIndex =
            summary.summaries.indexOfFirst {
                it.title != YouTubeConstants.DEFAULT_TOP_RESULT &&
                    it.items.any { item -> item is SongItem }
            }

        val updatedSummaries =
            if (songSectionIndex >= 0) {
                summary.summaries.mapIndexed { idx, section ->
                    if (idx == songSectionIndex) {
                        section.copy(items = rankSongsByRelevance((section.items + extraSongs).distinctBy { it.id }))
                    } else {
                        section
                    }
                }
            } else if (extraSongs.isNotEmpty()) {
                val topIndex = summary.summaries.indexOfFirst { it.title == YouTubeConstants.DEFAULT_TOP_RESULT }
                val newSongSection = SearchSummary(title = "Songs", items = rankSongsByRelevance(extraSongs))
                if (topIndex >= 0) {
                    summary.summaries.toMutableList().apply { add(topIndex + 1, newSongSection) }
                } else {
                    listOf(newSongSection) + summary.summaries
                }
            } else {
                summary.summaries
            }

        return summary.copy(summaries = updatedSummaries)
    }

    private fun launchMetadataEnrichment(rawPage: SearchSummaryPage) {
        metadataEnrichmentJob?.cancel()
        metadataEnrichmentJob =
            viewModelScope.launch {
                val allItems = rawPage.summaries.flatMap { it.items }
                if (allItems.isEmpty()) return@launch
                val resolvedItems =
                    runCatching { resolveSearchMetadata(allItems) }
                        .getOrNull()
                        ?: return@launch
                if (!isActive) return@launch
                var offset = 0
                val resolvedSummaries =
                    rawPage.summaries.map { summary ->
                        val nextOffset = offset + summary.items.size
                        val resolvedSummary = summary.copy(items = resolvedItems.subList(offset, nextOffset))
                        offset = nextOffset
                        resolvedSummary
                    }
                val resolvedPage = rawPage.copy(summaries = resolvedSummaries)
                ungatedSummaryPage = resolvedPage
                summaryPage = applySummaryFilters(resolvedPage)
            }
    }

    private suspend fun loadSummaryPage() {
        if (summaryPage != null) return
        summaryError = null
        supervisorScope {
            val summaryDeferred = async { YouTube.searchSummary(query) }
            val songDeferred = async { YouTube.search(query, YouTube.SearchFilter.FILTER_SONG) }

            val summaryResult = summaryDeferred.await()
            val songResult = songDeferred.await()

            val songPage = songResult.getOrNull()
            if (songPage != null && viewStateMap[YouTube.SearchFilter.FILTER_SONG.value] == null) {
                val rankedSongs = rankSongsByRelevance(songPage.items)
                viewStateMap[YouTube.SearchFilter.FILTER_SONG.value] =
                    ItemsPage(applyListFilters(rankedSongs), songPage.continuation)
                viewModelScope.launch {
                    val resolvedSongs = runCatching { resolveSearchMetadata(rankedSongs) }.getOrNull() ?: return@launch
                    if (!isActive) return@launch
                    viewStateMap[YouTube.SearchFilter.FILTER_SONG.value] =
                        ItemsPage(applyListFilters(resolvedSongs), songPage.continuation)
                }
            }

            val mergedPage =
                mergeSongRecallIntoSummary(
                    summary = summaryResult.getOrNull(),
                    songItems = songPage?.items.orEmpty(),
                )
            if (mergedPage != null) {
                // 先秒显原始召回与重排结果，后台异步补全时长和无链接歌手
                ungatedSummaryPage = mergedPage
                summaryPage = applySummaryFilters(mergedPage)
                launchMetadataEnrichment(mergedPage)
            } else {
                val failure = summaryResult.exceptionOrNull() ?: songResult.exceptionOrNull()
                if (failure != null) {
                    summaryError = failure
                    reportException(failure)
                } else {
                    summaryPage = SearchSummaryPage(emptyList())
                }
            }
        }
    }

    fun retry() {
        val activeFilter = filter.value
        if (activeFilter == null) {
            summaryError = null
            summaryPage = null
            viewModelScope.launch { loadSummaryPage() }
        } else {
            val filterValue = activeFilter.value
            filterErrors[filterValue] = null
            viewStateMap[filterValue] = null
            viewModelScope.launch { loadFilteredPage(activeFilter) }
        }
    }

    private suspend fun loadFilteredPage(currentFilter: YouTube.SearchFilter) {
        if (currentFilter == YouTube.SearchFilter.FILTER_EPISODE) {
            if (viewStateMap[currentFilter.value] == null) {
                loadSummaryPage()
                ungatedSummaryPage?.let { page ->
                    val episodes =
                        page.summaries
                            .firstOrNull { it.title == "Episodes" }
                            ?.items
                            .orEmpty()
                    viewStateMap[currentFilter.value] = ItemsPage(episodes, null)
                } ?: run {
                    filterErrors[currentFilter.value] = summaryError
                }
            }
            return
        }

        if (viewStateMap[currentFilter.value] != null) return
        filterErrors[currentFilter.value] = null
        YouTube
            .search(query, currentFilter)
            .onSuccess { result ->
                val initialItems =
                    if (currentFilter == YouTube.SearchFilter.FILTER_SONG) {
                        rankSongsByRelevance(result.items)
                    } else {
                        result.items
                    }
                viewStateMap[currentFilter.value] =
                    ItemsPage(
                        applyListFilters(initialItems),
                        result.continuation,
                    )
                viewModelScope.launch {
                    val resolved = runCatching { resolveSearchMetadata(initialItems) }.getOrNull() ?: return@launch
                    if (!isActive) return@launch
                    val existing = viewStateMap[currentFilter.value]
                    val resolvedList = applyListFilters(resolved)
                    val tail = existing?.items.orEmpty().drop(resolvedList.size)
                    viewStateMap[currentFilter.value] =
                        ItemsPage(
                            (resolvedList + tail).distinctBy { it.id },
                            existing?.continuation ?: result.continuation,
                        )
                }
            }.onFailure {
                filterErrors[currentFilter.value] = it
                reportException(it)
            }
    }

    init {
        viewModelScope.launch {
            filter.collect { filter ->
                if (filter == null) {
                    loadSummaryPage()
                } else {
                    loadFilteredPage(filter)
                }
            }
        }
    }

    fun loadMore() {
        val currentFilter = filter.value
        val filterValue = currentFilter?.value ?: return
        viewModelScope.launch {
            val viewState = viewStateMap[filterValue] ?: return@launch
            val continuation = viewState.continuation ?: return@launch
            val searchResult =
                YouTube.searchContinuation(continuation).getOrNull() ?: return@launch
            val initialMore = applyListFilters(searchResult.items)
            viewStateMap[filterValue] =
                ItemsPage(
                    (viewState.items + initialMore).distinctBy { it.id },
                    searchResult.continuation,
                )
            val resolvedItems = runCatching { resolveSearchMetadata(initialMore) }.getOrNull() ?: return@launch
            val latest = viewStateMap[filterValue] ?: return@launch
            val updatedById = applyListFilters(resolvedItems).associateBy { it.id }
            viewStateMap[filterValue] =
                latest.copy(
                    items = latest.items.map { item -> updatedById[item.id] ?: item },
                )
        }
    }
}
