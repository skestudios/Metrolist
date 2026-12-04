/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.viewmodels

import com.metrolist.shared.db.daos.PersonalSignalRow
import com.metrolist.shared.db.daos.SongArtistPair
import com.metrolist.shared.model.AlbumItem
import com.metrolist.shared.model.ArtistItem
import com.metrolist.shared.model.PlaylistItem
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.model.YTItem
import kotlin.math.ln
import kotlin.math.roundToInt

class AuditArtistShare(
    val name: String,
    val percent: Int,
)

/** The numbers shown in the "Analysis" box of the Taste audit window. */
class AuditReport(
    val songsAnalysed: Int,
    val plays: Int,
    val liked: Int,
    val downloaded: Int,
    val cached: Int,
    val top500: Int,
    val topArtists: List<AuditArtistShare>,
)

/**
 * Who and what you really listen to. The home page keeps only items that match this,
 * so songs by artists you never play are removed.
 */
class TasteProfile(
    val artistIds: Set<String>,
    val artistNames: Set<String>,
    val songIds: Set<String>,
) {
    private fun artistMatches(
        id: String?,
        name: String?,
    ): Boolean = (id != null && id in artistIds) || (name != null && name.trim().lowercase() in artistNames)

    fun matches(item: YTItem): Boolean =
        when (item) {
            is SongItem -> item.id in songIds || item.artists.any { artistMatches(it.id, it.name) }
            is AlbumItem -> item.artists.any { artistMatches(it.id, it.name) }
            is ArtistItem -> artistMatches(item.id, item.title)
            is PlaylistItem -> item.author?.let { artistMatches(null, it) } == true
            else -> false
        }
}

internal class TasteAnalysis(
    val profile: TasteProfile,
    val report: AuditReport,
    /** Artist ids you listen to most, strongest first. */
    val rankedArtistIds: List<String>,
)

private const val TASTE_ARTISTS = 40
private const val REPORT_ARTISTS = 8

/**
 * Scores every song from your whole history, then every artist from their songs.
 *
 * A song scores higher the more you played it and the longer you listened, and gets bonuses for being
 * liked, downloaded, cached, in your top 500, or played in the last 30 days.
 */
internal fun analyzeTaste(
    signals: List<PersonalSignalRow>,
    pairs: List<SongArtistPair>,
    artistNames: Map<String, String>,
    top500Ids: List<String>,
    favoriteNames: Set<String>,
    nowMs: Long,
): TasteAnalysis {
    val rank = HashMap<String, Int>()
    top500Ids.forEachIndexed { index, id -> rank[id] = index }
    val artistsBySong = pairs.groupBy({ it.songId }, { it.artistId })
    val recentCut = nowMs - 30L * 86_400_000L

    val scores = HashMap<String, Double>()
    val ownSongs = HashSet<String>(top500Ids)
    var plays = 0
    var liked = 0
    var downloaded = 0
    var cached = 0

    for (row in signals) {
        plays += row.totalPlays
        if (row.liked) liked++
        if (row.isDownloaded) downloaded++
        if (row.isCached) cached++
        if (row.liked || row.isDownloaded) ownSongs += row.songId

        var score = ln(1.0 + row.totalPlays.coerceAtLeast(0)) + 1.2 * ln(1.0 + row.recentPlayTimeMs.coerceAtLeast(0L) / 60_000.0)
        if (row.liked) score += 2.5
        if (row.isDownloaded) score += 2.0
        if (row.isCached) score += 0.5
        rank[row.songId]?.let { r -> score += 1.0 + 2.0 * (1.0 - r / 500.0) }
        if (row.lastPlayedAt > recentCut) score += 0.8

        for (artistId in artistsBySong[row.songId].orEmpty()) {
            scores[artistId] = (scores[artistId] ?: 0.0) + score
        }
    }

    val ranked = scores.entries.sortedByDescending { it.value }
    val tasteIds = ranked.take(TASTE_ARTISTS).map { it.key }
    val names = HashSet<String>(favoriteNames)
    tasteIds.forEach { id -> artistNames[id]?.let { names += it.trim().lowercase() } }

    val total = scores.values.sum()
    val shares =
        ranked
            .mapNotNull { (id, value) -> artistNames[id]?.let { name -> AuditArtistShare(name, if (total > 0) (value / total * 100).roundToInt() else 0) } }
            .take(REPORT_ARTISTS)

    return TasteAnalysis(
        profile = TasteProfile(tasteIds.toSet(), names, ownSongs),
        report = AuditReport(signals.size, plays, liked, downloaded, cached, top500Ids.size, shares),
        rankedArtistIds = tasteIds,
    )
}
