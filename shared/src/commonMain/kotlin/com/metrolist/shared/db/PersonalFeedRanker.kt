/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.db

import com.metrolist.shared.db.daos.PersonalSignalRow
import com.metrolist.shared.db.daos.SongArtistPair
import kotlin.math.exp
import kotlin.math.ln

/**
 * Builds a personalised ordering of the songs already on this device.
 *
 * It only uses data that is stored locally, so it works when signed out too:
 *  - listening events (how often, how long, how recently you played a song)
 *  - songs you liked
 *  - songs you downloaded (a deliberate "keep this" signal)
 *  - songs that were cached while streaming (they are in your rotation)
 *  - artist affinity (artists you listen to most lift their other songs)
 *
 * The result is stable for a few hours, then gently reshuffles, so the feed keeps moving
 * without flickering on every refresh.
 */
object PersonalFeedRanker {
    private const val DAY_MS = 86_400_000L
    private const val HOUR_MS = 3_600_000L
    private const val SEED_BUCKET_HOURS = 6L

    /** How far back "recent" listening reaches. Used by the database query. */
    const val RECENT_WINDOW_MS: Long = 14 * DAY_MS

    private const val RECENCY_DECAY_DAYS = 21.0
    private const val MAX_PER_ARTIST = 3

    private const val W_RECENT_PLAYS = 1.6
    private const val W_RECENT_MINUTES = 1.0
    private const val W_LIFETIME_PLAYS = 0.6
    private const val W_RECENCY = 1.4
    private const val B_LIKED = 2.0
    private const val B_DOWNLOADED = 1.5
    private const val B_CACHED = 0.8
    private const val W_ARTIST_AFFINITY = 2.0
    private const val JITTER_SIZE = 0.6
    private const val PENALTY_PLAYED_UNDER_3H = 2.5
    private const val PENALTY_PLAYED_UNDER_12H = 1.0

    /** Changes every [SEED_BUCKET_HOURS] hours so the order refreshes a few times per day. */
    fun seedFor(nowMs: Long): Long = nowMs / (SEED_BUCKET_HOURS * HOUR_MS)

    /**
     * @return song ids, best first, at most [limit] of them.
     */
    fun rank(
        signals: List<PersonalSignalRow>,
        artistPairs: List<SongArtistPair>,
        nowMs: Long,
        seed: Long = seedFor(nowMs),
        limit: Int = 40,
    ): List<String> {
        if (signals.isEmpty() || limit <= 0) return emptyList()

        val artistsBySong: Map<String, List<String>> =
            artistPairs.groupBy({ it.songId }, { it.artistId })

        // Pass 1: score each song from its own signals only.
        val base: Map<String, Double> = signals.associate { it.songId to baseScore(it, nowMs) }

        // Pass 2: how much of your listening each artist owns, scaled 0..1.
        val artistTotals = HashMap<String, Double>()
        for ((songId, score) in base) {
            val positive = if (score > 0.0) score else 0.0
            for (artistId in artistsBySong[songId].orEmpty()) {
                artistTotals[artistId] = (artistTotals[artistId] ?: 0.0) + positive
            }
        }
        val topArtistTotal = artistTotals.values.maxOrNull() ?: 0.0

        fun affinity(songId: String): Double {
            if (topArtistTotal <= 0.0) return 0.0
            val best = artistsBySong[songId].orEmpty().maxOfOrNull { artistTotals[it] ?: 0.0 } ?: 0.0
            return best / topArtistTotal
        }

        // Pass 3: final score = base + artist affinity + small stable jitter.
        val ranked =
            signals
                .map { row ->
                    val score =
                        (base[row.songId] ?: 0.0) +
                            W_ARTIST_AFFINITY * affinity(row.songId) +
                            JITTER_SIZE * jitter(row.songId, seed)
                    row.songId to score
                }.sortedByDescending { it.second }

        // Pass 4: keep variety, no artist takes over the whole list.
        val perArtist = HashMap<String, Int>()
        val picked = ArrayList<String>(limit)
        val deferred = ArrayList<String>()
        for ((songId, _) in ranked) {
            if (picked.size >= limit) break
            val mainArtist = artistsBySong[songId]?.firstOrNull()
            if (mainArtist == null) {
                picked += songId
                continue
            }
            val used = perArtist[mainArtist] ?: 0
            if (used < MAX_PER_ARTIST) {
                perArtist[mainArtist] = used + 1
                picked += songId
            } else {
                deferred += songId
            }
        }
        // If the library is small, fill the gaps with the songs that were skipped for variety.
        for (songId in deferred) {
            if (picked.size >= limit) break
            picked += songId
        }
        return picked
    }

    /** How much of your listening each artist owns (higher = you hear them more). */
    fun artistScores(
        signals: List<PersonalSignalRow>,
        artistPairs: List<SongArtistPair>,
        nowMs: Long,
    ): Map<String, Double> {
        val artistsBySong = artistPairs.groupBy({ it.songId }, { it.artistId })
        val totals = HashMap<String, Double>()
        for (row in signals) {
            val score = baseScore(row, nowMs).coerceAtLeast(0.0)
            for (artistId in artistsBySong[row.songId].orEmpty()) {
                totals[artistId] = (totals[artistId] ?: 0.0) + score
            }
        }
        return totals
    }

    internal fun baseScore(
        row: PersonalSignalRow,
        nowMs: Long,
    ): Double {
        val recentMinutes = row.recentPlayTimeMs.coerceAtLeast(0L) / 60_000.0
        var score =
            W_RECENT_PLAYS * ln(1.0 + row.recentPlays.coerceAtLeast(0)) +
                W_RECENT_MINUTES * ln(1.0 + recentMinutes) +
                W_LIFETIME_PLAYS * ln(1.0 + row.totalPlays.coerceAtLeast(0))

        if (row.lastPlayedAt > 0L) {
            val ageMs = (nowMs - row.lastPlayedAt).coerceAtLeast(0L)
            val ageDays = ageMs / DAY_MS.toDouble()
            score += W_RECENCY * exp(-ageDays / RECENCY_DECAY_DAYS)
            // Fatigue: a song you just heard should not sit at the top of the feed again.
            score -=
                when {
                    ageMs < 3 * HOUR_MS -> PENALTY_PLAYED_UNDER_3H
                    ageMs < 12 * HOUR_MS -> PENALTY_PLAYED_UNDER_12H
                    else -> 0.0
                }
        }

        if (row.liked) score += B_LIKED
        if (row.isDownloaded) score += B_DOWNLOADED
        if (row.isCached) score += B_CACHED
        return score
    }

    /** Deterministic pseudo-random value in -1..1 for a song and seed. */
    internal fun jitter(
        songId: String,
        seed: Long,
    ): Double {
        var h = songId.hashCode().toLong() xor (seed * -7046029254386353131L)
        h *= -7723592293110705685L
        h = h xor (h ushr 32)
        val unit = (h and 0xFFFFL).toDouble() / 0xFFFFL.toDouble()
        return unit * 2.0 - 1.0
    }
}
