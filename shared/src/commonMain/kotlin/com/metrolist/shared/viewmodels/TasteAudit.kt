/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.viewmodels

import com.metrolist.shared.db.MusicDatabase
import com.metrolist.shared.db.entities.ArtistEntity
import com.metrolist.shared.db.entities.PlaylistEntity
import com.metrolist.shared.db.entities.PlaylistSongMap
import com.metrolist.shared.db.entities.SongArtistMap
import com.metrolist.shared.db.mergeHistorySong
import com.metrolist.shared.db.withDatabaseTransaction
import com.metrolist.shared.model.AlbumItem
import com.metrolist.shared.model.ArtistItem
import com.metrolist.shared.model.PlaylistItem
import com.metrolist.shared.model.SearchFilter
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.model.YTItem
import com.metrolist.shared.model.isPodcast
import com.metrolist.shared.model.isVideoSong
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.state.GlobalYouTubeRepository
import com.metrolist.shared.utils.getCurrentTimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlin.time.Clock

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

    data class Running(
        val message: String,
    ) : AuditStatus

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

class AuditShelf(
    val title: String,
    val items: List<YTItem>,
)

/** What the audit found. The home screen swaps these into its sections and drops everything else. */
class AuditResult(
    val speedDial: List<YTItem>,
    val trending: List<SongItem>,
    val playlists: List<PlaylistItem>,
    val similar: List<AuditSimilar>,
    val newReleases: List<AlbumItem>,
    val albumCharts: List<AlbumItem>,
    val shelves: List<AuditShelf>,
    val favoriteArtists: List<ArtistItem>,
    val profile: TasteProfile,
    val report: AuditReport,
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
    val albums: List<AlbumItem>,
    val videos: List<SongItem>,
)

private const val MAX_SEEDS = 10
private const val TOP_SONGS = 500

/**
 * Reads your whole history (plays, likes, downloads, cache, top 500) and your favorites, works out which
 * artists you really listen to, then asks YouTube Music for matching content.
 *
 * YouTube does not give genre tags, so "genre" here means the artists you hear most and the artists
 * YouTube lists as similar to them.
 *
 * @return null when there is nothing to work with yet.
 */
internal suspend fun runTasteAudit(
    database: MusicDatabase,
    favorites: List<AuditFavorite>,
    localTopSongs: List<SongItem>,
    onProgress: (String) -> Unit = {},
): AuditResult? {
    val dao = database.dao()
    val now = getCurrentTimeMillis()
    val repo = GlobalYouTubeRepository.instance

    // 1. The analysis: everything you ever played, liked, downloaded or cached, plus your top 500.
    onProgress("Reading your plays, likes, downloads and top 500...")
    val signals = dao.personalSignals(0L)
    val pairs = dao.songArtistPairs()
    val profiles = dao.artistProfiles().associateBy { it.artistId }
    val top500 = dao.mostPlayedSongs(0L, limit = TOP_SONGS).first()
    val favoriteNames = favorites.filter { it.kind == AuditFavorites.ARTIST }.map { it.name.trim().lowercase() }.toSet()
    val analysis = analyzeTaste(signals, pairs, profiles.mapValues { it.value.name }, top500.map { it.id }, favoriteNames, now)

    val localArtists =
        analysis.rankedArtistIds.mapNotNull { artistId ->
            val profile = profiles[artistId] ?: return@mapNotNull null
            if (!artistId.startsWith("UC")) return@mapNotNull null
            ArtistItem(id = artistId, title = profile.name, thumbnail = profile.thumbnailUrl)
        }

    // 2. Artists and songs you added by hand. They go first, so they weigh the most.
    onProgress("Looking up your favorites...")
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

    // The profile decides what stays on the home page: your artists, your favorites, your own songs.
    val profile =
        TasteProfile(
            artistIds = analysis.profile.artistIds + favoriteArtists.map { it.id },
            artistNames = analysis.profile.artistNames + favoriteArtists.map { it.title.trim().lowercase() },
            songIds = analysis.profile.songIds + favoriteSongs.map { it.id },
        )

    // 3. For each artist: top songs, similar artists, albums, videos and community playlists.
    onProgress("Asking YouTube Music about ${seeds.size} artists you love...")
    val seedData: List<AuditSeedData> =
        coroutineScope {
            seeds
                .mapIndexed { index, seed ->
                    async {
                        try {
                            val page = repo.getArtist(seed.artist.id)
                            val everything = page.sections.values.flatten()
                            val topSongs = page.topTracksSection?.let { page.sections[it] }.orEmpty().filterIsInstance<SongItem>()
                            val anySongs = everything.filterIsInstance<SongItem>()
                            val songs = topSongs.ifEmpty { anySongs }.filter { !it.isPodcast && !it.isVideoSong }.take(10)
                            val similarArtists =
                                page.sections.values
                                    .firstOrNull { items -> items.isNotEmpty() && items.all { it is ArtistItem } }
                                    .orEmpty()
                                    .filterIsInstance<ArtistItem>()
                                    .filter { it.id != seed.artist.id }
                            val albums = everything.filterIsInstance<AlbumItem>()
                            val videos = anySongs.filter { it.isVideoSong && !it.isPodcast }.take(8)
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
                            AuditSeedData(seed, songs, similarArtists, playlists, albums, videos)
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

    // 4. Build the home sections, all from artists you actually listen to.
    onProgress("Rebuilding your home page...")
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
            .take(6)
            .map { AuditSimilar(it.seed.artist, it.songs.take(8) + it.similarArtists.take(6)) }

    val newReleases =
        seedData
            .flatMap { it.albums }
            .distinctBy { it.id }
            .sortedByDescending { it.year?.toIntOrNull() ?: 0 }
            .take(20)
    val albumCharts =
        seedData
            .flatMap { it.albums.take(6) }
            .distinctBy { it.id }
            .filter { album -> newReleases.none { it.id == album.id } }
            .take(15)

    val videoShelf = interleave(seedData.map { it.videos }).distinctBy { it.id }.take(20)
    val shelves = buildList { if (videoShelf.size >= 3) add(AuditShelf("Music videos from your artists", videoShelf)) }

    val names = seeds.take(5).joinToString(", ") { it.artist.title }
    val summary =
        if (names.isEmpty()) {
            "Home rebuilt from your listening history."
        } else {
            "Home rebuilt around: $names"
        }

    return AuditResult(
        speedDial = speedDial,
        trending = trending,
        playlists = playlists,
        similar = similar,
        newReleases = newReleases,
        albumCharts = albumCharts,
        shelves = shelves,
        favoriteArtists = favoriteArtists.distinctBy { it.id },
        profile = profile,
        report = analysis.report,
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

/* ---------- full artist catalogue, saved as a playlist in the Library ---------- */

/** The same artist always maps to the same playlist, so running the audit twice never duplicates it. */
internal fun catalogueId(artistId: String): String = "LP" + artistId.removePrefix("UC").take(8)

/**
 * Downloads the artist's whole song list from YouTube Music and saves it in the Library as a playlist
 * named "<artist> (all songs)". Songs already in that playlist are skipped.
 *
 * @return how many songs the artist has.
 */
internal suspend fun saveArtistCatalogue(
    database: MusicDatabase,
    artist: ArtistItem,
): Int {
    val songs =
        GlobalYouTubeRepository.instance
            .getArtistSongs(artist.id)
            .filter { !it.isPodcast }
            .distinctBy { it.id }
    if (songs.isEmpty()) return 0

    val dao = database.dao()
    val playlistId = catalogueId(artist.id)
    database.withDatabaseTransaction {
        val now = Clock.System.now().toLocalDateTime(TimeZone.UTC)

        // The artist also shows up under Library, Artists.
        val existingArtist = dao.auditArtistEntity(artist.id)
        dao.upsert(
            (existingArtist ?: ArtistEntity(id = artist.id, name = artist.title, thumbnailUrl = artist.thumbnail, channelId = artist.id))
                .copy(bookmarkedAt = existingArtist?.bookmarkedAt ?: now),
        )

        for (song in songs) {
            dao.upsert(mergeHistorySong(dao.auditSongEntity(song.id), song))
            song.artists.forEachIndexed { index, tiny ->
                val artistId = tiny.id
                if (artistId != null && artistId.isNotBlank()) {
                    if (dao.auditArtistEntity(artistId) == null) {
                        dao.upsert(ArtistEntity(id = artistId, name = tiny.name, thumbnailUrl = tiny.thumbnail, channelId = artistId))
                    }
                    dao.upsert(SongArtistMap(song.id, artistId, index))
                }
            }
        }

        dao.insert(
            PlaylistEntity(
                id = playlistId,
                name = "${artist.title} (all songs)",
                isLocal = true,
                isEditable = true,
                description = "Every song by ${artist.title}, added by the taste audit.",
                thumbnailUrl = songs.firstOrNull()?.thumbnail ?: artist.thumbnail,
            ),
        )
        val have = dao.auditPlaylistSongIds(playlistId).toHashSet()
        var position = dao.localPlaylistSongCount(playlistId)
        for (song in songs) {
            if (have.add(song.id)) dao.insert(PlaylistSongMap(songId = song.id, playlistId = playlistId, position = position++))
        }
        dao.updatePlaylistLastUpdated(playlistId)
    }
    return songs.size
}

internal class CatalogueResult(
    val artistName: String,
    val songs: Int,
)

/** Finds the artist by name, then saves their whole catalogue. Null when no artist matches. */
internal suspend fun addArtistCatalogueByName(
    database: MusicDatabase,
    name: String,
    onProgress: (String) -> Unit = {},
): CatalogueResult? {
    onProgress("Finding $name...")
    val artist =
        GlobalYouTubeRepository.instance
            .searchFiltered(name, SearchFilter.ARTIST)
            .items
            .filterIsInstance<ArtistItem>()
            .firstOrNull() ?: return null
    onProgress("Saving every song by ${artist.title}. This can take a minute...")
    return CatalogueResult(artist.title, saveArtistCatalogue(database, artist))
}
