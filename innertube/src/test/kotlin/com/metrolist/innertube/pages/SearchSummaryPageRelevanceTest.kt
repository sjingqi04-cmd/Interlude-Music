package com.metrolist.innertube.pages

import com.metrolist.innertube.YouTubeConstants
import com.metrolist.innertube.models.AlbumItem
import com.metrolist.innertube.models.Artist
import com.metrolist.innertube.models.ArtistItem
import com.metrolist.innertube.models.EpisodeItem
import com.metrolist.innertube.models.PlaylistItem
import com.metrolist.innertube.models.PodcastItem
import com.metrolist.innertube.models.SongItem
import com.metrolist.innertube.models.YTItem
import org.junit.Assert.assertEquals
import org.junit.Test

class SearchSummaryPageRelevanceTest {
    @Test
    fun `unrelated podcasts are dropped and the empty section disappears`() {
        val page = page(
            summary("Songs", song("擱淺", "周杰倫")),
            summary("Podcasts", podcast("三十不而已"), podcast("人生方程式")),
        )

        val filtered = page.filterRelevance("周杰伦")

        assertEquals(listOf("Songs"), filtered.summaries.map { it.title })
    }

    @Test
    fun `unrelated profiles are dropped`() {
        val page = page(summary("Profiles", profile("ing cz"), profile("Jun Chang")))

        assertEquals(emptyList<SearchSummary>(), page.filterRelevance("Jay Chou").summaries)
    }

    @Test
    fun `unrelated episodes are dropped`() {
        val page = page(summary("Episodes", episode("Is it the end for the vocal artist?")))

        assertEquals(emptyList<SearchSummary>(), page.filterRelevance("Jay Chou").summaries)
    }

    @Test
    fun `episode flagged song items are gated too`() {
        val page = page(summary("Episodes", episodeSong("抖音八卦")))

        assertEquals(emptyList<SearchSummary>(), page.filterRelevance("周杰伦").summaries)
    }

    @Test
    fun `songs and albums survive when the artist name uses another script`() {
        val page = page(
            summary("Songs", song("擱淺", "周杰倫"), song("菊花台", "周杰倫")),
            summary("Albums", album("范特西", "周杰倫")),
        )

        assertEquals(page, page.filterRelevance("Jay Chou"))
    }

    @Test
    fun `artist and playlist sections are never gated`() {
        val page = page(
            summary("Artists", artist("五月天 阿信")),
            summary("Playlists", playlist("All Time Mandopop Hits")),
        )

        assertEquals(page, page.filterRelevance("周杰伦"))
    }

    @Test
    fun `top result section is never gated`() {
        val page = page(summary(YouTubeConstants.DEFAULT_TOP_RESULT, podcast("三十不而已")))

        assertEquals(page, page.filterRelevance("周杰伦"))
    }

    @Test
    fun `matching podcast is kept`() {
        val page = page(summary("Podcasts", podcast("上沼恵美子のこころ晴天")))

        assertEquals(page, page.filterRelevance("晴天"))
    }

    @Test
    fun `only the unrelated items of a section are removed`() {
        val page = page(summary("Podcasts", podcast("三十不而已"), podcast("周杰伦的故事")))

        val filtered = page.filterRelevance("周杰伦")

        assertEquals(listOf("Podcasts"), filtered.summaries.map { it.title })
        assertEquals(listOf("周杰伦的故事"), filtered.summaries.single().items.map { it.title })
    }

    @Test
    fun `whitespace is ignored when matching`() {
        val page = page(summary("Profiles", profile("JayChou")))

        assertEquals(page, page.filterRelevance("Jay Chou"))
    }

    @Test
    fun `matching is case insensitive`() {
        val page = page(summary("Profiles", profile("JAY CHOU")))

        assertEquals(page, page.filterRelevance("jay chou"))
    }

    @Test
    fun `author name counts as a match`() {
        val page = page(summary("Podcasts", podcast("Season 2", author = "周杰伦")))

        assertEquals(page, page.filterRelevance("周杰伦"))
    }

    @Test
    fun `blank query leaves the page unchanged`() {
        val page = page(summary("Podcasts", podcast("三十不而已")))

        assertEquals(page, page.filterRelevance("   "))
    }

    @Test
    fun `traditional and simplified chinese queries match equivalently`() {
        val page = page(
            summary("Podcasts", podcast("周杰倫的音樂故事"), podcast("完全無關頻道")),
            summary("Episodes", episode("夜曲現場實錄", author = "周杰倫")),
        )

        val filtered = page.filterRelevance("周杰伦")

        assertEquals(listOf("Podcasts", "Episodes"), filtered.summaries.map { it.title })
        assertEquals(listOf("周杰倫的音樂故事"), filtered.summaries[0].items.map { it.title })
        assertEquals(listOf("夜曲現場實錄"), filtered.summaries[1].items.map { it.title })
    }

    private fun page(vararg summaries: SearchSummary) = SearchSummaryPage(summaries.toList())

    private fun summary(title: String, vararg items: YTItem) = SearchSummary(title, items.toList())

    private fun song(title: String, artist: String) = SongItem(
        id = title,
        title = title,
        artists = listOf(Artist(artist, null)),
        thumbnail = "https://example.com/a.jpg",
    )

    private fun episodeSong(title: String) = song(title, "阿臻聊影视").copy(isEpisode = true)

    private fun album(title: String, artist: String) = AlbumItem(
        browseId = title,
        playlistId = "PL$title",
        title = title,
        artists = listOf(Artist(artist, null)),
        thumbnail = "https://example.com/a.jpg",
    )

    private fun artist(name: String) = ArtistItem(
        id = name,
        title = name,
        thumbnail = null,
        shuffleEndpoint = null,
        radioEndpoint = null,
    )

    private fun profile(name: String) = artist(name).copy(isProfile = true)

    private fun playlist(title: String) = PlaylistItem(
        id = title,
        title = title,
        author = Artist("YouTube Music", null),
        songCountText = null,
        thumbnail = null,
        playEndpoint = null,
        shuffleEndpoint = null,
        radioEndpoint = null,
    )

    private fun podcast(title: String, author: String = "Some Channel") = PodcastItem(
        id = title,
        title = title,
        author = Artist(author, null),
        episodeCountText = null,
        thumbnail = null,
        playEndpoint = null,
        shuffleEndpoint = null,
    )

    private fun episode(title: String, author: String = "Some Channel") = EpisodeItem(
        id = title,
        title = title,
        author = Artist(author, null),
        thumbnail = "https://example.com/a.jpg",
    )
}