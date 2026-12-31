package com.tgserver.streamer.spatialposters

import com.tgserver.streamer.data.model.MediaItem

/**
 * Real library quality for one title, in the exact shape the SpatialPosters
 * sync endpoint accepts. Only identifiers and the computed quality ever
 * leave the device: no file names, channel names, paths or credentials.
 */
data class TitleQuality(
    val tmdbId: Int?,
    val type: String, // "movie" or "tv"
    val imdbId: String?,
    val resolution: String, // "4K", "1440p", "1080p", "720p" or "SD"
    val format: String, // "DV+HDR10+", "DV+HDR10", "DV+HDR", "DV", "HDR10+", "HDR" or "SDR"
    val fileCount: Int
)

/**
 * Computes per-title quality from library files.
 *
 * Resolution/format detection follows the same signals the library badges
 * already use (explicit pixel height in the file name wins, then the stored
 * quality/badge, then generic 4K/UHD wording; "4khdhub" source tags are
 * stripped so they never fake a 4K file). HDR/Dolby Vision markers are read
 * from the file name and quality badge.
 *
 * Movies use the best file. Series use the majority quality across
 * episodes (best file per episode first), so one 4K episode among many
 * 720p episodes does not put a false 4K badge on the poster.
 */
object SpatialQuality {

    private val IMDB_ID_REGEX = Regex("^tt\\d{7,10}$")

    private val RESOLUTION_RANK = mapOf(
        "SD" to 1, "720p" to 2, "1080p" to 3, "1440p" to 4, "4K" to 5
    )
    private val FORMAT_RANK = mapOf(
        "SDR" to 1, "HDR" to 2, "HDR10+" to 3, "DV" to 4,
        "DV+HDR" to 5, "DV+HDR10" to 6, "DV+HDR10+" to 7
    )

    private val SOURCE_TAG_REGEX = Regex("""(?i)4khdhub(\.com|\.org|\.net|\.in)?""")
    private val DV_REGEX = Regex("""(?i)(dolby[\s._-]?vision|\bdovi\b|\bdv\b)""")
    private val HDR10_PLUS_REGEX = Regex("""(?i)hdr[\s._-]?10[\s._-]?(?:\+|plus\b|p\b)""")
    private val HDR10_REGEX = Regex("""(?i)hdr[\s._-]?10(?![\s._-]?bits?\b)""")
    private val HDR_REGEX = Regex("""(?i)(\bhdr\b|\bhlg\b)""")

    private data class FileQuality(val resolution: String, val format: String) :
        Comparable<FileQuality> {
        override fun compareTo(other: FileQuality): Int {
            val byResolution = (RESOLUTION_RANK[resolution] ?: 0)
                .compareTo(RESOLUTION_RANK[other.resolution] ?: 0)
            if (byResolution != 0) return byResolution
            return (FORMAT_RANK[format] ?: 0).compareTo(FORMAT_RANK[other.format] ?: 0)
        }
    }

    fun compute(items: List<MediaItem>): List<TitleQuality> {
        // Group by TMDB id + type first; files without a TMDB id join the
        // matching IMDb group, and IMDb-only titles keep their own group.
        val tmdbGroups = LinkedHashMap<String, MutableList<MediaItem>>()
        val imdbOnlyGroups = LinkedHashMap<String, MutableList<MediaItem>>()
        val imdbToTmdbKey = HashMap<String, String>()

        for (item in items) {
            val type = syncType(item) ?: continue
            val tmdbId = item.tmdbId?.takeIf { it > 0 }
            val imdbId = item.imdbId?.trim()?.lowercase()
                ?.takeIf { IMDB_ID_REGEX.matches(it) }
            if (tmdbId == null && imdbId == null) continue
            if (detectFileQuality(item) == null) continue

            if (tmdbId != null) {
                val key = "tmdb_${type}_$tmdbId"
                tmdbGroups.getOrPut(key) { mutableListOf() }.add(item)
                if (imdbId != null) imdbToTmdbKey[imdbId] = key
            } else if (imdbId != null) {
                imdbOnlyGroups.getOrPut("imdb_$imdbId") { mutableListOf() }.add(item)
            }
        }
        // IMDb-only files that belong to a known TMDB title merge into it.
        for ((key, groupItems) in imdbOnlyGroups) {
            val imdbId = key.removePrefix("imdb_")
            val tmdbKey = imdbToTmdbKey[imdbId]
            if (tmdbKey != null) {
                tmdbGroups[tmdbKey]?.addAll(groupItems)
            }
        }

        val result = mutableListOf<TitleQuality>()
        for (groupItems in tmdbGroups.values) {
            titleQuality(groupItems)?.let { result.add(it) }
        }
        for ((key, groupItems) in imdbOnlyGroups) {
            if (imdbToTmdbKey.containsKey(key.removePrefix("imdb_"))) continue
            titleQuality(groupItems)?.let { result.add(it) }
        }
        return result.sortedWith(compareBy({ it.type }, { it.tmdbId ?: Int.MAX_VALUE }, { it.imdbId ?: "" }))
    }

    private fun titleQuality(items: List<MediaItem>): TitleQuality? {
        if (items.isEmpty()) return null
        val type = syncType(items.first()) ?: return null
        val tmdbId = items.firstNotNullOfOrNull { it.tmdbId?.takeIf { id -> id > 0 } }
        val imdbId = items.firstNotNullOfOrNull {
            it.imdbId?.trim()?.lowercase()?.takeIf { id -> IMDB_ID_REGEX.matches(id) }
        }
        if (tmdbId == null && imdbId == null) return null

        val scored = items.mapNotNull { item ->
            detectFileQuality(item)?.let { item to it }
        }
        if (scored.isEmpty()) return null

        val chosen = if (type == "tv") {
            // Best file per episode, then the quality most episodes have.
            val episodeBest = scored
                .groupBy { (item, _) -> (item.season ?: 1) to (item.episode ?: 1) }
                .values
                .mapNotNull { episodeFiles -> episodeFiles.maxByOrNull { it.second }?.second }
            episodeBest
                .groupingBy { it }
                .eachCount()
                .entries
                .maxWithOrNull(compareBy<Map.Entry<FileQuality, Int>> { it.value }.thenBy { it.key })
                ?.key
        } else {
            scored.maxByOrNull { it.second }?.second
        } ?: return null

        return TitleQuality(
            tmdbId = tmdbId,
            type = type,
            imdbId = imdbId,
            resolution = chosen.resolution,
            format = chosen.format,
            fileCount = scored.size
        )
    }

    private fun syncType(item: MediaItem): String? = when (item.type.lowercase()) {
        "movie" -> "movie"
        "series", "anime", "tv" -> "tv"
        else -> if (item.season != null && item.episode != null) "tv" else null
    }

    private fun detectFileQuality(item: MediaItem): FileQuality? {
        val resolution = detectResolution(item) ?: return null
        return FileQuality(resolution, detectFormat(item))
    }

    private fun detectResolution(item: MediaItem): String? {
        val fileName = item.fileName.lowercase().replace(SOURCE_TAG_REGEX, "")
        val stored = (item.quality + " " + item.qualityBadge).lowercase()
            .replace(SOURCE_TAG_REGEX, "")

        // Explicit pixel height in the file name is ground truth.
        when {
            Regex("""\b2160p?\b""").containsMatchIn(fileName) -> return "4K"
            Regex("""\b1440p?\b""").containsMatchIn(fileName) -> return "1440p"
            Regex("""\b(1080p?|fhd)\b""").containsMatchIn(fileName) -> return "1080p"
            Regex("""\b720p?\b""").containsMatchIn(fileName) -> return "720p"
            Regex("""\b(576p?|540p?|480p?|360p?|sd)\b""").containsMatchIn(fileName) -> return "SD"
        }
        // Then the stored quality/badge, explicit heights before generic words.
        when {
            stored.contains("2160") -> return "4K"
            stored.contains("1440") -> return "1440p"
            stored.contains("1080") || Regex("""\bfhd\b""").containsMatchIn(stored) -> return "1080p"
            stored.contains("720") -> return "720p"
            stored.contains("480") || stored.contains("360") ||
                Regex("""\bsd\b""").containsMatchIn(stored) -> return "SD"
        }
        val combined = "$fileName $stored"
        return when {
            Regex("""\b(4k|uhd|ultra[\s._-]?hd)\b""").containsMatchIn(combined) -> "4K"
            Regex("""\b(2k|qhd)\b""").containsMatchIn(combined) -> "1440p"
            Regex("""\bhd\b""").containsMatchIn(combined) -> "720p"
            else -> null // Unknown quality is skipped, never guessed.
        }
    }

    private fun detectFormat(item: MediaItem): String {
        val text = (item.fileName + " " + item.quality + " " + item.qualityBadge)
            .replace(SOURCE_TAG_REGEX, "")
        val isDv = DV_REGEX.containsMatchIn(text)
        val isHdr10Plus = HDR10_PLUS_REGEX.containsMatchIn(text)
        val isHdr10 = !isHdr10Plus && HDR10_REGEX.containsMatchIn(text)
        val isHdr = !isHdr10Plus && !isHdr10 && HDR_REGEX.containsMatchIn(text)
        return when {
            isDv && isHdr10Plus -> "DV+HDR10+"
            isDv && isHdr10 -> "DV+HDR10"
            isDv && isHdr -> "DV+HDR"
            isDv -> "DV"
            isHdr10Plus -> "HDR10+"
            isHdr10 || isHdr -> "HDR"
            else -> "SDR"
        }
    }
}
