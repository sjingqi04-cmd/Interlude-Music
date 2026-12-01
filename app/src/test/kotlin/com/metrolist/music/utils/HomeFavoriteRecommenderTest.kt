package com.metrolist.music.utils

import com.metrolist.innertube.models.Artist
import com.metrolist.innertube.models.SongItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeFavoriteRecommenderTest {
    private fun fakeSong(
        id: String,
        artistId: String = "artist_$id",
        artistName: String = "Artist $id",
    ): SongItem =
        SongItem(
            id = id,
            title = "Title $id",
            artists = listOf(Artist(name = artistName, id = artistId)),
            duration = 200,
            thumbnail = "https://example.com/$id.jpg",
        )

    @Test
    fun `rank boosts liked songs and artist affinity while penalizing recently played`() {
        val lovedMatch =
            HomeFavoriteRecommender.RecommendationCandidate(
                song = fakeSong("loved_match", artistId = "a_top"),
                seedAffinity = 1.0,
                fromRemoteRelated = true,
            )
        val recentOnly =
            HomeFavoriteRecommender.RecommendationCandidate(
                song = fakeSong("recent_song", artistId = "a_top"),
                seedAffinity = 1.0,
                fromRemoteRelated = false,
            )
        val discoverySong =
            HomeFavoriteRecommender.RecommendationCandidate(
                song = fakeSong("fresh_pick", artistId = "a_mid"),
                seedAffinity = 1.2,
                fromRemoteRelated = true,
            )

        val ranked =
            HomeFavoriteRecommender.rank(
                candidates = listOf(recentOnly, discoverySong, lovedMatch),
                artistScores = mapOf("a_top" to 4.0, "a_mid" to 1.5),
                likedSongIds = setOf("loved_match"),
                recentPlayedIds = setOf("recent_song"),
                limit = 10,
            )

        assertEquals(listOf("loved_match", "fresh_pick", "recent_song"), ranked.map { it.id })
    }

    @Test
    fun `rank caps primary artist frequency before overflow and excludes blocked songs or artists`() {
        val candidates =
            listOf(
                HomeFavoriteRecommender.RecommendationCandidate(fakeSong("s1", artistId = "a_spam"), seedAffinity = 3.0),
                HomeFavoriteRecommender.RecommendationCandidate(fakeSong("s2", artistId = "a_spam"), seedAffinity = 2.9),
                HomeFavoriteRecommender.RecommendationCandidate(fakeSong("s3", artistId = "a_spam"), seedAffinity = 2.8),
                HomeFavoriteRecommender.RecommendationCandidate(fakeSong("s4", artistId = "a_spam"), seedAffinity = 2.7),
                HomeFavoriteRecommender.RecommendationCandidate(fakeSong("other", artistId = "a_other"), seedAffinity = 1.0),
                HomeFavoriteRecommender.RecommendationCandidate(fakeSong("blocked_song", artistId = "a_ok"), seedAffinity = 5.0),
                HomeFavoriteRecommender.RecommendationCandidate(fakeSong("by_blocked_artist", artistId = "a_bad"), seedAffinity = 5.0),
            )

        val ranked =
            HomeFavoriteRecommender.rank(
                candidates = candidates,
                artistScores = mapOf("a_spam" to 3.0, "a_other" to 1.0),
                likedSongIds = emptySet(),
                recentPlayedIds = emptySet(),
                blockedIds = setOf("blocked_song"),
                blockedArtistIds = setOf("a_bad"),
                limit = 3,
            )

        assertEquals(listOf("s1", "s2", "other"), ranked.map { it.id })
        assertTrue(ranked.none { it.id == "blocked_song" || it.id == "by_blocked_artist" })
    }

    @Test
    fun `rank deduplicates identical song ids keeping highest seed affinity`() {
        val low = HomeFavoriteRecommender.RecommendationCandidate(fakeSong("dup", artistId = "a1"), seedAffinity = 0.4, fromRemoteRelated = false)
        val high = HomeFavoriteRecommender.RecommendationCandidate(fakeSong("dup", artistId = "a1"), seedAffinity = 3.0, fromRemoteRelated = true)
        val mid = HomeFavoriteRecommender.RecommendationCandidate(fakeSong("mid", artistId = "a2"), seedAffinity = 2.0, fromRemoteRelated = true)

        val ranked =
            HomeFavoriteRecommender.rank(
                candidates = listOf(low, mid, high),
                artistScores = mapOf("a1" to 1.0, "a2" to 1.0),
                likedSongIds = emptySet(),
                recentPlayedIds = emptySet(),
                limit = 10,
            )

        assertEquals(listOf("dup", "mid"), ranked.map { it.id })
    }
}
