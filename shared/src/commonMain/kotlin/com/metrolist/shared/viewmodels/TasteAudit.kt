/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.viewmodels

import com.metrolist.shared.db.MusicDatabase
import com.metrolist.shared.db.PersonalFeedRanker
import com.metrolist.shared.model.ArtistItem
import com.metrolist.shared.model.PlaylistItem
import com.metrolist.shared.model.SearchFilter
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.model.YTItem
import com.metrolist.shared.model.isPodcast
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.state.GlobalYouTubeRepository
import com.metrolist.shared.utils.getCurrentTimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** An artist or song the user asked to hear more of. [kind] is "artist" or "song". */
@Serializable
data class AuditFavorite(
    val kind: String,
    val name: String,
)

object AuditFavorites {
    const val ARTIST = "artist"
    const val SONG = "song"

    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(AuditFavorite.serializer())

    fun load(): List<AuditFavorite> =
        try {
            json.decodeFromString(serializer, Settings.shared.auditFavoritesJson)
        } catch (_: Exception) {
            emptyList()
        }

    fun save(favorites: List<AuditFavorite>) {
        Settings.shared.auditFavoritesJson = json.encodeToString(serializer, favorites)
    }
}

sealed interface AuditStatus {
    data object Idle : AuditStatus

    data object Running : AuditStatus

    data class Done(
        val summary: String,
    ) : AuditStatus

    data class Failed(
        val message: String,
    ) : AuditStatus
}

class AuditSimilar(
    val artist: ArtistItem,
    val items: List<YTItem>,
)

/** What the audit found. The home screen swaps these into its sections. */
class AuditResult(
    val speedDial: List<YTItem>,
    val trending: List<SongItem>,
    val playlists: List<PlaylistItem>,
    val similar: List<AuditSimilar>,
    val summary: String,
)

private class AuditSeed(
    val artist: ArtistItem,
    val isFavorite: Boolean,
)

private class AuditSeedData(
    val seed: AuditSeed,
    val songs: List<SongItem>,
    val similarArtists: List<ArtistItem>,
    val playlists: List<PlaylistItem>,
)

private const val AUDIT_WINDOW_MS = 90L * 86_400_000L
private const val MAX_SEEDS = 8

/**
 * Looks at what you listened to (last 90 days), what you liked, downloaded and cached, and the
 * artists and songs you added as favorites. Then it asks YouTube Music for matching content.
 *
 * YouTube does not give genre tags, so "genre" here means: the artists you hear most and the
 * artists YouTube lists as similar to them.
 *
 * @return null when there is nothing to work with yet.
 */
internal suspend fun runTasteAudit(
    database: MusicDatabase,
    favorites: List<AuditFavorite>,
    localTopSongs: List<SongItem>,
): AuditResult? {
    val dao = database.dao()
    val now = getCurrentTimeMillis()
    val repo = GlobalYouTubeRepository.instance

    // 1. Artists from your own history, strongest first. Only real YouTube channels (ids start with UC).
    val signals = dao.personalSignals(now - AUDIT_WINDOW_MS)
    val profiles = dao.artistProfiles().associateBy { it.artistId }
    val localArtists =
        PersonalFeedRanker
            .artistScores(signals, dao.songArtistPairs(), now)
            .entries
            .sortedByDescending { it.value }
            .mapNotNull { (artistId, _) ->
                val profile = profiles[artistId] ?: return@mapNotNull null
                if (!artistId.startsWith("UC")) return@mapNotNull null
                ArtistItem(id = artistId, title = profile.name, thumbnail = profile.thumbnailUrl)
            }.take(MAX_SEEDS)

    // 2. Artists and songs you added by hand. They go first, so they weigh the most.
    val favoriteArtists = ArrayList<ArtistItem>()
    val favoriteSongs = ArrayList<SongItem>()
    for (favorite in favorites) {
        try {
            when (favorite.kind) {
                AuditFavorites.ARTIST -> {
                    repo
                        .searchFiltered(favorite.name, SearchFilter.ARTIST)
                        .items
                        .filterIsInstance<ArtistItem>()
                        .firstOrNull()
                        ?.let { favoriteArtists += it }
                }

                AuditFavorites.SONG -> {
                    val song =
                        repo
                            .searchFiltered(favorite.name, SearchFilter.SONG)
                            .items
                            .filterIsInstance<SongItem>()
                            .firstOrNull { !it.isPodcast }
                    if (song != null) {
                        favoriteSongs += song
                        val owner = song.artists.firstOrNull()
                        val ownerId = owner?.id
                        if (owner != null && ownerId != null && ownerId.startsWith("UC")) {
                            favoriteArtists += ArtistItem(id = ownerId, title = owner.name, thumbnail = owner.thumbnail)
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // One failed lookup must not stop the whole audit.
        }
    }

    val seeds =
        (favoriteArtists.map { AuditSeed(it, isFavorite = true) } + localArtists.map { AuditSeed(it, isFavorite = false) })
            .distinctBy { it.artist.id }
            .take(MAX_SEEDS)

    if (seeds.isEmpty() && localTopSongs.isEmpty() && favoriteSongs.isEmpty()) return null

    // 3. For each artist: their top songs, similar artists, and community playlists.
    val seedData: List<AuditSeedData> =
        coroutineScope {
            seeds
                .mapIndexed { index, seed ->
                    async {
                        try {
                            val page = repo.getArtist(seed.artist.id)
                            val topSongs = page.topTracksSection?.let { page.sections[it] }.orEmpty().filterIsInstance<SongItem>()
                            val anySongs = page.sections.values.flatten().filterIsInstance<SongItem>()
                            val songs = topSongs.ifEmpty { anySongs }.filter { !it.isPodcast }.take(10)
                            val similarArtists =
                                page.sections.values
                                    .firstOrNull { items -> items.isNotEmpty() && items.all { it is ArtistItem } }
                                    .orEmpty()
                                    .filterIsInstance<ArtistItem>()
                                    .filter { it.id != seed.artist.id }
                            val playlists =
                                if (index < 3) {
                                    try {
                                        repo
                                            .searchFiltered(seed.artist.title, SearchFilter.COMMUNITY_PLAYLIST)
                                            .items
                                            .filterIsInstance<PlaylistItem>()
                                            .take(4)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Exception) {
                                        emptyList()
                                    }
                                } else {
                                    emptyList()
                                }
                            AuditSeedData(seed, songs, similarArtists, playlists)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                    }
                }.awaitAll()
                .filterNotNull()
        }

    if (seedData.isEmpty() && localTopSongs.isEmpty() && favoriteSongs.isEmpty()) return null

    // 4. Build the home sections.
    val trending =
        (favoriteSongs + interleave(seedData.map { it.songs }) + localTopSongs)
            .distinctBy { it.id }
            .take(30)

    val speedDial =
        buildList<YTItem> {
            addAll(favoriteSongs.take(3))
            addAll(seeds.take(5).map { it.artist })
            addAll(localTopSongs.take(4))
        }.distinctBy { it.id }
            .take(9)

    val playlists = seedData.flatMap { it.playlists }.distinctBy { it.id }.take(12)

    val similar =
        seedData
            .filter { it.songs.isNotEmpty() || it.similarArtists.isNotEmpty() }
            .take(5)
            .map { AuditSimilar(it.seed.artist, it.songs.take(8) + it.similarArtists.take(6)) }

    val names = seeds.take(5).joinToString(", ") { it.artist.title }
    val summary =
        if (names.isEmpty()) {
            "Home refreshed from your listening history."
        } else {
            "Home refreshed around: $names"
        }

    return AuditResult(
        speedDial = speedDial,
        trending = trending,
        playlists = playlists,
        similar = similar,
        summary = summary,
    )
}

/** Takes one song from each list in turn, so no single artist fills the top of the list. */
private fun interleave(lists: List<List<SongItem>>): List<SongItem> {
    val out = ArrayList<SongItem>()
    var index = 0
    while (lists.any { index < it.size }) {
        for (list in lists) list.getOrNull(index)?.let { out += it }
        index++
    }
    return out
}
