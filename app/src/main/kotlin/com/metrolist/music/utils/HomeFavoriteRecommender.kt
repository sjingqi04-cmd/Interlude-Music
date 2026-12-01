/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.utils

import com.metrolist.innertube.models.SongItem
import com.metrolist.music.db.entities.Song

/**
 * 首页「算法推荐 · 猜你喜欢」多因子重排引擎：
 * 结合用户艺人画像权重、种子关联度、收藏偏好与探索新鲜度，同时抑制单一艺人连续刷屏。
 */
internal object HomeFavoriteRecommender {
    private const val MAX_SONGS_PER_ARTIST = 2

    data class RecommendationCandidate(
        val song: SongItem,
        val seedAffinity: Double = 0.0,
        val fromRemoteRelated: Boolean = true,
    )

    fun rank(
        candidates: List<RecommendationCandidate>,
        artistScores: Map<String, Double>,
        likedSongIds: Set<String>,
        recentPlayedIds: Set<String>,
        blockedIds: Set<String> = emptySet(),
        blockedArtistIds: Set<String> = emptySet(),
        limit: Int = 20,
    ): List<SongItem> {
        if (candidates.isEmpty() || limit <= 0) return emptyList()

        // 1. 过滤黑名单与无效项，并对同首歌曲合并取最高分特征
        val mergedById = LinkedHashMap<String, RecommendationCandidate>()
        for (candidate in candidates) {
            val song = candidate.song
            if (song.id in blockedIds) continue
            if (song.artists.any { it.id != null && it.id in blockedArtistIds }) continue

            val prev = mergedById[song.id]
            if (prev == null || candidate.seedAffinity > prev.seedAffinity) {
                mergedById[song.id] = candidate
            }
        }

        // 2. 多因子综合得分排序
        val scored =
            mergedById.values
                .map { candidate ->
                    val song = candidate.song
                    val artistAffinity =
                        song.artists
                            .mapNotNull { artist -> artist.id?.let { artistScores[it] } }
                            .maxOrNull() ?: 0.0
                    val likedBonus = if (song.id in likedSongIds) 1.6 else 0.0
                    val discoveryBonus = if (candidate.fromRemoteRelated && song.id !in recentPlayedIds) 1.4 else 0.0
                    val recentPenalty = if (song.id in recentPlayedIds) -2.2 else 0.0
                    val totalScore =
                        artistAffinity * 0.65 +
                            candidate.seedAffinity * 1.15 +
                            likedBonus +
                            discoveryBonus +
                            recentPenalty
                    candidate.song to totalScore
                }.sortedByDescending { it.second }

        // 3. 多样性控制：同一主艺人在推荐栏最多连续或累计占 MAX_SONGS_PER_ARTIST 首，保留末尾溢流
        val artistCounts = HashMap<String, Int>()
        val selected = ArrayList<SongItem>(limit)
        val overflow = ArrayList<SongItem>()

        for ((song, _) in scored) {
            val primaryArtistKey =
                song.artists.firstOrNull()?.let { it.id ?: it.name.lowercase() }
            if (primaryArtistKey != null) {
                val count = artistCounts[primaryArtistKey] ?: 0
                if (count < MAX_SONGS_PER_ARTIST) {
                    artistCounts[primaryArtistKey] = count + 1
                    selected.add(song)
                } else {
                    overflow.add(song)
                }
            } else {
                selected.add(song)
            }
            if (selected.size >= limit) break
        }

        if (selected.size < limit && overflow.isNotEmpty()) {
            selected.addAll(overflow.take(limit - selected.size))
        }
        return selected
    }

    /** 将本地高评价/红心曲转化为统一推荐候选，确保离线或无历史扩展时仍可出歌。 */
    fun localCandidatesFromSongs(
        songs: List<Song>,
        seedAffinity: Double,
    ): List<RecommendationCandidate> =
        songs.map { song ->
            RecommendationCandidate(
                song =
                    SongItem(
                        id = song.id,
                        title = song.title,
                        artists =
                            song.artists.map { artist ->
                                com.metrolist.innertube.models.Artist(
                                    name = artist.name,
                                    id = artist.id,
                                )
                            },
                        album =
                            song.album?.let { album ->
                                com.metrolist.innertube.models.Album(
                                    name = album.title,
                                    id = album.id,
                                )
                            },
                        duration = song.song.duration.takeIf { it > 0 },
                        thumbnail = song.thumbnailUrl ?: "",
                        explicit = song.song.explicit,
                    ),
                seedAffinity = seedAffinity,
                fromRemoteRelated = false,
            )
        }
}
