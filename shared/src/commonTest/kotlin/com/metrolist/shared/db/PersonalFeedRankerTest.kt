/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.db

import com.metrolist.shared.db.daos.PersonalSignalRow
import com.metrolist.shared.db.daos.SongArtistPair
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PersonalFeedRankerTest {
    private val now = 1_800_000_000_000L
    private val day = 86_400_000L

    private fun row(
        id: String,
        recentPlays: Int = 0,
        recentMinutes: Int = 0,
        totalPlays: Int = recentPlays,
        lastPlayedDaysAgo: Int? = null,
        liked: Boolean = false,
        downloaded: Boolean = false,
        cached: Boolean = false,
    ) = PersonalSignalRow(
        songId = id,
        recentPlayTimeMs = recentMinutes * 60_000L,
        recentPlays = recentPlays,
        totalPlays = totalPlays,
        lastPlayedAt = lastPlayedDaysAgo?.let { now - it * day } ?: 0L,
        liked = liked,
        isDownloaded = downloaded,
        isCached = cached,
    )

    @Test
    fun emptyInputGivesEmptyResult() {
        assertTrue(PersonalFeedRanker.rank(emptyList(), emptyList(), now).isEmpty())
    }

    @Test
    fun oftenPlayedRecentSongBeatsRarelyPlayedOldSong() {
        val ids =
            PersonalFeedRanker.rank(
                listOf(
                    row("old", recentPlays = 1, recentMinutes = 3, lastPlayedDaysAgo = 40),
                    row("hot", recentPlays = 12, recentMinutes = 45, totalPlays = 30, lastPlayedDaysAgo = 2),
                ),
                emptyList(),
                now,
            )
        assertEquals("hot", ids.first())
    }

    @Test
    fun likedAndDownloadedSongsRankAboveNeverSavedOnesWithSamePlays() {
        val ids =
            PersonalFeedRanker.rank(
                listOf(
                    row("plain", recentPlays = 3, lastPlayedDaysAgo = 5),
                    row("saved", recentPlays = 3, lastPlayedDaysAgo = 5, liked = true, downloaded = true),
                ),
                emptyList(),
                now,
            )
        assertEquals("saved", ids.first())
    }

    @Test
    fun songHeardMinutesAgoIsDemoted() {
        val justPlayed = row("justPlayed", recentPlays = 5, totalPlays = 5).copy(lastPlayedAt = now - 10 * 60_000L)
        val earlier = row("earlier", recentPlays = 5, lastPlayedDaysAgo = 3)
        assertTrue(PersonalFeedRanker.baseScore(earlier, now) > PersonalFeedRanker.baseScore(justPlayed, now))
    }

    @Test
    fun noArtistTakesOverTheList() {
        val rows = (1..8).map { row("a$it", recentPlays = 10, lastPlayedDaysAgo = 2) } +
            listOf(row("b1", recentPlays = 1, lastPlayedDaysAgo = 2))
        val pairs = (1..8).map { SongArtistPair("a$it", "artistA") } + SongArtistPair("b1", "artistB")
        val top4 = PersonalFeedRanker.rank(rows, pairs, now, limit = 4)
        assertEquals(4, top4.size)
        assertTrue("b1" in top4)
        assertEquals(3, top4.count { it.startsWith("a") })
    }

    @Test
    fun sameSeedGivesSameOrder() {
        val rows = (1..20).map { row("s$it", recentPlays = it % 3 + 1, lastPlayedDaysAgo = it) }
        val first = PersonalFeedRanker.rank(rows, emptyList(), now, seed = 7L)
        val second = PersonalFeedRanker.rank(rows, emptyList(), now, seed = 7L)
        assertEquals(first, second)
    }
}
