package com.tgserver.streamer.spatialposters

import com.tgserver.streamer.data.model.MediaItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpatialQualityTest {

    private fun item(
        fileName: String,
        type: String = "movie",
        tmdbId: Int? = 550,
        imdbId: String? = "tt0137523",
        quality: String = "",
        season: Int? = null,
        episode: Int? = null
    ) = MediaItem(
        id = fileName,
        channelId = 1L,
        messageId = fileName.hashCode(),
        title = "Title",
        type = type,
        season = season,
        episode = episode,
        quality = quality,
        qualityBadge = quality,
        fileName = fileName,
        imdbId = imdbId,
        tmdbId = tmdbId
    )

    @Test
    fun `movie uses best resolution then best format`() {
        val result = SpatialQuality.compute(
            listOf(
                item("Movie.2024.1080p.WEB-DL.mkv"),
                item("Movie.2024.2160p.WEB-DL.DV.HDR10.mkv"),
                item("Movie.2024.2160p.WEB-DL.HDR10Plus.mkv")
            )
        )
        assertEquals(1, result.size)
        assertEquals("4K", result[0].resolution)
        assertEquals("DV+HDR10", result[0].format)
        assertEquals(3, result[0].fileCount)
        assertEquals(550, result[0].tmdbId)
        assertEquals("movie", result[0].type)
    }

    @Test
    fun `format order covers DV and HDR combinations`() {
        fun formatOf(fileName: String) =
            SpatialQuality.compute(listOf(item(fileName)))[0].format

        assertEquals("DV+HDR10+", formatOf("Movie.2160p.DV.HDR10+.mkv"))
        assertEquals("DV+HDR", formatOf("Movie.2160p.Dolby.Vision.HDR.mkv"))
        assertEquals("DV", formatOf("Movie.2160p.DOVI.mkv"))
        assertEquals("HDR10+", formatOf("Movie.2160p.HDR10Plus.mkv"))
        assertEquals("HDR", formatOf("Movie.2160p.HDR10.mkv"))
        assertEquals("HDR", formatOf("Movie.1080p.HDR.mkv"))
        assertEquals("SDR", formatOf("Movie.1080p.WEB-DL.mkv"))
    }

    @Test
    fun `series uses majority episode quality not one best episode`() {
        val items = mutableListOf(
            item("Show.S01E01.2160p.DV.mkv", type = "series", season = 1, episode = 1)
        )
        for (episode in 2..6) {
            items.add(
                item(
                    "Show.S01E0$episode.720p.WEB-DL.mkv",
                    type = "series", season = 1, episode = episode
                )
            )
        }
        val result = SpatialQuality.compute(items)
        assertEquals(1, result.size)
        assertEquals("tv", result[0].type)
        assertEquals("720p", result[0].resolution)
        assertEquals("SDR", result[0].format)
        assertEquals(6, result[0].fileCount)
    }

    @Test
    fun `imdb only title is kept and unknown quality is skipped`() {
        val result = SpatialQuality.compute(
            listOf(
                item("Movie.1440p.WEB-DL.mkv", tmdbId = null),
                item("Other.WEB-DL.mkv", tmdbId = 999, imdbId = "tt9999999")
            )
        )
        assertEquals(1, result.size)
        assertEquals(null, result[0].tmdbId)
        assertEquals("tt0137523", result[0].imdbId)
        assertEquals("1440p", result[0].resolution)
    }

    @Test
    fun `source tag never fakes 4K and explicit height wins`() {
        val result = SpatialQuality.compute(
            listOf(item("Movie.2024.1080p.4KHDHub.WEB-DL.mkv"))
        )
        assertEquals("1080p", result[0].resolution)
        assertTrue(SpatialQuality.compute(listOf(item("Movie.WEB-DL.mkv"))).isEmpty())
    }

    @Test
    fun `malformed imdb id is dropped and never sent`() {
        val withTmdb = SpatialQuality.compute(
            listOf(item("Movie.1080p.WEB-DL.mkv", tmdbId = 603, imdbId = "603"))
        )
        assertEquals(1, withTmdb.size)
        assertEquals(null, withTmdb[0].imdbId)
        // No TMDB id and no valid IMDb id: nothing the server can key on.
        val noIds = SpatialQuality.compute(
            listOf(item("Movie.1080p.WEB-DL.mkv", tmdbId = null, imdbId = "not-an-id"))
        )
        assertTrue(noIds.isEmpty())
    }
}
