package com.tgserver.streamer.metadata

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Anime-only guard tests: AniList/Kitsu must only ever run for anime
 * channels. A live-action series or movie must never receive anime
 * provider IDs.
 */
class AnimeMatchLogicTest {

    @Test
    fun `live action never gets anime providers`() {
        for (preference in listOf("seasonal", "kitsu", "absolute")) {
            for (mode in listOf(AnimeMatchLogic.MODE_HYBRID, AnimeMatchLogic.MODE_LEGACY)) {
                val order = AnimeMatchLogic.providerOrder(
                    isAnimeChannel = false,
                    animePreference = preference,
                    providerMode = mode
                )
                assertFalse(
                    "anime provider leaked into live-action order: $order",
                    order.any { AnimeMatchLogic.isAnimeProvider(it) }
                )
                assertEquals(
                    listOf("tmdb", "tvdb", "cinemeta"),
                    order
                )
            }
        }
        assertFalse(AnimeMatchLogic.animeProvidersAllowed(isAnimeChannel = false))
    }

    @Test
    fun `anime channel gets anime providers`() {
        assertTrue(AnimeMatchLogic.animeProvidersAllowed(isAnimeChannel = true))

        val seasonal = AnimeMatchLogic.providerOrder(true, "seasonal")
        assertTrue(seasonal.contains(AnimeMatchLogic.PROVIDER_ANILIST))
        assertTrue(seasonal.contains(AnimeMatchLogic.PROVIDER_KITSU))
        // Seasonal grouping stays with TMDB/TVDB first.
        assertEquals(AnimeMatchLogic.PROVIDER_TMDB, seasonal.first())

        val absolute = AnimeMatchLogic.providerOrder(true, "kitsu")
        assertEquals(AnimeMatchLogic.PROVIDER_ANILIST, absolute.first())
        assertEquals(AnimeMatchLogic.PROVIDER_KITSU, absolute[1])
    }

    @Test
    fun `legacy mode rolls back to pre-hybrid order but stays anime only`() {
        val legacy = AnimeMatchLogic.providerOrder(
            isAnimeChannel = true,
            animePreference = "kitsu",
            providerMode = AnimeMatchLogic.MODE_LEGACY
        )
        assertEquals(
            listOf("tmdb", "tvdb", "kitsu", "cinemeta"),
            legacy
        )
        assertFalse(legacy.contains(AnimeMatchLogic.PROVIDER_ANILIST))
    }

    @Test
    fun `backfill only for anime titles with an existing anime identity`() {
        // Live-action: never, even with IDs present.
        assertFalse(
            AnimeMatchLogic.shouldBackfillAnimeIds(
                isAnimeChannel = false,
                isManuallyMatched = false,
                hasKitsuId = true,
                hasAnilistId = false,
                hasMalId = false
            )
        )
        // Manual matches are never touched.
        assertFalse(
            AnimeMatchLogic.shouldBackfillAnimeIds(
                isAnimeChannel = true,
                isManuallyMatched = true,
                hasKitsuId = true,
                hasAnilistId = false,
                hasMalId = false
            )
        )
        // Unmatched anime title: detection handles it, not backfill.
        assertFalse(
            AnimeMatchLogic.shouldBackfillAnimeIds(
                isAnimeChannel = true,
                isManuallyMatched = false,
                hasKitsuId = false,
                hasAnilistId = false,
                hasMalId = false
            )
        )
        // Anime title with Kitsu ID but missing AniList/MAL: backfill.
        assertTrue(
            AnimeMatchLogic.shouldBackfillAnimeIds(
                isAnimeChannel = true,
                isManuallyMatched = false,
                hasKitsuId = true,
                hasAnilistId = false,
                hasMalId = false
            )
        )
        // Fully mapped: nothing to do.
        assertFalse(
            AnimeMatchLogic.shouldBackfillAnimeIds(
                isAnimeChannel = true,
                isManuallyMatched = false,
                hasKitsuId = true,
                hasAnilistId = true,
                hasMalId = true
            )
        )
    }

    @Test
    fun `season suffix stripping and markers`() {
        assertEquals(
            "Mushoku Tensei",
            AnimeMatchLogic.stripSeasonSuffix("Mushoku Tensei 2nd Season")
        )
        assertEquals(
            "Spy x Family",
            AnimeMatchLogic.stripSeasonSuffix("Spy x Family Season 2 Part 2")
        )
        assertEquals(
            "Akame ga Kill!",
            AnimeMatchLogic.stripSeasonSuffix("Akame ga Kill!")
        )
        assertEquals(2, AnimeMatchLogic.seasonMarker("Mushoku Tensei 2nd Season"))
        assertEquals(3, AnimeMatchLogic.seasonMarker("Show Season 3"))
        assertEquals(null, AnimeMatchLogic.seasonMarker("Akame ga Kill!"))
    }

    @Test
    fun `candidate adjustment rewards year format and episode fit`() {
        val good = AnimeMatchLogic.candidateAdjustment(
            queryTitle = "Akame ga Kill!",
            candidateTitle = "Akame ga Kill!",
            queryYear = 2014,
            candidateYear = 2014,
            itemType = "series",
            candidateFormat = "TV",
            episode = 24,
            candidateEpisodeCount = 24
        )
        val wrongYearMovie = AnimeMatchLogic.candidateAdjustment(
            queryTitle = "Akame ga Kill!",
            candidateTitle = "Akame ga Kill!",
            queryYear = 2014,
            candidateYear = 2020,
            itemType = "series",
            candidateFormat = "MOVIE",
            episode = 24,
            candidateEpisodeCount = 1
        )
        assertTrue(good > 0.15)
        assertTrue(wrongYearMovie < 0.0)
        assertTrue(good > wrongYearMovie)
    }
}
