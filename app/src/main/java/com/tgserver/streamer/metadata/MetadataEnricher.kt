package com.tgserver.streamer.metadata

import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import com.tgserver.streamer.data.model.MediaItem
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.text.Normalizer
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val TAG = "MetadataEnricher"

data class EnrichedMetadata(
    val title: String? = null,
    val type: String? = null,
    val year: String? = null,
    val overview: String? = null,
    val posterUrl: String? = null,
    val backdropUrl: String? = null,
    val episodeTitle: String? = null,
    val imdbId: String? = null,
    val tmdbId: Int? = null,
    val kitsuId: Int? = null,
    val anilistId: Int? = null,
    val malId: Int? = null,
    val runtimeMinutes: Int? = null,
    val rating: Double? = null,
    val episodeThumbnailUrl: String? = null,
    val tvdbId: Int? = null,
    val dbPriority: String? = null
)

data class EpisodeMetadata(
    val title: String? = null,
    val overview: String? = null,
    val thumbnailUrl: String? = null,
    val runtimeMinutes: Int? = null
)

data class FullMetadataResult(
    val metadata: EnrichedMetadata,
    val episodeTitles: Map<Pair<Int, Int>, String>,
    val episodeThumbnails: Map<Pair<Int, Int>, String> = emptyMap()
)

class MetadataEnricher {

    companion object {
        private val defaultInstance = MetadataEnricher()

        fun enrich(
            item: MediaItem,
            isAnimeChannel: Boolean = false,
            tmdbKey: String = "",
            tvdbKey: String = "",
            animePreference: String = "seasonal",
            animeProviderMode: String = AnimeMatchLogic.MODE_HYBRID
        ): MediaItem {
            defaultInstance.enrich(item, isAnimeChannel, tmdbKey, tvdbKey, animePreference, animeProviderMode)
            return item
        }

        fun resolveRuntimeSeconds(item: MediaItem): Int {
            return defaultInstance.resolveRuntimeSeconds(item)
        }

        fun clearCache() {
            defaultInstance.clearCache()
        }

        /** Enable the on-disk metadata cache (survives app restarts). */
        fun initDiskCache(dir: File) {
            defaultInstance.initDiskCache(dir)
        }

        fun invalidateTitle(title: String) {
            defaultInstance.invalidateTitle(title)
        }

        fun fetchFullMetadataDetails(
            meta: EnrichedMetadata,
            tmdbKey: String = "",
            tvdbKey: String = ""
        ): FullMetadataResult {
            return defaultInstance.fetchFullMetadataDetails(meta, tmdbKey, tvdbKey)
        }

        fun searchCandidates(
            query: String,
            type: String,
            tmdbKey: String = ""
        ): List<EnrichedMetadata> {
            return defaultInstance.searchCandidates(query, type, tmdbKey)
        }

        fun calculateSimilarity(query: String, candidate: String): Double {
            return defaultInstance.calculateSimilarity(query, candidate)
        }

        fun cleanCandidateTitle(raw: String?): String {
            if (raw.isNullOrBlank()) return ""
            var t = raw
                .replace(Regex("(?i)\\[(?:franchise|collection|batch)\\]"), "")
                .trim()
            if (Regex("[a-zA-Z]{2,}").containsMatchIn(t)) {
                t = t.replace(
                    Regex("[\\s._\\-\\u2010-\\u2015\\u2212\\u30fc\\uff0d\\uff5e~·•【】（）「」『』［］()\\[\\]]*[\\u3040-\\u30ff\\u3400-\\u4dbf\\u4e00-\\u9fff]+[\\s._\\-\\u2010-\\u2015\\u2212\\u30fc\\uff0d\\uff5e~·•【】（）「」『』［］()\\[\\]]*"),
                    " "
                )
            }
            t = t.replace(Regex("\\s*\\((?:19|20)\\d{2}\\)$"), "").trim()
            t = t.replace(Regex("[\\-\\u2010-\\u2015\\u2212\\uff0d](\\s*[\\-\\u2010-\\u2015\\u2212\\uff0d])+"), " ")
            t = t.replace(Regex("^[:\\s._\\-\\u2010-\\u2015\\u2212\\u30fc\\uff0d\\uff5e~·•]+"), "")
            t = t.replace(Regex("[:\\s._\\-\\u2010-\\u2015\\u2212\\u30fc\\uff0d\\uff5e~·•]+$"), "")
            return t.replace(Regex("\\s+"), " ").trim()
        }

        fun isCjkText(text: String?): Boolean {
            if (text.isNullOrBlank()) return false
            return Regex("[\\u3040-\\u30ff\\u3400-\\u4dbf\\u4e00-\\u9fff]").containsMatchIn(text)
        }
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    private val cache = ConcurrentHashMap<String, EnrichedMetadata>()
    private val showCache = ConcurrentHashMap<String, EnrichedMetadata>()
    private val runtimeCache = ConcurrentHashMap<String, Int>()
    // Titles that matched nothing, remembered briefly so a rescan
    // does not repeat five doomed provider lookups per file. Short
    // TTL: a provider outage must not poison results for long.
    private val negativeCache = ConcurrentHashMap<String, Long>()
    private val entryTimes = ConcurrentHashMap<String, Long>()

    // --- On-disk metadata cache ---
    // In-memory caches died with the process, so every app restart
    // re-asked TMDB/TVDB/AniList/Kitsu/Cinemeta for the same titles.
    // Entries persist to one JSON file; keys already encode type,
    // season/episode, year, anime channel, preference, provider
    // mode and which API keys were present, so a settings change
    // naturally misses instead of serving a stale match. Manual
    // rematch goes through invalidateTitle, which purges disk too.
    data class DiskEntry(val metadata: EnrichedMetadata?, val savedAt: Long)

    @Volatile private var diskCacheFile: File? = null
    @Volatile private var diskLoaded = false
    private val diskExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "metadata-cache-writer").apply { isDaemon = true }
    }
    @Volatile private var savePending = false

    fun initDiskCache(dir: File) {
        if (diskLoaded) return
        diskLoaded = true
        val file = File(dir, "metadata_cache.json")
        diskCacheFile = file
        diskExecutor.execute {
            try {
                if (!file.exists()) return@execute
                val type = object : TypeToken<Map<String, DiskEntry>>() {}.type
                val entries: Map<String, DiskEntry> =
                    Gson().fromJson(file.readText(), type) ?: return@execute
                val now = System.currentTimeMillis()
                val positiveTtl = 90L * 24 * 3600 * 1000
                val negativeTtl = 7L * 24 * 3600 * 1000
                entries.forEach { (key, entry) ->
                    val age = now - entry.savedAt
                    when {
                        key.startsWith("c:") && entry.metadata != null && age < positiveTtl -> {
                            cache.putIfAbsent(key.removePrefix("c:"), entry.metadata)
                            entryTimes[key] = entry.savedAt
                        }
                        key.startsWith("s:") && entry.metadata != null && age < positiveTtl -> {
                            showCache.putIfAbsent(key.removePrefix("s:"), entry.metadata)
                            entryTimes[key] = entry.savedAt
                        }
                        key.startsWith("n:") && age < negativeTtl -> {
                            negativeCache.putIfAbsent(key.removePrefix("n:"), entry.savedAt)
                            entryTimes[key] = entry.savedAt
                        }
                    }
                }
                Log.d(TAG, "Metadata disk cache loaded: ${cache.size} items, ${showCache.size} shows, ${negativeCache.size} negatives")
            } catch (e: Exception) {
                Log.w(TAG, "Metadata disk cache load failed: ${e.message}")
            }
        }
    }

    private fun scheduleDiskSave() {
        val file = diskCacheFile ?: return
        if (savePending) return
        savePending = true
        diskExecutor.execute {
            try {
                Thread.sleep(2000)
                savePending = false
                val now = System.currentTimeMillis()
                val out = HashMap<String, DiskEntry>()
                cache.forEach { (k, v) ->
                    out["c:$k"] = DiskEntry(v, entryTimes["c:$k"] ?: now)
                }
                showCache.forEach { (k, v) ->
                    out["s:$k"] = DiskEntry(v, entryTimes["s:$k"] ?: now)
                }
                negativeCache.forEach { (k, ts) ->
                    out["n:$k"] = DiskEntry(null, ts)
                }
                // Cap size: drop oldest entries beyond 6000.
                val capped = if (out.size > 6000) {
                    out.entries.sortedByDescending { it.value.savedAt }
                        .take(6000).associate { it.key to it.value }
                } else out
                val tmp = File(file.parentFile, file.name + ".tmp")
                tmp.writeText(Gson().toJson(capped))
                if (!tmp.renameTo(file)) {
                    tmp.copyTo(file, overwrite = true)
                    tmp.delete()
                }
            } catch (e: Exception) {
                savePending = false
                Log.w(TAG, "Metadata disk cache save failed: ${e.message}")
            }
        }
    }

    private fun rememberPositive(prefix: String, key: String) {
        entryTimes["$prefix:$key"] = System.currentTimeMillis()
        scheduleDiskSave()
    }

    fun clearCache() {
        cache.clear()
        showCache.clear()
        runtimeCache.clear()
        anilistCache.clear()
        negativeCache.clear()
        entryTimes.clear()
        diskCacheFile?.let { runCatching { it.delete() } }
    }

    fun invalidateTitle(title: String) {
        val clean = sanitizeTitle(title).lowercase()
        if (clean.isBlank()) return
        cache.keys.removeIf { it.lowercase().contains(clean) }
        showCache.keys.removeIf { it.lowercase().contains(clean) }
        negativeCache.keys.removeIf { it.lowercase().contains(clean) }
        entryTimes.keys.removeIf { it.lowercase().contains(clean) }
        scheduleDiskSave()
    }

    fun fetchFullMetadataDetails(
        meta: EnrichedMetadata,
        tmdbKey: String = "",
        tvdbKey: String = ""
    ): FullMetadataResult {
        val episodeMap = mutableMapOf<Pair<Int, Int>, String>()
        val episodeThumbMap = mutableMapOf<Pair<Int, Int>, String>()
        var resultMeta = meta
        val cType = if (meta.type == "movie") "movie" else "series"

        // 1. TMDB: Priority 1 (Cleaner English metadata, posters, backdrops, episode stills)
        var tmdbId = resultMeta.tmdbId
        val targetImdb = (resultMeta.imdbId ?: meta.imdbId)?.lowercase()?.trim()
        if (tmdbKey.isNotBlank()) {
            // 1A. Direct lookup by IMDb ID via TMDB /find endpoint (Exact ID match, avoids fuzzy search mismatches)
            if (tmdbId == null && !targetImdb.isNullOrBlank() && targetImdb.matches(Regex("(?i)^tt\\d+$"))) {
                try {
                    val findUrl = "https://api.themoviedb.org/3/find/$targetImdb?api_key=$tmdbKey&external_source=imdb_id"
                    val req = Request.Builder().url(findUrl).build()
                    httpClient.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val body = resp.body?.string()
                            if (!body.isNullOrBlank()) {
                                val root = JsonParser.parseString(body).asJsonObject
                                val priList = if (meta.type == "movie") root.getAsJsonArray("movie_results") else root.getAsJsonArray("tv_results")
                                val secList = if (meta.type == "movie") root.getAsJsonArray("tv_results") else root.getAsJsonArray("movie_results")
                                val targetArray = if (priList != null && priList.size() > 0) priList else secList
                                if (targetArray != null && targetArray.size() > 0) {
                                    val obj = targetArray[0].asJsonObject
                                    tmdbId = obj.get("id").asInt
                                    val name = if (obj.has("title")) obj.get("title")?.asString else obj.get("name")?.asString
                                    val relDate = if (obj.has("release_date")) obj.get("release_date")?.asString else obj.get("first_air_date")?.asString
                                    val year = relDate?.split("-")?.firstOrNull()
                                    val overview = obj.get("overview")?.asString
                                    val posterPath = obj.get("poster_path")?.asString
                                    val bgPath = obj.get("backdrop_path")?.asString

                                    resultMeta = resultMeta.copy(
                                        tmdbId = tmdbId,
                                        title = if (resultMeta.title.isNullOrBlank()) cleanCandidateTitle(name) else resultMeta.title,
                                        year = resultMeta.year ?: year,
                                        overview = if (!overview.isNullOrBlank() && !isCjkText(overview)) overview else resultMeta.overview,
                                        posterUrl = resultMeta.posterUrl ?: posterPath?.let { "https://image.tmdb.org/t/p/w780$it" },
                                        backdropUrl = resultMeta.backdropUrl ?: bgPath?.let { "https://image.tmdb.org/t/p/original$it" },
                                        imdbId = targetImdb
                                    )
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "TMDB /find by imdbId failed: ${e.message}")
                }
            }

            // 1B. Fallback search by title if still no tmdbId and no imdbId
            if (tmdbId == null && targetImdb.isNullOrBlank() && !meta.title.isNullOrBlank()) {
                val tmdbSearch = tryTmdb(meta.title, meta.type ?: "series", null, null, tmdbKey, meta.year)
                if (tmdbSearch != null && tmdbSearch.tmdbId != null) {
                    tmdbId = tmdbSearch.tmdbId
                    resultMeta = resultMeta.copy(
                        tmdbId = tmdbId,
                        title = if (resultMeta.title.isNullOrBlank()) cleanCandidateTitle(tmdbSearch.title) else resultMeta.title,
                        year = resultMeta.year ?: tmdbSearch.year,
                        overview = if (!tmdbSearch.overview.isNullOrBlank() && !isCjkText(tmdbSearch.overview)) tmdbSearch.overview else resultMeta.overview,
                        posterUrl = tmdbSearch.posterUrl ?: resultMeta.posterUrl,
                        backdropUrl = tmdbSearch.backdropUrl ?: resultMeta.backdropUrl
                    )
                }
            }
            if (tmdbId != null && tmdbId > 0) {
                try {
                    val ep = if (meta.type == "movie") "movie/$tmdbId" else "tv/$tmdbId"
                    val url = "https://api.themoviedb.org/3/$ep?api_key=$tmdbKey&language=en-US&append_to_response=external_ids"
                    val req = Request.Builder().url(url).build()
                    httpClient.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val body = resp.body?.string()
                            if (!body.isNullOrBlank()) {
                                val obj = JsonParser.parseString(body).asJsonObject
                                val rawName = if (meta.type == "movie") obj.get("title")?.asString else obj.get("name")?.asString
                                val name = cleanCandidateTitle(rawName)
                                val relDate = if (meta.type == "movie") obj.get("release_date")?.asString else obj.get("first_air_date")?.asString
                                val cleanYear = relDate?.split("-")?.firstOrNull()
                                val desc = obj.get("overview")?.asString
                                val posterPath = obj.get("poster_path")?.asString
                                val bgPath = obj.get("backdrop_path")?.asString
                                val extIds = obj.getAsJsonObject("external_ids")
                                val resolvedImdb = extIds?.get("imdb_id")?.asString

                                resultMeta = resultMeta.copy(
                                    title = if (resultMeta.title.isNullOrBlank() && name.isNotBlank()) name else resultMeta.title,
                                    year = resultMeta.year ?: cleanYear,
                                    overview = if (!desc.isNullOrBlank() && !isCjkText(desc)) desc else resultMeta.overview,
                                    posterUrl = posterPath?.let { "https://image.tmdb.org/t/p/w780$it" } ?: resultMeta.posterUrl,
                                    backdropUrl = bgPath?.let { "https://image.tmdb.org/t/p/original$it" } ?: resultMeta.backdropUrl,
                                    imdbId = resolvedImdb ?: resultMeta.imdbId,
                                    tmdbId = tmdbId
                                )

                                // Fetch season episode titles and still thumbnails from TMDB
                                if (meta.type != "movie" && obj.has("number_of_seasons")) {
                                    val numSeasons = obj.get("number_of_seasons").asInt
                                    for (s in 1..numSeasons) {
                                        val sUrl = "https://api.themoviedb.org/3/tv/$tmdbId/season/$s?api_key=$tmdbKey&language=en-US"
                                        val sReq = Request.Builder().url(sUrl).build()
                                        httpClient.newCall(sReq).execute().use { sResp ->
                                            if (sResp.isSuccessful) {
                                                val sBody = sResp.body?.string()
                                                if (!sBody.isNullOrBlank()) {
                                                    val sObj = JsonParser.parseString(sBody).asJsonObject
                                                    val eps = sObj.getAsJsonArray("episodes")
                                                    if (eps != null) {
                                                        for (epElem in eps) {
                                                            val epObj = epElem.asJsonObject
                                                            val epNum = epObj.get("episode_number")?.asInt
                                                            val epName = cleanCandidateTitle(epObj.get("name")?.asString)
                                                            val stillPath = epObj.get("still_path")?.asString
                                                            val epThumb = if (!stillPath.isNullOrBlank()) "https://image.tmdb.org/t/p/w500$stillPath" else null
                                                            if (epNum != null) {
                                                                if (epName.isNotBlank() && !episodeMap.containsKey(Pair(s, epNum))) {
                                                                    episodeMap[Pair(s, epNum)] = epName
                                                                }
                                                                if (!epThumb.isNullOrBlank() && !episodeThumbMap.containsKey(Pair(s, epNum))) {
                                                                    episodeThumbMap[Pair(s, epNum)] = epThumb
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                } catch (_: Exception) {}
            }
        }

        // 2. TheTVDB: Priority 2 (Fallback / Supplement)
        if (tvdbKey.isNotBlank() && meta.type != "movie") {
            try {
                var tvdbId = meta.tvdbId
                val token = getTvdbAuthToken(tvdbKey)
                // 2A. If IMDb ID is available, look up TVDB by remote_id directly
                if (tvdbId == null && !targetImdb.isNullOrBlank() && !token.isNullOrBlank()) {
                    try {
                        val sUrl = "https://api4.thetvdb.com/v4/search?remote_id=$targetImdb"
                        val sReq = Request.Builder().url(sUrl).addHeader("Authorization", "Bearer $token").build()
                        httpClient.newCall(sReq).execute().use { sResp ->
                            if (sResp.isSuccessful) {
                                val sBody = sResp.body?.string()
                                if (!sBody.isNullOrBlank()) {
                                    val root = JsonParser.parseString(sBody).asJsonObject
                                    val data = root.getAsJsonArray("data")
                                    if (data != null && data.size() > 0) {
                                        val firstObj = data[0].asJsonObject
                                        val tId = firstObj.get("tvdb_id")?.asString?.toIntOrNull()
                                            ?: firstObj.get("id")?.asString?.removePrefix("series-")?.toIntOrNull()
                                        if (tId != null) tvdbId = tId
                                    }
                                }
                            }
                        }
                    } catch (_: Exception) {}
                }
                // 2B. Fallback search by title
                if (tvdbId == null && targetImdb.isNullOrBlank() && !meta.title.isNullOrBlank()) {
                    val tvdbRes = tryTvdb(meta.title, meta.type ?: "series", tvdbKey, year = meta.year)
                    if (tvdbRes != null && tvdbRes.tvdbId != null) {
                        tvdbId = tvdbRes.tvdbId
                        resultMeta = resultMeta.copy(
                            tvdbId = tvdbId,
                            title = if (resultMeta.title.isNullOrBlank()) cleanCandidateTitle(tvdbRes.title) else resultMeta.title,
                            year = resultMeta.year ?: tvdbRes.year,
                            overview = if (resultMeta.overview.isNullOrBlank() && !isCjkText(tvdbRes.overview)) tvdbRes.overview else resultMeta.overview,
                            posterUrl = resultMeta.posterUrl ?: tvdbRes.posterUrl
                        )
                    }
                }
                if (tvdbId != null) {
                    val token = getTvdbAuthToken(tvdbKey)
                    if (!token.isNullOrBlank()) {
                        val sUrl = "https://api4.thetvdb.com/v4/series/$tvdbId/episodes/default?page=0"
                        val sReq = Request.Builder().url(sUrl).addHeader("Authorization", "Bearer $token").build()
                        httpClient.newCall(sReq).execute().use { sResp ->
                            if (sResp.isSuccessful) {
                                val sBody = sResp.body?.string()
                                if (!sBody.isNullOrBlank()) {
                                    val root = JsonParser.parseString(sBody).asJsonObject
                                    val data = root.getAsJsonObject("data")?.getAsJsonArray("episodes")
                                    if (data != null) {
                                        for (epElem in data) {
                                            val epObj = epElem.asJsonObject
                                            val sNum = epObj.get("seasonNumber")?.asInt ?: 1
                                            val eNum = epObj.get("number")?.asInt
                                            val epName = cleanCandidateTitle(epObj.get("name")?.asString)
                                            var epImg = epObj.get("image")?.asString
                                            if (!epImg.isNullOrBlank()) {
                                                if (!epImg.startsWith("http://") && !epImg.startsWith("https://")) {
                                                    epImg = "https://artworks.thetvdb.com/" + epImg.removePrefix("/")
                                                }
                                                if (epImg.endsWith("_t.jpg")) {
                                                    epImg = epImg.replace(Regex("_t\\.jpg$"), ".jpg")
                                                } else if (epImg.contains("/_cache/")) {
                                                    epImg = epImg.replace("/_cache/", "/")
                                                }
                                            }
                                            if (eNum != null) {
                                                if (epName.isNotBlank() && !episodeMap.containsKey(Pair(sNum, eNum))) {
                                                    episodeMap[Pair(sNum, eNum)] = epName
                                                }
                                                if (!epImg.isNullOrBlank() && !episodeThumbMap.containsKey(Pair(sNum, eNum))) {
                                                    episodeThumbMap[Pair(sNum, eNum)] = epImg
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "TVDB full fetch skipped: ${e.message}")
            }
        }

        // 3. Kitsu: If Kitsu ID is available (anime fallback/supplement or primary if prioritized)
        val kitsuId = resultMeta.kitsuId ?: meta.kitsuId
        val isKitsuPriority = meta.dbPriority?.split(",")?.firstOrNull()?.trim()?.lowercase() == "kitsu"
        if (kitsuId != null && kitsuId > 0) {
            try {
                val animeUrl = "https://kitsu.io/api/edge/anime/$kitsuId"
                val req = Request.Builder().url(animeUrl).header("User-Agent", "NoxMedia/1.0").build()
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string()
                        if (!body.isNullOrBlank()) {
                            val root = JsonParser.parseString(body).asJsonObject
                            val dataObj = root.getAsJsonObject("data")
                            val attr = dataObj?.getAsJsonObject("attributes")
                            if (attr != null) {
                                val cTitle = attr.get("canonicalTitle")?.asString
                                val synopsis = attr.get("synopsis")?.asString
                                val startDate = attr.get("startDate")?.asString
                                val cleanYear = startDate?.split("-")?.firstOrNull()
                                val posterObj = attr.getAsJsonObject("posterImage")
                                val poster = posterObj?.get("large")?.asString ?: posterObj?.get("original")?.asString ?: posterObj?.get("medium")?.asString
                                val coverObj = attr.getAsJsonObject("coverImage")
                                val bg = coverObj?.get("original")?.asString ?: coverObj?.get("large")?.asString

                                resultMeta = resultMeta.copy(
                                    title = if (isKitsuPriority && !cTitle.isNullOrBlank()) cTitle else (resultMeta.title ?: cTitle),
                                    year = if (isKitsuPriority && !cleanYear.isNullOrBlank()) cleanYear else (resultMeta.year ?: cleanYear),
                                    overview = if (isKitsuPriority && !synopsis.isNullOrBlank()) synopsis else (if (resultMeta.overview.isNullOrBlank()) synopsis else resultMeta.overview),
                                    posterUrl = if (isKitsuPriority && !poster.isNullOrBlank()) poster else (resultMeta.posterUrl ?: poster),
                                    backdropUrl = if (isKitsuPriority && !bg.isNullOrBlank()) bg else (resultMeta.backdropUrl ?: bg),
                                    kitsuId = kitsuId
                                )
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "Kitsu anime detail fetch failed: ${e.message}")
            }

            try {
                val epUrl = "https://kitsu.io/api/edge/anime/$kitsuId/episodes?page[limit]=50"
                val epReq = Request.Builder().url(epUrl).header("User-Agent", "NoxMedia/1.0").build()
                httpClient.newCall(epReq).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string()
                        if (!body.isNullOrBlank()) {
                            val root = JsonParser.parseString(body).asJsonObject
                            val data = root.getAsJsonArray("data")
                            if (data != null) {
                                for (epElem in data) {
                                    val epObj = epElem.asJsonObject
                                    val epAttr = epObj.getAsJsonObject("attributes") ?: continue
                                    val epNum = epAttr.get("number")?.asInt ?: epAttr.get("relativeNumber")?.asInt
                                    val seasonNum = epAttr.get("seasonNumber")?.asInt ?: 1
                                    val titlesObj = epAttr.getAsJsonObject("titles")
                                    val epTitle = epAttr.get("canonicalTitle")?.asString
                                        ?: titlesObj?.get("en_us")?.asString
                                        ?: titlesObj?.get("en_jp")?.asString
                                        ?: titlesObj?.get("ja_jp")?.asString
                                    val thumbObj = epAttr.getAsJsonObject("thumbnail")
                                    val thumb = thumbObj?.get("original")?.asString
                                        ?: thumbObj?.get("large")?.asString
                                        ?: thumbObj?.get("medium")?.asString
                                    if (epNum != null) {
                                        if (!epTitle.isNullOrBlank() && (isKitsuPriority || !episodeMap.containsKey(Pair(seasonNum, epNum)))) {
                                            episodeMap[Pair(seasonNum, epNum)] = epTitle
                                        }
                                        if (!thumb.isNullOrBlank() && (isKitsuPriority || !episodeThumbMap.containsKey(Pair(seasonNum, epNum)))) {
                                            episodeThumbMap[Pair(seasonNum, epNum)] = thumb
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "Kitsu episode fetch failed: ${e.message}")
            }
        }

        // 4. Cinemeta / Metahub fallback: If IMDb ID is available
        val imdbId = resultMeta.imdbId ?: meta.imdbId
        if (!imdbId.isNullOrBlank() && imdbId.matches(Regex("(?i)^tt\\d+$"))) {
            try {
                val url = "https://v3-cinemeta.strem.io/meta/$cType/$imdbId.json"
                val req = Request.Builder().url(url).header("User-Agent", "NoxMedia/1.0").build()
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string()
                        if (!body.isNullOrBlank()) {
                            val root = JsonParser.parseString(body).asJsonObject
                            val metaObj = root.getAsJsonObject("meta")
                            if (metaObj != null) {
                                val name = metaObj.get("name")?.asString
                                val rawYear = metaObj.get("year")?.asString ?: metaObj.get("releaseInfo")?.asString
                                val cleanYear = Regex("(?:^|[^0-9])((?:19|20)\\d{2})(?:[^0-9]|$)").find(rawYear ?: "")?.groupValues?.get(1) ?: rawYear
                                val poster = metaObj.get("poster")?.asString
                                val bg = metaObj.get("background")?.asString
                                val desc = metaObj.get("description")?.asString
                                val mRating = metaObj.get("imdbRating")?.asString?.toDoubleOrNull() ?: metaObj.get("rating")?.asString?.toDoubleOrNull()

                                if (metaObj.has("videos")) {
                                    val vids = metaObj.getAsJsonArray("videos")
                                    for (v in vids) {
                                        val vo = v.asJsonObject
                                        val s = vo.get("season")?.asInt ?: 1
                                        val e = vo.get("episode")?.asInt ?: vo.get("number")?.asInt
                                        val epName = vo.get("name")?.asString ?: vo.get("title")?.asString
                                        val epThumb = vo.get("thumbnail")?.asString
                                        if (e != null) {
                                            if (!epName.isNullOrBlank() && !episodeMap.containsKey(Pair(s, e))) {
                                                episodeMap[Pair(s, e)] = epName
                                            }
                                            if (!epThumb.isNullOrBlank() && !episodeThumbMap.containsKey(Pair(s, e))) {
                                                episodeThumbMap[Pair(s, e)] = epThumb
                                            }
                                        }
                                    }
                                }

                                resultMeta = resultMeta.copy(
                                    title = resultMeta.title ?: name,
                                    year = resultMeta.year ?: cleanYear,
                                    overview = if (resultMeta.overview.isNullOrBlank()) desc else resultMeta.overview,
                                    posterUrl = resultMeta.posterUrl ?: poster,
                                    backdropUrl = resultMeta.backdropUrl ?: bg,
                                    imdbId = imdbId,
                                    rating = resultMeta.rating ?: mRating
                                )
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "Cinemeta full fetch failed: ${e.message}")
            }

            // Fill Metahub episode thumbnails for any episode still missing a thumbnail
            for ((key, _) in episodeMap) {
                if (!episodeThumbMap.containsKey(key)) {
                    episodeThumbMap[key] = "https://episodes.metahub.space/$imdbId/${key.first}/${key.second}/w780.jpg"
                }
            }
        }

        // Final sanitation on year: extract 4 digits if present
        val finalYear = Regex("(?:^|[^0-9])((?:19|20)\\d{2})(?:[^0-9]|$)").find(resultMeta.year ?: "")?.groupValues?.get(1) ?: resultMeta.year
        resultMeta = resultMeta.copy(year = finalYear)

        return FullMetadataResult(resultMeta, episodeMap, episodeThumbMap)
    }

    fun enrich(
        item: MediaItem,
        isAnimeChannel: Boolean = false,
        tmdbKey: String = "",
        tvdbKey: String = "",
        animePreference: String = "seasonal",
        animeProviderMode: String = AnimeMatchLogic.MODE_HYBRID
    ) {
        val queryTitle = sanitizeTitle(item.title)
        if (queryTitle.isBlank()) return

        // If item has season or episode, strictly enforce series type
        if (item.season != null || item.episode != null) {
            item.type = "series"
        }

        val cleanYear = Regex("(?:^|[^0-9])((?:19|20)\\d{2})(?:[^0-9]|$)").find(item.year ?: "")?.groupValues?.get(1)

        // Key-presence flags: a match found without a TMDB key must
        // not shadow the better match available after adding one.
        val keyFlags = "tmdb=${tmdbKey.isNotBlank()}:tvdb=${tvdbKey.isNotBlank()}"
        val cacheKey = "$queryTitle:${item.type}:${item.season}:${item.episode}:${cleanYear ?: ""}:${isAnimeChannel}:$animePreference:$animeProviderMode:$keyFlags"
        cache[cacheKey]?.let { cached ->
            applyMetadata(item, cached)
            return
        }
        negativeCache[cacheKey]?.let { ts ->
            if (System.currentTimeMillis() - ts < 7L * 24 * 3600 * 1000) return
            negativeCache.remove(cacheKey)
        }

        // Fast path for series: If show metadata is already cached, reuse it!
        // Show cache key includes cleanYear to prevent cross-show pollution (e.g. Kingdom 2012 Anime vs Kingdom 2007 British series)
        val showKey = "${queryTitle.lowercase()}:${item.type}:${cleanYear ?: ""}:$isAnimeChannel:$animePreference:$animeProviderMode:$keyFlags"
        if (item.type == "series") {
            showCache[showKey]?.let { cachedShow ->
                var epTitle: String? = null
                var epThumb: String? = null

                // 1. TMDB episode info (Priority 1)
                if (tmdbKey.isNotBlank() && item.season != null && item.episode != null && cachedShow.tmdbId != null) {
                    val tmdbEp = fetchTmdbEpisodeInfo(cachedShow.tmdbId, item.season, item.episode, tmdbKey)
                    if (!tmdbEp.title.isNullOrBlank()) epTitle = cleanCandidateTitle(tmdbEp.title)
                    if (!tmdbEp.thumbnailUrl.isNullOrBlank()) epThumb = tmdbEp.thumbnailUrl
                }

                // 2. TVDB episode info (Fallback 1)
                if ((epTitle.isNullOrBlank() || epThumb.isNullOrBlank()) && tvdbKey.isNotBlank() && item.season != null && item.episode != null && cachedShow.tvdbId != null) {
                    val tvdbEp = fetchTvdbEpisodeInfo(cachedShow.tvdbId, item.season, item.episode, tvdbKey)
                    if (tvdbEp != null) {
                        if (epTitle.isNullOrBlank() && !tvdbEp.title.isNullOrBlank()) epTitle = cleanCandidateTitle(tvdbEp.title)
                        if (epThumb.isNullOrBlank() && !tvdbEp.thumbnailUrl.isNullOrBlank()) epThumb = tvdbEp.thumbnailUrl
                    }
                }

                // 3. Kitsu episode info (for anime fallback)
                if ((epTitle.isNullOrBlank() || epThumb.isNullOrBlank()) && item.episode != null && cachedShow.kitsuId != null) {
                    val kitsuEp = fetchKitsuEpisodeInfo(cachedShow.kitsuId, item.episode)
                    if (epTitle.isNullOrBlank() && !kitsuEp.title.isNullOrBlank()) epTitle = cleanCandidateTitle(kitsuEp.title)
                    if (epThumb.isNullOrBlank() && !kitsuEp.thumbnailUrl.isNullOrBlank()) epThumb = kitsuEp.thumbnailUrl
                }

                // 4. Metahub fallback for episode thumbnail if IMDb ID exists
                if (epThumb.isNullOrBlank() && !cachedShow.imdbId.isNullOrBlank() && cachedShow.imdbId!!.startsWith("tt", ignoreCase = true) && item.episode != null) {
                    epThumb = "https://episodes.metahub.space/${cachedShow.imdbId}/${item.season ?: 1}/${item.episode}/w780.jpg"
                }

                val enriched = cachedShow.copy(
                    episodeTitle = epTitle ?: cachedShow.episodeTitle,
                    episodeThumbnailUrl = epThumb ?: cachedShow.episodeThumbnailUrl
                )
                cache[cacheKey] = enriched
                rememberPositive("c", cacheKey)
                applyMetadata(item, enriched)
                return
            }
        }

        var result: EnrichedMetadata? = null

        // Provider priority comes from AnimeMatchLogic so the
        // anime-only guard lives in exactly one place: AniList/Kitsu
        // only ever run for anime channels, never for live-action
        // series or movies. Later providers only fill fields the
        // earlier ones left missing.
        val order = AnimeMatchLogic.providerOrder(
            isAnimeChannel, animePreference, animeProviderMode
        )
        for (provider in order) {
            if (AnimeMatchLogic.isAnimeProvider(provider) &&
                !AnimeMatchLogic.animeProvidersAllowed(isAnimeChannel)
            ) {
                continue
            }
            val providerResult = when (provider) {
                AnimeMatchLogic.PROVIDER_TMDB ->
                    if (tmdbKey.isNotBlank()) {
                        tryTmdb(queryTitle, item.type, item.season, item.episode, tmdbKey, cleanYear)
                    } else null
                AnimeMatchLogic.PROVIDER_TVDB ->
                    if (tvdbKey.isNotBlank()) {
                        tryTvdb(queryTitle, item.type, tvdbKey, item.season, item.episode, cleanYear)
                    } else null
                AnimeMatchLogic.PROVIDER_ANILIST ->
                    tryAniList(queryTitle, cleanYear, item.type)
                AnimeMatchLogic.PROVIDER_KITSU ->
                    tryKitsu(queryTitle, item.episode, cleanYear, item.type)
                AnimeMatchLogic.PROVIDER_CINEMETA ->
                    if (result == null || result.imdbId.isNullOrBlank()) {
                        tryCinemeta(queryTitle, item.type)
                    } else null
                else -> null
            }
            if (providerResult != null) {
                result = if (result == null) providerResult
                    else mergeSupplement(result, providerResult)
            }
        }

        // Metahub fallback for episode thumbnail if IMDb ID exists
        if (result != null && result.episodeThumbnailUrl.isNullOrBlank() && !result.imdbId.isNullOrBlank() && result.imdbId!!.startsWith("tt", ignoreCase = true) && item.episode != null) {
            result = result.copy(
                episodeThumbnailUrl = "https://episodes.metahub.space/${result.imdbId}/${item.season ?: 1}/${item.episode}/w780.jpg"
            )
        }

        if (result != null) {
            cache[cacheKey] = result
            rememberPositive("c", cacheKey)
            if (item.type == "series") {
                showCache[showKey] = result
                rememberPositive("s", showKey)
            }
            applyMetadata(item, result)
        } else {
            negativeCache[cacheKey] = System.currentTimeMillis()
            entryTimes["n:$cacheKey"] = System.currentTimeMillis()
            scheduleDiskSave()
        }
    }

    /**
     * Fill only the fields [base] is missing from [supplement]. The
     * first provider that matched owns title/poster/overview; later
     * providers contribute IDs and episode data they know better.
     */
    private fun mergeSupplement(
        base: EnrichedMetadata,
        supplement: EnrichedMetadata
    ): EnrichedMetadata {
        return base.copy(
            title = base.title ?: supplement.title,
            type = base.type ?: supplement.type,
            year = base.year ?: supplement.year,
            overview = if (base.overview.isNullOrBlank() &&
                !isCjkText(supplement.overview)
            ) supplement.overview else base.overview,
            posterUrl = base.posterUrl ?: supplement.posterUrl,
            backdropUrl = base.backdropUrl ?: supplement.backdropUrl,
            episodeTitle = base.episodeTitle ?: supplement.episodeTitle,
            episodeThumbnailUrl = base.episodeThumbnailUrl
                ?: supplement.episodeThumbnailUrl,
            imdbId = base.imdbId ?: supplement.imdbId,
            tmdbId = base.tmdbId ?: supplement.tmdbId,
            tvdbId = base.tvdbId ?: supplement.tvdbId,
            kitsuId = base.kitsuId ?: supplement.kitsuId,
            anilistId = base.anilistId ?: supplement.anilistId,
            malId = base.malId ?: supplement.malId,
            runtimeMinutes = base.runtimeMinutes ?: supplement.runtimeMinutes,
            rating = base.rating ?: supplement.rating
        )
    }

    private fun applyMetadata(item: MediaItem, meta: EnrichedMetadata) {
        if (item.isManuallyMatched) {
            // Manual matches are never auto-overwritten: enrichment may
            // only fill fields the user left empty.
            if (item.posterUrl.isNullOrBlank() && !meta.posterUrl.isNullOrBlank()) {
                item.posterUrl = meta.posterUrl
            }
            if (item.backdropUrl.isNullOrBlank() && !meta.backdropUrl.isNullOrBlank()) {
                item.backdropUrl = meta.backdropUrl
            }
            if (item.overview.isNullOrBlank() && !meta.overview.isNullOrBlank()) {
                item.overview = meta.overview
            }
            if (item.episodeTitle.isNullOrBlank() && !meta.episodeTitle.isNullOrBlank()) {
                item.episodeTitle = cleanCandidateTitle(meta.episodeTitle)
            }
            if (item.episodeThumbnailUrl.isNullOrBlank() &&
                !meta.episodeThumbnailUrl.isNullOrBlank()
            ) {
                item.episodeThumbnailUrl = meta.episodeThumbnailUrl
            }
            if (item.imdbId.isNullOrBlank() && !meta.imdbId.isNullOrBlank()) {
                item.imdbId = meta.imdbId
            }
            if ((item.tmdbId ?: 0) <= 0 && (meta.tmdbId ?: 0) > 0) item.tmdbId = meta.tmdbId
            if ((item.tvdbId ?: 0) <= 0 && (meta.tvdbId ?: 0) > 0) item.tvdbId = meta.tvdbId
            if ((item.kitsuId ?: 0) <= 0 && (meta.kitsuId ?: 0) > 0) item.kitsuId = meta.kitsuId
            if ((item.anilistId ?: 0) <= 0 && (meta.anilistId ?: 0) > 0) item.anilistId = meta.anilistId
            if ((item.malId ?: 0) <= 0 && (meta.malId ?: 0) > 0) item.malId = meta.malId
            return
        }
        val cleanTitle = cleanCandidateTitle(meta.title)
        if (cleanTitle.isNotBlank()) item.title = cleanTitle
        if (item.season != null || item.episode != null) {
            item.type = "series"
        } else if (!meta.type.isNullOrBlank()) {
            item.type = meta.type
        }
        if (!meta.year.isNullOrBlank()) item.year = meta.year
        if (!meta.overview.isNullOrBlank()) {
            if (!isCjkText(meta.overview) || isCjkText(item.overview)) {
                item.overview = meta.overview
            }
        }
        if (!meta.posterUrl.isNullOrBlank()) item.posterUrl = meta.posterUrl
        if (!meta.backdropUrl.isNullOrBlank()) item.backdropUrl = meta.backdropUrl
        if (!meta.episodeTitle.isNullOrBlank()) item.episodeTitle = cleanCandidateTitle(meta.episodeTitle)
        if (!meta.episodeThumbnailUrl.isNullOrBlank()) item.episodeThumbnailUrl = meta.episodeThumbnailUrl
        if (!meta.imdbId.isNullOrBlank()) item.imdbId = meta.imdbId
        if (meta.tmdbId != null && meta.tmdbId > 0) item.tmdbId = meta.tmdbId
        if (meta.tvdbId != null && meta.tvdbId > 0) item.tvdbId = meta.tvdbId
        if (meta.kitsuId != null && meta.kitsuId > 0) item.kitsuId = meta.kitsuId
        if (meta.anilistId != null && meta.anilistId > 0) item.anilistId = meta.anilistId
        if (meta.malId != null && meta.malId > 0) item.malId = meta.malId
        if (item.durationSeconds <= 0 && meta.runtimeMinutes != null && meta.runtimeMinutes > 0) {
            item.durationSeconds = meta.runtimeMinutes * 60
        }
        if (meta.rating != null && meta.rating > 0.0) {
            item.rating = meta.rating
        }
    }

    fun resolveRuntimeSeconds(item: MediaItem): Int {
        if (item.type == "movie") {
            if (item.durationSeconds in 1800..21600) return item.durationSeconds
        } else {
            if (item.durationSeconds in 300..10800) return item.durationSeconds
        }

        val imdbId = item.imdbId
        if (!imdbId.isNullOrBlank()) {
            val cachedSec = runtimeCache[imdbId]
            if (cachedSec != null && cachedSec > 0) {
                item.durationSeconds = cachedSec
                return cachedSec
            }
        }
        return 0
    }

    private fun fetchTmdbEpisodeTitle(tmdbId: Int, season: Int, episode: Int, apiKey: String): String? {
        return fetchTmdbEpisodeInfo(tmdbId, season, episode, apiKey).title
    }

    private fun fetchTmdbEpisodeInfo(tmdbId: Int, season: Int, episode: Int, apiKey: String): EpisodeMetadata {
        return try {
            val epUrl = "https://api.themoviedb.org/3/tv/$tmdbId/season/$season/episode/$episode?api_key=$apiKey"
            val epReq = Request.Builder().url(epUrl).build()
            httpClient.newCall(epReq).execute().use { epResp ->
                if (epResp.isSuccessful) {
                    val epBody = epResp.body?.string()
                    if (!epBody.isNullOrBlank()) {
                        val epObj = JsonParser.parseString(epBody).asJsonObject
                        val epName = epObj.get("name")?.asString
                        val runtime = epObj.get("runtime")?.asInt
                        val stillPath = epObj.get("still_path")?.asString
                        val epThumb = if (!stillPath.isNullOrBlank()) "https://image.tmdb.org/t/p/w500$stillPath" else null
                        val epOverview = epObj.get("overview")?.asString
                        EpisodeMetadata(epName, epOverview, epThumb, runtime)
                    } else EpisodeMetadata()
                } else EpisodeMetadata()
            }
        } catch (_: Exception) {
            EpisodeMetadata()
        }
    }

    private fun fetchTvdbEpisodeInfo(tvdbId: Int, season: Int, episode: Int, apiKey: String): EpisodeMetadata? {
        val token = getTvdbAuthToken(apiKey) ?: return null
        return try {
            val url = "https://api4.thetvdb.com/v4/series/$tvdbId/episodes/default?season=$season&page=0"
            val req = Request.Builder()
                .url(url)
                .addHeader("Authorization", "Bearer $token")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                val root = JsonParser.parseString(body).asJsonObject
                val dataObj = root.getAsJsonObject("data") ?: return null
                val epList = dataObj.getAsJsonArray("episodes") ?: return null
                for (epElem in epList) {
                    val epObj = epElem.asJsonObject
                    val epNum = epObj.get("number")?.asInt
                    val sNum = epObj.get("seasonNumber")?.asInt ?: season
                    if (sNum == season && epNum == episode) {
                        val epName = epObj.get("name")?.asString
                        val epOverview = epObj.get("overview")?.asString
                        val epRuntime = epObj.get("runtime")?.asInt
                        var epImg = epObj.get("image")?.asString
                        if (!epImg.isNullOrBlank()) {
                            if (!epImg.startsWith("http://") && !epImg.startsWith("https://")) {
                                epImg = "https://artworks.thetvdb.com/" + epImg.removePrefix("/")
                            }
                            if (epImg.endsWith("_t.jpg")) {
                                epImg = epImg.replace(Regex("_t\\.jpg$"), ".jpg")
                            } else if (epImg.contains("/_cache/")) {
                                epImg = epImg.replace("/_cache/", "/")
                            }
                        }
                        return EpisodeMetadata(
                            title = epName,
                            overview = epOverview,
                            thumbnailUrl = epImg,
                            runtimeMinutes = epRuntime
                        )
                    }
                }
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchKitsuEpisodeInfo(kitsuId: Int, episode: Int): EpisodeMetadata {
        return try {
            val url = "https://kitsu.io/api/edge/episodes?filter[mediaId]=$kitsuId&filter[mediaType]=Anime&filter[number]=$episode"
            val req = Request.Builder().url(url).header("User-Agent", "NoxMedia/1.0").build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val body = resp.body?.string()
                    if (!body.isNullOrBlank()) {
                        val root = JsonParser.parseString(body).asJsonObject
                        val data = root.getAsJsonArray("data")
                        val epObj = data?.firstOrNull()?.asJsonObject
                        val attr = epObj?.getAsJsonObject("attributes")
                        if (attr != null) {
                            val canonical = attr.get("canonicalTitle")?.asString
                            val titles = attr.getAsJsonObject("titles")
                            val title = canonical
                                ?: titles?.get("en_us")?.asString
                                ?: titles?.get("en_jp")?.asString
                            val synopsis = attr.get("synopsis")?.asString
                            val thumbObj = attr.getAsJsonObject("thumbnail")
                            val thumb = thumbObj?.get("original")?.asString
                                ?: thumbObj?.get("large")?.asString
                                ?: thumbObj?.get("medium")?.asString
                            val length = attr.get("length")?.asInt
                            EpisodeMetadata(title, synopsis, thumb, length)
                        } else EpisodeMetadata()
                    } else EpisodeMetadata()
                } else EpisodeMetadata()
            }
        } catch (_: Exception) {
            EpisodeMetadata()
        }
    }


    // --- AniList API (Free GraphQL, anime specialist) ---
    // Anime-only: callers must gate this behind
    // AnimeMatchLogic.animeProvidersAllowed. The GraphQL query also
    // hard-filters type: ANIME plus anime formats, so a live-action
    // entry can never match even if called by mistake.
    private val anilistCache = ConcurrentHashMap<String, EnrichedMetadata>()
    private val anilistLock = Any()
    @Volatile private var anilistNextAllowedAt: Long = 0L

    private fun tryAniList(
        title: String,
        year: String? = null,
        itemType: String = "series",
        allowStrippedRetry: Boolean = true
    ): EnrichedMetadata? {
        val cacheKey = "${title.lowercase()}:$itemType:${year ?: ""}"
        anilistCache[cacheKey]?.let { return it }
        try {
            // AniList degraded rate limit is ~30/min; pace requests and
            // honour Retry-After instead of hammering into a ban.
            synchronized(anilistLock) {
                val waitMs = anilistNextAllowedAt - System.currentTimeMillis()
                if (waitMs > 0) {
                    try { Thread.sleep(minOf(waitMs, 10_000L)) } catch (_: Exception) {}
                }
                anilistNextAllowedAt = System.currentTimeMillis() + 2_100L
            }

            val formats = if (itemType == "movie") {
                "[MOVIE]"
            } else {
                "[TV, TV_SHORT, ONA, OVA, SPECIAL]"
            }
            val query = """
                query (${'$'}search: String) {
                  Page(page: 1, perPage: 10) {
                    media(search: ${'$'}search, type: ANIME, format_in: $formats, sort: SEARCH_MATCH) {
                      id
                      idMal
                      title { romaji english native }
                      synonyms
                      description(asHtml: false)
                      format
                      episodes
                      duration
                      averageScore
                      seasonYear
                      startDate { year }
                      coverImage { extraLarge large }
                      bannerImage
                    }
                  }
                }
            """.trimIndent()
            val payload = com.google.gson.JsonObject().apply {
                addProperty("query", query)
                add("variables", com.google.gson.JsonObject().apply {
                    addProperty("search", title)
                })
            }
            val body = payload.toString()
                .toRequestBody("application/json".toMediaType())
            val req = Request.Builder()
                .url("https://graphql.anilist.co")
                .header("User-Agent", "NoxMedia/1.0")
                .header("Accept", "application/json")
                .post(body)
                .build()

            httpClient.newCall(req).execute().use { resp ->
                if (resp.code == 429) {
                    val retryAfterSec = resp.header("Retry-After")
                        ?.toLongOrNull() ?: 60L
                    synchronized(anilistLock) {
                        anilistNextAllowedAt = System.currentTimeMillis() +
                            retryAfterSec * 1000L
                    }
                    Log.d(TAG, "AniList rate limited, retry after ${retryAfterSec}s")
                    return null
                }
                if (!resp.isSuccessful) return null
                val respBody = resp.body?.string() ?: return null
                val root = JsonParser.parseString(respBody).asJsonObject
                val media = root.getAsJsonObject("data")
                    ?.getAsJsonObject("Page")
                    ?.getAsJsonArray("media") ?: return null
                if (media.size() == 0) return null

                val queryYear = year?.toIntOrNull()
                var bestCandidate: EnrichedMetadata? = null
                var bestScore = 0.0

                for (i in 0 until media.size()) {
                    val obj = media[i].asJsonObject
                    val anilistId = obj.get("id")?.takeIf { !it.isJsonNull }?.asInt
                        ?: continue
                    val malId = obj.get("idMal")?.takeIf { !it.isJsonNull }?.asInt
                    val titleObj = obj.getAsJsonObject("title")
                    val candidateTitles = mutableListOf<String>()
                    for (key in listOf("english", "romaji", "native")) {
                        titleObj?.get(key)?.takeIf { !it.isJsonNull }?.asString
                            ?.takeIf { it.isNotBlank() }
                            ?.let { candidateTitles.add(it) }
                    }
                    obj.getAsJsonArray("synonyms")?.forEach { elem ->
                        if (!elem.isJsonNull) {
                            elem.asString?.takeIf { it.isNotBlank() }
                                ?.let { candidateTitles.add(it) }
                        }
                    }
                    if (candidateTitles.isEmpty()) continue

                    val candidateYear = obj.get("seasonYear")
                        ?.takeIf { !it.isJsonNull }?.asInt
                        ?: obj.getAsJsonObject("startDate")?.get("year")
                            ?.takeIf { !it.isJsonNull }?.asInt
                    val format = obj.get("format")
                        ?.takeIf { !it.isJsonNull }?.asString
                    val episodeCount = obj.get("episodes")
                        ?.takeIf { !it.isJsonNull }?.asInt

                    var matchScore = 0.0
                    for (candidateTitle in candidateTitles) {
                        val base = maxOf(
                            calculateSimilarity(title, candidateTitle),
                            calculateSimilarity(
                                AnimeMatchLogic.stripSeasonSuffix(title),
                                AnimeMatchLogic.stripSeasonSuffix(candidateTitle)
                            )
                        )
                        val adjusted = base + AnimeMatchLogic.candidateAdjustment(
                            queryTitle = title,
                            candidateTitle = candidateTitle,
                            queryYear = queryYear,
                            candidateYear = candidateYear,
                            itemType = itemType,
                            candidateFormat = format,
                            episode = null,
                            candidateEpisodeCount = episodeCount
                        )
                        if (adjusted > matchScore) matchScore = adjusted
                    }

                    if (matchScore > bestScore) {
                        bestScore = matchScore
                        val coverObj = obj.getAsJsonObject("coverImage")
                        val posterUrl = coverObj?.get("extraLarge")
                            ?.takeIf { !it.isJsonNull }?.asString
                            ?: coverObj?.get("large")
                                ?.takeIf { !it.isJsonNull }?.asString
                        val description = obj.get("description")
                            ?.takeIf { !it.isJsonNull }?.asString
                            ?.replace(Regex("<[^>]+>"), " ")
                            ?.replace(Regex("\\s+"), " ")
                            ?.trim()
                        bestCandidate = EnrichedMetadata(
                            title = candidateTitles.first(),
                            type = if (format == "MOVIE") "movie" else "series",
                            year = candidateYear?.toString(),
                            overview = description,
                            posterUrl = posterUrl,
                            backdropUrl = obj.get("bannerImage")
                                ?.takeIf { !it.isJsonNull }?.asString,
                            anilistId = anilistId,
                            malId = malId,
                            runtimeMinutes = obj.get("duration")
                                ?.takeIf { !it.isJsonNull }?.asInt,
                            rating = obj.get("averageScore")
                                ?.takeIf { !it.isJsonNull }?.asDouble
                                ?.div(10.0)
                        )
                    }
                }

                if (bestScore >= 0.60 && bestCandidate != null) {
                    // Fill the Kitsu ID from the mapping graph so
                    // Stremio/Jellyfin kitsu: compatibility is kept.
                    val matchedAnilistId = bestCandidate.anilistId
                    val withKitsu = if (matchedAnilistId != null) {
                        val kitsuId = fetchKitsuIdByExternal(
                            "anilist/anime", matchedAnilistId
                        ) ?: bestCandidate.malId?.let {
                            fetchKitsuIdByExternal("myanimelist/anime", it)
                        }
                        if (kitsuId != null) {
                            bestCandidate.copy(kitsuId = kitsuId)
                        } else bestCandidate
                    } else bestCandidate
                    anilistCache[cacheKey] = withKitsu
                    return withKitsu
                }
                if (allowStrippedRetry) {
                    val stripped = AnimeMatchLogic.stripSeasonSuffix(title)
                    if (stripped.isNotBlank() &&
                        !stripped.equals(title, ignoreCase = true)
                    ) {
                        return tryAniList(stripped, year, itemType, false)
                    }
                }
                return null
            }
        } catch (e: Exception) {
            Log.d(TAG, "AniList lookup skipped: ${e.message}")
            return null
        }
    }

    /**
     * Cross-IDs for a Kitsu anime from its mapping graph:
     * Pair(anilistId, malId), either may be null.
     */
    fun fetchKitsuCrossIds(kitsuId: Int): Pair<Int?, Int?>? {
        return try {
            val url = "https://kitsu.io/api/edge/anime/$kitsuId/mappings"
            val req = Request.Builder().url(url)
                .header("User-Agent", "NoxMedia/1.0").build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                val data = JsonParser.parseString(body).asJsonObject
                    .getAsJsonArray("data") ?: return null
                var anilistId: Int? = null
                var malId: Int? = null
                for (elem in data) {
                    val attr = elem.asJsonObject
                        .getAsJsonObject("attributes") ?: continue
                    val site = attr.get("externalSite")
                        ?.takeIf { !it.isJsonNull }?.asString ?: continue
                    val externalId = attr.get("externalId")
                        ?.takeIf { !it.isJsonNull }?.asString
                        ?.substringAfterLast("/")?.toIntOrNull() ?: continue
                    when (site) {
                        "anilist/anime", "anilist" -> anilistId = externalId
                        "myanimelist/anime" -> malId = externalId
                    }
                }
                if (anilistId == null && malId == null) null
                else Pair(anilistId, malId)
            }
        } catch (e: Exception) {
            Log.d(TAG, "Kitsu mappings skipped: ${e.message}")
            null
        }
    }

    /**
     * Reverse mapping lookup: external ID (AniList/MAL) -> Kitsu ID.
     */
    fun fetchKitsuIdByExternal(externalSite: String, externalId: Int): Int? {
        return try {
            val site = URLEncoder.encode(externalSite, "UTF-8")
            val url = "https://kitsu.io/api/edge/mappings" +
                "?filter[externalSite]=$site" +
                "&filter[externalId]=$externalId&include=item"
            val req = Request.Builder().url(url)
                .header("User-Agent", "NoxMedia/1.0").build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                val root = JsonParser.parseString(body).asJsonObject
                val included = root.getAsJsonArray("included")
                if (included != null) {
                    for (elem in included) {
                        val obj = elem.asJsonObject
                        if (obj.get("type")?.asString == "anime") {
                            return obj.get("id")?.asString?.toIntOrNull()
                        }
                    }
                }
                val data = root.getAsJsonArray("data")
                val first = data?.firstOrNull()?.asJsonObject
                first?.getAsJsonObject("relationships")
                    ?.getAsJsonObject("item")
                    ?.getAsJsonObject("data")
                    ?.get("id")?.asString?.toIntOrNull()
            }
        } catch (e: Exception) {
            Log.d(TAG, "Kitsu reverse mapping skipped: ${e.message}")
            null
        }
    }

    /**
     * Resolve whichever anime cross-IDs are missing for one title.
     * Returns Triple(kitsuId, anilistId, malId) with existing values
     * preserved. Anime-only: callers must gate with
     * [AnimeMatchLogic.shouldBackfillAnimeIds].
     */
    fun resolveAnimeCrossIds(
        kitsuId: Int?,
        anilistId: Int?,
        malId: Int?
    ): Triple<Int?, Int?, Int?> {
        var kitsu = kitsuId?.takeIf { it > 0 }
        var anilist = anilistId?.takeIf { it > 0 }
        var mal = malId?.takeIf { it > 0 }
        if (kitsu != null && (anilist == null || mal == null)) {
            fetchKitsuCrossIds(kitsu)?.let { (a, m) ->
                if (anilist == null) anilist = a
                if (mal == null) mal = m
            }
        }
        if (kitsu == null && anilist != null) {
            kitsu = fetchKitsuIdByExternal("anilist/anime", anilist)
        }
        if (kitsu == null && mal != null) {
            kitsu = fetchKitsuIdByExternal("myanimelist/anime", mal)
        }
        if (kitsu != null && (anilist == null || mal == null)) {
            fetchKitsuCrossIds(kitsu)?.let { (a, m) ->
                if (anilist == null) anilist = a
                if (mal == null) mal = m
            }
        }
        return Triple(kitsu, anilist, mal)
    }

    // --- Kitsu API (Free, Anime Specialist) ---
    // Anime-only: callers must gate this behind
    // AnimeMatchLogic.animeProvidersAllowed. Never call for
    // live-action content.
    private fun tryKitsu(
        title: String,
        episode: Int? = null,
        year: String? = null,
        itemType: String = "series",
        allowStrippedRetry: Boolean = true
    ): EnrichedMetadata? {
        try {
            val enc = URLEncoder.encode(title, "UTF-8")
            val url = "https://kitsu.io/api/edge/anime?filter[text]=$enc&page[limit]=10"
            val req = Request.Builder().url(url).header("User-Agent", "NoxMedia/1.0").build()

            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                val root = JsonParser.parseString(body).asJsonObject
                val data = root.getAsJsonArray("data") ?: return null
                if (data.size() == 0) return null

                val queryYear = year?.toIntOrNull()
                var bestCandidate: EnrichedMetadata? = null
                var bestScore = 0.0

                for (i in 0 until minOf(data.size(), 10)) {
                    val itemObj = data[i].asJsonObject
                    val kitsuId = itemObj.get("id")?.asString?.toIntOrNull()
                    val attr = itemObj.getAsJsonObject("attributes") ?: continue

                    val canonicalTitle = attr.get("canonicalTitle")?.asString ?: ""
                    val candidateTitles = mutableListOf(canonicalTitle)
                    val titlesObj = attr.getAsJsonObject("titles")
                    if (titlesObj != null) {
                        for (key in listOf("en", "en_jp", "en_us", "ja_jp")) {
                            titlesObj.get(key)?.takeIf { !it.isJsonNull }?.asString
                                ?.takeIf { it.isNotBlank() }
                                ?.let { candidateTitles.add(it) }
                        }
                    }
                    attr.getAsJsonArray("abbreviatedTitles")?.forEach { elem ->
                        if (!elem.isJsonNull) {
                            elem.asString?.takeIf { it.isNotBlank() }
                                ?.let { candidateTitles.add(it) }
                        }
                    }

                    val startDate = attr.get("startDate")?.takeIf { !it.isJsonNull }?.asString
                    val candidateYear = startDate?.split("-")?.firstOrNull()
                    val subtype = attr.get("subtype")?.takeIf { !it.isJsonNull }?.asString
                    val episodeCount = attr.get("episodeCount")
                        ?.takeIf { !it.isJsonNull }?.asInt

                    var matchScore = 0.0
                    for (candidateTitle in candidateTitles) {
                        val base = maxOf(
                            calculateSimilarity(title, candidateTitle),
                            calculateSimilarity(
                                AnimeMatchLogic.stripSeasonSuffix(title),
                                AnimeMatchLogic.stripSeasonSuffix(candidateTitle)
                            )
                        )
                        val adjusted = base + AnimeMatchLogic.candidateAdjustment(
                            queryTitle = title,
                            candidateTitle = candidateTitle,
                            queryYear = queryYear,
                            candidateYear = candidateYear?.toIntOrNull(),
                            itemType = itemType,
                            candidateFormat = subtype,
                            episode = episode,
                            candidateEpisodeCount = episodeCount
                        )
                        if (adjusted > matchScore) matchScore = adjusted
                    }

                    if (matchScore > bestScore) {
                        bestScore = matchScore
                        val synopsis = attr.get("synopsis")?.takeIf { !it.isJsonNull }?.asString

                        val posterObj = attr.getAsJsonObject("posterImage")
                        val posterUrl = posterObj?.get("large")?.asString ?: posterObj?.get("original")?.asString ?: posterObj?.get("medium")?.asString

                        val coverObj = attr.getAsJsonObject("coverImage")
                        val backdropUrl = coverObj?.get("original")?.asString ?: coverObj?.get("large")?.asString

                        val rating = attr.get("averageRating")
                            ?.takeIf { !it.isJsonNull }?.asString?.toDoubleOrNull()
                            ?.div(10.0)

                        var epTitle: String? = null
                        var epThumb: String? = null
                        var epRuntime: Int? = null
                        if (kitsuId != null && episode != null) {
                            val epInfo = fetchKitsuEpisodeInfo(kitsuId, episode)
                            epTitle = epInfo.title
                            epThumb = epInfo.thumbnailUrl
                            epRuntime = epInfo.runtimeMinutes
                        }

                        bestCandidate = EnrichedMetadata(
                            title = canonicalTitle,
                            type = if (subtype.equals("movie", true)) "movie" else "series",
                            year = candidateYear,
                            overview = synopsis,
                            posterUrl = posterUrl,
                            backdropUrl = backdropUrl,
                            episodeTitle = epTitle,
                            episodeThumbnailUrl = epThumb,
                            kitsuId = kitsuId,
                            runtimeMinutes = epRuntime,
                            rating = rating
                        )
                    }
                }

                if (bestScore >= 0.60 && bestCandidate != null) {
                    val matchedKitsuId = bestCandidate.kitsuId
                    if (matchedKitsuId != null && matchedKitsuId > 0) {
                        val crossIds = fetchKitsuCrossIds(matchedKitsuId)
                        if (crossIds != null) {
                            return bestCandidate.copy(
                                anilistId = crossIds.first,
                                malId = crossIds.second
                            )
                        }
                    }
                    return bestCandidate
                }
                // Season/part suffixes often poison the search itself;
                // retry once with the stripped base title.
                if (allowStrippedRetry) {
                    val stripped = AnimeMatchLogic.stripSeasonSuffix(title)
                    if (stripped.isNotBlank() &&
                        !stripped.equals(title, ignoreCase = true)
                    ) {
                        return tryKitsu(stripped, episode, year, itemType, false)
                    }
                }
                return null
            }
        } catch (e: Exception) {
            Log.d(TAG, "Kitsu lookup skipped: ${e.message}")
            return null
        }
    }

    // --- TheTVDB (TVDB v4) API ---
    private var tvdbToken: String? = null
    private var tvdbTokenExpiry: Long = 0L

    private fun getTvdbAuthToken(apiKey: String): String? {
        val now = System.currentTimeMillis()
        if (!tvdbToken.isNullOrBlank() && now < tvdbTokenExpiry) {
            return tvdbToken
        }
        try {
            val jsonBody = """{"apikey":"$apiKey"}"""
            val body = jsonBody.toRequestBody("application/json".toMediaType())
            val req = Request.Builder()
                .url("https://api4.thetvdb.com/v4/login")
                .post(body)
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val respStr = resp.body?.string()
                    if (!respStr.isNullOrBlank()) {
                        val root = JsonParser.parseString(respStr).asJsonObject
                        val token = root.getAsJsonObject("data")?.get("token")?.asString
                        if (!token.isNullOrBlank()) {
                            tvdbToken = token
                            tvdbTokenExpiry = now + 24 * 3600 * 1000L
                            return token
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "TVDB login failed: ${e.message}")
        }
        return null
    }

    private fun fetchTvdbEnglishTranslation(type: String, tvdbId: Int, apiKey: String): Pair<String?, String?> {
        val token = getTvdbAuthToken(apiKey) ?: return Pair(null, null)
        return try {
            val endpoint = if (type == "movie") "movies" else "series"
            val url = "https://api4.thetvdb.com/v4/$endpoint/$tvdbId/translations/eng"
            val req = Request.Builder()
                .url(url)
                .addHeader("Authorization", "Bearer $token")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return Pair(null, null)
                val body = resp.body?.string() ?: return Pair(null, null)
                val root = JsonParser.parseString(body).asJsonObject
                val data = root.getAsJsonObject("data") ?: return Pair(null, null)
                val engName = data.get("name")?.asString
                val engOverview = data.get("overview")?.asString
                Pair(engName, engOverview)
            }
        } catch (_: Exception) {
            Pair(null, null)
        }
    }

    private fun tryTvdb(
        title: String,
        type: String,
        apiKey: String,
        season: Int? = null,
        episode: Int? = null,
        year: String? = null
    ): EnrichedMetadata? {
        val token = getTvdbAuthToken(apiKey) ?: return null
        try {
            val enc = URLEncoder.encode(title, "UTF-8")
            val targetType = if (type == "movie") "movie" else "series"
            val cleanYear = Regex("(?:^|[^0-9])((?:19|20)\\d{2})(?:[^0-9]|$)").find(year ?: "")?.groupValues?.get(1)
            var url = "https://api4.thetvdb.com/v4/search?query=$enc&type=$targetType"
            if (!cleanYear.isNullOrBlank()) {
                url += "&year=$cleanYear"
            }
            val req = Request.Builder()
                .url(url)
                .addHeader("Authorization", "Bearer $token")
                .build()

            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                val root = JsonParser.parseString(body).asJsonObject
                val data = root.getAsJsonArray("data") ?: return null
                if (data.size() == 0) return null

                var bestCandidate: EnrichedMetadata? = null
                var bestScore = 0.0

                for (i in 0 until minOf(data.size(), 8)) {
                    val cand = data[i].asJsonObject
                    var name = cand.get("name")?.asString ?: continue
                    var score = calculateSimilarity(title, name)
                    val candYear = cand.get("year")?.asString
                    if (!cleanYear.isNullOrBlank() && !candYear.isNullOrBlank()) {
                        if (candYear == cleanYear) {
                            score += 0.35
                        } else {
                            val cY = candYear.toIntOrNull()
                            val tY = cleanYear.toIntOrNull()
                            if (cY != null && tY != null && kotlin.math.abs(cY - tY) > 1) {
                                score -= 0.35
                            }
                        }
                    }

                    if (score > bestScore) {
                        bestScore = score
                        var overview = cand.get("overview")?.asString
                        val rawImg = cand.get("image_url")?.asString ?: cand.get("thumbnail")?.asString
                        val imageUrl = if (!rawImg.isNullOrBlank()) {
                            var fixed = if (!rawImg.startsWith("http://") && !rawImg.startsWith("https://")) {
                                "https://artworks.thetvdb.com/" + rawImg.removePrefix("/")
                            } else {
                                rawImg
                            }
                            if (fixed.endsWith("_t.jpg")) {
                                fixed = fixed.replace(Regex("_t\\.jpg$"), ".jpg")
                            } else if (fixed.contains("/_cache/")) {
                                fixed = fixed.replace("/_cache/", "/")
                            }
                            fixed
                        } else null

                        val tvdbId = cand.get("tvdb_id")?.asString?.toIntOrNull()
                            ?: cand.get("id")?.asString?.removePrefix("series-")?.toIntOrNull()

                        // If name or overview contains CJK text, fetch English translation
                        if (tvdbId != null && (isCjkText(name) || isCjkText(overview))) {
                            val (engName, engOverview) = fetchTvdbEnglishTranslation(targetType, tvdbId, apiKey)
                            if (!engName.isNullOrBlank()) name = engName
                            if (!engOverview.isNullOrBlank()) overview = engOverview
                        }

                        name = cleanCandidateTitle(name)
                        if (isCjkText(overview)) overview = null

                        var epTitle: String? = null
                        var epThumb: String? = null
                        var epRuntime: Int? = null
                        if (type == "series" && season != null && episode != null && tvdbId != null) {
                            val epInfo = fetchTvdbEpisodeInfo(tvdbId, season, episode, apiKey)
                            if (epInfo != null) {
                                epTitle = cleanCandidateTitle(epInfo.title)
                                epThumb = epInfo.thumbnailUrl
                                epRuntime = epInfo.runtimeMinutes
                            }
                        }

                        bestCandidate = EnrichedMetadata(
                            title = name,
                            year = candYear,
                            overview = overview,
                            posterUrl = imageUrl,
                            backdropUrl = null,
                            episodeTitle = epTitle,
                            episodeThumbnailUrl = epThumb,
                            tvdbId = tvdbId,
                            runtimeMinutes = epRuntime
                        )
                    }
                }

                if (bestScore >= 0.60) {
                    return bestCandidate
                }
                return null
            }
        } catch (e: Exception) {
            Log.d(TAG, "TVDB lookup skipped: ${e.message}")
            return null
        }
    }

    // --- TMDB API ---
    private fun tryTmdb(
        title: String,
        type: String,
        season: Int?,
        episode: Int?,
        apiKey: String,
        year: String? = null
    ): EnrichedMetadata? {
        val direct = searchTmdbInternal(title, type, season, episode, apiKey, year)
        if (direct != null) return direct

        // Cross-type fallback: if movie was requested, try series, and vice-versa
        val altType = if (type == "movie") "series" else "movie"
        val altRes = searchTmdbInternal(title, altType, season, episode, apiKey, year)
        if (altRes != null) return altRes

        // Strip trailing year (e.g. "Bleach 2004" -> "Bleach")
        val noYear = title.replace(Regex("\\s+(19|20)\\d{2}$"), "").trim()
        if (noYear.isNotBlank() && noYear != title) {
            val noYearRes = searchTmdbInternal(noYear, type, season, episode, apiKey, year)
                ?: searchTmdbInternal(noYear, altType, season, episode, apiKey, year)
            if (noYearRes != null) return noYearRes
        }

        return null
    }

    private fun searchTmdbInternal(
        title: String,
        type: String,
        season: Int?,
        episode: Int?,
        apiKey: String,
        year: String? = null
    ): EnrichedMetadata? {
        val cleanYear = Regex("(?:^|[^0-9])((?:19|20)\\d{2})(?:[^0-9]|$)").find(year ?: "")?.groupValues?.get(1)
        val resWithYear = queryTmdb(title, type, season, episode, apiKey, cleanYear)
        if (resWithYear != null) return resWithYear
        if (!cleanYear.isNullOrBlank()) {
            // Fallback without year constraint in case release year differs slightly on TMDB
            return queryTmdb(title, type, season, episode, apiKey, null)
        }
        return null
    }

    private fun queryTmdb(
        title: String,
        type: String,
        season: Int?,
        episode: Int?,
        apiKey: String,
        cleanYear: String?
    ): EnrichedMetadata? {
        try {
            val enc = URLEncoder.encode(title, "UTF-8")
            val endpoint = if (type == "movie") "search/movie" else "search/tv"
            var url = "https://api.themoviedb.org/3/$endpoint?api_key=$apiKey&query=$enc&language=en-US&include_adult=false"
            if (!cleanYear.isNullOrBlank()) {
                if (type == "movie") {
                    url += "&primary_release_year=$cleanYear"
                } else {
                    url += "&first_air_date_year=$cleanYear"
                }
            }
            val req = Request.Builder().url(url).build()

            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                val root = JsonParser.parseString(body).asJsonObject
                val results = root.getAsJsonArray("results") ?: return null
                if (results.size() == 0) return null

                var bestCandidate: EnrichedMetadata? = null
                var bestScore = 0.0

                for (i in 0 until minOf(results.size(), 8)) {
                    val cand = results[i].asJsonObject
                    var officialTitle = if (type == "movie") cand.get("title")?.asString else cand.get("name")?.asString
                    if (officialTitle.isNullOrBlank()) continue

                    var score = calculateSimilarity(title, officialTitle)
                    val releaseDate = if (type == "movie") cand.get("release_date")?.asString else cand.get("first_air_date")?.asString
                    val candYear = releaseDate?.split("-")?.firstOrNull()

                    if (!cleanYear.isNullOrBlank() && !candYear.isNullOrBlank()) {
                        if (candYear == cleanYear) {
                            score += 0.35
                        } else {
                            val cY = candYear.toIntOrNull()
                            val tY = cleanYear.toIntOrNull()
                            if (cY != null && tY != null && kotlin.math.abs(cY - tY) > 1) {
                                score -= 0.35
                            }
                        }
                    }

                    if (score > bestScore) {
                        bestScore = score
                        val tmdbId = cand.get("id").asInt
                        var overview = cand.get("overview")?.asString
                        if (isCjkText(overview)) overview = null

                        val posterPath = cand.get("poster_path")?.asString
                        val backdropPath = cand.get("backdrop_path")?.asString

                        val posterUrl = if (!posterPath.isNullOrBlank()) "https://image.tmdb.org/t/p/w780$posterPath" else null
                        val backdropUrl = if (!backdropPath.isNullOrBlank()) "https://image.tmdb.org/t/p/original$backdropPath" else null

                        officialTitle = cleanCandidateTitle(officialTitle)

                        var epTitle: String? = null
                        var epThumb: String? = null
                        var epRuntime: Int? = null
                        if (type == "series" && season != null && episode != null) {
                            val epInfo = fetchTmdbEpisodeInfo(tmdbId, season, episode, apiKey)
                            epTitle = cleanCandidateTitle(epInfo.title)
                            epThumb = epInfo.thumbnailUrl
                            epRuntime = epInfo.runtimeMinutes
                        }

                        // Resolve IMDb ID from TMDB external_ids
                        var tmdbImdbId: String? = null
                        try {
                            val extEndpoint = if (type == "movie") "movie" else "tv"
                            val extUrl = "https://api.themoviedb.org/3/$extEndpoint/$tmdbId/external_ids?api_key=$apiKey"
                            val extReq = Request.Builder().url(extUrl).build()
                            httpClient.newCall(extReq).execute().use { extResp ->
                                if (extResp.isSuccessful) {
                                    val extBody = extResp.body?.string()
                                    if (!extBody.isNullOrBlank()) {
                                        val extObj = JsonParser.parseString(extBody).asJsonObject
                                        tmdbImdbId = extObj.get("imdb_id")?.asString
                                    }
                                }
                            }
                        } catch (_: Exception) {}

                        val candRating = try { cand.get("vote_average")?.asDouble } catch (_: Exception) { null }

                        bestCandidate = EnrichedMetadata(
                            title = officialTitle,
                            year = candYear,
                            overview = overview,
                            posterUrl = posterUrl,
                            backdropUrl = backdropUrl,
                            episodeTitle = epTitle,
                            episodeThumbnailUrl = epThumb,
                            tmdbId = tmdbId,
                            imdbId = tmdbImdbId,
                            runtimeMinutes = epRuntime,
                            rating = candRating
                        )
                    }
                }

                if (bestScore >= 0.60) {
                    return bestCandidate
                }
                return null
            }
        } catch (e: Exception) {
            Log.d(TAG, "TMDB lookup skipped: ${e.message}")
            return null
        }
    }

    // --- Cinemeta Free API (Stremio Official) ---
    private fun tryCinemeta(title: String, type: String): EnrichedMetadata? {
        val direct = searchCinemetaInternal(title, type)
        if (direct != null) return direct

        // For series, fallback without year (e.g. "Bleach 2004" -> "Bleach")
        if (type == "series") {
            val noYear = title.replace(Regex("\\s+(19|20)\\d{2}$"), "").trim()
            if (noYear.isNotBlank() && noYear != title) {
                val noYearRes = searchCinemetaInternal(noYear, type)
                if (noYearRes != null) return noYearRes
            }
        }

        // Cross-type fallback: if movie was requested, try series, and vice-versa
        val altType = if (type == "movie") "series" else "movie"
        val altRes = searchCinemetaInternal(title, altType)
        if (altRes != null) return altRes

        val words = title.split(" ").filter { it.isNotBlank() }
        if (words.size > 2) {
            val shortened = words.take(3).joinToString(" ")
            val shortRes = searchCinemetaInternal(shortened, type)
            if (shortRes != null) return shortRes
        }
        return null
    }

    private fun searchCinemetaInternal(title: String, type: String): EnrichedMetadata? {
        try {
            val enc = URLEncoder.encode(title, "UTF-8")
            val cType = if (type == "movie") "movie" else "series"
            val url = "https://v3-cinemeta.strem.io/catalog/$cType/top/search=$enc.json"
            val req = Request.Builder().url(url).header("User-Agent", "NoxMedia/1.0").build()

            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                val root = JsonParser.parseString(body).asJsonObject
                val metas = root.getAsJsonArray("metas") ?: return null
                if (metas.size() == 0) return null

                var bestCandidate: EnrichedMetadata? = null
                var bestScore = 0.0

                val checkCount = minOf(metas.size(), 8)
                for (i in 0 until checkCount) {
                    val obj = metas[i].asJsonObject
                    val name = obj.get("name")?.asString ?: continue
                    val score = calculateSimilarity(title, name)
                    if (score > bestScore) {
                        bestScore = score
                        val rawYear = obj.get("year")?.asString ?: obj.get("releaseInfo")?.asString
                        val year = Regex("(?:^|[^0-9])((?:19|20)\\d{2})(?:[^0-9]|$)").find(rawYear ?: "")?.groupValues?.get(1) ?: rawYear
                        val poster = obj.get("poster")?.asString
                        val background = obj.get("background")?.asString
                        val desc = obj.get("description")?.asString
                        val imdbId = obj.get("imdb_id")?.asString ?: obj.get("id")?.asString
                        val candRating = obj.get("imdbRating")?.asString?.toDoubleOrNull() ?: obj.get("rating")?.asString?.toDoubleOrNull()

                        bestCandidate = EnrichedMetadata(
                            title = name,
                            year = year,
                            overview = desc,
                            posterUrl = poster,
                            backdropUrl = background,
                            imdbId = imdbId,
                            rating = candRating
                        )
                    }
                }

                // Enforce minimum similarity threshold to reject loose/wrong matches (e.g. "08" -> "08/15")
                if (bestScore >= 0.60 && bestCandidate != null) {
                    val candImdb = bestCandidate.imdbId
                    if (!candImdb.isNullOrBlank()) {
                        try {
                            val metaUrl = "https://v3-cinemeta.strem.io/meta/$cType/$candImdb.json"
                            val mReq = Request.Builder().url(metaUrl).header("User-Agent", "NoxMedia/1.0").build()
                            httpClient.newCall(mReq).execute().use { mResp ->
                                if (mResp.isSuccessful) {
                                    val mBody = mResp.body?.string()
                                    if (!mBody.isNullOrBlank()) {
                                        val mRoot = JsonParser.parseString(mBody).asJsonObject
                                        val mObj = mRoot.getAsJsonObject("meta")
                                        val mRt = mObj?.get("runtime")?.asString
                                        if (!mRt.isNullOrBlank()) {
                                            val mins = Regex("(\\d+)").find(mRt)?.groupValues?.get(1)?.toIntOrNull()
                                            if (mins != null && mins > 0) {
                                                runtimeCache[candImdb] = mins * 60
                                                bestCandidate = bestCandidate.copy(runtimeMinutes = mins)
                                            }
                                        }
                                        val detailRating = mObj?.get("imdbRating")?.asString?.toDoubleOrNull() ?: mObj?.get("rating")?.asString?.toDoubleOrNull()
                                        if (detailRating != null && detailRating > 0.0) {
                                            bestCandidate = bestCandidate.copy(rating = detailRating)
                                        }
                                    }
                                }
                            }
                        } catch (_: Exception) {}
                    }
                    return bestCandidate
                }
                return null
            }
        } catch (e: Exception) {
            Log.d(TAG, "Cinemeta lookup skipped: ${e.message}")
            return null
        }
    }

    fun searchCandidates(
        query: String,
        type: String,
        tmdbKey: String = ""
    ): List<EnrichedMetadata> {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) return emptyList()

        val results = mutableListOf<EnrichedMetadata>()
        val seenImdb = mutableSetOf<String>()
        val seenTmdb = mutableSetOf<Int>()
        val seenKitsu = mutableSetOf<Int>()
        val seenTitleYear = mutableSetOf<String>()
        val isAnime = (type.lowercase() == "anime")
        val cType = if (type == "movie") "movie" else "series"

        // 1. Direct ID Detection (IMDb ID, TMDB ID / URL, or Kitsu ID / URL)
        val imdbMatch = Regex("(?i)(?:^|/|title/)(tt\\d{5,11})(?:/|\\?|$)").find(cleanQuery)?.groupValues?.get(1)
            ?: if (cleanQuery.matches(Regex("(?i)^tt\\d+$"))) cleanQuery else null

        val tmdbMatch = Regex("(?i)themoviedb\\.org/(?:movie|tv)/(\\d+)").find(cleanQuery)?.groupValues?.get(1)
            ?: Regex("(?i)^tmdb[:/\\-](\\d+)$").find(cleanQuery)?.groupValues?.get(1)
            ?: if (!isAnime && imdbMatch == null && cleanQuery.matches(Regex("^\\d{2,9}$"))) cleanQuery else null

        val kitsuMatch = Regex("(?i)kitsu\\.io/anime/(\\d+)").find(cleanQuery)?.groupValues?.get(1)
            ?: Regex("(?i)^kitsu[:/\\-](\\d+)$").find(cleanQuery)?.groupValues?.get(1)
            ?: if (isAnime && imdbMatch == null && cleanQuery.matches(Regex("^\\d{1,8}$"))) cleanQuery else null

        // 1A. Direct Kitsu Anime Lookup
        if (kitsuMatch != null) {
            val kId = kitsuMatch.toIntOrNull()
            if (kId != null && kId > 0 && !seenKitsu.contains(kId)) {
                try {
                    val url = "https://kitsu.io/api/edge/anime/$kId"
                    val req = Request.Builder().url(url).header("User-Agent", "NoxMedia/1.0").build()
                    httpClient.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val body = resp.body?.string()
                            if (!body.isNullOrBlank()) {
                                val root = JsonParser.parseString(body).asJsonObject
                                val dataObj = root.getAsJsonObject("data")
                                if (dataObj != null) {
                                    val attr = dataObj.getAsJsonObject("attributes")
                                    val name = attr?.get("canonicalTitle")?.asString
                                    val startDate = attr?.get("startDate")?.asString
                                    val year = startDate?.split("-")?.firstOrNull()
                                    val overview = attr?.get("synopsis")?.asString
                                    val posterObj = attr?.getAsJsonObject("posterImage")
                                    val posterUrl = posterObj?.get("large")?.asString ?: posterObj?.get("original")?.asString ?: posterObj?.get("medium")?.asString
                                    val coverObj = attr?.getAsJsonObject("coverImage")
                                    val bgUrl = coverObj?.get("original")?.asString ?: coverObj?.get("large")?.asString

                                    val candidate = EnrichedMetadata(
                                        title = name,
                                        type = "anime",
                                        year = year,
                                        overview = overview,
                                        posterUrl = posterUrl,
                                        backdropUrl = bgUrl,
                                        kitsuId = kId
                                    )
                                    results.add(candidate)
                                    seenKitsu.add(kId)
                                    if (name != null) seenTitleYear.add("${name.lowercase().trim()}:${year ?: ""}")
                                }
                            }
                        }
                    }
                } catch (_: Exception) {}
            }
        }

        // 1B. Direct IMDb ID Lookup (TMDB Find API + Cinemeta)
        if (imdbMatch != null) {
            val targetImdb = imdbMatch.lowercase()
            // Priority 1: TMDB /find endpoint using IMDb ID
            if (tmdbKey.isNotBlank()) {
                try {
                    val url = "https://api.themoviedb.org/3/find/$targetImdb?api_key=$tmdbKey&external_source=imdb_id"
                    val req = Request.Builder().url(url).build()
                    httpClient.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val body = resp.body?.string()
                            if (!body.isNullOrBlank()) {
                                val root = JsonParser.parseString(body).asJsonObject
                                val priList = if (type == "movie") root.getAsJsonArray("movie_results") else root.getAsJsonArray("tv_results")
                                val secList = if (type == "movie") root.getAsJsonArray("tv_results") else root.getAsJsonArray("movie_results")
                                val targetArray = if (priList != null && priList.size() > 0) priList else secList
                                if (targetArray != null && targetArray.size() > 0) {
                                    val obj = targetArray[0].asJsonObject
                                    val tId = obj.get("id").asInt
                                    val name = if (obj.has("title")) obj.get("title")?.asString else obj.get("name")?.asString
                                    val relDate = if (obj.has("release_date")) obj.get("release_date")?.asString else obj.get("first_air_date")?.asString
                                    val year = relDate?.split("-")?.firstOrNull()
                                    val overview = obj.get("overview")?.asString
                                    val posterPath = obj.get("poster_path")?.asString
                                    val bgPath = obj.get("backdrop_path")?.asString

                                    val candidate = EnrichedMetadata(
                                        title = name,
                                        type = type,
                                        year = year,
                                        overview = overview,
                                        posterUrl = posterPath?.let { "https://image.tmdb.org/t/p/w780$it" },
                                        backdropUrl = bgPath?.let { "https://image.tmdb.org/t/p/original$it" },
                                        imdbId = targetImdb,
                                        tmdbId = tId
                                    )
                                    results.add(candidate)
                                    seenImdb.add(targetImdb)
                                    seenTmdb.add(tId)
                                    if (name != null) seenTitleYear.add("${name.lowercase().trim()}:${year ?: ""}")
                                }
                            }
                        }
                    }
                } catch (_: Exception) {}
            }

            // Priority 2: Cinemeta direct meta lookup
            if (!seenImdb.contains(targetImdb)) {
                try {
                    val url = "https://v3-cinemeta.strem.io/meta/$cType/$targetImdb.json"
                    val req = Request.Builder().url(url).header("User-Agent", "NoxMedia/1.0").build()
                    httpClient.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val body = resp.body?.string()
                            if (!body.isNullOrBlank()) {
                                val root = JsonParser.parseString(body).asJsonObject
                                val metaObj = root.getAsJsonObject("meta")
                                if (metaObj != null) {
                                    val name = metaObj.get("name")?.asString
                                    val rawYear = metaObj.get("year")?.asString ?: metaObj.get("releaseInfo")?.asString
                                    val year = Regex("(?:^|[^0-9])((?:19|20)\\d{2})(?:[^0-9]|$)").find(rawYear ?: "")?.groupValues?.get(1) ?: rawYear
                                    val poster = metaObj.get("poster")?.asString
                                    val bg = metaObj.get("background")?.asString
                                    val desc = metaObj.get("description")?.asString
                                    val candidate = EnrichedMetadata(
                                        title = name,
                                        type = type,
                                        year = year,
                                        overview = desc,
                                        posterUrl = poster,
                                        backdropUrl = bg,
                                        imdbId = targetImdb
                                    )
                                    results.add(candidate)
                                    seenImdb.add(targetImdb)
                                    if (name != null) seenTitleYear.add("${name.lowercase().trim()}:${year ?: ""}")
                                }
                            }
                        }
                    }
                } catch (_: Exception) {}
            }
        }

        // 1C. Direct TMDB ID Lookup (TMDB API /movie/{id} or /tv/{id} + Cinemeta)
        if (tmdbMatch != null) {
            val tId = tmdbMatch.toIntOrNull()
            if (tId != null && tId > 0 && !seenTmdb.contains(tId)) {
                if (tmdbKey.isNotBlank()) {
                    try {
                        val endpoints = if (type == "movie") listOf("movie", "tv") else listOf("tv", "movie")
                        for (ep in endpoints) {
                            if (seenTmdb.contains(tId)) break
                            val url = "https://api.themoviedb.org/3/$ep/$tId?api_key=$tmdbKey&append_to_response=external_ids"
                            val req = Request.Builder().url(url).build()
                            httpClient.newCall(req).execute().use { resp ->
                                if (resp.isSuccessful) {
                                    val body = resp.body?.string()
                                    if (!body.isNullOrBlank()) {
                                        val obj = JsonParser.parseString(body).asJsonObject
                                        val name = if (obj.has("title")) obj.get("title")?.asString else obj.get("name")?.asString
                                        if (!name.isNullOrBlank()) {
                                            val relDate = if (obj.has("release_date")) obj.get("release_date")?.asString else obj.get("first_air_date")?.asString
                                            val year = relDate?.split("-")?.firstOrNull()
                                            val overview = obj.get("overview")?.asString
                                            val posterPath = obj.get("poster_path")?.asString
                                            val bgPath = obj.get("backdrop_path")?.asString
                                            val extIds = obj.getAsJsonObject("external_ids")
                                            val resolvedImdb = extIds?.get("imdb_id")?.asString

                                            val candidate = EnrichedMetadata(
                                                title = name,
                                                type = type,
                                                year = year,
                                                overview = overview,
                                                posterUrl = posterPath?.let { "https://image.tmdb.org/t/p/w780$it" },
                                                backdropUrl = bgPath?.let { "https://image.tmdb.org/t/p/original$it" },
                                                imdbId = resolvedImdb,
                                                tmdbId = tId
                                            )
                                            results.add(candidate)
                                            seenTmdb.add(tId)
                                            if (resolvedImdb != null) seenImdb.add(resolvedImdb.lowercase())
                                            seenTitleYear.add("${name.lowercase().trim()}:${year ?: ""}")
                                        }
                                    }
                                }
                            }
                        }
                    } catch (_: Exception) {}
                }

                // Fallback: Cinemeta supports tmdb:$tId
                if (!seenTmdb.contains(tId)) {
                    try {
                        val url = "https://v3-cinemeta.strem.io/meta/$cType/tmdb:$tId.json"
                        val req = Request.Builder().url(url).header("User-Agent", "NoxMedia/1.0").build()
                        httpClient.newCall(req).execute().use { resp ->
                            if (resp.isSuccessful) {
                                val body = resp.body?.string()
                                if (!body.isNullOrBlank()) {
                                    val root = JsonParser.parseString(body).asJsonObject
                                    val metaObj = root.getAsJsonObject("meta")
                                    if (metaObj != null) {
                                        val name = metaObj.get("name")?.asString
                                        val rawYear = metaObj.get("year")?.asString ?: metaObj.get("releaseInfo")?.asString
                                        val year = Regex("(?:^|[^0-9])((?:19|20)\\d{2})(?:[^0-9]|$)").find(rawYear ?: "")?.groupValues?.get(1) ?: rawYear
                                        val poster = metaObj.get("poster")?.asString
                                        val bg = metaObj.get("background")?.asString
                                        val desc = metaObj.get("description")?.asString
                                        val resolvedImdb = metaObj.get("imdb_id")?.asString
                                        val candidate = EnrichedMetadata(
                                            title = name,
                                            type = type,
                                            year = year,
                                            overview = desc,
                                            posterUrl = poster,
                                            backdropUrl = bg,
                                            imdbId = resolvedImdb,
                                            tmdbId = tId
                                        )
                                        results.add(candidate)
                                        seenTmdb.add(tId)
                                        if (resolvedImdb != null) seenImdb.add(resolvedImdb.lowercase())
                                        if (name != null) seenTitleYear.add("${name.lowercase().trim()}:${year ?: ""}")
                                    }
                                }
                            }
                        }
                    } catch (_: Exception) {}
                }
            }
        }

        // 2. Kitsu Anime Search (Primary for type == "anime")
        if (isAnime) {
            try {
                val enc = URLEncoder.encode(cleanQuery, "UTF-8")
                val url = "https://kitsu.io/api/edge/anime?filter[text]=$enc&page[limit]=15"
                val req = Request.Builder().url(url).header("User-Agent", "NoxMedia/1.0").build()
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string()
                        if (!body.isNullOrBlank()) {
                            val root = JsonParser.parseString(body).asJsonObject
                            val data = root.getAsJsonArray("data")
                            if (data != null) {
                                for (i in 0 until data.size()) {
                                    val itemObj = data[i].asJsonObject
                                    val kId = itemObj.get("id")?.asString?.toIntOrNull()
                                    if (kId != null && seenKitsu.contains(kId)) continue

                                    val attr = itemObj.getAsJsonObject("attributes") ?: continue
                                    val name = attr.get("canonicalTitle")?.asString ?: ""
                                    if (name.isBlank()) continue

                                    val startDate = attr.get("startDate")?.asString
                                    val year = startDate?.split("-")?.firstOrNull()
                                    val overview = attr.get("synopsis")?.asString

                                    val posterObj = attr.getAsJsonObject("posterImage")
                                    val posterUrl = posterObj?.get("large")?.asString ?: posterObj?.get("original")?.asString ?: posterObj?.get("medium")?.asString

                                    val coverObj = attr.getAsJsonObject("coverImage")
                                    val bgUrl = coverObj?.get("original")?.asString ?: coverObj?.get("large")?.asString

                                    val normKey = "${name.lowercase().trim()}:${year ?: ""}"
                                    if (seenTitleYear.contains(normKey)) continue

                                    if (kId != null) seenKitsu.add(kId)
                                    seenTitleYear.add(normKey)

                                    results.add(
                                        EnrichedMetadata(
                                            title = name,
                                            type = "anime",
                                            year = year,
                                            overview = overview,
                                            posterUrl = posterUrl,
                                            backdropUrl = bgUrl,
                                            kitsuId = kId
                                        )
                                    )
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) {}
        }

        // 3. High-speed TMDB search (Priority for Movie/Series, Fallback for Anime)
        if (tmdbKey.isNotBlank() && (!isAnime || results.size < 3)) {
            try {
                val enc = URLEncoder.encode(cleanQuery, "UTF-8")
                val endpoint = if (type == "movie") "search/movie" else "search/tv"
                val url = "https://api.themoviedb.org/3/$endpoint?api_key=$tmdbKey&query=$enc"
                val req = Request.Builder().url(url).build()
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string()
                        if (!body.isNullOrBlank()) {
                            val root = JsonParser.parseString(body).asJsonObject
                            val items = root.getAsJsonArray("results")
                            if (items != null) {
                                for (i in 0 until minOf(items.size(), 10)) {
                                    val obj = items[i].asJsonObject
                                    val tmdbId = obj.get("id").asInt
                                    val name = if (type == "movie") obj.get("title")?.asString else obj.get("name")?.asString
                                    if (name.isNullOrBlank()) continue
                                    val overview = obj.get("overview")?.asString
                                    val posterPath = obj.get("poster_path")?.asString
                                    val bgPath = obj.get("backdrop_path")?.asString
                                    val relDate = if (type == "movie") obj.get("release_date")?.asString else obj.get("first_air_date")?.asString
                                    val year = relDate?.split("-")?.firstOrNull()

                                    val posterUrl = if (!posterPath.isNullOrBlank()) "https://image.tmdb.org/t/p/w780$posterPath" else null
                                    val bgUrl = if (!bgPath.isNullOrBlank()) "https://image.tmdb.org/t/p/original$bgPath" else null

                                    seenTmdb.add(tmdbId)
                                    seenTitleYear.add("${name.lowercase().trim()}:${year ?: ""}")

                                    results.add(
                                        EnrichedMetadata(
                                            title = name,
                                            type = type,
                                            year = year,
                                            overview = overview,
                                            posterUrl = posterUrl,
                                            backdropUrl = bgUrl,
                                            tmdbId = tmdbId
                                        )
                                    )
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) {}
        }

        // 4. Cinemeta catalog search (Fallback, deduplicating against TMDB results)
        if (!isAnime || results.size < 3) {
            try {
                val enc = URLEncoder.encode(cleanQuery, "UTF-8")
                val url = "https://v3-cinemeta.strem.io/catalog/$cType/top/search=$enc.json"
                val req = Request.Builder().url(url).header("User-Agent", "NoxMedia/1.0").build()
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string()
                        if (!body.isNullOrBlank()) {
                            val root = JsonParser.parseString(body).asJsonObject
                            val metas = root.getAsJsonArray("metas")
                            if (metas != null) {
                                for (i in 0 until minOf(metas.size(), 12)) {
                                    val obj = metas[i].asJsonObject
                                    val name = obj.get("name")?.asString ?: continue
                                    val rawYear = obj.get("year")?.asString ?: obj.get("releaseInfo")?.asString
                                    val year = Regex("(?:^|[^0-9])((?:19|20)\\d{2})(?:[^0-9]|$)").find(rawYear ?: "")?.groupValues?.get(1) ?: rawYear
                                    val poster = obj.get("poster")?.asString
                                    val bg = obj.get("background")?.asString
                                    val desc = obj.get("description")?.asString
                                    val imdbId = obj.get("imdb_id")?.asString ?: obj.get("id")?.asString

                                    // Check if already seen via IMDb ID or exact Title+Year from TMDB
                                    val normKey = "${name.lowercase().trim()}:${year ?: ""}"
                                    if (imdbId != null && seenImdb.contains(imdbId.lowercase())) continue
                                    if (seenTitleYear.contains(normKey)) {
                                        // If we already have this from TMDB, enrich the existing item with imdbId if missing
                                        if (!imdbId.isNullOrBlank()) {
                                            val idx = results.indexOfFirst {
                                                it.title.equals(name, ignoreCase = true) && (it.year == year || it.year == null)
                                            }
                                            if (idx >= 0 && results[idx].imdbId.isNullOrBlank()) {
                                                results[idx] = results[idx].copy(imdbId = imdbId)
                                            }
                                        }
                                        continue
                                    }

                                    if (imdbId != null) seenImdb.add(imdbId.lowercase())
                                    seenTitleYear.add(normKey)

                                    results.add(
                                        EnrichedMetadata(
                                            title = name,
                                            type = type,
                                            year = year,
                                            overview = desc,
                                            posterUrl = poster,
                                            backdropUrl = bg,
                                            imdbId = imdbId
                                        )
                                    )
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) {}
        }

        if (imdbMatch == null && tmdbMatch == null && kitsuMatch == null) {
            results.sortByDescending { calculateSimilarity(cleanQuery, it.title ?: "") }
        }
        return results
    }

    fun calculateSimilarity(query: String, candidate: String): Double {
        val nq = normalizeForComparison(query)
        val nc = normalizeForComparison(candidate)
        if (nq.isBlank() || nc.isBlank()) return 0.0
        if (nq == nc) return 1.0

        val qWords = nq.split(" ").filter { it.isNotBlank() }
        val cWords = nc.split(" ").filter { it.isNotBlank() }
        if (qWords.isEmpty() || cWords.isEmpty()) return 0.0

        val qSet = qWords.toSet()
        val cSet = cWords.toSet()

        val qAlpha = qSet.filter { !it.all { ch -> ch.isDigit() } }.toSet()
        val cAlpha = cSet.filter { !it.all { ch -> ch.isDigit() } }.toSet()

        // If query has alphabetic words, candidate MUST match at least one significant alphabetic word!
        if (qAlpha.isNotEmpty()) {
            val overlapAlpha = qAlpha.intersect(cAlpha)
            if (overlapAlpha.isEmpty()) {
                var substrFound = false
                for (qw in qAlpha) {
                    if (qw.length >= 3 && cAlpha.any { cw -> cw.length >= 3 && (cw.contains(qw) || qw.contains(cw)) }) {
                        substrFound = true
                        break
                    }
                }
                if (!substrFound) return 0.0
            }
        } else {
            // Query is purely numbers: Candidate must match exactly or be identical!
            if (nq != nc) return 0.0
        }

        // Dice coefficient
        val intersection = qSet.intersect(cSet).size
        var dice = 2.0 * intersection / (qSet.size + cSet.size)

        // Substring bonus
        if (nq.contains(nc) || nc.contains(nq)) {
            dice = maxOf(dice, 0.75)
        }

        return dice
    }

    private fun normalizeForComparison(s: String): String {
        val decomposed = Normalizer.normalize(s, Normalizer.Form.NFD)
            .replace(Regex("\\p{M}"), "")
        return decomposed.lowercase()
            .replace(Regex("^(the|a|an)\\s+"), "")
            .replace(Regex("['’‘`]"), "")
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun sanitizeTitle(name: String): String {
        return name
            .replace(Regex("(?i)\\.(mkv|mp4|avi|mov|webm)$"), "")
            .replace(Regex("(?i)(2160p|1080p|720p|480p|4k|uhd|hdr|hevc|x264|x265|aac|dts|bluray|web-?dl|web-?rip|proper|repack|hq)"), "")
            .replace(Regex("['’‘`\":;]"), " ")
            .replace(Regex("[\\[\\]\\(\\)\\._-]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}
