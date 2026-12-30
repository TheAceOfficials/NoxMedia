package com.tgserver.streamer.metadata

/**
 * Pure, Android-free decision logic for anime metadata matching.
 *
 * Kept separate from [MetadataEnricher] so the anime-only guard and the
 * provider ordering can be unit-tested on the JVM. The guard is a hard
 * product rule: AniList/Kitsu detection may only ever run for content
 * from a channel the user marked as anime. Live-action series and
 * movies must never receive anime provider IDs.
 */
object AnimeMatchLogic {

    const val PROVIDER_TMDB = "tmdb"
    const val PROVIDER_TVDB = "tvdb"
    const val PROVIDER_ANILIST = "anilist"
    const val PROVIDER_KITSU = "kitsu"
    const val PROVIDER_CINEMETA = "cinemeta"

    /** Provider mode values stored in preferences. */
    const val MODE_HYBRID = "hybrid"
    const val MODE_LEGACY = "legacy"

    fun isAnimeProvider(provider: String): Boolean =
        provider == PROVIDER_ANILIST || provider == PROVIDER_KITSU

    /**
     * The anime-only guard. Anime providers are allowed only when the
     * channel is marked anime. A title that was already matched as
     * non-anime (it carries TMDB/TVDB/IMDb IDs and no anime IDs, from a
     * non-anime channel) must never be backfilled with anime IDs.
     */
    fun animeProvidersAllowed(isAnimeChannel: Boolean): Boolean = isAnimeChannel

    fun shouldBackfillAnimeIds(
        isAnimeChannel: Boolean,
        isManuallyMatched: Boolean,
        hasKitsuId: Boolean,
        hasAnilistId: Boolean,
        hasMalId: Boolean
    ): Boolean {
        if (!isAnimeChannel) return false
        if (isManuallyMatched) return false
        // Only titles that already carry an anime identity get their
        // missing cross-IDs filled. Unmatched anime titles go through
        // normal detection instead, never a blind backfill.
        if (!hasKitsuId && !hasAnilistId && !hasMalId) return false
        return !hasKitsuId || !hasAnilistId || !hasMalId
    }

    /**
     * Provider priority for one enrich pass.
     *
     * - Non-anime: TMDB -> TVDB -> Cinemeta. Anime providers never run.
     * - Anime + seasonal preference: TMDB/TVDB keep seasonal grouping,
     *   then AniList/Kitsu fill anime IDs and episode data.
     * - Anime + absolute ("kitsu") preference: AniList/Kitsu first so
     *   absolute numbering wins, TMDB/TVDB supplement afterwards.
     * - Legacy mode (rollback flag): the pre-hybrid order, still
     *   anime-only for Kitsu.
     */
    fun providerOrder(
        isAnimeChannel: Boolean,
        animePreference: String,
        providerMode: String = MODE_HYBRID
    ): List<String> {
        if (!isAnimeChannel) {
            return listOf(PROVIDER_TMDB, PROVIDER_TVDB, PROVIDER_CINEMETA)
        }
        if (providerMode == MODE_LEGACY) {
            return listOf(
                PROVIDER_TMDB, PROVIDER_TVDB, PROVIDER_KITSU, PROVIDER_CINEMETA
            )
        }
        return if (animePreference == "kitsu" || animePreference == "absolute") {
            listOf(
                PROVIDER_ANILIST, PROVIDER_KITSU,
                PROVIDER_TMDB, PROVIDER_TVDB, PROVIDER_CINEMETA
            )
        } else {
            listOf(
                PROVIDER_TMDB, PROVIDER_TVDB,
                PROVIDER_ANILIST, PROVIDER_KITSU, PROVIDER_CINEMETA
            )
        }
    }

    private val SEASON_SUFFIX_REGEX = Regex(
        """(?i)[\s:.\-–—]*(?:season\s*\d+|\d+(?:st|nd|rd|th)\s+season|part\s*\d+|cour\s*\d+|s\d{1,2})$"""
    )
    private val SEASON_MARKER_REGEX = Regex(
        """(?i)(?:season\s*(\d+)|\b(\d+)(?:st|nd|rd|th)\s+season|\bpart\s*(\d+)|\bcour\s*(\d+))"""
    )

    /** Season/part number mentioned in a title, if any. */
    fun seasonMarker(title: String): Int? {
        val match = SEASON_MARKER_REGEX.find(title) ?: return null
        return match.groupValues.drop(1).firstOrNull { it.isNotBlank() }
            ?.toIntOrNull()
    }

    /**
     * Title with a trailing season/part suffix removed, so
     * "Mushoku Tensei 2nd Season" can match the base entry while the
     * season marker is scored separately.
     */
    fun stripSeasonSuffix(title: String): String {
        var result = title.trim()
        // Strip repeatedly for titles like "Show Season 2 Part 2".
        repeat(3) {
            val stripped = SEASON_SUFFIX_REGEX.replace(result, "").trim()
            if (stripped == result || stripped.isBlank()) return result
            result = stripped
        }
        return result
    }

    /**
     * Score adjustment for one anime candidate on top of the raw title
     * similarity: year agreement, format agreement (movie vs series),
     * episode-count plausibility and season-marker agreement.
     */
    fun candidateAdjustment(
        queryTitle: String,
        candidateTitle: String,
        queryYear: Int?,
        candidateYear: Int?,
        itemType: String,
        candidateFormat: String?,
        episode: Int?,
        candidateEpisodeCount: Int?
    ): Double {
        var adjustment = 0.0

        if (queryYear != null && candidateYear != null) {
            adjustment += when {
                candidateYear == queryYear -> 0.12
                kotlin.math.abs(candidateYear - queryYear) == 1 -> 0.03
                else -> -0.18
            }
        }

        val format = candidateFormat?.uppercase()
        if (!format.isNullOrBlank()) {
            val candidateIsMovie = format == "MOVIE"
            adjustment += when {
                itemType == "movie" && candidateIsMovie -> 0.08
                itemType == "movie" && !candidateIsMovie -> -0.10
                itemType != "movie" && candidateIsMovie -> -0.10
                else -> 0.04
            }
        }

        if (episode != null && candidateEpisodeCount != null &&
            candidateEpisodeCount > 0
        ) {
            adjustment += if (episode <= candidateEpisodeCount) 0.05 else -0.08
        }

        val querySeason = seasonMarker(queryTitle)
        val candidateSeason = seasonMarker(candidateTitle)
        if (querySeason != null && candidateSeason != null) {
            adjustment += if (querySeason == candidateSeason) 0.10 else -0.15
        } else if (querySeason != null && querySeason > 1 && candidateSeason == null) {
            // Query asks for season 2+ but the candidate looks like the
            // base entry; small penalty so a true season entry wins.
            adjustment -= 0.04
        }

        return adjustment
    }
}
