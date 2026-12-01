package com.metrolist.innertube.pages

import com.metrolist.innertube.models.MusicCardShelfRenderer
import com.metrolist.innertube.models.MusicResponsiveListItemRenderer
import com.metrolist.innertube.models.SongItem
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalSerializationApi::class)
class SearchParsingTest {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    @Test
    fun `search page preserves song when artists lack browseId or separator and thumbnail is empty`() {
        val rawRenderer = """
            {
              "flexColumns": [
                {
                  "musicResponsiveListItemFlexColumnRenderer": {
                    "text": {
                      "runs": [
                        { "text": "擱淺" },
                        { "text": " (Live)" }
                      ]
                    }
                  }
                },
                {
                  "musicResponsiveListItemFlexColumnRenderer": {
                    "text": {
                      "runs": [
                        { "text": "周杰倫" }
                      ]
                    }
                  }
                }
              ],
              "playlistItemData": { "videoId": "song_001" }
            }
        """.trimIndent()

        val renderer = json.decodeFromString<MusicResponsiveListItemRenderer>(rawRenderer)
        val item = SearchPage.toYTItem(renderer) as? SongItem

        assertNotNull("无分割符及无缩略图的单曲不应被静默丢弃", item)
        assertEquals("song_001", item?.id)
        assertEquals("擱淺 (Live)", item?.title)
        assertEquals(listOf("周杰倫"), item?.artists?.map { it.name })
        assertEquals("", item?.thumbnail)
    }

    @Test
    fun `search suggestion keeps song when third column album lacks browseId`() {
        val rawRenderer = """
            {
              "flexColumns": [
                {
                  "musicResponsiveListItemFlexColumnRenderer": {
                    "text": { "runs": [ { "text": "晴天" } ] }
                  }
                },
                {
                  "musicResponsiveListItemFlexColumnRenderer": {
                    "text": {
                      "runs": [
                        {
                          "text": "周杰伦",
                          "navigationEndpoint": {
                            "browseEndpoint": {
                              "browseId": "UC_ARTIST_1",
                              "browseEndpointContextSupportedConfigs": {
                                "browseEndpointContextMusicConfig": {
                                  "pageType": "MUSIC_PAGE_TYPE_ARTIST"
                                }
                              }
                            }
                          }
                        },
                        { "text": " • " },
                        { "text": "4:29" }
                      ]
                    }
                  }
                },
                {
                  "musicResponsiveListItemFlexColumnRenderer": {
                    "text": {
                      "runs": [
                        { "text": "叶惠美（无跳转链接）" }
                      ]
                    }
                  }
                }
              ],
              "playlistItemData": { "videoId": "song_002" }
            }
        """.trimIndent()

        val renderer = json.decodeFromString<MusicResponsiveListItemRenderer>(rawRenderer)
        val item = SearchSuggestionPage.fromMusicResponsiveListItemRenderer(renderer) as? SongItem

        assertNotNull("专辑列缺少 browseEndpoint 时不应整首丢弃推荐歌曲", item)
        assertEquals("song_002", item?.id)
        assertEquals("晴天", item?.title)
        assertNull("无 browseId 的专辑不应强行生成无效 Album，但歌曲必须保留", item?.album)
        assertEquals(269, item?.duration)
    }

    @Test
    fun `card shelf preserves top song even without artist link or thumbnail`() {
        val rawCard = """
            {
              "title": { "runs": [ { "text": "七里香" } ] },
              "subtitle": {
                "runs": [
                  { "text": "Song" },
                  { "text": " • " },
                  { "text": "周杰倫" },
                  { "text": " • " },
                  { "text": "4:59" }
                ]
              },
              "thumbnail": {},
              "buttons": [],
              "onTap": {
                "watchEndpoint": { "videoId": "song_003" }
              }
            }
        """.trimIndent()

        val card = json.decodeFromString<MusicCardShelfRenderer>(rawCard)
        val item = SearchSummaryPage.fromMusicCardShelfRenderer(card) as? SongItem

        assertNotNull("Top Result 卡缺少缩略图或歌手链接时不应丢弃单曲", item)
        assertEquals("song_003", item?.id)
        assertEquals("七里香", item?.title)
        assertEquals(listOf("周杰倫"), item?.artists?.map { it.name })
        assertEquals(299, item?.duration)
    }

    @Test
    fun `search text normalization scores simplified-traditional and mixed song-artist queries accurately`() {
        val exactTraditional = SearchTextNormalization.scoreSongMatch(
            query = "周杰伦 搁浅",
            title = "擱淺",
            artistNames = listOf("周杰倫"),
        )
        val coverVersion = SearchTextNormalization.scoreSongMatch(
            query = "周杰伦 搁浅",
            title = "擱淺 (某翻唱版)",
            artistNames = listOf("某翻唱歌手"),
        )
        val unrelatedSongBySameArtist = SearchTextNormalization.scoreSongMatch(
            query = "周杰伦 搁浅",
            title = "雙截棍",
            artistNames = listOf("周杰倫"),
        )

        assertTrue(
            "原唱正版应高于翻唱与同歌手其他歌曲 ($exactTraditional vs cover=$coverVersion, other=$unrelatedSongBySameArtist)",
            exactTraditional > coverVersion && coverVersion > unrelatedSongBySameArtist,
        )
        assertEquals(
            SearchTextNormalization.normalize("周杰倫 - 擱淺!"),
            SearchTextNormalization.normalize("周杰伦搁浅"),
        )
    }
}
