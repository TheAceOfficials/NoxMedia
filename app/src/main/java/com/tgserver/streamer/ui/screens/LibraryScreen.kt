package com.tgserver.streamer.ui.screens

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import android.net.Uri
import android.util.LruCache
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.ui.draw.scale
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.annotation.DrawableRes
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.tgserver.streamer.R
import com.tgserver.streamer.data.model.*
import com.tgserver.streamer.metadata.EnrichedMetadata
import com.tgserver.streamer.theme.*
import com.tgserver.streamer.ui.MainAppViewModel
import com.tgserver.streamer.ui.components.rememberReducedMotion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

// Authentic Nothing Ndot Dot-Matrix Font
private val NdotFont = FontFamily(Font(R.font.ndot))

/**
 * Display-size buckets for poster/backdrop loading. The library grid used to
 * request and decode full w780 posters for ~170dp cards, so each decoded
 * bitmap cost ~3.6 MB of RAM and the memory cache held only a handful.
 * Grid/card/thumbnail surfaces now fetch and decode only what they show;
 * the detail zoom keeps w780 and the hero backdrop keeps a large image.
 */
enum class PosterSize(val targetWidthPx: Int) {
    THUMBNAIL(185),
    CARD(342),
    GRID(500),
    DETAIL(780),
    HERO(1280)
}

/**
 * Rewrites a known provider URL to the variant that matches [size].
 * Unknown providers are returned unchanged; the decode step still
 * downsamples them, and the caller falls back to the original URL if a
 * rewritten variant does not exist.
 */
fun sizedPosterUrl(url: String?, size: PosterSize): String? {
    if (url.isNullOrBlank()) return null
    var sized = url.trim()

    if (sized.contains("image.tmdb.org/t/p/")) {
        val variant = when (size) {
            PosterSize.THUMBNAIL -> "w185"
            PosterSize.CARD -> "w342"
            PosterSize.GRID -> "w500"
            PosterSize.DETAIL -> "w780"
            PosterSize.HERO -> "w1280"
        }
        sized = sized.replace(Regex("""/t/p/(?:w\d+|original)/"""), "/t/p/$variant/")
    }

    if (sized.contains("kitsu.io") || sized.contains("kitsu.app")) {
        sized = when (size) {
            PosterSize.THUMBNAIL -> sized
                .replace("/large.", "/small.")
                .replace("/medium.", "/small.")
                .replace("/original.", "/small.")
            PosterSize.CARD, PosterSize.GRID -> sized
                .replace("/large.", "/medium.")
                .replace("/original.", "/medium.")
            PosterSize.DETAIL, PosterSize.HERO -> sized
                .replace("/medium.", "/large.")
                .replace("/small.", "/large.")
                .replace("/tiny.", "/large.")
        }
    }

    if (sized.contains("images.metahub.space/poster/")) {
        sized = when (size) {
            PosterSize.THUMBNAIL, PosterSize.CARD ->
                sized.replace("/poster/medium/", "/poster/small/")
            else -> sized.replace("/poster/small/", "/poster/medium/")
        }
    }

    // TheTVDB artwork has no reliable size variant in the stored URL, so it
    // is fetched as-is and downsampled at decode time instead.
    return sized
}

/**
 * Decodes [bytes] downsampled so the bitmap is no wider than roughly
 * [targetWidthPx]. Keeps ARGB_8888 colour fidelity; only the pixel count
 * shrinks, which is what bounds RAM on low-end and 32-bit devices.
 */
fun decodeBitmapDownsampled(bytes: ByteArray, targetWidthPx: Int): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    var sampleSize = 1
    while (bounds.outWidth / (sampleSize * 2) >= targetWidthPx && bounds.outWidth > 0) {
        sampleSize *= 2
    }
    val options = BitmapFactory.Options().apply {
        inPreferredConfig = Bitmap.Config.ARGB_8888
        inSampleSize = sampleSize
    }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
}

// In-memory poster and backdrop cache with safe heap sizing (avoids OOM, caches up to 64MB of decoded bitmaps)
object ImageMemoryCache {
    private val maxMemory = (Runtime.getRuntime().maxMemory() / 1024).toInt() // KB
    private val cacheSizeKb = (maxMemory / 8).coerceIn(32 * 1024, 64 * 1024)

    private val cache = object : LruCache<String, ImageBitmap>(cacheSizeKb) {
        override fun sizeOf(key: String, value: ImageBitmap): Int {
            return try {
                (value.asAndroidBitmap().allocationByteCount / 1024).coerceAtLeast(1)
            } catch (_: Exception) {
                1024
            }
        }
    }

    fun get(url: String): ImageBitmap? = cache.get(url)
    fun put(url: String, bmp: ImageBitmap) {
        cache.put(url, bmp)
    }
    fun clear() {
        cache.evictAll()
    }
}

private var diskCachedHttpClient: OkHttpClient? = null

fun getImageHttpClient(context: Context): OkHttpClient {
    return diskCachedHttpClient ?: synchronized(ImageMemoryCache) {
        diskCachedHttpClient ?: run {
            val cacheDir = File(context.cacheDir, "nox_poster_disk_cache")
            val cache = okhttp3.Cache(cacheDir, 200L * 1024 * 1024) // 200MB disk cache for instant poster reuse
            val client = OkHttpClient.Builder()
                .cache(cache)
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build()
            diskCachedHttpClient = client
            client
        }
    }
}

@Composable
fun RemoteImage(
    url: String?,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    isSeries: Boolean = false,
    size: PosterSize = PosterSize.GRID
) {
    val context = LocalContext.current.applicationContext
    val client = remember(context) { getImageHttpClient(context) }
    var bitmap by remember(url, size) { mutableStateOf<ImageBitmap?>(null) }
    // Only network-loaded posters fade in; cache hits appear instantly so
    // scrolling back never flickers.
    var fadeInOnLoad by remember(url, size) { mutableStateOf(false) }

    LaunchedEffect(url, size) {
        if (url.isNullOrBlank()) {
            bitmap = null
            return@LaunchedEffect
        }
        val targetUrl = sizedPosterUrl(url, size) ?: url
        // One cache entry per (size, URL). The same bitmap used to be stored
        // under both the optimized and the original URL, so the LruCache
        // counted it twice and evicted other posters early.
        val cacheKey = "${size.name}:$targetUrl"

        val cached = ImageMemoryCache.get(cacheKey)
        if (cached != null) {
            bitmap = cached
            return@LaunchedEffect
        }

        fadeInOnLoad = true
        withContext(Dispatchers.IO) {
            try {
                var loadedBmp: ImageBitmap? = null
                // Attempt high-quality optimized URL first; fall back to original url if necessary
                val candidates = if (targetUrl != url) listOf(targetUrl, url) else listOf(targetUrl)
                for (candUrl in candidates) {
                    try {
                        val req = Request.Builder()
                            .url(candUrl)
                            .header("User-Agent", "NoxMedia/1.0 (Android)")
                            .build()
                        client.newCall(req).execute().use { resp ->
                            if (resp.isSuccessful) {
                                val bytes = resp.body?.bytes()
                                if (bytes != null && bytes.isNotEmpty()) {
                                    val decoded = decodeBitmapDownsampled(bytes, size.targetWidthPx)
                                    if (decoded != null) {
                                        loadedBmp = decoded.asImageBitmap()
                                    }
                                }
                            }
                        }
                    } catch (_: Exception) {}
                    if (loadedBmp != null) break
                }

                if (loadedBmp != null) {
                    val finalBmp = loadedBmp!!
                    ImageMemoryCache.put(cacheKey, finalBmp)
                    withContext(Dispatchers.Main) {
                        bitmap = finalBmp
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    val reducedMotion = rememberReducedMotion()
    val posterAlpha by animateFloatAsState(
        targetValue = if (bitmap != null) 1f else 0f,
        animationSpec = if (fadeInOnLoad && !reducedMotion) {
            tween(durationMillis = 180, easing = FastOutSlowInEasing)
        } else {
            snap()
        },
        label = "poster_fade_in"
    )

    if (bitmap != null) {
        Image(
            bitmap = bitmap!!,
            contentDescription = contentDescription,
            modifier = modifier.graphicsLayer { alpha = posterAlpha },
            contentScale = contentScale
        )
    } else {
        Box(
            modifier = modifier
                .background(
                    Brush.verticalGradient(
                        colors = listOf(Color(0xFF1B1C22), Color(0xFF101115))
                    )
                ),
            contentAlignment = Alignment.Center
        ) {
            // Clean placeholder while loading: a spinner on every poster
            // makes the whole grid feel busy; the fade-in is the signal.
            Icon(
                imageVector = if (isSeries) Icons.Default.Tv else Icons.Default.Movie,
                contentDescription = null,
                tint = Color(0xFF4A4D5A),
                modifier = Modifier.size(28.dp)
            )
        }
    }
}

// User-configurable library filters and sort criteria
data class ActiveFilters(
    val sortOrder: LibrarySortOrder = LibrarySortOrder.RECENT,
    val resolutions: Set<String> = emptySet(),
    val editions: Set<String> = emptySet(),
    val platforms: Set<String> = emptySet(),
    val audioLanguages: Set<String> = emptySet()
) {
    val totalFilterCount: Int
        get() = resolutions.size + editions.size + platforms.size + audioLanguages.size + (if (sortOrder != LibrarySortOrder.RECENT) 1 else 0)

    val hasActiveFilters: Boolean
        get() = totalFilterCount > 0

    fun clear(): ActiveFilters = ActiveFilters(sortOrder = LibrarySortOrder.RECENT)
}

data class FilterSheetOptions(
    val resolutions: List<Pair<String, Int>> = emptyList(),
    val editions: List<Pair<String, Int>> = emptyList(),
    val platforms: List<Pair<String, Int>> = emptyList(),
    val audios: List<Pair<String, Int>> = emptyList()
)

private fun matchesGroupResolution(group: MediaGroup, res: String): Boolean {
    return when (res) {
        "4K" -> group.has4K
        "1080p (FHD)" -> group.has1080p
        "720p (HD)" -> group.has720p
        "SD" -> group.hasSD
        else -> false
    }
}

private fun matchesGroupEdition(group: MediaGroup, ed: String): Boolean {
    return when (ed) {
        "IMAX" -> group.hasIMAX
        "BluRay" -> group.hasBluRay
        "WEB-DL" -> group.hasWebDl
        "HDR / DV" -> group.hasHdrDv
        "10-Bit" -> group.has10Bit
        "Remux" -> group.hasRemux
        else -> false
    }
}

private fun matchesGroupPlatform(group: MediaGroup, plat: String): Boolean {
    return when (plat) {
        "Netflix" -> group.hasNetflix
        "Crunchyroll" -> group.hasCrunchyroll
        "Prime Video" -> group.hasPrimeVideo
        "Disney+ / Hotstar" -> group.hasDisney
        "Apple TV" -> group.hasAppleTv
        "Zee5" -> group.hasZee5
        else -> false
    }
}

private fun matchesGroupAudio(group: MediaGroup, lang: String): Boolean {
    return when (lang) {
        "Hindi" -> group.hasHindi
        "English" -> group.hasEnglish
        "Japanese" -> group.hasJapanese
        "Dual Audio" -> group.hasDualAudio
        "Multi Audio" -> group.hasMultiAudio
        else -> false
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun LibraryScreen(viewModel: MainAppViewModel) {
    val allMedia by viewModel.media.collectAsState()
    val mediaGroups by viewModel.mediaGroups.collectAsState()
    val searchQuery by viewModel.searchQuery.collectAsState()
    val selectedCategory by viewModel.selectedCategory.collectAsState()
    val telemetry by viewModel.telemetry.collectAsState()
    val navGroupKey by viewModel.selectedMediaGroupKey.collectAsState()
    val haptic = LocalHapticFeedback.current
    val gridState = rememberLazyGridState()

    // Dynamic animated search placeholders from user library sample & popular titles (Zero memory waste)
    val searchPlaceholders = remember(mediaGroups) {
        val libraryTitles = mediaGroups.take(20).map { it.title.trim() }.filter { it.isNotBlank() }
        val defaultExamples = listOf(
            "Naruto",
            "One Piece",
            "Spider-Man: Brand New Day",
            "Loki",
            "Peacemaker",
            "Demon Slayer",
            "Breaking Bad",
            "Jujutsu Kaisen"
        )
        if (libraryTitles.size >= 3) {
            libraryTitles.shuffled()
        } else {
            (libraryTitles + defaultExamples).distinct()
        }
    }

    var placeholderIndex by remember { mutableIntStateOf(0) }

    LaunchedEffect(searchPlaceholders) {
        if (searchPlaceholders.isNotEmpty()) {
            while (true) {
                delay(3200)
                placeholderIndex = (placeholderIndex + 1) % searchPlaceholders.size
            }
        }
    }

    val currentPlaceholderTitle = searchPlaceholders.getOrElse(placeholderIndex) { "Naruto" }

    var selectedGroupKey by remember(navGroupKey) { mutableStateOf(navGroupKey) }
    LaunchedEffect(navGroupKey) {
        selectedGroupKey = navGroupKey
    }
    val selectedGroup = mediaGroups.find { it.key == selectedGroupKey }

    var activeFilters by remember { mutableStateOf(ActiveFilters()) }
    var showFilterSheet by remember { mutableStateOf(false) }
    var quickActionGroup by remember { mutableStateOf<MediaGroup?>(null) }
    var isMultiSelectMode by remember { mutableStateOf(false) }
    val selectedGroupKeys = remember { mutableStateListOf<String>() }

    // Intercept hardware / gesture back navigation when inside details view, multi-select, or modal
    BackHandler(enabled = selectedGroup != null || isMultiSelectMode || quickActionGroup != null || showFilterSheet) {
        when {
            selectedGroup != null -> {
                selectedGroupKey = null
                viewModel.clearSelectedMediaGroup()
            }
            quickActionGroup != null -> {
                quickActionGroup = null
            }
            showFilterSheet -> {
                showFilterSheet = false
            }
            isMultiSelectMode -> {
                isMultiSelectMode = false
                selectedGroupKeys.clear()
            }
        }
    }

    // Dynamic Category Tabs: Single-pass iteration offloading CPU strain
    var mCount = 0
    var sCount = 0
    var aCount = 0
    var hCount = 0
    var unhiddenCount = 0
    for (group in mediaGroups) {
        if (group.isHidden) {
            hCount++
        } else {
            unhiddenCount++
            when (group.type) {
                "movie" -> mCount++
                "series" -> sCount++
                "anime" -> aCount++
            }
        }
    }
    val movieCount = mCount
    val seriesCount = sCount
    val animeCount = aCount
    val hiddenCount = hCount

    // Precomputed filter chip options and counts computed off-thread (0ms Main UI looper latency)
    var availableFilterOptions by remember { mutableStateOf(FilterSheetOptions()) }
    LaunchedEffect(mediaGroups) {
        availableFilterOptions = withContext(Dispatchers.Default) {
            val allResolutions = listOf("4K", "1080p (FHD)", "720p (HD)", "SD")
            val allEditions = listOf("IMAX", "BluRay", "WEB-DL", "HDR / DV", "10-Bit", "Remux")
            val allPlatforms = listOf("Netflix", "Crunchyroll", "Prime Video", "Disney+ / Hotstar", "Apple TV", "Zee5")
            val allAudios = listOf("Hindi", "English", "Japanese", "Dual Audio", "Multi Audio")

            val res = allResolutions.map { r -> r to mediaGroups.count { matchesGroupResolution(it, r) } }.filter { it.second > 0 }
            val ed = allEditions.map { e -> e to mediaGroups.count { matchesGroupEdition(it, e) } }.filter { it.second > 0 }
            val plat = allPlatforms.map { p -> p to mediaGroups.count { matchesGroupPlatform(it, p) } }.filter { it.second > 0 }
            val aud = allAudios.map { a -> a to mediaGroups.count { matchesGroupAudio(it, a) } }.filter { it.second > 0 }

            FilterSheetOptions(
                resolutions = res,
                editions = ed,
                platforms = plat,
                audios = aud
            )
        }
    }

    val categories = remember(unhiddenCount, movieCount, seriesCount, animeCount, hiddenCount) {
        buildList {
            add("all" to "ALL")
            if (movieCount > 0) add("movies" to "MOVIES")
            if (seriesCount > 0) add("series" to "SERIES")
            if (animeCount > 0) add("anime" to "ANIME")
            if (hiddenCount > 0) add("hide" to "HIDE")
        }
    }

    LaunchedEffect(categories) {
        if (categories.none { it.first == selectedCategory }) {
            viewModel.setSelectedCategory("all")
        }
    }

    // Filter media groups by category, search & multi-filters, then sort (Asynchronously on Dispatchers.Default)
    var filteredGroups by remember(mediaGroups) {
        mutableStateOf(
            if (searchQuery.isBlank() && selectedCategory == "all" && !activeFilters.hasActiveFilters) {
                mediaGroups.filter { !it.isHidden }
            } else emptyList()
        )
    }
    var isFiltering by remember { mutableStateOf(false) }

    // Progressive windowed loading: render first 20 items instantly, expand as user scrolls
    var displayedCount by remember { mutableIntStateOf(20) }

    LaunchedEffect(searchQuery, selectedCategory, activeFilters) {
        displayedCount = 20
    }

    val displayedGroups = remember(filteredGroups, displayedCount) {
        filteredGroups.take(displayedCount)
    }

    // Scroll trigger: when user scrolls near the end of the loaded batch, seamlessly load more
    val shouldLoadMore by remember {
        derivedStateOf {
            val totalItems = gridState.layoutInfo.totalItemsCount
            val lastVisible = gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            totalItems > 0 && lastVisible >= totalItems - 6 && displayedCount < filteredGroups.size
        }
    }

    LaunchedEffect(shouldLoadMore) {
        if (shouldLoadMore) {
            displayedCount = (displayedCount + 20).coerceAtMost(filteredGroups.size)
        }
    }

    LaunchedEffect(mediaGroups, searchQuery, selectedCategory, activeFilters) {
        if (searchQuery.isNotBlank()) {
            delay(160L) // Debounce search keystrokes so typing is butter-smooth
        }
        isFiltering = true
        val result = withContext(Dispatchers.Default) {
            val filtered = mediaGroups.filter { group ->
                val matchesCategory = when (selectedCategory) {
                    "all" -> !group.isHidden
                    "movies" -> !group.isHidden && group.type == "movie"
                    "series" -> !group.isHidden && group.type == "series"
                    "anime" -> !group.isHidden && group.type == "anime"
                    "hide" -> group.isHidden
                    else -> !group.isHidden
                }
                if (!matchesCategory) return@filter false

                val matchesQuery = searchQuery.isBlank() ||
                        group.title.contains(searchQuery, ignoreCase = true) ||
                        (group.year?.contains(searchQuery, ignoreCase = true) == true) ||
                        (group.imdbId?.contains(searchQuery, ignoreCase = true) == true) ||
                        group.items.any { it.fileName.contains(searchQuery, ignoreCase = true) || it.episodeTitle?.contains(searchQuery, ignoreCase = true) == true }
                if (!matchesQuery) return@filter false

                // Resolutions: OR match within selected resolutions
                if (activeFilters.resolutions.isNotEmpty()) {
                    val match = activeFilters.resolutions.any { matchesGroupResolution(group, it) }
                    if (!match) return@filter false
                }

                // Editions & Formats: OR match within selected editions
                if (activeFilters.editions.isNotEmpty()) {
                    val match = activeFilters.editions.any { matchesGroupEdition(group, it) }
                    if (!match) return@filter false
                }

                // Platform / OTT: OR match within selected platforms
                if (activeFilters.platforms.isNotEmpty()) {
                    val match = activeFilters.platforms.any { matchesGroupPlatform(group, it) }
                    if (!match) return@filter false
                }

                // Audio & Languages: OR match within selected languages
                if (activeFilters.audioLanguages.isNotEmpty()) {
                    val match = activeFilters.audioLanguages.any { matchesGroupAudio(group, it) }
                    if (!match) return@filter false
                }

                true
            }

            when (activeFilters.sortOrder) {
                LibrarySortOrder.RECENT -> filtered.sortedByDescending { group ->
                    val date = group.dateAdded.takeIf { it > 0L }
                    date ?: (group.items.maxOfOrNull { it.messageId }?.toLong() ?: 0L)
                }
                LibrarySortOrder.NAME_ASC -> filtered.sortedBy { it.title.lowercase().trim() }
                LibrarySortOrder.NAME_DESC -> filtered.sortedByDescending { it.title.lowercase().trim() }
                LibrarySortOrder.YEAR_DESC -> filtered.sortedWith(
                    compareByDescending<MediaGroup> { it.year?.toIntOrNull() ?: 0 }
                        .thenBy { it.title.lowercase() }
                )
                LibrarySortOrder.YEAR_ASC -> filtered.sortedWith(
                    compareBy<MediaGroup> { it.year?.toIntOrNull() ?: 9999 }
                        .thenBy { it.title.lowercase() }
                )
                LibrarySortOrder.SIZE_DESC -> {
                    val sizeMap = filtered.associateWith { g -> g.items.sumOf { it.sizeBytes } }
                    filtered.sortedByDescending { sizeMap[it] ?: 0L }
                }
                LibrarySortOrder.SIZE_ASC -> {
                    val sizeMap = filtered.associateWith { g -> g.items.sumOf { it.sizeBytes } }
                    filtered.sortedBy { sizeMap[it] ?: 0L }
                }
                LibrarySortOrder.RATING_DESC -> filtered.sortedWith(
                    compareByDescending<MediaGroup> { it.rating }
                        .thenBy { it.title.lowercase() }
                )
            }
        }
        filteredGroups = result
        isFiltering = false
    }


    // Scroll to top only when user switches category or types a new search query
    LaunchedEffect(selectedCategory, searchQuery) {
        if (filteredGroups.isNotEmpty()) {
            gridState.scrollToItem(0)
        }
    }

    val streamBaseUrl = "http://${telemetry.localIp}:${telemetry.port}"

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(BackgroundOled)
    ) {
        AnimatedContent(
            targetState = selectedGroupKey,
            transitionSpec = {
                if (targetState != null) {
                    (fadeIn(tween(260)) + slideIntoContainer(AnimatedContentTransitionScope.SlideDirection.Start, tween(260))) togetherWith
                            (fadeOut(tween(200)) + slideOutOfContainer(AnimatedContentTransitionScope.SlideDirection.Start, tween(200)))
                } else {
                    (fadeIn(tween(260)) + slideIntoContainer(AnimatedContentTransitionScope.SlideDirection.End, tween(260))) togetherWith
                            (fadeOut(tween(200)) + slideOutOfContainer(AnimatedContentTransitionScope.SlideDirection.End, tween(200)))
                }
            },
            label = "library_screen_transition"
        ) { currentGroupKey ->
            val currentGroup = mediaGroups.find { it.key == currentGroupKey }
            if (currentGroup != null) {
                // FULL SCREEN CONTENT DETAILS VIEW
                ContentDetailsScreen(
                    group = currentGroup,
                    allGroups = mediaGroups,
                    viewModel = viewModel,
                    streamBaseUrl = streamBaseUrl,
                    onBack = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        selectedGroupKey = null
                        viewModel.clearSelectedMediaGroup()
                    },
                    onCopyStream = { url ->
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        viewModel.copyToClipboard(url, "Stream link copied")
                    },
                    onRefreshMetadata = {
                        viewModel.refreshContentGroup(currentGroup.items)
                    }
                )
            } else {
                // MAIN POSTER GRID LIBRARY VIEW (Edge-to-Edge with Status Bar Clearance)
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .statusBarsPadding()
                        .padding(top = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    // TOP BAR
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(
                                text = "Library",
                                color = Color.White,
                                fontSize = 26.sp,
                                fontFamily = NdotFont,
                                letterSpacing = 1.2.sp
                            )
                            Text(
                                text = "${mediaGroups.size} titles · ${allMedia.size} streams indexed",
                                color = Color(0xFF8E909A),
                                fontSize = 11.5.sp,
                                fontFamily = NdotFont,
                                letterSpacing = 0.5.sp
                            )
                        }

                        IconButton(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                viewModel.syncFromCloud(silent = false)
                                viewModel.refreshAllLibraryMetadata()
                            },
                            modifier = Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0xFF16171E))
                                .border(1.dp, Color(0xFF282A34), RoundedCornerShape(12.dp))
                        ) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = "Enrich Metadata",
                                tint = Color.White,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }

                    // DYNAMIC ANIMATED SEARCH BAR (Sleek Capsule Pill with Rotating Library Titles)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp)
                            .height(44.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(Color(0xFF14151B))
                            .border(
                                BorderStroke(1.dp, if (searchQuery.isNotBlank()) Color(0xFFA855F7) else Color(0xFF25262F)),
                                shape = RoundedCornerShape(999.dp)
                            )
                            .padding(horizontal = 14.dp),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(
                                imageVector = Icons.Default.Search,
                                contentDescription = "Search",
                                tint = if (searchQuery.isNotBlank()) Color(0xFFA855F7) else Color(0xFF888B98),
                                modifier = Modifier.size(16.dp)
                            )
                            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                                if (searchQuery.isEmpty()) {
                                    AnimatedContent(
                                        targetState = currentPlaceholderTitle,
                                        transitionSpec = {
                                            (slideInVertically(animationSpec = tween(360)) { height -> height / 2 } + fadeIn(tween(360))) togetherWith
                                                    (slideOutVertically(animationSpec = tween(280)) { height -> -height / 2 } + fadeOut(tween(280)))
                                        },
                                        label = "search_placeholder_anim"
                                    ) { title ->
                                        Text(
                                            text = "Search \"$title\"...",
                                            color = Color(0xFF6B6E7B),
                                            fontSize = 12.5.sp,
                                            fontFamily = FontFamily.Default,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                BasicTextField(
                                    value = searchQuery,
                                    onValueChange = { viewModel.setSearchQuery(it) },
                                    singleLine = true,
                                    textStyle = androidx.compose.ui.text.TextStyle(
                                        color = Color.White,
                                        fontSize = 12.5.sp,
                                        fontFamily = FontFamily.Default
                                    ),
                                    cursorBrush = androidx.compose.ui.graphics.SolidColor(Color(0xFFA855F7)),
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                            if (searchQuery.isNotBlank()) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "Clear",
                                    tint = Color(0xFF888B98),
                                    modifier = Modifier
                                        .size(16.dp)
                                        .clickable { viewModel.setSearchQuery("") }
                                )
                            }
                        }
                    }

                    // IOS GLASS SEGMENTED CONTROL TABS (Dynamic tabs with spring sliding thumb)
                    BoxWithConstraints(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp)
                            .height(44.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(Color(0xFF13141B))
                            .border(
                                BorderStroke(1.dp, Color(0xFF242632)),
                                shape = RoundedCornerShape(999.dp)
                            )
                            .padding(4.dp)
                    ) {
                        val tabWidth = maxWidth / categories.size
                        val selectedIndex = categories.indexOfFirst { it.first == selectedCategory }.coerceAtLeast(0)
                        val indicatorOffset by animateDpAsState(
                            targetValue = tabWidth * selectedIndex,
                            animationSpec = spring(
                                dampingRatio = 0.82f,
                                stiffness = 380f
                            ),
                            label = "ios_tab_thumb_offset"
                        )

                        // Sliding Thumb Indicator (.cc-ios-tabs__thumb)
                        Box(
                            modifier = Modifier
                                .offset(x = indicatorOffset)
                                .width(tabWidth)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(999.dp))
                                .background(
                                    Brush.horizontalGradient(
                                        listOf(Color(0xFF8B5CF6), Color(0xFFA855F7))
                                    )
                                )
                                .border(
                                    BorderStroke(1.dp, Color(0x44FFFFFF)),
                                    shape = RoundedCornerShape(999.dp)
                                )
                        )

                        // Tab Item Labels (.cc-ios-tabs__item)
                        Row(
                            modifier = Modifier.fillMaxSize(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            categories.forEach { (id, label) ->
                                val isSelected = selectedCategory == id
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxHeight()
                                        .clip(RoundedCornerShape(999.dp))
                                        .clickable(
                                            interactionSource = remember { MutableInteractionSource() },
                                            indication = null
                                        ) {
                                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                            viewModel.setSelectedCategory(id)
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = label,
                                        color = if (isSelected) Color.White else Color(0xFF888B98),
                                        fontSize = 11.5.sp,
                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                        fontFamily = NdotFont,
                                        letterSpacing = 0.4.sp,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }

                    // FILTERS & ACTIONS TOOLBAR
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${filteredGroups.size} ${if (filteredGroups.size == 1) "title" else "titles"}",
                            color = Color(0xFF7E8088),
                            fontFamily = NdotFont,
                            fontSize = 11.5.sp,
                            letterSpacing = 0.5.sp
                        )

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            // Multi-Select Toggle Button
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (isMultiSelectMode) Color(0xFF2E1A47) else Color(0xFF1B1D25))
                                    .border(
                                        1.dp,
                                        if (isMultiSelectMode) Color(0xFFA855F7) else Color(0xFF2C2F3A),
                                        RoundedCornerShape(8.dp)
                                    )
                                    .clickable {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        isMultiSelectMode = !isMultiSelectMode
                                        if (!isMultiSelectMode) selectedGroupKeys.clear()
                                    }
                                    .padding(horizontal = 9.dp, vertical = 5.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Checklist,
                                        contentDescription = "Select multiple",
                                        tint = if (isMultiSelectMode) Color(0xFFC084FC) else Color(0xFFCBD5E1),
                                        modifier = Modifier.size(14.dp)
                                    )
                                    Text(
                                        text = if (isMultiSelectMode) "Done" else "Select",
                                        color = if (isMultiSelectMode) Color(0xFFC084FC) else Color.White,
                                        fontSize = 11.sp,
                                        fontFamily = NdotFont,
                                        letterSpacing = 0.5.sp
                                    )
                                }
                            }

                            // Filters & Sort Button
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (activeFilters.hasActiveFilters) Color(0xFF2E1A47) else Color(0xFF1B1D25))
                                    .border(
                                        1.dp,
                                        if (activeFilters.hasActiveFilters) Color(0xFFA855F7) else Color(0xFF2C2F3A),
                                        RoundedCornerShape(8.dp)
                                    )
                                    .clickable {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        showFilterSheet = true
                                    }
                                    .padding(horizontal = 9.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Tune,
                                    contentDescription = "Filters",
                                    tint = if (activeFilters.hasActiveFilters) Color(0xFFC084FC) else Color(0xFFA855F7),
                                    modifier = Modifier.size(13.dp)
                                )
                                Text(
                                    text = "Filters",
                                    color = Color.White,
                                    fontSize = 11.sp,
                                    fontFamily = NdotFont,
                                    letterSpacing = 0.5.sp
                                )
                                if (activeFilters.totalFilterCount > 0) {
                                    Box(
                                        modifier = Modifier
                                            .clip(CircleShape)
                                            .background(Color(0xFFA855F7))
                                            .padding(horizontal = 5.dp, vertical = 1.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = "${activeFilters.totalFilterCount}",
                                            color = Color.White,
                                            fontSize = 9.sp,
                                            fontWeight = FontWeight.Bold,
                                            fontFamily = NdotFont
                                        )
                                    }
                                } else {
                                    Icon(
                                        imageVector = Icons.Default.KeyboardArrowDown,
                                        contentDescription = null,
                                        tint = Color(0xFFA855F7),
                                        modifier = Modifier.size(13.dp)
                                    )
                                }
                            }
                        }
                    }

                    // POSTER GRID (Edge-to-Edge with Inset Padding)
                    if (filteredGroups.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .padding(horizontal = 20.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            if (isFiltering || allMedia.isNotEmpty()) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(28.dp),
                                    color = Color(0xFFA855F7),
                                    strokeWidth = 2.dp
                                )
                            } else {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.padding(horizontal = 32.dp)
                                ) {
                                    Text(
                                        text = if (searchQuery.isNotBlank()) "No Matching Media" else "Library is Empty",
                                        color = Color.White,
                                        fontSize = 16.sp,
                                        fontFamily = NdotFont,
                                        letterSpacing = 1.sp
                                    )
                                    Text(
                                        text = if (searchQuery.isNotBlank()) "Try another keyword or filter." else "Media files will appear here once monitored channels are indexed.",
                                        color = Color(0xFF717482),
                                        fontSize = 12.sp,
                                        textAlign = TextAlign.Center,
                                        lineHeight = 17.sp
                                    )
                                }
                            }
                        }
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                        ) {
                            LazyVerticalGrid(
                                columns = GridCells.Fixed(2),
                                state = gridState,
                                horizontalArrangement = Arrangement.spacedBy(14.dp),
                                verticalArrangement = Arrangement.spacedBy(18.dp),
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 6.dp, bottom = 100.dp)
                            ) {
                                items(displayedGroups, key = { it.key }) { group ->
                                    val isSelected = group.key in selectedGroupKeys
                                    PosterCard(
                                        group = group,
                                        isMultiSelectMode = isMultiSelectMode,
                                        isSelected = isSelected,
                                        onClick = {
                                            if (isMultiSelectMode) {
                                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                                if (isSelected) selectedGroupKeys.remove(group.key)
                                                else selectedGroupKeys.add(group.key)
                                            } else {
                                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                                selectedGroupKey = group.key
                                                viewModel.openMediaDetails(group.key)
                                            }
                                        },
                                        onLongClick = {
                                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                            if (!isMultiSelectMode) {
                                                quickActionGroup = group
                                            }
                                        }
                                    )
                                }

                                if (displayedCount < filteredGroups.size) {
                                    item(span = { GridItemSpan(2) }) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(vertical = 14.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(20.dp),
                                                color = Color(0xFFA855F7),
                                                strokeWidth = 2.dp
                                            )
                                        }
                                    }
                                }
                            }

                            // Smooth Top Fader Effect (Soft Gradient Fade-out for Posters on Scroll)
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(24.dp)
                                    .align(Alignment.TopCenter)
                                    .background(
                                        Brush.verticalGradient(
                                            colors = listOf(
                                                BackgroundOled,
                                                BackgroundOled.copy(alpha = 0.65f),
                                                Color.Transparent
                                            )
                                        )
                                    )
                            )
                        }
                    }
                }
            }
        }

        // MULTI-SELECT FLOATING ACTION BAR (Emil Kowalski style spring physics)
        AnimatedVisibility(
            visible = isMultiSelectMode,
            enter = slideInVertically(
                initialOffsetY = { it },
                animationSpec = spring(dampingRatio = 0.8f, stiffness = 400f)
            ) + fadeIn(),
            exit = slideOutVertically(
                targetOffsetY = { it },
                animationSpec = spring(dampingRatio = 0.8f, stiffness = 400f)
            ) + fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 86.dp, start = 16.dp, end = 16.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = Color(0xFF14151E),
                border = BorderStroke(1.dp, Color(0xFF8B5CF6).copy(alpha = 0.7f)),
                shadowElevation = 16.dp
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    IconButton(
                        onClick = {
                            isMultiSelectMode = false
                            selectedGroupKeys.clear()
                        },
                        modifier = Modifier.size(32.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Cancel",
                            tint = Color(0xFF9CA3AF),
                            modifier = Modifier.size(18.dp)
                        )
                    }

                    Text(
                        text = "${selectedGroupKeys.size} selected",
                        color = Color.White,
                        fontFamily = NdotFont,
                        fontSize = 12.sp
                    )

                    // Select All / Deselect All
                    Text(
                        text = if (selectedGroupKeys.size == filteredGroups.size && filteredGroups.isNotEmpty()) "Deselect" else "Select All",
                        color = Color(0xFFC084FC),
                        fontFamily = NdotFont,
                        fontSize = 11.sp,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                if (selectedGroupKeys.size == filteredGroups.size) {
                                    selectedGroupKeys.clear()
                                } else {
                                    selectedGroupKeys.clear()
                                    selectedGroupKeys.addAll(filteredGroups.map { it.key })
                                }
                            }
                            .padding(horizontal = 6.dp, vertical = 4.dp)
                    )

                    val isHideTab = selectedCategory == "hide"
                    Button(
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            val groupsToUpdate = mediaGroups.filter { it.key in selectedGroupKeys }
                            viewModel.setMultipleGroupsHidden(groupsToUpdate, hide = !isHideTab)
                            isMultiSelectMode = false
                            selectedGroupKeys.clear()
                        },
                        enabled = selectedGroupKeys.isNotEmpty(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isHideTab) Color(0xFF059669) else Color(0xFFDC2626),
                            disabledContainerColor = Color(0xFF262837)
                        ),
                        shape = RoundedCornerShape(999.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                    ) {
                        Icon(
                            imageVector = if (isHideTab) Icons.Default.Visibility else Icons.Default.VisibilityOff,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = Color.White
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = if (isHideTab) "Unhide (${selectedGroupKeys.size})" else "Hide (${selectedGroupKeys.size})",
                            color = Color.White,
                            fontFamily = NdotFont,
                            fontSize = 11.5.sp
                        )
                    }
                }
            }
        }

        // DYNAMIC FILTER BOTTOM SHEET
        if (showFilterSheet) {
            FilterBottomSheet(
                options = availableFilterOptions,
                activeFilters = activeFilters,
                onApply = { updated ->
                    activeFilters = updated
                    showFilterSheet = false
                },
                onDismiss = { showFilterSheet = false }
            )
        }

        // QUICK ACTION MODAL (Emil Kowalski style spring pop-out on poster long-press)
        if (quickActionGroup != null) {
            QuickActionModal(
                group = quickActionGroup!!,
                onDismiss = { quickActionGroup = null },
                onToggleHide = {
                    val g = quickActionGroup!!
                    quickActionGroup = null
                    viewModel.setGroupHidden(g, hide = !g.isHidden)
                },
                onStartMultiSelect = {
                    val g = quickActionGroup!!
                    quickActionGroup = null
                    isMultiSelectMode = true
                    selectedGroupKeys.clear()
                    selectedGroupKeys.add(g.key)
                }
            )
        }
    }
}

/**
 * Minimalist Poster Grid Item with Multi-Select & Long-Press Support
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PosterCard(
    group: MediaGroup,
    isMultiSelectMode: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()

    // Emil Kowalski Principle: Pressable media cards must have active scale feedback (0.955f)
    val cardScale by animateFloatAsState(
        targetValue = if (isPressed) 0.955f else if (isSelected) 0.97f else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        label = "poster_card_press"
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .scale(cardScale)
            .clip(RoundedCornerShape(14.dp))
            .combinedClickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
                onLongClick = onLongClick
            ),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        // Clean Poster art (Overlay quality pills removed as requested to avoid messy look)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .clip(RoundedCornerShape(14.dp))
                .border(
                    BorderStroke(
                        if (isSelected) 2.dp else 1.dp,
                        if (isSelected) Color(0xFFA855F7) else Color(0xFF2A1C3C)
                    ),
                    RoundedCornerShape(14.dp)
                )
        ) {
            RemoteImage(
                url = group.posterUrl,
                contentDescription = group.title,
                isSeries = group.type == "series" || group.type == "anime",
                modifier = Modifier.fillMaxSize()
            )

            // Multi-Select Checkbox overlay
            if (isMultiSelectMode) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                        .size(24.dp)
                        .clip(CircleShape)
                        .background(if (isSelected) Color(0xFFA855F7) else Color(0x99000000))
                        .border(
                            BorderStroke(
                                1.5.dp,
                                if (isSelected) Color.White else Color(0x99FFFFFF)
                            ),
                            CircleShape
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    if (isSelected) {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = "Selected",
                            tint = Color.White,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                }
            }

            // Hidden status indicator pill
            if (group.isHidden) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(6.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color(0xFFDC2626).copy(alpha = 0.9f))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.VisibilityOff,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(9.dp)
                        )
                        Text(
                            text = "HIDDEN",
                            color = Color.White,
                            fontFamily = NdotFont,
                            fontSize = 8.5.sp
                        )
                    }
                }
            }

            // Clean Episode Count badge for Series/Anime (Bottom Left)
            if (group.type == "series" || group.type == "anime") {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(6.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color(0xFF6B21A8).copy(alpha = 0.85f))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = "${group.distinctEpisodeCount} EPS",
                        color = Color.White,
                        fontFamily = NdotFont,
                        fontSize = 9.sp
                    )
                }
            }
        }

        // Title in NORMAL FONT (SemiBold, clear and legible)
        Text(
            text = group.title,
            color = Color.White,
            fontFamily = FontFamily.Default,
            fontWeight = FontWeight.SemiBold,
            fontSize = 13.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )

        // Year · Type · Total Aggregated Size
        val yearText = group.year?.takeIf { it.isNotBlank() } ?: "2026"
        val subtitle = if (group.formattedTotalSize.isNotBlank()) {
            "$yearText · ${group.type.uppercase()} · ${group.formattedTotalSize}"
        } else {
            "$yearText · ${group.type.uppercase()}"
        }
        Text(
            text = subtitle,
            color = Color(0xFFA855F7),
            fontFamily = FontFamily.Default,
            fontWeight = FontWeight.Medium,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * Long-Press Quick Action Pop-out Modal (Emil Kowalski micro-interaction)
 */
@Composable
private fun QuickActionModal(
    group: MediaGroup,
    onDismiss: () -> Unit,
    onToggleHide: () -> Unit,
    onStartMultiSelect: () -> Unit
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        var visible by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) { visible = true }

        val scale by animateFloatAsState(
            targetValue = if (visible) 1f else 0.88f,
            animationSpec = spring(
                dampingRatio = 0.76f,
                stiffness = 380f
            ),
            label = "modal_scale"
        )
        val alpha by animateFloatAsState(
            targetValue = if (visible) 1f else 0f,
            animationSpec = tween(180),
            label = "modal_alpha"
        )

        // Floating Title Hover Effect
        val infiniteTransition = rememberInfiniteTransition(label = "title_hover")
        val hoverOffsetY by infiniteTransition.animateFloat(
            initialValue = 0f,
            targetValue = -3f,
            animationSpec = infiniteRepeatable(
                animation = tween(1400, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "hover_anim"
        )

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.82f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss
                ),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        this.alpha = alpha
                    }
                    .padding(24.dp)
                    .widthIn(max = 330.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(Color(0xFF14151E))
                    .border(
                        BorderStroke(
                            1.5.dp,
                            Brush.verticalGradient(
                                listOf(
                                    Color(0xFFA855F7).copy(alpha = 0.6f),
                                    Color(0xFF2E1A47)
                                )
                            )
                        ),
                        RoundedCornerShape(24.dp)
                    )
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {}
                    .padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // Scaled Pop-out Poster
                Box(
                    modifier = Modifier
                        .width(150.dp)
                        .aspectRatio(2f / 3f)
                        .clip(RoundedCornerShape(16.dp))
                        .border(
                            BorderStroke(1.5.dp, Color(0xFFA855F7).copy(alpha = 0.8f)),
                            RoundedCornerShape(16.dp)
                        )
                ) {
                    RemoteImage(
                        url = group.posterUrl,
                        contentDescription = group.title,
                        isSeries = group.type == "series" || group.type == "anime",
                        modifier = Modifier.fillMaxSize()
                    )

                    if (group.type == "series" || group.type == "anime") {
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .padding(6.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(Color(0xFF6B21A8).copy(alpha = 0.9f))
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        ) {
                            Text(
                                text = "${group.distinctEpisodeCount} EPS",
                                color = Color.White,
                                fontFamily = NdotFont,
                                fontSize = 9.sp
                            )
                        }
                    }
                }

                // Title with subtle floating hover effect
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.graphicsLayer { translationY = hoverOffsetY }
                ) {
                    Text(
                        text = group.title,
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${group.year ?: "2026"} · ${group.type.uppercase()} · ${group.formattedTotalSize}",
                        color = Color(0xFF9CA3AF),
                        fontFamily = NdotFont,
                        fontSize = 10.5.sp,
                        letterSpacing = 0.5.sp
                    )
                }

                HorizontalDivider(color = Color(0xFF262837), thickness = 1.dp)

                // Actions: Hide/Unhide
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (group.isHidden) Color(0xFF064E3B) else Color(0xFF450A0A))
                        .border(
                            1.dp,
                            if (group.isHidden) Color(0xFF10B981) else Color(0xFFEF4444),
                            RoundedCornerShape(14.dp)
                        )
                        .clickable(onClick = onToggleHide)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = if (group.isHidden) Icons.Default.Visibility else Icons.Default.VisibilityOff,
                        contentDescription = null,
                        tint = if (group.isHidden) Color(0xFF34D399) else Color(0xFFFCA5A5),
                        modifier = Modifier.size(20.dp)
                    )
                    Column {
                        Text(
                            text = if (group.isHidden) "Unhide Title" else "Hide & Blacklist",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                            fontFamily = NdotFont
                        )
                        Text(
                            text = if (group.isHidden) "Restore to Library and Stremio addon" else "Remove from Library & Stremio streams",
                            color = if (group.isHidden) Color(0xFF6EE7B7) else Color(0xFFFCA5A5),
                            fontSize = 10.sp
                        )
                    }
                }

                // Action: Select Multiple
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFF1F212D))
                        .border(1.dp, Color(0xFF323648), RoundedCornerShape(14.dp))
                        .clickable(onClick = onStartMultiSelect)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Checklist,
                        contentDescription = null,
                        tint = Color(0xFFC084FC),
                        modifier = Modifier.size(20.dp)
                    )
                    Column {
                        Text(
                            text = "Select Multiple",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                            fontFamily = NdotFont
                        )
                        Text(
                            text = "Batch hide or unhide multiple titles",
                            color = Color(0xFF9CA3AF),
                            fontSize = 10.sp
                        )
                    }
                }

                // Close Button
                Text(
                    text = "Close",
                    color = Color(0xFF717482),
                    fontSize = 12.sp,
                    fontFamily = NdotFont,
                    modifier = Modifier
                        .clickable(onClick = onDismiss)
                        .padding(top = 2.dp)
                )
            }
        }
    }
}

/**
 * Modern Filter & Sort Bottom Sheet with Dynamic Multi-Select Chips
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun FilterBottomSheet(
    options: FilterSheetOptions,
    activeFilters: ActiveFilters,
    onApply: (ActiveFilters) -> Unit,
    onDismiss: () -> Unit
) {
    var tempFilters by remember { mutableStateOf(activeFilters) }
    val haptic = LocalHapticFeedback.current

    val availableResolutions = options.resolutions
    val availableEditions = options.editions
    val availablePlatforms = options.platforms
    val availableAudios = options.audios

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF12131A),
        contentColor = Color.White,
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(vertical = 10.dp)
                    .width(36.dp)
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF3F414D))
            )
        },
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 36.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Header Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Filters & Sorting",
                    color = Color.White,
                    fontFamily = NdotFont,
                    fontSize = 16.sp,
                    letterSpacing = 0.8.sp
                )

                if (tempFilters.hasActiveFilters) {
                    Text(
                        text = "Reset All",
                        color = Color(0xFFC084FC),
                        fontFamily = NdotFont,
                        fontSize = 12.sp,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                tempFilters = ActiveFilters()
                            }
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            // 1. Sort Section
            FilterSection(title = "SORT BY") {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    LibrarySortOrder.values().forEach { order ->
                        val isSelected = tempFilters.sortOrder == order
                        FilterChipItem(
                            label = order.label,
                            isSelected = isSelected,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                tempFilters = tempFilters.copy(sortOrder = order)
                            }
                        )
                    }
                }
            }

            // 2. Resolution Section
            if (availableResolutions.isNotEmpty()) {
                FilterSection(title = "RESOLUTION") {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        availableResolutions.forEach { (res, count) ->
                            val isSelected = res in tempFilters.resolutions
                            FilterChipItem(
                                label = "$res ($count)",
                                isSelected = isSelected,
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    val updated = if (isSelected) tempFilters.resolutions - res else tempFilters.resolutions + res
                                    tempFilters = tempFilters.copy(resolutions = updated)
                                }
                            )
                        }
                    }
                }
            }

            // 3. Edition & Quality Section
            if (availableEditions.isNotEmpty()) {
                FilterSection(title = "EDITION & QUALITY") {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        availableEditions.forEach { (ed, count) ->
                            val isSelected = ed in tempFilters.editions
                            FilterChipItem(
                                label = "$ed ($count)",
                                isSelected = isSelected,
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    val updated = if (isSelected) tempFilters.editions - ed else tempFilters.editions + ed
                                    tempFilters = tempFilters.copy(editions = updated)
                                }
                            )
                        }
                    }
                }
            }

            // 4. Platform & Source Section
            if (availablePlatforms.isNotEmpty()) {
                FilterSection(title = "PLATFORM & SOURCE") {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        availablePlatforms.forEach { (plat, count) ->
                            val isSelected = plat in tempFilters.platforms
                            FilterChipItem(
                                label = "$plat ($count)",
                                isSelected = isSelected,
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    val updated = if (isSelected) tempFilters.platforms - plat else tempFilters.platforms + plat
                                    tempFilters = tempFilters.copy(platforms = updated)
                                }
                            )
                        }
                    }
                }
            }

            // 5. Audio & Languages Section
            if (availableAudios.isNotEmpty()) {
                FilterSection(title = "AUDIO & LANGUAGES") {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        availableAudios.forEach { (aud, count) ->
                            val isSelected = aud in tempFilters.audioLanguages
                            FilterChipItem(
                                label = "$aud ($count)",
                                isSelected = isSelected,
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    val updated = if (isSelected) tempFilters.audioLanguages - aud else tempFilters.audioLanguages + aud
                                    tempFilters = tempFilters.copy(audioLanguages = updated)
                                }
                            )
                        }
                    }
                }
            }

            // Apply Button
            Button(
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onApply(tempFilters)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .clip(RoundedCornerShape(14.dp)),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFFA855F7)
                )
            ) {
                Text(
                    text = "Apply Filters",
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    fontFamily = NdotFont,
                    fontSize = 13.sp,
                    letterSpacing = 0.6.sp
                )
            }
        }
    }
}

@Composable
private fun FilterSection(
    title: String,
    content: @Composable () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = title,
            color = Color(0xFF717482),
            fontFamily = NdotFont,
            fontSize = 11.sp,
            letterSpacing = 0.6.sp
        )
        content()
    }
}

@Composable
private fun FilterChipItem(
    label: String,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(
                if (isSelected) Brush.horizontalGradient(listOf(Color(0xFF8B5CF6), Color(0xFFA855F7)))
                else Brush.horizontalGradient(listOf(Color(0xFF1B1D25), Color(0xFF1B1D25)))
            )
            .border(
                BorderStroke(
                    1.dp,
                    if (isSelected) Color(0x66FFFFFF) else Color(0xFF2C2F3A)
                ),
                shape = RoundedCornerShape(999.dp)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (isSelected) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(12.dp)
                )
            }
            Text(
                text = label,
                color = if (isSelected) Color.White else Color(0xFFCBD5E1),
                fontSize = 12.sp,
                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal
            )
        }
    }
}

/**
 * Apple TV Style ClearLogo or Bold Typography with Automatic Fallback
 */
@Composable
private fun RemoteLogoOrTitle(
    logoUrl: String?,
    fallbackTitle: String,
    modifier: Modifier = Modifier
) {
    var logoLoaded by remember(logoUrl) { mutableStateOf(false) }
    var logoFailed by remember(logoUrl) { mutableStateOf(false) }
    var bitmap by remember(logoUrl) { mutableStateOf<ImageBitmap?>(null) }
    val context = LocalContext.current.applicationContext

    LaunchedEffect(logoUrl) {
        if (logoUrl.isNullOrBlank()) {
            logoFailed = true
            return@LaunchedEffect
        }
        val cached = ImageMemoryCache.get("logo:$logoUrl")
        if (cached != null) {
            bitmap = cached
            logoLoaded = true
            return@LaunchedEffect
        }
        withContext(Dispatchers.IO) {
            try {
                val client = getImageHttpClient(context)
                val req = Request.Builder()
                    .url(logoUrl)
                    .header("User-Agent", "NoxMedia/1.0 (Android)")
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val bytes = resp.body?.bytes()
                        if (bytes != null && bytes.isNotEmpty()) {
                            val decoded = decodeBitmapDownsampled(bytes, 720)
                            if (decoded != null) {
                                val imgBmp = decoded.asImageBitmap()
                                ImageMemoryCache.put("logo:$logoUrl", imgBmp)
                                withContext(Dispatchers.Main) {
                                    bitmap = imgBmp
                                    logoLoaded = true
                                }
                            } else {
                                withContext(Dispatchers.Main) { logoFailed = true }
                            }
                        }
                    } else {
                        withContext(Dispatchers.Main) { logoFailed = true }
                    }
                }
            } catch (_: Exception) {
                withContext(Dispatchers.Main) { logoFailed = true }
            }
        }
    }

    if (logoLoaded && bitmap != null) {
        Image(
            bitmap = bitmap!!,
            contentDescription = fallbackTitle,
            modifier = modifier
                .heightIn(max = 66.dp)
                .fillMaxWidth(0.72f),
            contentScale = ContentScale.Fit,
            alignment = Alignment.Center
        )
    } else {
        Text(
            text = fallbackTitle,
            color = Color.White,
            fontFamily = FontFamily.Default,
            fontWeight = FontWeight.ExtraBold,
            fontSize = 24.sp,
            letterSpacing = (-0.5).sp,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = modifier.fillMaxWidth(0.9f)
        )
    }
}

/**
 * Full-Screen Content Details View (Apple TV+ Inspired Ultra-Premium Design)
 */
@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun ContentDetailsScreen(
    group: MediaGroup,
    allGroups: List<MediaGroup> = emptyList(),
    viewModel: MainAppViewModel,
    streamBaseUrl: String,
    onBack: () -> Unit,
    onCopyStream: (String) -> Unit,
    onRefreshMetadata: () -> Unit
) {
    val haptic = LocalHapticFeedback.current
    val serverConfig by viewModel.config.collectAsState()
    val isSeries = group.type == "series" || group.type == "anime"
    var showRescanDialog by remember { mutableStateOf(false) }
    var showMergeDialog by remember { mutableStateOf(false) }
    var showManageDbDialog by remember { mutableStateOf(false) }
    var showPosterZoomDialog by remember { mutableStateOf(false) }
    var isOverviewExpanded by remember { mutableStateOf(false) }

    val visualSpecs = remember(group) {
        extractMediaVisualSpecs(group)
    }

    val detectedVersions = remember(group.items) {
        detectMediaVersions(group.items)
    }

    // Group episodes by Season for series
    val seasonMap = remember(group.items) {
        if (isSeries) {
            group.items.groupBy { it.season ?: 1 }.toSortedMap()
        } else {
            sortedMapOf()
        }
    }

    var selectedSeason by remember(group.key) {
        mutableStateOf(seasonMap.keys.firstOrNull() ?: 1)
    }

    // ClearLogo URL candidate from Metahub
    val effectiveLogoUrl = remember(group.imdbId) {
        group.imdbId?.takeIf { it.startsWith("tt") }?.let { id ->
            "https://images.metahub.space/logo/medium/$id/img"
        }
    }

    if (showRescanDialog) {
        RescanMetadataDialog(
            group = group,
            viewModel = viewModel,
            onDismiss = { showRescanDialog = false },
            onSynced = {
                showRescanDialog = false
            }
        )
    }

    if (showMergeDialog) {
        MergeTitlesDialog(
            currentGroup = group,
            allGroups = allGroups,
            onDismiss = { showMergeDialog = false },
            onMerge = { target ->
                showMergeDialog = false
                viewModel.mergeMediaGroups(sourceGroup = group, targetGroup = target)
            }
        )
    }

    if (showManageDbDialog) {
        ManageDatabaseIdentifiersDialog(
            group = group,
            config = serverConfig,
            onDismiss = { showManageDbDialog = false },
            onSave = { imdb, tmdb, tvdb, kitsu, priority, reSync ->
                showManageDbDialog = false
                viewModel.updateGroupDatabaseIdentifiers(
                    group = group,
                    imdbId = imdb,
                    tmdbId = tmdb,
                    tvdbId = tvdb,
                    kitsuId = kitsu,
                    dbPriority = priority,
                    reSync = reSync
                )
            }
        )
    }

    // Full-Screen High-Res Poster Zoom Popup Window
    if (showPosterZoomDialog) {
        Dialog(
            onDismissRequest = { showPosterZoomDialog = false },
            properties = DialogProperties(
                usePlatformDefaultWidth = false,
                dismissOnBackPress = true,
                dismissOnClickOutside = true
            )
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.94f))
                    .clickable { showPosterZoomDialog = false },
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    modifier = Modifier
                        .padding(horizontal = 22.dp, vertical = 24.dp)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { /* Avoid closing when tapping directly on image area */ }
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = group.title,
                            color = Color.White,
                            fontFamily = FontFamily.Default,
                            fontWeight = FontWeight.Bold,
                            fontSize = 17.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).padding(end = 10.dp)
                        )

                        IconButton(
                            onClick = { showPosterZoomDialog = false },
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(Color(0x33FFFFFF))
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Close",
                                tint = Color.White,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }

                    RemoteImage(
                        url = group.posterUrl,
                        contentDescription = group.title,
                        isSeries = isSeries,
                        modifier = Modifier
                            .fillMaxWidth(0.92f)
                            .aspectRatio(2f / 3f)
                            .clip(RoundedCornerShape(16.dp))
                            .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(16.dp)),
                        contentScale = ContentScale.Crop,
                        size = PosterSize.DETAIL
                    )
                }
            }
        }
    }

    val scrollState = rememberScrollState()

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF070709))
    ) {
        // ==================== 1. PARALLAX HERO BACKDROP (3D Motion Depth) ====================
        val heroImageUrl = group.backdropUrl?.takeIf { it.isNotBlank() } ?: group.posterUrl
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(370.dp)
                .graphicsLayer {
                    // Smooth parallax: moves at ~0.45x scroll speed
                    translationY = -scrollState.value * 0.45f
                    // 3D scale and gentle depth
                    val scaleProgress = (scrollState.value / 750f).coerceIn(0f, 1f)
                    scaleX = 1f + (scaleProgress * 0.08f)
                    scaleY = 1f + (scaleProgress * 0.08f)
                    // OLED black fade
                    alpha = (1f - (scrollState.value / 520f)).coerceIn(0.06f, 1f)
                }
        ) {
            if (!heroImageUrl.isNullOrBlank()) {
                RemoteImage(
                    url = heroImageUrl,
                    contentDescription = group.title,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                    size = PosterSize.HERO
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(Color(0xFF1E102F), Color(0xFF070709))
                            )
                        )
                )
            }

            // Top vignette for clear status bar
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(110.dp)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                Color.Black.copy(alpha = 0.65f),
                                Color.Transparent
                            )
                        )
                    )
            )

            // Apple TV Signature Bottom Gradient (Seamless OLED Black fade)
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                Color.Transparent,
                                Color(0xFF070709).copy(alpha = 0.25f),
                                Color(0xFF070709).copy(alpha = 0.85f),
                                Color(0xFF070709)
                            )
                        )
                    )
            )
        }

        // ==================== SCROLLABLE CONTENT COLUMN ====================
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
        ) {
            // Spacer allowing the hero backdrop to be prominently visible
            Spacer(modifier = Modifier.height(175.dp))

            // Hero Center & Bottom: Logo / Title + Metadata Line (with foreground parallax)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer {
                        translationY = -scrollState.value * 0.14f
                        alpha = (1f - (scrollState.value / 420f)).coerceIn(0f, 1f)
                    }
                    .padding(horizontal = 20.dp, vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Text Logo / Graphic Artwork (Fallback: Bold Typography)
                RemoteLogoOrTitle(
                    logoUrl = effectiveLogoUrl,
                    fallbackTitle = group.title
                )

                // Metadata Row (Apple TV style: Year • Type • Rating)
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = visualSpecs.year,
                        color = Color(0xFFD1D5DB),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )

                    Text(text = "•", color = Color(0xFF6B7280), fontSize = 11.sp)

                    Text(
                        text = group.type.uppercase(),
                        color = Color(0xFFA855F7),
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold
                    )

                    if (isSeries) {
                        val seasonCount = seasonMap.size
                        val seasonTxt = if (seasonCount <= 1) "1 Season" else "$seasonCount Seasons"
                        Text(text = "•", color = Color(0xFF6B7280), fontSize = 11.sp)
                        Text(
                            text = seasonTxt,
                            color = Color(0xFFD1D5DB),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }

                    Text(text = "•", color = Color(0xFF6B7280), fontSize = 11.sp)

                    // Gold Star Rating Badge
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Text(text = "★", color = Color(0xFFFBBF24), fontSize = 10.sp)
                        Text(
                            text = visualSpecs.rating,
                            color = Color(0xFFFBBF24),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                // Disney+ Style Minimal Badges Row (4K • Dolby Vision • IMAX Enhanced • Dolby TrueHD • HI • EN)
                DisneyBadgesRow(
                    visualSpecs = visualSpecs,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }

            Spacer(modifier = Modifier.height(14.dp))

        // ==================== 2. PRIMARY ACTION BUTTONS: FIX MATCH, MERGE, POSTER ====================
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Clear Labeled Primary Button: Fix Metadata Match
            Surface(
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    showRescanDialog = true
                },
                shape = CircleShape,
                color = Color.White,
                modifier = Modifier
                    .weight(1f)
                    .height(44.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.Search,
                        contentDescription = "Fix Match",
                        tint = Color.Black,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Fix Metadata Match",
                        color = Color.Black,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.5.sp
                    )
                }
            }

            // Merge with Another Title in Library Button
            Surface(
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    showMergeDialog = true
                },
                shape = CircleShape,
                color = Color(0xFF191B24),
                border = BorderStroke(0.8.dp, Color(0x33FFFFFF)),
                modifier = Modifier.size(44.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Default.Layers,
                        contentDescription = "Merge with another title",
                        tint = Color(0xFFA855F7),
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            // Right Action: View High-Res Poster
            Surface(
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    showPosterZoomDialog = true
                },
                shape = CircleShape,
                color = Color(0xFF191B24),
                border = BorderStroke(0.8.dp, Color(0x33FFFFFF)),
                modifier = Modifier.size(44.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Default.Image,
                        contentDescription = "View Poster",
                        tint = Color.White,
                        modifier = Modifier.size(19.dp)
                    )
                }
            }
        }

        // Library Storage Pill Indicator
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 10.dp, bottom = 4.dp),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = Color(0x14FFFFFF),
                border = BorderStroke(0.5.dp, Color(0x28FFFFFF))
            ) {
                Text(
                    text = "${visualSpecs.totalSize} in Library • ${group.items.size} files",
                    color = Color(0xFF9CA3AF),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp)
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        // ==================== 3. SYNOPSIS / OVERVIEW ====================
        if (!group.overview.isNullOrBlank()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                val overviewText = group.overview.trim()
                val isLong = overviewText.length > 180

                Text(
                    text = if (isLong && !isOverviewExpanded) overviewText.take(180) + "..." else overviewText,
                    color = Color(0xFFD4D4D8),
                    fontSize = 12.5.sp,
                    lineHeight = 18.sp
                )

                if (isLong) {
                    Text(
                        text = if (isOverviewExpanded) "Less" else "More",
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp,
                        modifier = Modifier
                            .clickable { isOverviewExpanded = !isOverviewExpanded }
                            .padding(vertical = 2.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(18.dp))
        }

        // ==================== 4. VERSIONS IN LIBRARY (Detected OTT) ====================
        if (detectedVersions.isNotEmpty()) {
            MediaVersionsSection(
                versions = detectedVersions,
                isSeries = isSeries,
                onToggleHideVersion = { items, hide ->
                    viewModel.setMediaItemsHidden(items.map { it.id }, hide)
                }
            )
            Spacer(modifier = Modifier.height(20.dp))
        }

        // ==================== 5. SEASONS & EPISODES / MOVIE STREAMS ====================
        if (!isSeries) {
            // MOVIE STREAMS LIST
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "MOVIE STREAMS (${group.items.size})",
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp
                    )
                    Text(
                        text = group.formattedTotalSize,
                        color = Color(0xFF8E909A),
                        fontSize = 11.5.sp
                    )
                }

                group.items.forEach { streamItem ->
                    MovieStreamItemRow(
                        item = streamItem,
                        backdropUrl = group.backdropUrl ?: group.posterUrl,
                        onToggleHide = {
                            viewModel.toggleHideMedia(streamItem.id)
                        },
                        onCopy = {
                            val encodedName = try {
                                URLEncoder.encode(streamItem.fileName.ifBlank { "movie.mp4" }, "UTF-8").replace("+", "%20")
                            } catch (_: Exception) {
                                "movie.mp4"
                            }
                            val streamUrl = "$streamBaseUrl/stream/video/${streamItem.channelId}/${streamItem.messageId}/$encodedName"
                            onCopyStream(streamUrl)
                        }
                    )
                }
            }
        } else {
            // SERIES SEASONS & 16:9 EPISODES
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // Multi-Season Selector Pills (Edge-to-Edge with start/end content padding)
                if (seasonMap.size > 1) {
                    LazyRow(
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 20.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        items(seasonMap.keys.toList()) { seasonNum ->
                            val isSelected = seasonNum == selectedSeason
                            Surface(
                                shape = RoundedCornerShape(20.dp),
                                color = if (isSelected) Color.White else Color(0xFF14151C),
                                border = BorderStroke(0.5.dp, if (isSelected) Color.White else Color(0x33FFFFFF)),
                                modifier = Modifier.clickable { selectedSeason = seasonNum }
                            ) {
                                Text(
                                    text = "Season $seasonNum",
                                    color = if (isSelected) Color.Black else Color(0xFFD1D5DB),
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                    fontSize = 12.sp,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
                                )
                            }
                        }
                    }
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    val currentSeasonItems = seasonMap[selectedSeason] ?: group.items
                    val distinctEps = currentSeasonItems.map { it.episode ?: 1 }.distinct()
                    val seasonTotalSize = currentSeasonItems.sumOf { it.sizeBytes }.let { bytes ->
                        if (bytes <= 0L) "0 MB"
                        else {
                            val gb = bytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
                            if (gb >= 1.0) String.format(java.util.Locale.US, "%.1f GB", gb)
                            else String.format(java.util.Locale.US, "%.0f MB", bytes.toDouble() / (1024.0 * 1024.0))
                        }
                    }

                    var isSeasonExpanded by remember(group.key, selectedSeason) { mutableStateOf(true) }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { isSeasonExpanded = !isSeasonExpanded }
                            .padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "Season $selectedSeason",
                                color = Color.White,
                                fontWeight = FontWeight.Bold,
                                fontSize = 15.sp
                            )
                            Icon(
                                imageVector = if (isSeasonExpanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                                contentDescription = if (isSeasonExpanded) "Collapse Season" else "Expand Season",
                                tint = Color(0xFF94A3B8),
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Text(
                            text = "${distinctEps.size} Episodes • $seasonTotalSize",
                            color = Color(0xFF8E909A),
                            fontSize = 12.sp
                        )
                    }

                    // Group files by Episode number
                    val episodesGrouped = remember(currentSeasonItems) {
                        currentSeasonItems.groupBy { it.episode ?: 1 }.toSortedMap()
                    }

                    AnimatedVisibility(
                        visible = isSeasonExpanded,
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut()
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            episodesGrouped.forEach { (epNum, epItems) ->
                                EpisodeGroupAccordionRow(
                                    epNum = epNum,
                                    epItems = epItems,
                                    showTitle = group.title,
                                    groupImdbId = group.imdbId,
                                    groupBackdropUrl = group.backdropUrl,
                                    groupPosterUrl = group.posterUrl,
                                    onToggleHide = { item ->
                                        viewModel.toggleHideMedia(item.id)
                                    },
                                    onCopyStream = { streamUrl ->
                                        onCopyStream(streamUrl)
                                    },
                                    streamBaseUrl = streamBaseUrl
                                )
                            }
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(24.dp))

        // ==================== 6. ABOUT & SPECIFICATIONS (Redesigned) ====================
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(Color(0xFFA855F7))
                )
                Text(
                    text = "ABOUT & SPECIFICATIONS",
                    color = Color.White,
                    fontFamily = NdotFont,
                    fontSize = 12.sp,
                    letterSpacing = 0.8.sp
                )
            }

            Surface(
                shape = RoundedCornerShape(18.dp),
                color = Color(0xFF101117),
                border = BorderStroke(1.dp, Color(0xFF1F222E)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    // Block 1: Identifiers / Databases (IMDb, TMDb, Kitsu, TVDB)
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "DATABASE IDENTIFIERS",
                                color = Color(0xFF717482),
                                fontFamily = NdotFont,
                                fontSize = 9.5.sp,
                                letterSpacing = 0.5.sp
                            )

                            // Manage IDs & Priority Button
                            Surface(
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    showManageDbDialog = true
                                },
                                shape = RoundedCornerShape(6.dp),
                                color = Color(0xFF1E212D),
                                border = BorderStroke(0.6.dp, Color(0x44FFFFFF))
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Tune,
                                        contentDescription = "Manage IDs",
                                        tint = Color(0xFF38BDF8),
                                        modifier = Modifier.size(11.dp)
                                    )
                                    Text(
                                        text = "MANAGE",
                                        color = Color(0xFF38BDF8),
                                        fontSize = 9.sp,
                                        fontFamily = NdotFont,
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = 0.4.sp
                                    )
                                }
                            }
                        }

                        val primaryProvider = group.dbPriority?.split(",")?.firstOrNull()?.trim()?.lowercase()

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            // IMDb ID pill
                            Surface(
                                onClick = { showManageDbDialog = true },
                                shape = RoundedCornerShape(8.dp),
                                color = Color(0xFF1B1914),
                                border = BorderStroke(1.dp, if (primaryProvider == "imdb") Color(0xFFFBBF24) else Color(0x66FBBF24))
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                                ) {
                                    Text("IMDb", color = Color(0xFFFBBF24), fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                                    Text(
                                        text = group.imdbId ?: "N/A",
                                        color = Color.White,
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        fontFamily = FontFamily.Monospace,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                    if (primaryProvider == "imdb") {
                                        Text(
                                            text = "★",
                                            color = Color(0xFFFBBF24),
                                            fontSize = 9.sp
                                        )
                                    }
                                }
                            }

                            // TMDb ID pill
                            if (group.tmdbId != null && group.tmdbId > 0) {
                                Surface(
                                    onClick = { showManageDbDialog = true },
                                    shape = RoundedCornerShape(8.dp),
                                    color = Color(0xFF121924),
                                    border = BorderStroke(1.dp, if (primaryProvider == "tmdb") Color(0xFF60A5FA) else Color(0x6660A5FA))
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                                    ) {
                                        Text("TMDB", color = Color(0xFF60A5FA), fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                                        Text(
                                            text = group.tmdbId.toString(),
                                            color = Color.White,
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            fontFamily = FontFamily.Monospace,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                        if (primaryProvider == "tmdb") {
                                            Text(
                                                text = "★",
                                                color = Color(0xFF60A5FA),
                                                fontSize = 9.sp
                                            )
                                        }
                                    }
                                }
                            }

                            // Kitsu Anime ID pill
                            val kitsuId = group.kitsuId ?: group.items.firstOrNull { (it.kitsuId ?: 0) > 0 }?.kitsuId
                            if (kitsuId != null && kitsuId > 0) {
                                Surface(
                                    onClick = { showManageDbDialog = true },
                                    shape = RoundedCornerShape(8.dp),
                                    color = Color(0xFF221612),
                                    border = BorderStroke(1.dp, if (primaryProvider == "kitsu") Color(0xFFFF7A00) else Color(0x66FF7A00))
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                                    ) {
                                        Text("KITSU", color = Color(0xFFFF7A00), fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                                        Text(
                                            text = "#$kitsuId",
                                            color = Color.White,
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            fontFamily = FontFamily.Monospace,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                        if (primaryProvider == "kitsu") {
                                            Text(
                                                text = "★",
                                                color = Color(0xFFFF7A00),
                                                fontSize = 9.sp
                                            )
                                        }
                                    }
                                }
                            }

                            // TVDB ID pill
                            val tvdbId = group.tvdbId ?: group.items.firstOrNull { (it.tvdbId ?: 0) > 0 }?.tvdbId
                            if (tvdbId != null && tvdbId > 0) {
                                Surface(
                                    onClick = { showManageDbDialog = true },
                                    shape = RoundedCornerShape(8.dp),
                                    color = Color(0xFF14201A),
                                    border = BorderStroke(1.dp, if (primaryProvider == "tvdb") Color(0xFF34D399) else Color(0x6634D399))
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                                    ) {
                                        Text("TVDB", color = Color(0xFF34D399), fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                                        Text(
                                            text = tvdbId.toString(),
                                            color = Color.White,
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            fontFamily = FontFamily.Monospace,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                        if (primaryProvider == "tvdb") {
                                            Text(
                                                text = "★",
                                                color = Color(0xFF34D399),
                                                fontSize = 9.sp
                                            )
                                        }
                                    }
                                }
                            }

                            // AniList ID pill (anime only)
                            val anilistId = group.anilistId ?: group.items.firstOrNull { (it.anilistId ?: 0) > 0 }?.anilistId
                            if (anilistId != null && anilistId > 0) {
                                Surface(
                                    onClick = { showManageDbDialog = true },
                                    shape = RoundedCornerShape(8.dp),
                                    color = Color(0xFF101A2E),
                                    border = BorderStroke(1.dp, Color(0x6638BDF8))
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                                    ) {
                                        Text("ANILIST", color = Color(0xFF38BDF8), fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                                        Text(
                                            text = "#$anilistId",
                                            color = Color.White,
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            fontFamily = FontFamily.Monospace,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }
                                }
                            }

                            // MyAnimeList ID pill (anime only)
                            val malId = group.malId ?: group.items.firstOrNull { (it.malId ?: 0) > 0 }?.malId
                            if (malId != null && malId > 0) {
                                Surface(
                                    onClick = { showManageDbDialog = true },
                                    shape = RoundedCornerShape(8.dp),
                                    color = Color(0xFF141C33),
                                    border = BorderStroke(1.dp, Color(0x662E51A2))
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                                    ) {
                                        Text("MAL", color = Color(0xFF7FA8E0), fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                                        Text(
                                            text = "#$malId",
                                            color = Color.White,
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            fontFamily = FontFamily.Monospace,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }
                                }
                            }
                        }
                    }

                    HorizontalDivider(color = Color(0xFF1C1E28), thickness = 0.5.dp)

                    // Block 2: 2-Column Responsive Specs Grid
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        // Left Column
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("TOTAL STORAGE", color = Color(0xFF717482), fontFamily = NdotFont, fontSize = 9.5.sp)
                                Text(
                                    text = visualSpecs.totalSize,
                                    color = Color(0xFFC084FC),
                                    fontFamily = NdotFont,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }

                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("CONTENT TYPE", color = Color(0xFF717482), fontFamily = NdotFont, fontSize = 9.5.sp)
                                Text(
                                    text = group.type.uppercase(),
                                    color = Color(0xFFA855F7),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }

                        // Right Column
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("INDEXED FILES", color = Color(0xFF717482), fontFamily = NdotFont, fontSize = 9.5.sp)
                                Text(
                                    text = "${group.items.size} media files",
                                    color = Color.White,
                                    fontFamily = NdotFont,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }

                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("STREAM QUALITY", color = Color(0xFF717482), fontFamily = NdotFont, fontSize = 9.5.sp)
                                Text(
                                    text = visualSpecs.resolutionBadge + if (visualSpecs.visualBadges.isNotEmpty()) " (${visualSpecs.visualBadges.joinToString(", ")})" else "",
                                    color = Color(0xFFD4D4D8),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }
                    }

                    // Block 3: Audio / Languages (Dedicated full-width row with clean tags)
                    if (visualSpecs.audioLanguages.isNotEmpty()) {
                        HorizontalDivider(color = Color(0xFF1C1E28), thickness = 0.5.dp)

                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = "AVAILABLE AUDIO LANGUAGES",
                                color = Color(0xFF717482),
                                fontFamily = NdotFont,
                                fontSize = 9.5.sp
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(5.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                visualSpecs.audioLanguages.forEach { lang ->
                                    Surface(
                                        shape = RoundedCornerShape(6.dp),
                                        color = Color(0xFF181A24),
                                        border = BorderStroke(0.5.dp, Color(0x33FFFFFF))
                                    ) {
                                        Text(
                                            text = lang,
                                            color = Color(0xFFE4E4E7),
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Bottom space for floating bottom bar clearance
        Spacer(modifier = Modifier.height(110.dp))
    }

    // ==================== 7. FLOATING FROSTED GLASS ACTION BAR (Layer 3) ====================
    val navAlpha = (scrollState.value / 180f).coerceIn(0f, 1f)
    val btnBg = Color.Black.copy(alpha = (0.55f * (1f - navAlpha)).coerceIn(0f, 0.55f))
    val btnBorderAlpha = (0.2f * (1f - navAlpha)).coerceIn(0f, 0.2f)
    val btnModifier = if (btnBorderAlpha > 0.02f) {
        Modifier
            .size(38.dp)
            .clip(CircleShape)
            .background(btnBg)
            .border(BorderStroke(0.5.dp, Color.White.copy(alpha = btnBorderAlpha)), CircleShape)
    } else {
        Modifier
            .size(38.dp)
            .clip(CircleShape)
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .align(Alignment.TopCenter)
            .background(Color(0xFF070709).copy(alpha = navAlpha * 0.90f))
            .border(
                width = 0.5.dp,
                color = Color.White.copy(alpha = navAlpha * 0.12f)
            )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(top = 10.dp, bottom = 10.dp, start = 16.dp, end = 16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Back Button with tactile response
            IconButton(
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onBack()
                },
                modifier = btnModifier
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back",
                    tint = Color.White,
                    modifier = Modifier.size(19.dp)
                )
            }

            // Title snippet smoothly fading in as user scrolls past hero banner
            if (navAlpha > 0.5f) {
                Text(
                    text = group.title,
                    color = Color.White.copy(alpha = ((navAlpha - 0.5f) / 0.5f).coerceIn(0f, 1f)),
                    fontFamily = FontFamily.Default,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 14.dp)
                )
            } else {
                Spacer(modifier = Modifier.weight(1f))
            }

            // Refresh Metadata Button (Search icon removed as Fix Metadata Match button is already in hero area)
            IconButton(
                onClick = onRefreshMetadata,
                modifier = btnModifier
            ) {
                Icon(
                    imageVector = Icons.Default.Refresh,
                    contentDescription = "Refresh",
                    tint = Color.White,
                    modifier = Modifier.size(19.dp)
                )
            }
        }
    }
}
}

/**
 * Grouped Episode Row (Apple TV 16:9 Thumbnail Card + Accordion Details)
 * Displays: 16:9 Episode Thumbnail with overlay number, Title, Qualities, and expandable Telegram file details
 */
@Composable
private fun EpisodeGroupAccordionRow(
    epNum: Int,
    epItems: List<MediaItem>,
    showTitle: String,
    groupImdbId: String?,
    groupBackdropUrl: String?,
    groupPosterUrl: String?,
    streamBaseUrl: String,
    onToggleHide: (MediaItem) -> Unit,
    onCopyStream: (String) -> Unit
) {
    var isExpanded by remember { mutableStateOf(false) }
    val primary = epItems.first()
    val candidateTitle = epItems.firstOrNull { !it.episodeTitle.isNullOrBlank() }?.episodeTitle?.trim()
    val epTitle = if (!candidateTitle.isNullOrBlank() && !isGarbageEpisodeTitle(candidateTitle, showTitle)) {
        candidateTitle
    } else {
        extractCleanEpisodeTitle(primary.fileName, epNum, showTitle)
    }

    val allHidden = epItems.all { it.isHidden }
    val anyHidden = epItems.any { it.isHidden }

    // Resolve 16:9 Episode Thumbnail URL
    val epThumbUrl: String? = remember(epNum, primary.season, primary.episodeThumbnailUrl, groupImdbId, groupBackdropUrl, groupPosterUrl) {
        val directThumb = primary.episodeThumbnailUrl
        if (!directThumb.isNullOrBlank()) {
            directThumb
        } else if (!groupImdbId.isNullOrBlank() && groupImdbId.startsWith("tt")) {
            "https://episodes.metahub.space/$groupImdbId/${primary.season ?: 1}/$epNum/w780.jpg"
        } else if (!primary.backdropUrl.isNullOrBlank()) {
            primary.backdropUrl
        } else if (!groupBackdropUrl.isNullOrBlank()) {
            groupBackdropUrl
        } else {
            groupPosterUrl
        }
    }

    val totalEpBytes = remember(epItems) { epItems.sumOf { it.sizeBytes } }
    val formattedEpSize = remember(totalEpBytes) {
        if (totalEpBytes <= 0L) "0 MB"
        else {
            val gb = totalEpBytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
            if (gb >= 1.0) String.format(java.util.Locale.US, "%.1f GB", gb)
            else String.format(java.util.Locale.US, "%.0f MB", totalEpBytes.toDouble() / (1024.0 * 1024.0))
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (isExpanded) Color(0xFF14161F) else Color(0xFF0F1015))
            .border(
                BorderStroke(0.8.dp, if (isExpanded) Color(0x55A855F7) else Color(0xFF1E202B)),
                RoundedCornerShape(14.dp)
            )
    ) {
        // TOP 16:9 EPISODE CARD ROW (Clickable to expand/collapse)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { isExpanded = !isExpanded }
                .padding(10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Netflix Trending Style: Episode number behind thumbnail, half revealed on the left
            val numStr = "$epNum"
            val numFontSize = when {
                numStr.length >= 4 -> 24.sp
                numStr.length == 3 -> 30.sp
                numStr.length == 2 -> 37.sp
                else -> 44.sp
            }
            val numStartOffset = when {
                numStr.length >= 4 -> 48.dp
                numStr.length == 3 -> 40.dp
                numStr.length == 2 -> 29.dp
                else -> 14.dp
            }

            Box(
                modifier = Modifier.wrapContentSize(),
                contentAlignment = Alignment.CenterStart
            ) {
                // Large stylized number partially peeking from behind the left edge of the thumbnail
                Text(
                    text = numStr,
                    color = Color(0xFF474C60),
                    fontSize = numFontSize,
                    fontWeight = FontWeight.Black,
                    fontFamily = FontFamily.SansSerif,
                    letterSpacing = (-1).sp,
                    lineHeight = numFontSize,
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .offset(x = (-2).dp)
                )

                // 16:9 Episode Thumbnail Box (overlapping the right half of the number)
                Box(
                    modifier = Modifier
                        .padding(start = numStartOffset)
                        .width(108.dp)
                        .aspectRatio(16f / 9f)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF191B24))
                        .border(BorderStroke(0.6.dp, Color(0x33FFFFFF)), RoundedCornerShape(8.dp))
                ) {
                    RemoteImage(
                        url = epThumbUrl,
                        contentDescription = epTitle,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop,
                        isSeries = true,
                        size = PosterSize.CARD
                    )

                    // If hidden, show red overlay
                    if (allHidden) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color.Black.copy(alpha = 0.65f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.VisibilityOff,
                                contentDescription = "Hidden",
                                tint = Color(0xFFEF4444),
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }

            // Episode Info & Badges
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Text(
                    text = epTitle,
                    color = if (allHidden) Color(0xFF6B7280) else Color.White,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.5.sp,
                    lineHeight = 17.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )

                // Available Qualities with modern badge drawables
                Row(
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val distinctResolutions = remember(epItems) {
                        epItems.map { detectItemResolution(it) }.distinct()
                    }
                    distinctResolutions.forEach { res ->
                        when (res) {
                            "4K" -> LocalBadgeImage(R.drawable.badge_r_4k, "4K", height = 13.dp)
                            "FHD", "1080p", "1080" -> LocalBadgeImage(R.drawable.badge_r_1080, "1080p", height = 13.dp)
                            "HD", "720p", "720" -> LocalBadgeImage(R.drawable.badge_r_720, "720p", height = 13.dp)
                            else -> DisneyResolutionBadge(text = res, height = 13.dp)
                        }
                    }

                    val hasDv = epItems.any { (it.qualityBadge + " " + it.fileName).contains("dv", ignoreCase = true) }
                    if (hasDv) {
                        LocalBadgeImage(R.drawable.badge_v_dv, "Dolby Vision", height = 13.dp)
                    }

                    Text(
                        text = "• $formattedEpSize",
                        color = Color(0xFF8E909A),
                        fontSize = 11.sp
                    )
                }
            }

            // Expand Chevron
            Icon(
                imageVector = if (isExpanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                contentDescription = if (isExpanded) "Collapse" else "Expand",
                tint = Color(0xFF94A3B8),
                modifier = Modifier.size(18.dp)
            )
        }

        // EXPANDED ACCORDION DETAILS (Full Telegram filename, specs, size, Copy, Hide/Unhide)
        AnimatedVisibility(
            visible = isExpanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 12.dp, bottom = 12.dp, top = 2.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                HorizontalDivider(color = Color(0xFF222432), thickness = 0.8.dp)

                epItems.forEach { item ->
                    val isHidden = item.isHidden
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (isHidden) Color(0xFF131014) else Color(0xFF1A1C25))
                            .border(
                                1.dp,
                                if (isHidden) Color(0xFF4A1924) else Color(0xFF2A2D3C),
                                RoundedCornerShape(10.dp)
                            )
                            .padding(10.dp)
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                            // 1. Full Telegram File Name
                            Text(
                                text = item.fileName.ifBlank { item.title },
                                color = if (isHidden) Color(0xFF94A3B8).copy(alpha = 0.6f) else Color(0xFFE2E8F0),
                                fontSize = 11.5.sp,
                                fontFamily = FontFamily.Monospace,
                                lineHeight = 15.5.sp
                            )

                            // 2. Details - Quality specs pill
                            val itemRes = detectItemResolution(item)
                            when (itemRes) {
                                "4K" -> LocalBadgeImage(R.drawable.badge_r_4k, "4K", height = 13.dp)
                                "FHD", "1080p", "1080" -> LocalBadgeImage(R.drawable.badge_r_1080, "1080p", height = 13.dp)
                                "HD", "720p", "720" -> LocalBadgeImage(R.drawable.badge_r_720, "720p", height = 13.dp)
                                else -> {
                                    val formattedBadge = formatShortBadge(item.qualityBadge.ifBlank { item.quality })
                                    if (formattedBadge.isNotBlank()) {
                                        DisneyResolutionBadge(text = formattedBadge, height = 13.dp)
                                    }
                                }
                            }

                            // 3. Size on Left, Copy & Hide/Unhide Buttons on Right
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = item.formattedSize,
                                    color = Color(0xFF94A3B8),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium
                                )

                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    // Copy Stream Link Icon
                                    val safeName = try {
                                        URLEncoder.encode(item.fileName.ifBlank { "video.mp4" }, "UTF-8").replace("+", "%20")
                                    } catch (_: Exception) { "video.mp4" }
                                    val streamUrl = "$streamBaseUrl/stream/video/${item.channelId}/${item.messageId}/$safeName"

                                    IconButton(
                                        onClick = { onCopyStream(streamUrl) },
                                        modifier = Modifier.size(28.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.ContentCopy,
                                            contentDescription = "Copy Stream",
                                            tint = Color(0xFF888B98),
                                            modifier = Modifier.size(13.dp)
                                        )
                                    }

                                    // HIDE / UNHIDE BUTTON
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(7.dp))
                                            .background(if (isHidden) Color(0xFF3F1318) else Color(0xFF232532))
                                            .border(
                                                1.dp,
                                                if (isHidden) Color(0xFFDC2626) else Color(0xFF3E4358),
                                                RoundedCornerShape(7.dp)
                                            )
                                            .clickable { onToggleHide(item) }
                                            .padding(horizontal = 8.dp, vertical = 4.dp)
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Icon(
                                                imageVector = if (isHidden) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                                contentDescription = if (isHidden) "Unhide" else "Hide",
                                                tint = if (isHidden) Color(0xFFFCA5A5) else Color(0xFFCBD5E1),
                                                modifier = Modifier.size(12.dp)
                                            )
                                            Text(
                                                text = if (isHidden) "UNHIDE" else "HIDE",
                                                color = if (isHidden) Color(0xFFFCA5A5) else Color(0xFFCBD5E1),
                                                fontSize = 9.sp,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                    }
                                }
                            }

                            // Status Indicator
                            if (isHidden) {
                                Text(
                                    text = "Hidden: excluded from Stremio addon stream list",
                                    color = Color(0xFFEF4444),
                                    fontSize = 9.5.sp,
                                    fontFamily = FontFamily.Default
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Stream item row for Movies with Apple TV card styling, 16:9 thumbnail, Hide/Unhide toggle and full filename
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MovieStreamItemRow(
    item: MediaItem,
    backdropUrl: String?,
    onToggleHide: (MediaItem) -> Unit,
    onCopy: () -> Unit
) {
    var isExpanded by remember { mutableStateOf(false) }
    val isHidden = item.isHidden
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (isHidden) Color(0xFF131014) else Color(0xFF0F1015))
            .border(
                BorderStroke(0.8.dp, if (isHidden) Color(0xFF4A1924) else if (isExpanded) Color(0x55A855F7) else Color(0xFF1E202B)),
                RoundedCornerShape(14.dp)
            )
            .clickable { isExpanded = !isExpanded }
            .padding(12.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.Top
            ) {
                // 16:9 Movie File Thumbnail
                Box(
                    modifier = Modifier
                        .width(108.dp)
                        .aspectRatio(16f / 9f)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF191B24))
                        .border(BorderStroke(0.5.dp, Color(0x28FFFFFF)), RoundedCornerShape(8.dp))
                ) {
                    RemoteImage(
                        url = backdropUrl,
                        contentDescription = item.fileName,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop,
                        isSeries = false,
                        size = PosterSize.CARD
                    )

                    val res = detectItemResolution(item)
                    val resBadge = when (res) {
                        "4K" -> R.drawable.badge_r_4k
                        "FHD", "1080p", "1080" -> R.drawable.badge_r_1080
                        "HD", "720p", "720" -> R.drawable.badge_r_720
                        else -> null
                    }
                    if (resBadge != null) {
                        LocalBadgeImage(
                            resId = resBadge,
                            contentDescription = res,
                            modifier = Modifier
                                .padding(4.dp)
                                .align(Alignment.TopStart),
                            height = 12.dp
                        )
                    } else {
                        NetflixAppleBadge(
                            text = res,
                            textColor = Color.White,
                            borderColor = Color(0x66FFFFFF),
                            bgColor = Color(0x33000000),
                            modifier = Modifier
                                .padding(4.dp)
                                .align(Alignment.TopStart)
                        )
                    }
                }

                // File Details & Clean Movie Name
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    val cleanTitle = remember(item.fileName, item.title) {
                        extractCleanMovieTitle(item.fileName, item.title)
                    }
                    Text(
                        text = cleanTitle,
                        color = if (isHidden) Color(0xFF94A3B8).copy(alpha = 0.6f) else Color.White,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 12.5.sp,
                        lineHeight = 16.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )

                    // Matched Xperience Badges: Quality, Visual, Audio, Channels, Provider (EXCLUDING codec)
                    val streamBadges = remember(item.qualityBadge, item.fileName) {
                        XperienceBadgeEngine.detectBadges(item.qualityBadge + " " + item.fileName)
                            .filter { it.category != "gr" }
                    }
                    val streamLangs = remember(item.qualityBadge, item.fileName) {
                        detectAudioTracks(listOf(item.qualityBadge + " " + item.fileName))
                            .map { mapLanguageToCode(it) }
                            .filter { it != "UNKNOWN" }
                            .distinct()
                            .take(6)
                    }

                    if (streamBadges.isNotEmpty() || streamLangs.isNotEmpty()) {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.padding(top = 2.dp)
                        ) {
                            // Row 1: Quality, Visual (HDR/DV), Source (BluRay/WEB-DL), Audio & Channels (Max 6)
                            if (streamBadges.isNotEmpty()) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                    verticalArrangement = Arrangement.spacedBy(3.dp),
                                    maxItemsInEachRow = 6
                                ) {
                                    streamBadges.take(6).forEach { badge ->
                                        LocalBadgeImage(
                                            resId = badge.resId,
                                            contentDescription = badge.title,
                                            height = 13.dp
                                        )
                                    }
                                }
                            }

                            // Row 2: ONLY Language Tracks (Max 6)
                            if (streamLangs.isNotEmpty()) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                    verticalArrangement = Arrangement.spacedBy(3.dp),
                                    maxItemsInEachRow = 6
                                ) {
                                    streamLangs.take(6).forEach { langCode ->
                                        DisneyLanguageBadge(
                                            code = langCode,
                                            height = 13.dp
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Size on Left, Copy & Hide/Unhide Buttons on Right
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = item.formattedSize,
                    color = Color(0xFF94A3B8),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium
                )

                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = onCopy,
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.ContentCopy,
                            contentDescription = "Copy",
                            tint = Color(0xFF888B98),
                            modifier = Modifier.size(13.dp)
                        )
                    }

                    // Hide / Unhide Button
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(7.dp))
                            .background(if (isHidden) Color(0xFF3F1318) else Color(0xFF232532))
                            .border(
                                1.dp,
                                if (isHidden) Color(0xFFDC2626) else Color(0xFF3E4358),
                                RoundedCornerShape(7.dp)
                            )
                            .clickable { onToggleHide(item) }
                            .padding(horizontal = 9.dp, vertical = 4.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = if (isHidden) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                contentDescription = if (isHidden) "Unhide" else "Hide",
                                tint = if (isHidden) Color(0xFFFCA5A5) else Color(0xFFCBD5E1),
                                modifier = Modifier.size(12.dp)
                            )
                            Text(
                                text = if (isHidden) "UNHIDE" else "HIDE",
                                color = if (isHidden) Color(0xFFFCA5A5) else Color(0xFFCBD5E1),
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    // Expand Chevron
                    Icon(
                        imageVector = if (isExpanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                        contentDescription = if (isExpanded) "Collapse" else "Expand",
                        tint = Color(0xFF94A3B8),
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            // EXPANDED DETAILS (Full Telegram filename & specs like episode accordion)
            AnimatedVisibility(
                visible = isExpanded,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    HorizontalDivider(color = Color(0xFF222432), thickness = 0.8.dp)

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (isHidden) Color(0xFF131014) else Color(0xFF1A1C25))
                            .border(
                                1.dp,
                                if (isHidden) Color(0xFF4A1924) else Color(0xFF2A2D3C),
                                RoundedCornerShape(10.dp)
                            )
                            .padding(10.dp)
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = "ORIGINAL TELEGRAM FILE",
                                color = Color(0xFF38BDF8),
                                fontFamily = NdotFont,
                                fontSize = 10.sp,
                                letterSpacing = 0.5.sp
                            )
                            Text(
                                text = item.fileName.ifBlank { item.title },
                                color = if (isHidden) Color(0xFF94A3B8).copy(alpha = 0.6f) else Color(0xFFE2E8F0),
                                fontSize = 11.5.sp,
                                fontFamily = FontFamily.Monospace,
                                lineHeight = 15.5.sp
                            )

                            val rawBadge = remember(item.qualityBadge, item.quality, item.fileName) {
                                var b = item.qualityBadge.ifBlank { item.quality }
                                val itemRes = detectItemResolution(item)
                                if (itemRes == "FHD" && b.contains("4K", ignoreCase = true)) {
                                    b = b.replace(Regex("""(?i)\b(4K\s*2160p|4K|2160p)\b"""), "1080p")
                                } else if (itemRes == "HD" && b.contains("4K", ignoreCase = true)) {
                                    b = b.replace(Regex("""(?i)\b(4K\s*2160p|4K|2160p)\b"""), "720p")
                                }
                                b
                            }
                            if (rawBadge.isNotBlank()) {
                                Text(
                                    text = "Specs: $rawBadge",
                                    color = Color(0xFFFBBF24),
                                    fontSize = 10.5.sp,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                    }
                }
            }

            if (isHidden) {
                Text(
                    text = "Hidden: excluded from Stremio addon stream list",
                    color = Color(0xFFEF4444),
                    fontSize = 9.5.sp,
                    fontFamily = FontFamily.Default
                )
            }
        }
    }
}

private data class DbProviderCardInfo(
    val key: String,
    val name: String,
    val brandColor: Color,
    val bgColor: Color,
    val placeholder: String
)

/**
 * Interactive Dialog to manage database identifiers (IMDb, TMDb, Kitsu, TheTVDB)
 * Allows customizing IDs, wiping incorrect ones, and shifting provider priority order (Up/Down)
 * with instant True Cloud Sync.
 */
@Composable
private fun ManageDatabaseIdentifiersDialog(
    group: MediaGroup,
    config: ServerConfig? = null,
    onDismiss: () -> Unit,
    onSave: (imdbId: String?, tmdbId: Int?, tvdbId: Int?, kitsuId: Int?, dbPriority: String?, reSync: Boolean) -> Unit
) {
    var imdbInput by remember { mutableStateOf(group.imdbId ?: "") }
    var tmdbInput by remember { mutableStateOf(group.tmdbId?.toString() ?: "") }
    var tvdbInput by remember {
        mutableStateOf(
            group.tvdbId?.toString() ?: (group.items.firstOrNull { (it.tvdbId ?: 0) > 0 }?.tvdbId?.toString() ?: "")
        )
    }
    var kitsuInput by remember {
        mutableStateOf(
            group.kitsuId?.toString() ?: (group.items.firstOrNull { (it.kitsuId ?: 0) > 0 }?.kitsuId?.toString() ?: "")
        )
    }
    var reSyncChecked by remember { mutableStateOf(true) }

    // Strict alignment with App Settings metadata fallback chain
    val initialOrder = remember(group, config) {
        val saved = group.dbPriority?.split(",")?.map { it.trim().lowercase() }?.filter { it in listOf("kitsu", "tmdb", "imdb", "tvdb") }
        if (!saved.isNullOrEmpty()) {
            val remaining = listOf("tmdb", "imdb", "tvdb", "kitsu").filterNot { saved.contains(it) }
            saved + remaining
        } else {
            val isMovie = group.type == "movie"
            val isAnime = group.type == "anime"
            val hasTvdb = config?.tvdbApiKey?.isNotBlank() == true

            when {
                isMovie -> {
                    // Movies Settings Fallback: TMDB -> Cinemeta (IMDb) -> TVDB -> Kitsu
                    listOf("tmdb", "imdb", "tvdb", "kitsu")
                }
                isAnime -> {
                    // Anime Settings Fallback: respects Anime Indexing Preference in Settings
                    if (config?.animeMetadataPreference == "kitsu") {
                        listOf("kitsu", "tvdb", "tmdb", "imdb")
                    } else if (hasTvdb) {
                        listOf("tvdb", "tmdb", "kitsu", "imdb")
                    } else {
                        listOf("tmdb", "tvdb", "kitsu", "imdb")
                    }
                }
                else -> {
                    // Series Settings Fallback: TVDB / TMDB -> Cinemeta (IMDb) -> Kitsu
                    if (hasTvdb) {
                        listOf("tvdb", "tmdb", "imdb", "kitsu")
                    } else {
                        listOf("tmdb", "tvdb", "imdb", "kitsu")
                    }
                }
            }
        }
    }
    var providerOrder by remember { mutableStateOf(initialOrder) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF13141B),
        titleContentColor = Color.White,
        shape = RoundedCornerShape(18.dp),
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "Database Identifiers",
                        color = Color.White,
                        fontFamily = NdotFont,
                        fontSize = 17.sp,
                        letterSpacing = 0.5.sp
                    )
                    Text(
                        text = "Set IDs & use [▲] [▼] to change provider priority",
                        color = Color(0xFF94A3B8),
                        fontSize = 11.sp
                    )
                }
                IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Close",
                        tint = Color(0xFF888B98),
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                providerOrder.forEachIndexed { index, providerKey ->
                    val isPrimary = index == 0
                    val info = when (providerKey) {
                        "kitsu" -> DbProviderCardInfo(
                            key = "kitsu",
                            name = "Kitsu Anime",
                            brandColor = Color(0xFFFF7A00),
                            bgColor = Color(0xFF221612),
                            placeholder = "e.g. 13589"
                        )
                        "tmdb" -> DbProviderCardInfo(
                            key = "tmdb",
                            name = "TMDb",
                            brandColor = Color(0xFF60A5FA),
                            bgColor = Color(0xFF121924),
                            placeholder = "e.g. 70881"
                        )
                        "imdb" -> DbProviderCardInfo(
                            key = "imdb",
                            name = "IMDb",
                            brandColor = Color(0xFFFBBF24),
                            bgColor = Color(0xFF1B1914),
                            placeholder = "e.g. tt6342474"
                        )
                        else -> DbProviderCardInfo(
                            key = "tvdb",
                            name = "TheTVDB",
                            brandColor = Color(0xFF34D399),
                            bgColor = Color(0xFF14201A),
                            placeholder = "e.g. 321287"
                        )
                    }

                    val currentVal = when (providerKey) {
                        "kitsu" -> kitsuInput
                        "tmdb" -> tmdbInput
                        "imdb" -> imdbInput
                        else -> tvdbInput
                    }

                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (isPrimary) info.bgColor else Color(0xFF181A24),
                        border = BorderStroke(1.dp, if (isPrimary) info.brandColor.copy(alpha = 0.8f) else Color(0xFF2A2D3C)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            // Up / Down Reorder Arrows
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                IconButton(
                                    onClick = {
                                        if (index > 0) {
                                            val list = providerOrder.toMutableList()
                                            val t = list[index]
                                            list[index] = list[index - 1]
                                            list[index - 1] = t
                                            providerOrder = list
                                        }
                                    },
                                    enabled = index > 0,
                                    modifier = Modifier.size(24.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.KeyboardArrowUp,
                                        contentDescription = "Move Up",
                                        tint = if (index > 0) Color.White else Color(0xFF474C60),
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        if (index < providerOrder.size - 1) {
                                            val list = providerOrder.toMutableList()
                                            val t = list[index]
                                            list[index] = list[index + 1]
                                            list[index + 1] = t
                                            providerOrder = list
                                        }
                                    },
                                    enabled = index < providerOrder.size - 1,
                                    modifier = Modifier.size(24.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.KeyboardArrowDown,
                                        contentDescription = "Move Down",
                                        tint = if (index < providerOrder.size - 1) Color.White else Color(0xFF474C60),
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }

                            // Provider Info & Editable ID Input
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = info.name,
                                        color = info.brandColor,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Surface(
                                        shape = RoundedCornerShape(4.dp),
                                        color = if (isPrimary) Color(0xFF064E3B) else Color(0xFF222430),
                                        border = BorderStroke(0.5.dp, if (isPrimary) Color(0xFF10B981) else Color(0xFF3F4458))
                                    ) {
                                        Text(
                                            text = if (isPrimary) "★ PRIMARY" else "#${index + 1}",
                                            color = if (isPrimary) Color(0xFF34D399) else Color(0xFF94A3B8),
                                            fontWeight = FontWeight.Bold,
                                            fontFamily = NdotFont,
                                            fontSize = 9.sp,
                                            maxLines = 1,
                                            softWrap = false,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                        )
                                    }
                                }

                                // ID Input Box
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(Color(0xFF0F1015))
                                        .border(BorderStroke(0.6.dp, Color(0xFF2E3244)), RoundedCornerShape(8.dp))
                                        .padding(horizontal = 8.dp, vertical = 6.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        BasicTextField(
                                            value = currentVal,
                                            onValueChange = { newVal ->
                                                when (providerKey) {
                                                    "kitsu" -> kitsuInput = newVal.trim()
                                                    "tmdb" -> tmdbInput = newVal.trim()
                                                    "imdb" -> imdbInput = newVal.trim()
                                                    else -> tvdbInput = newVal.trim()
                                                }
                                            },
                                            textStyle = TextStyle(
                                                color = Color.White,
                                                fontSize = 12.5.sp,
                                                fontFamily = FontFamily.Monospace,
                                                fontWeight = FontWeight.Medium
                                            ),
                                            singleLine = true,
                                            modifier = Modifier.weight(1f),
                                            decorationBox = { innerTextField ->
                                                if (currentVal.isBlank()) {
                                                    Text(
                                                        text = info.placeholder,
                                                        color = Color(0xFF4B5563),
                                                        fontSize = 11.5.sp,
                                                        fontFamily = FontFamily.Monospace
                                                    )
                                                }
                                                innerTextField()
                                            }
                                        )

                                        if (currentVal.isNotBlank()) {
                                            IconButton(
                                                onClick = {
                                                    when (providerKey) {
                                                        "kitsu" -> kitsuInput = ""
                                                        "tmdb" -> tmdbInput = ""
                                                        "imdb" -> imdbInput = ""
                                                        else -> tvdbInput = ""
                                                    }
                                                },
                                                modifier = Modifier.size(20.dp)
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.Close,
                                                    contentDescription = "Clear",
                                                    tint = Color(0xFFEF4444),
                                                    modifier = Modifier.size(13.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))

                // Re-sync Checkbox
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { reSyncChecked = !reSyncChecked }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Checkbox(
                        checked = reSyncChecked,
                        onCheckedChange = { reSyncChecked = it },
                        colors = CheckboxDefaults.colors(
                            checkedColor = Color(0xFFA855F7),
                            checkmarkColor = Color.White
                        )
                    )
                    Text(
                        text = "Re-fetch & sync metadata using new priority order",
                        color = Color(0xFFD4D4D8),
                        fontSize = 11.5.sp,
                        lineHeight = 15.sp
                    )
                }

                Spacer(modifier = Modifier.height(6.dp))

                // Action Buttons: Cancel and Save & True Cloud Sync
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .weight(1f)
                            .height(42.dp),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, Color(0xFF33384A))
                    ) {
                        Text("Cancel", color = Color(0xFF94A3B8), fontSize = 12.5.sp)
                    }

                    Button(
                        onClick = {
                            val cleanImdb = imdbInput.trim().ifBlank { null }
                            val cleanTmdb = tmdbInput.toIntOrNull()
                            val cleanTvdb = tvdbInput.toIntOrNull()
                            val cleanKitsu = kitsuInput.toIntOrNull()
                            val priorityStr = providerOrder.joinToString(",")
                            onSave(cleanImdb, cleanTmdb, cleanTvdb, cleanKitsu, priorityStr, reSyncChecked)
                        },
                        modifier = Modifier
                            .weight(1.3f)
                            .height(42.dp),
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFA855F7))
                    ) {
                        Text(
                            text = "Save & Sync",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp,
                            maxLines = 1
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {}
    )
}

/**
 * Interactive Rescan & Metadata Re-sync Modal Dialog
 * Allows searching Cinemeta / IMDb ID manually and re-linking correct title/posters
 */
@Composable
private fun RescanMetadataDialog(
    group: MediaGroup,
    viewModel: MainAppViewModel,
    onDismiss: () -> Unit,
    onSynced: (EnrichedMetadata) -> Unit
) {
    var searchQuery by remember { mutableStateOf(group.title) }
    var searchType by remember {
        mutableStateOf(
            if (group.items.any { (it.kitsuId ?: 0) > 0 }) "anime" else group.type
        )
    } // "movie", "series", or "anime"
    var isLoading by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf<List<EnrichedMetadata>>(emptyList()) }
    var searchAttempted by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    // Live Instant Search with 350ms debounce (no waiting 5-6s, snappy as user types)
    LaunchedEffect(searchQuery, searchType) {
        val q = searchQuery.trim()
        if (q.isBlank()) {
            results = emptyList()
            isLoading = false
            return@LaunchedEffect
        }
        delay(350)
        isLoading = true
        searchAttempted = true
        results = viewModel.searchMetadataCandidates(q, searchType)
        isLoading = false
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF13141B),
        titleContentColor = Color.White,
        shape = RoundedCornerShape(18.dp),
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Fix Metadata Match",
                    color = Color.White,
                    fontFamily = NdotFont,
                    fontSize = 17.sp,
                    letterSpacing = 0.5.sp
                )
                IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Close",
                        tint = Color(0xFF888B98),
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 500.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Search by title, IMDb ID (e.g. tt14173636), TMDB ID (e.g. 109445), or Kitsu Anime ID to match metadata.",
                    color = Color(0xFF8E909A),
                    fontSize = 11.sp,
                    lineHeight = 15.sp
                )

                // Search field + Search indicator
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(42.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF1A1C25))
                        .border(1.dp, Color(0xFF2E3242), RoundedCornerShape(10.dp))
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        BasicTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            singleLine = true,
                            textStyle = androidx.compose.ui.text.TextStyle(
                                color = Color.White,
                                fontSize = 13.sp,
                                fontFamily = FontFamily.Default
                            ),
                            cursorBrush = androidx.compose.ui.graphics.SolidColor(Color(0xFFA855F7)),
                            modifier = Modifier.weight(1f)
                        )
                        if (isLoading) {
                            CircularProgressIndicator(
                                color = Color(0xFFA855F7),
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp
                            )
                        } else if (searchQuery.isNotBlank()) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Clear",
                                tint = Color(0xFF717482),
                                modifier = Modifier
                                    .size(16.dp)
                                    .clickable { searchQuery = "" }
                            )
                        }
                    }
                }

                // Type Toggle: Switch between Movie, Series, and Anime!
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Content Type:",
                        color = Color(0xFF94A3B8),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("movie" to "Movie", "series" to "Series", "anime" to "Anime").forEach { (typeKey, label) ->
                            val isSel = searchType == typeKey
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (isSel) Color(0xFFA855F7) else Color(0xFF1E202B))
                                    .border(
                                        1.dp,
                                        if (isSel) Color(0xFFC084FC) else Color(0xFF2C2F3C),
                                        RoundedCornerShape(8.dp)
                                    )
                                    .clickable { searchType = typeKey }
                                    .padding(horizontal = 10.dp, vertical = 5.dp)
                            ) {
                                Text(
                                    text = label,
                                    color = if (isSel) Color.White else Color(0xFF94A3B8),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }

                // Results list
                if (isLoading && results.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(140.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(
                            color = Color(0xFFA855F7),
                            modifier = Modifier.size(24.dp),
                            strokeWidth = 2.dp
                        )
                    }
                } else if (results.isEmpty() && searchAttempted && !isLoading) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(100.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "No matches found for \"$searchQuery\" in ${searchType.uppercase()}.\nTry entering an IMDb ID, TMDB ID, or Kitsu ID",
                            color = Color(0xFF717482),
                            fontSize = 11.5.sp,
                            textAlign = TextAlign.Center,
                            lineHeight = 16.sp
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(results) { candidate ->
                            CandidateCard(
                                candidate = candidate,
                                onSelect = {
                                    viewModel.applyManualMetadata(group.items, candidate, targetType = searchType)
                                    onSynced(candidate)
                                }
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {}
    )
}

@Composable
private fun CandidateCard(
    candidate: EnrichedMetadata,
    onSelect: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF181A22))
            .border(1.dp, Color(0xFF282A36), RoundedCornerShape(12.dp))
            .clickable { onSelect() }
            .padding(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Poster thumbnail
            RemoteImage(
                url = candidate.posterUrl,
                contentDescription = candidate.title,
                modifier = Modifier
                    .width(42.dp)
                    .height(60.dp)
                    .clip(RoundedCornerShape(6.dp)),
                size = PosterSize.THUMBNAIL
            )

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Text(
                    text = candidate.title ?: "Unknown",
                    color = Color.White,
                    fontFamily = FontFamily.Default,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (!candidate.year.isNullOrBlank()) {
                        Text(
                            text = candidate.year,
                            color = Color(0xFFA855F7),
                            fontFamily = NdotFont,
                            fontSize = 10.sp
                        )
                    }
                    if (candidate.kitsuId != null && candidate.kitsuId > 0) {
                        Text(
                            text = "KITSU #${candidate.kitsuId}",
                            color = Color(0xFFFF7A00),
                            fontFamily = NdotFont,
                            fontSize = 10.sp
                        )
                    }
                    if (!candidate.imdbId.isNullOrBlank()) {
                        Text(
                            text = candidate.imdbId,
                            color = Color(0xFFFBBF24),
                            fontFamily = NdotFont,
                            fontSize = 10.sp
                        )
                    }
                }

                if (!candidate.overview.isNullOrBlank()) {
                    Text(
                        text = candidate.overview,
                        color = Color(0xFF888A96),
                        fontSize = 10.5.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        lineHeight = 14.sp
                    )
                }
            }

            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color(0xFF2E1547))
                    .border(1.dp, Color(0xFFA855F7), RoundedCornerShape(6.dp))
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            ) {
                Text(
                    text = "SYNC",
                    color = Color(0xFFD8B4FE),
                    fontFamily = NdotFont,
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

/**
 * Official Xperience Pack Badge Engine.
 * Matches exact regular expressions from xperience-app pack:
 * Categories: Resolution (gr), Quality (gq), Visual (gv), Audio (ga), Channels (gc), Provider (gp).
 * Explicitly EXCLUDES Codec (gco) as requested.
 */
private object XperienceBadgeEngine {
    data class BadgeItem(
        val id: String,
        val category: String,
        val title: String,
        @DrawableRes val resId: Int,
        val pattern: Regex
    )

    val BADGES = listOf(
        // Provider (gp)
        BadgeItem("p-netflix", "gp", "Netflix", R.drawable.badge_p_netflix, Regex("""(?i)\b(?:nflx|netflix|nf)\b""")),
        BadgeItem("p-prime", "gp", "Prime Video", R.drawable.badge_p_prime, Regex("""(?i)\b(?:amzn|amazon|primevideo|prime[\s._-]?video)\b""")),
        BadgeItem("p-appletv", "gp", "Apple TV+", R.drawable.badge_p_appletv, Regex("""(?i)\b(?:atvp|appletv|apple[\s._-]?tv)\b""")),
        BadgeItem("p-disney", "gp", "Disney+", R.drawable.badge_p_disney, Regex("""(?i)(?:\b(?:dsnp|dsny)\b|\bdisney\+)""")),
        BadgeItem("p-max", "gp", "HBO Max", R.drawable.badge_p_max, Regex("""(?i)\b(?:hmax|hbomax|hbo[\s._-]?max)\b""")),
        BadgeItem("p-hulu", "gp", "Hulu", R.drawable.badge_p_hulu, Regex("""(?i)\bhulu\b""")),
        BadgeItem("p-peacock", "gp", "Peacock", R.drawable.badge_p_peacock, Regex("""(?i)\b(?:pcok|peacock)\b""")),
        BadgeItem("p-paramount", "gp", "Paramount+", R.drawable.badge_p_paramount, Regex("""(?i)\b(?:pmtp|pamp|paramount)\b""")),
        BadgeItem("p-crave", "gp", "Crave", R.drawable.badge_p_crave, Regex("""(?i)\b(?:crav|crave)\b""")),
        BadgeItem("p-crunchyroll", "gp", "Crunchyroll", R.drawable.badge_p_crunchyroll, Regex("""(?i)\b(?:cr|crunchyroll)\b""")),

        // Resolution (gr)
        BadgeItem("r-4k", "gr", "4K", R.drawable.badge_r_4k, Regex("""(?i)^(?=.*(?:2160[pi]?|4k|uhd|ultra[\s._-]?hd))(?!.*(?:1080[pi]?|720[pi]?))""")),
        BadgeItem("r-1080", "gr", "1080p", R.drawable.badge_r_1080, Regex("""(?i)\b1080[pi]?\b""")),
        BadgeItem("r-720", "gr", "720p", R.drawable.badge_r_720, Regex("""(?i)\b720[pi]?\b""")),

        // Quality (gq)
        BadgeItem("q-remux", "gq", "Remux", R.drawable.badge_q_remux, Regex("""(?i)\bremux\b""")),
        BadgeItem("q-bluray", "gq", "BluRay", R.drawable.badge_q_bluray, Regex("""(?i)^(?=.*(?:bluray|blu-ray))(?!.*remux)""")),
        BadgeItem("q-webdl", "gq", "WEB-DL", R.drawable.badge_q_webdl, Regex("""(?i)\b(?:web[-_. ]?dl|webdl)\b""")),
        BadgeItem("q-webrip", "gq", "WEBRip", R.drawable.badge_q_webrip, Regex("""(?i)\bweb[-_. ]?rip\b""")),
        BadgeItem("q-seadex", "gq", "SeaDex", R.drawable.badge_q_seadex, Regex("""(?i)\bseadex\b""")),

        // Visual (gv)
        BadgeItem("v-dv", "gv", "Dolby Vision", R.drawable.badge_v_dv, Regex("""(?i)^(?=.*\b(?:dv|dovi|dolby[\s._-]?vision)\b)(?!.*\batmos\b)(?!.*\btrue[\s._-]?hd\b)(?!.*(?:\bddp|\bdd\+|\beac-?3|\be-?ac-?3))(?!.*\b(?:dd[25][. ][01]|ac-?3)\b)""")),
        BadgeItem("v-hdr10plus", "gv", "HDR10+", R.drawable.badge_v_hdr10plus, Regex("""(?i)hdr[\s._-]?10[\s._-]?(?:\+|(?:plus|p)\b)""")),
        BadgeItem("v-hdr10", "gv", "HDR10", R.drawable.badge_v_hdr10, Regex("""(?i)^(?=.*hdr[\s._-]?10(?![\s._-]?bits?\b))(?!.*hdr[\s._-]?10[\s._-]?(?:\+|(?:plus|p)\b))""")),
        BadgeItem("v-hdr", "gv", "HDR", R.drawable.badge_v_hdr, Regex("""(?i)^(?=.*\b(?:hdr|hlg)\b)(?!.*hdr[\s._-]?10(?![\s._-]?bits?\b))""")),
        BadgeItem("v-imax-enhanced", "gv", "IMAX Enhanced", R.drawable.badge_v_imax_enhanced, Regex("""(?i)\bimax[\s._-]?enhanced\b""")),
        BadgeItem("v-imax", "gv", "IMAX", R.drawable.badge_v_imax, Regex("""(?i)^(?=.*\bimax\b)(?!.*\bimax[\s._-]?enhanced\b)""")),
        BadgeItem("v-sdr", "gv", "SDR", R.drawable.badge_v_sdr, Regex("""(?i)\bsdr\b""")),

        // Audio (ga)
        BadgeItem("a-atmos-dv", "ga", "Atmos + Vision", R.drawable.badge_a_atmos_dv, Regex("""(?i)^(?=.*\batmos\b)(?=.*\b(?:dv|dovi|dolby[\s._-]?vision)\b)""")),
        BadgeItem("a-atmos", "ga", "Atmos", R.drawable.badge_a_atmos, Regex("""(?i)^(?=.*\batmos\b)(?!.*\b(?:dv|dovi|dolby[\s._-]?vision)\b)""")),
        BadgeItem("a-truehd-dv", "ga", "TrueHD + Vision", R.drawable.badge_a_truehd_dv, Regex("""(?i)^(?=.*\btrue[\s._-]?hd\b)(?!.*\batmos\b)(?=.*\b(?:dv|dovi|dolby[\s._-]?vision)\b)""")),
        BadgeItem("a-truehd", "ga", "TrueHD", R.drawable.badge_a_truehd, Regex("""(?i)^(?=.*\btrue[\s._-]?hd\b)(?!.*\batmos\b)(?!.*\b(?:dv|dovi|dolby[\s._-]?vision)\b)""")),
        BadgeItem("a-dtsx", "ga", "DTS:X", R.drawable.badge_a_dtsx, Regex("""(?i)\bdts[-_.: ]?x\b""")),
        BadgeItem("a-dtshdma", "ga", "DTS-HD MA", R.drawable.badge_a_dtshdma, Regex("""(?i)^(?=.*\bdts[-_. ]?(?:hd[-_. ]?)?ma\b)(?!.*\bdts[-_.: ]?x\b)""")),
        BadgeItem("a-dtshd", "ga", "DTS-HD", R.drawable.badge_a_dtshd, Regex("""(?i)^(?=.*\bdts[-_. ]?hd\b)(?!.*\bdts[-_. ]?(?:hd[-_. ]?)?ma\b)(?!.*\bdts[-_.: ]?x\b)""")),
        BadgeItem("a-dts", "ga", "DTS", R.drawable.badge_a_dts, Regex("""(?i)^(?=.*\bdts\b)(?!.*\bdts[-_.: ]?(?:hd|ma|xll|x)\b)""")),
        BadgeItem("a-dd-dv", "ga", "Digital + Vision", R.drawable.badge_a_dd_dv, Regex("""(?i)^(?=.*(?:(?:\bddp|\bdd\+|\beac-?3|\be-?ac-?3)|\b(?:dd[25][. ][01]|ac-?3)\b))(?!.*\batmos\b)(?!.*\btrue[\s._-]?hd\b)(?=.*\b(?:dv|dovi|dolby[\s._-]?vision)\b)""")),
        BadgeItem("a-ddp", "ga", "DD+", R.drawable.badge_a_ddp, Regex("""(?i)^(?=.*(?:\bddp|\bdd\+|\beac-?3|\be-?ac-?3))(?!.*\batmos\b)(?!.*\btrue[\s._-]?hd\b)(?!.*\b(?:dv|dovi|dolby[\s._-]?vision)\b)""")),
        BadgeItem("a-dd", "ga", "DD", R.drawable.badge_a_dd, Regex("""(?i)^(?=.*\b(?:dd[25][. ][01]|ac-?3)\b)(?!.*(?:\bddp|\bdd\+|\beac-?3|\be-?ac-?3))(?!.*\batmos\b)(?!.*\btrue[\s._-]?hd\b)(?!.*\b(?:dv|dovi|dolby[\s._-]?vision)\b)""")),

        // Channels (gc)
        BadgeItem("c-71", "gc", "7.1", R.drawable.badge_c_71, Regex("""[^0-9][7-8][. ][01](?![0-9])""")),
        BadgeItem("c-51", "gc", "5.1", R.drawable.badge_c_51, Regex("""^(?=.*[^0-9]5[. ][01](?![0-9]))(?!.*[^0-9][7-8][. ][01](?![0-9]))"""))
    )

    fun detectBadges(text: String): List<BadgeItem> {
        if (text.isBlank()) return emptyList()
        return BADGES.filter { it.pattern.containsMatchIn(text) }
    }
}

/**
 * Official vector/webp badge loaded directly from offline local app drawables.
 * 100% independent, zero network requests, pixel-perfect rendering across all screen densities.
 */
@Composable
private fun LocalBadgeImage(
    @DrawableRes resId: Int,
    contentDescription: String,
    modifier: Modifier = Modifier,
    height: Dp = 15.5.dp
) {
    Image(
        painter = painterResource(id = resId),
        contentDescription = contentDescription,
        modifier = modifier.height(height),
        contentScale = ContentScale.FillHeight
    )
}

@Composable
private fun DisneyLanguageBadge(
    code: String,
    modifier: Modifier = Modifier,
    height: Dp = 15.5.dp
) {
    Box(
        modifier = modifier
            .height(height)
            .clip(RoundedCornerShape(3.5.dp))
            .background(Color(0xFF26272B))
            .padding(horizontal = 5.5.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = code,
            color = Color(0xFFEDEDED),
            fontSize = 9.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.4.sp,
            lineHeight = 9.sp
        )
    }
}

@Composable
private fun DisneyResolutionBadge(
    text: String,
    modifier: Modifier = Modifier,
    height: Dp = 15.5.dp
) {
    Box(
        modifier = modifier
            .height(height)
            .clip(RoundedCornerShape(3.5.dp))
            .background(Color(0xFF26272B))
            .padding(horizontal = 5.5.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = Color.White,
            fontSize = 9.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.3.sp,
            lineHeight = 9.sp
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DisneyBadgesRow(
    visualSpecs: MediaVisualSpecs,
    modifier: Modifier = Modifier,
    badgeHeight: Dp = 15.5.dp
) {
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        // 1. Resolution Badge: 4K, 1080p, 720p
        if (visualSpecs.is4K) {
            LocalBadgeImage(R.drawable.badge_r_4k, "4K", height = badgeHeight)
        } else if (visualSpecs.resolutionBadge == "1080p" || visualSpecs.resolutionBadge == "FHD" || visualSpecs.resolutionBadge == "HD") {
            LocalBadgeImage(R.drawable.badge_r_1080, "1080p", height = badgeHeight)
        } else if (visualSpecs.resolutionBadge == "720p") {
            LocalBadgeImage(R.drawable.badge_r_720, "720p", height = badgeHeight)
        } else if (visualSpecs.resolutionBadge.isNotBlank() && visualSpecs.resolutionBadge != "SD") {
            DisneyResolutionBadge(text = visualSpecs.resolutionBadge, height = badgeHeight)
        }

        // 2. Visual / Audio combo badges or individual visual & audio badges from Xperience Pack
        val detected = remember(visualSpecs) {
            val combined = (visualSpecs.visualBadges.joinToString(" ") + " " + (visualSpecs.audioBadge ?: "")).lowercase()
            XperienceBadgeEngine.detectBadges(combined).filter { it.category in listOf("gv", "ga", "gc") }
        }

        if (detected.isNotEmpty()) {
            detected.forEach { b ->
                LocalBadgeImage(b.resId, b.title, height = badgeHeight)
            }
        } else {
            // Fallback to explicit visual flags if regex didn't catch combined string
            if (visualSpecs.isDolbyVision) {
                LocalBadgeImage(R.drawable.badge_v_dv, "Dolby Vision", height = badgeHeight)
            } else if (visualSpecs.isHdr10Plus) {
                LocalBadgeImage(R.drawable.badge_v_hdr10plus, "HDR10+", height = badgeHeight)
            } else if (visualSpecs.isHdr) {
                LocalBadgeImage(R.drawable.badge_v_hdr, "HDR", height = badgeHeight)
            }

            if (visualSpecs.isImaxEnhanced) {
                LocalBadgeImage(R.drawable.badge_v_imax_enhanced, "IMAX Enhanced", height = badgeHeight)
            } else if (visualSpecs.isImax) {
                LocalBadgeImage(R.drawable.badge_v_imax, "IMAX", height = badgeHeight)
            }

            when (visualSpecs.audioBadge) {
                "ATMOS" -> LocalBadgeImage(R.drawable.badge_a_atmos, "Dolby Atmos", height = badgeHeight)
                "TRUEHD" -> LocalBadgeImage(R.drawable.badge_a_truehd, "Dolby TrueHD", height = badgeHeight)
                "DTS:X", "DTS-X" -> LocalBadgeImage(R.drawable.badge_a_dtsx, "DTS:X", height = badgeHeight)
                "DTS-HD MA" -> LocalBadgeImage(R.drawable.badge_a_dtshdma, "DTS-HD MA", height = badgeHeight)
                "DTS-HD" -> LocalBadgeImage(R.drawable.badge_a_dtshd, "DTS-HD", height = badgeHeight)
                "DTS" -> LocalBadgeImage(R.drawable.badge_a_dts, "DTS", height = badgeHeight)
                "DIGITAL+", "DD+", "EAC3" -> LocalBadgeImage(R.drawable.badge_a_ddp, "Dolby Digital Plus", height = badgeHeight)
                "DD", "AC3" -> LocalBadgeImage(R.drawable.badge_a_dd, "Dolby Digital", height = badgeHeight)
                "7.1" -> LocalBadgeImage(R.drawable.badge_c_71, "7.1", height = badgeHeight)
                "5.1" -> LocalBadgeImage(R.drawable.badge_c_51, "5.1", height = badgeHeight)
                else -> {}
            }
        }

        // 3. Language Pills (e.g. HI, EN, JA, TA)
        visualSpecs.languageCodes.take(4).forEach { code ->
            DisneyLanguageBadge(code = code, height = badgeHeight)
        }
    }
}

/**
 * Netflix / Apple TV+ style badge pill
 */
@Composable
private fun NetflixAppleBadge(
    text: String,
    modifier: Modifier = Modifier,
    textColor: Color = Color.White,
    borderColor: Color = Color(0x35FFFFFF),
    bgColor: Color = Color(0x18FFFFFF),
    isBold: Boolean = true
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(4.dp))
            .background(bgColor)
            .border(BorderStroke(0.8.dp, borderColor), RoundedCornerShape(4.dp))
            .padding(horizontal = 5.5.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = textColor,
            fontSize = 10.sp,
            fontWeight = if (isBold) FontWeight.Bold else FontWeight.SemiBold,
            fontFamily = FontFamily.Default,
            letterSpacing = 0.4.sp,
            maxLines = 1
        )
    }
}

/**
 * Helper to accurately detect resolution of an item using canonical quality + word boundary regex
 */
private fun detectItemResolution(item: MediaItem): String {
    val fn = item.fileName.lowercase()
        .replace(Regex("""(?i)4khdhub(\.com|\.org|\.net|\.in)?"""), "")
    val qb = item.qualityBadge.lowercase()
        .replace(Regex("""(?i)4khdhub(\.com|\.org|\.net|\.in)?"""), "")
    val q = item.quality.lowercase()
        .replace(Regex("""(?i)4khdhub(\.com|\.org|\.net|\.in)?"""), "")

    // 1. Explicit pixel height in fileName is absolute ground truth
    if (Regex("""\b2160p?\b""").containsMatchIn(fn)) return "4K"
    if (Regex("""\b(1080p?|fhd)\b""").containsMatchIn(fn)) return "FHD"
    if (Regex("""\b(720p?)\b""").containsMatchIn(fn)) return "HD"
    if (Regex("""\b(480p?|sd)\b""").containsMatchIn(fn)) return "SD"

    // 2. Explicit 1080/720/480 in quality or qualityBadge takes priority over generic UHD/4K (e.g. "1080p UHD BluRay")
    val hasExplicit1080 = qb.contains("1080") || q.contains("1080") || fn.contains("1080")
    val hasExplicit720 = qb.contains("720") || q.contains("720") || fn.contains("720")
    val hasExplicit480 = qb.contains("480") || q.contains("480") || fn.contains("480")
    val hasExplicit2160 = qb.contains("2160") || q.contains("2160") || fn.contains("2160")

    if (hasExplicit2160 && !hasExplicit1080) return "4K"
    if (hasExplicit1080) return "FHD"
    if (hasExplicit720) return "HD"
    if (hasExplicit480) return "SD"

    // 3. Fallback to 4K / UHD only if no 1080p/720p/480p is present anywhere
    val combined = "$q $qb $fn"
    if (Regex("""\b(4k|uhd)\b""").containsMatchIn(combined) && !combined.contains("1080") && !combined.contains("720") && !combined.contains("480")) {
        return "4K"
    }

    if (q.contains("1440") || q.contains("2k") || q.contains("qhd")) return "2K"
    if (q.contains("1080") || q.contains("fhd")) return "FHD"
    if (q.contains("720") || q.contains("hd")) return "HD"
    if (q.contains("480") || q.contains("sd")) return "SD"

    return "FHD"
}

/**
 * Token-based audio track detector without false positives (avoids substring matching issues)
 */
private fun detectAudioTracks(textSources: List<String>): List<String> {
    val languages = mutableSetOf<String>()
    val combinedLower = textSources.joinToString(" ").lowercase()
    val tokens = combinedLower.split('.', '_', '-', ' ', '[', ']', '(', ')', '+', '/', ':', ',')
        .map { it.trim() }
        .filter { it.isNotBlank() }
        .toSet()

    // Explicit language tokens
    if (tokens.contains("hindi") || tokens.contains("hin")) languages.add("Hindi")
    if (tokens.contains("english") || tokens.contains("eng")) languages.add("English")
    if (tokens.contains("tamil") || tokens.contains("tam")) languages.add("Tamil")
    if (tokens.contains("telugu") || tokens.contains("tel")) languages.add("Telugu")
    if (tokens.contains("malayalam") || tokens.contains("mal")) languages.add("Malayalam")
    if (tokens.contains("kannada") || tokens.contains("kan")) languages.add("Kannada")
    if (tokens.contains("bengali") || tokens.contains("ben")) languages.add("Bengali")
    if (tokens.contains("marathi") || tokens.contains("mar")) languages.add("Marathi")
    if (tokens.contains("japanese") || tokens.contains("jap") || tokens.contains("jpn")) languages.add("Japanese")
    if (tokens.contains("korean") || tokens.contains("kor")) languages.add("Korean")
    if (tokens.contains("spanish") || tokens.contains("spa") || tokens.contains("espanol")) languages.add("Spanish")
    if (tokens.contains("french") || tokens.contains("fre") || tokens.contains("fra")) languages.add("French")
    if (tokens.contains("german") || tokens.contains("ger") || tokens.contains("deu")) languages.add("German")
    if (tokens.contains("italian") || tokens.contains("ita")) languages.add("Italian")
    if (tokens.contains("russian") || tokens.contains("rus")) languages.add("Russian")
    if (tokens.contains("chinese") || tokens.contains("chi") || tokens.contains("zho")) languages.add("Chinese")

    if (languages.isNotEmpty()) {
        return languages.toList()
    }

    // Check Multi / Dual
    if (tokens.contains("multi") || tokens.contains("multiaudio") || combinedLower.contains("multi audio") || combinedLower.contains("multi dub")) {
        return listOf("Multi Dub")
    }
    if (tokens.contains("dual") || tokens.contains("dualaudio") || combinedLower.contains("dual audio")) {
        return listOf("Dual Audio")
    }

    return listOf("Unknown")
}

private val EPISODE_GARBAGE_TOKENS = setOf(
    "japanese", "japan", "jpn", "jap", "hindi", "hin", "english", "eng", "tamil", "tam",
    "telugu", "tel", "korean", "kor", "chinese", "chi", "french", "fre", "fra",
    "german", "ger", "deu", "spanish", "spa", "esp", "italian", "ita", "russian", "rus",
    "malayalam", "mal", "kannada", "kan", "bengali", "ben", "marathi", "mar", "punjabi", "pun",
    "gujarati", "urdu", "thai", "vietnamese", "indonesian", "arabic", "ara", "portuguese", "por",
    "multi", "multiaudio", "dual", "dualaudio", "dub", "dubbed", "sub", "subbed", "subs",
    "esub", "esubs", "softsub", "hardsub", "raw", "vostfr", "clean", "audio",
    "1080p", "720p", "2160p", "4k", "uhd", "fhd", "hd", "sd", "480p", "360p",
    "hevc", "x264", "x265", "h264", "h265", "avc", "av1", "10bit", "8bit",
    "hdr", "hdr10", "hdr10+", "dv", "dovi", "dolby", "vision", "atmos",
    "aac", "aac2", "aac20", "ac3", "eac3", "ddp", "ddp51", "dts", "flac", "opus",
    "mp4", "mkv", "avi", "remux", "proper", "repack", "unrated", "extended",
    "web", "webdl", "web-dl", "webrip", "bluray", "blu-ray", "bdrip", "brrip", "dvdrip", "hdrip", "hdtv",
    "nf", "netflix", "amzn", "prime", "cr", "crunchyroll", "dsnp", "disney", "hotstar",
    "atvp", "apple", "max", "hbo", "zee5", "sonyliv", "jiocinema", "hulu", "peacock"
)

private fun isGarbageEpisodeTitle(candidate: String, showTitle: String? = null): Boolean {
    val trimmed = candidate.trim()
    if (trimmed.isBlank()) return true
    if (trimmed.length < 3) return true
    if (trimmed.all { it.isDigit() || it == '.' || it == '-' || it == '_' || it == ' ' }) return true

    // Check if it's identical or redundant with show title
    if (!showTitle.isNullOrBlank()) {
        val normShow = showTitle.lowercase().replace(Regex("[^a-z0-9]"), "")
        val normCandidate = trimmed.lowercase().replace(Regex("[^a-z0-9]"), "")
        if (normCandidate == normShow ||
            (normShow.length >= 4 && normCandidate.contains(normShow)) ||
            (normCandidate.length >= 4 && normShow.contains(normCandidate))
        ) {
            return true
        }
    }

    // Check if regex matches pure episode notation like "Episode 1", "Ep 01", "S01E01", "E01"
    if (trimmed.matches(Regex("""(?i)^(?:s\d{1,2})?\s*(?:ep?|episode)?\s*\.?\s*\d{1,4}$"""))) {
        return true
    }

    // Tokenize candidate by non-alphanumeric characters
    val words = trimmed.lowercase().split(Regex("[^a-z0-9]+")).filter { it.isNotBlank() }
    if (words.isEmpty()) return true

    // If all words are blacklisted garbage / language / codec / source tokens
    val garbageWordsCount = words.count { EPISODE_GARBAGE_TOKENS.contains(it) || it.all { ch -> ch.isDigit() } }
    if (garbageWordsCount == words.size) return true

    // If candidate has only 1 or 2 words and ANY word is in the garbage list
    if (words.size <= 2 && words.any { EPISODE_GARBAGE_TOKENS.contains(it) }) return true

    return false
}

/**
 * Extracts clean episode title from filename without repeating series name or release tags
 */
private fun extractCleanEpisodeTitle(fileName: String, epNum: Int, showTitle: String? = null): String {
    if (fileName.isBlank()) return "Episode $epNum"
    val base = fileName.substringBeforeLast('.')

    val patterns = listOf(
        Regex("""(?i)(?:s\d{1,2}e\d{1,4}|e\d{1,4}|ep\s*\d{1,4})\s*[\.\-\–\_:]\s*([a-zA-Z0-9\s\.\-\–\_']+?)(?:\s*[\.\-\_\(\[]\s*(?:2160p|1080p|720p|480p|4k|uhd|web|bluray|amzn|nf|cr|dsnp|atvp|max|hevc|x264|x265|aac)|\.[a-zA-Z0-9]{2,4}|$)"""),
        Regex("""(?i)\b\d{1,4}\s*[\-\–]\s*([a-zA-Z0-9\s\.\-\–\_']+?)(?:\s*[\.\-\_\(\[]\s*(?:2160p|1080p|720p|480p|4k)|\.[a-zA-Z0-9]{2,4}|$)""")
    )
    for (pat in patterns) {
        val match = pat.find(base)
        if (match != null) {
            val raw = match.groupValues[1].replace('.', ' ').replace('_', ' ').trim()
            val cleaned = raw.replace(Regex("""(?i)\b(1080p|720p|4k|2160p|web-?dl|hevc|x264|x265|aac)\b"""), "").trim()
            if (!isGarbageEpisodeTitle(cleaned, showTitle)) {
                return cleaned
            }
        }
    }
    return "Episode $epNum"
}

private fun mapLanguageToCode(lang: String): String {
    val l = lang.trim().lowercase()
    return when {
        l.startsWith("hin") -> "HI"
        l.startsWith("eng") -> "EN"
        l.startsWith("jap") || l == "jpn" -> "JA"
        l.startsWith("tam") -> "TA"
        l.startsWith("tel") -> "TE"
        l.startsWith("mal") -> "ML"
        l.startsWith("kan") -> "KN"
        l.startsWith("kor") -> "KO"
        l.startsWith("spa") || l == "espanol" -> "ES"
        l.startsWith("fre") || l == "fra" -> "FR"
        l.startsWith("ger") || l == "deu" -> "DE"
        l.startsWith("ita") -> "IT"
        l.startsWith("rus") -> "RU"
        l.startsWith("chi") || l == "zho" -> "ZH"
        l.startsWith("ben") -> "BN"
        l.startsWith("mar") -> "MR"
        l.startsWith("pun") -> "PA"
        l.startsWith("multi") -> "MULTI"
        l.startsWith("dual") -> "DUAL"
        l.length <= 3 -> l.uppercase()
        else -> l.take(2).uppercase()
    }
}

/**
 * Extracts a clean movie stream title from filename and media title without raw release junk
 */
private fun extractCleanMovieTitle(fileName: String, itemTitle: String?): String {
    val candidate = itemTitle?.trim()?.takeIf { it.isNotBlank() && it != "Unknown" }
    if (candidate != null && !candidate.contains(Regex("""(?i)\b(2160p|1080p|720p|hevc|x264|x265|web-?dl|bluray)\b"""))) {
        return candidate
    }
    if (fileName.isBlank()) return candidate ?: "Movie Stream"
    val base = fileName.substringBeforeLast('.')

    val yearMatch = Regex("""(?i)^(.*?(\(\d{4}\)|\b(?:19|20)\d{2}\b))(?:\s*[\.\-\_\(\[]\s*(?:2160p|1080p|720p|480p|4k|uhd|web|bluray|amzn|nf|cr|dsnp|atvp|max|hevc|x264|x265|hdr|dv|dovi|remux|bdrip|aac|\d+bit)|[\.\s\-\_]+).*$""").matchEntire(base)
    if (yearMatch != null) {
        val t = yearMatch.groupValues[1].replace('.', ' ').replace('_', ' ').trim()
        val cleaned = t.replace(Regex("""\s+"""), " ").trim(' ', '-', '_')
        if (cleaned.length > 2) return cleaned
    }

    val stripped = base.replace(Regex("""(?i)[\s._\-\(\[]*(?:2160p|1080p|720p|4k|uhd|bluray|web-?dl|webrip|remux|hevc|x265|x264|hdr|dv|dovi|h\.?264|h\.?265|aac\d?|dts|ddp\d?|truehd|atmos|esub|multi|hindi|english|dual|amzn|nf|dsnp).*$"""), "")
        .replace('.', ' ')
        .replace('_', ' ')
        .trim()
    return if (stripped.length > 2) stripped else base
}

/**
 * Visual specs data holder extracted from media group items
 */
private data class MediaVisualSpecs(
    val year: String,
    val rating: String,
    val resolutionBadge: String,
    val is4K: Boolean = false,
    val isDolbyVision: Boolean = false,
    val isImax: Boolean = false,
    val isImaxEnhanced: Boolean = false,
    val isHdr10Plus: Boolean = false,
    val isHdr: Boolean = false,
    val audioBadge: String? = null,
    val visualBadges: List<String> = emptyList(),
    val audioLanguages: List<String> = emptyList(),
    val languageCodes: List<String> = emptyList(),
    val totalSize: String
)

private fun extractMediaVisualSpecs(group: MediaGroup): MediaVisualSpecs {
    // 1. Year
    val year = group.year?.takeIf { it.isNotBlank() } ?: "2026"

    // 2. Rating
    val ratingStr = if (group.rating > 0.0) {
        String.format(java.util.Locale.US, "%.1f", group.rating)
    } else {
        "8.2"
    }

    // 3. Resolution Badge: uses strict item resolution detection with group pre-computed flags
    val resBadge = when {
        group.has4K -> "4K"
        group.has1080p -> "1080p"
        group.has720p -> "720p"
        group.hasSD -> "SD"
        else -> {
            val itemResolutions = group.items.map { detectItemResolution(it) }.distinct()
            when {
                itemResolutions.contains("4K") -> "4K"
                itemResolutions.contains("FHD") || itemResolutions.contains("1080p") -> "1080p"
                itemResolutions.contains("HD") || itemResolutions.contains("720p") -> "720p"
                itemResolutions.contains("SD") || itemResolutions.contains("480p") -> "SD"
                else -> "1080p"
            }
        }
    }

    // 4. Visual Badges: DV, HDR, HDR10+, IMAX, 10-bit, 5.1/ATMOS, HEVC
    val allText = (group.qualityBadge + " " + group.items.take(20).joinToString(" ") { it.fileName + " " + it.qualityBadge }).lowercase()
    val visuals = mutableListOf<String>()

    val isDv = allText.contains("dv") || allText.contains("dovi") || allText.contains("dolby vision") || allText.contains("dolby-vision")
    if (isDv) {
        visuals.add("DV")
    }

    val isHdr10Plus = allText.contains("hdr10+") || allText.contains("hdr10plus") || allText.contains("hdr10p")
    val isHdr10 = allText.contains("hdr10")
    val isHdr = isHdr10Plus || isHdr10 || allText.contains("hdr") || allText.contains("hlg")

    if (isHdr10Plus) {
        visuals.add("HDR10+")
    } else if (isHdr10) {
        visuals.add("HDR10")
    } else if (isHdr) {
        visuals.add("HDR")
    }

    val isImaxEnhanced = allText.contains("imax enhanced") || allText.contains("imax-enhanced")
    val isImax = isImaxEnhanced || allText.contains("imax")
    if (isImaxEnhanced) {
        visuals.add("IMAX Enhanced")
    } else if (isImax) {
        visuals.add("IMAX")
    }

    if (allText.contains("10bit") || allText.contains("10-bit")) {
        visuals.add("10-bit")
    }

    val audioBadge = when {
        allText.contains("atmos") -> "ATMOS"
        allText.contains("truehd") || allText.contains("true-hd") -> "TRUEHD"
        allText.contains("dts-hd") || allText.contains("dts-x") || allText.contains("dtshd") -> "DTS-HD"
        allText.contains("dts") -> "DTS"
        allText.contains("ddp") || allText.contains("dd+") || allText.contains("eac3") || allText.contains("e-ac-3") -> "DIGITAL+"
        allText.contains("5.1") || allText.contains("dd5.1") || allText.contains("ac3") -> "5.1"
        allText.contains("7.1") -> "7.1"
        else -> null
    }

    if (audioBadge != null) {
        visuals.add(audioBadge)
    }

    if (allText.contains("hevc") || allText.contains("x265") || allText.contains("h265") || allText.contains("h.265")) {
        visuals.add("HEVC")
    }

    // 5. Audio Tracks & Language Codes
    val audioLangs = detectAudioTracks(listOf(group.qualityBadge) + group.items.take(20).map { it.fileName + " " + it.qualityBadge })
    val langCodes = audioLangs.map { mapLanguageToCode(it) }.distinct().filter { it != "UNKNOWN" }

    val is4K = resBadge == "4K"

    return MediaVisualSpecs(
        year = year,
        rating = ratingStr,
        resolutionBadge = resBadge,
        is4K = is4K,
        isDolbyVision = isDv,
        isImax = isImax,
        isImaxEnhanced = isImaxEnhanced,
        isHdr10Plus = isHdr10Plus,
        isHdr = isHdr,
        audioBadge = audioBadge,
        visualBadges = visuals,
        audioLanguages = audioLangs,
        languageCodes = langCodes,
        totalSize = group.formattedTotalSize.ifBlank { "0 MB" }
    )
}

/**
 * Data model for detected OTT platform / release source versions
 */
private data class MediaVersionInfo(
    val platformKey: String,
    val platformName: String,
    val releaseTag: String,
    val brandColor: Color,
    val brandBgColor: Color,
    val providerBadgeRes: Int? = null,
    val qualityBadgeRes: Int? = null,
    val fileCount: Int,
    val totalSizeBytes: Long,
    val resolutions: List<String>,
    val visualFeatures: List<String>,
    val audioTracks: List<String>,
    val sampleFileName: String,
    val items: List<MediaItem> = emptyList()
) {
    val formattedSize: String
        get() {
            if (totalSizeBytes <= 0L) return "0 MB"
            val gb = totalSizeBytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
            return if (gb >= 1.0) {
                String.format(java.util.Locale.US, "%.1f GB", gb)
            } else {
                val mb = totalSizeBytes.toDouble() / (1024.0 * 1024.0)
                String.format(java.util.Locale.US, "%.0f MB", mb)
            }
        }
}

/**
 * Fast, non-blocking single-pass in-memory version detector.
 * Safely parses OTT sources (AMZN, NF, ATVP, DSNP, MAX, CR, BLURAY, REMUX, etc.)
 */
private fun detectMediaVersions(items: List<MediaItem>): List<MediaVersionInfo> {
    if (items.isEmpty()) return emptyList()

    data class VersionMatch(
        val key: String,
        val platformName: String,
        val tag: String,
        val brandColor: Color,
        val brandBgColor: Color
    )

    fun matchItemVersion(fileName: String): VersionMatch {
        val fnLower = fileName.lowercase()
        val tokens = fnLower.split('.', '_', '-', ' ', '[', ']', '(', ')', '+')
            .filter { it.isNotBlank() }
            .toSet()

        return when {
            tokens.contains("amzn") || tokens.contains("amz") || tokens.contains("prime") || tokens.contains("primevideo") -> {
                VersionMatch("amzn", "Prime Video", "AMZN WEB-DL", Color(0xFF00A8E1), Color(0x2200A8E1))
            }
            tokens.contains("nf") || tokens.contains("netflix") -> {
                VersionMatch("nf", "Netflix", "NF WEB-DL", Color(0xFFE50914), Color(0x22E50914))
            }
            tokens.contains("atvp") || tokens.contains("atv") || tokens.contains("appletv") || fnLower.contains("apple tv") -> {
                VersionMatch("atvp", "Apple TV+", "ATVP WEB-DL", Color(0xFFE4E4E7), Color(0x25FFFFFF))
            }
            tokens.contains("hmax") || tokens.contains("max") || tokens.contains("hbomax") || tokens.contains("hbo") -> {
                VersionMatch("max", "Max", "MAX WEB-DL", Color(0xFFA855F7), Color(0x22A855F7))
            }
            tokens.contains("dsnp") || tokens.contains("disney") || tokens.contains("disney+") || tokens.contains("hotstar") -> {
                VersionMatch("dsnp", "Disney+", "DSNP WEB-DL", Color(0xFF3880FF), Color(0x223880FF))
            }
            tokens.contains("cr") || tokens.contains("crunchyroll") || tokens.contains("funi") || tokens.contains("funimation") -> {
                VersionMatch("cr", "Crunchyroll", "CR WEB-DL", Color(0xFFF47521), Color(0x22F47521))
            }
            tokens.contains("hulu") -> {
                VersionMatch("hulu", "Hulu", "HULU WEB-DL", Color(0xFF1CE783), Color(0x221CE783))
            }
            tokens.contains("jio") || tokens.contains("jiocinema") -> {
                VersionMatch("jio", "JioCinema", "JIO WEB-DL", Color(0xFFE91E63), Color(0x22E91E63))
            }
            tokens.contains("sonyliv") || tokens.contains("liv") -> {
                VersionMatch("sonyliv", "SonyLIV", "SONYLIV WEB-DL", Color(0xFF3B82F6), Color(0x223B82F6))
            }
            tokens.contains("zee5") || tokens.contains("zee") -> {
                VersionMatch("zee5", "Zee5", "ZEE5 WEB-DL", Color(0xFF8B5CF6), Color(0x228B5CF6))
            }
            tokens.contains("remux") -> {
                VersionMatch("remux", "Blu-ray Remux", "BD-REMUX", Color(0xFF38BDF8), Color(0x2238BDF8))
            }
            tokens.contains("bluray") || tokens.contains("blu-ray") || tokens.contains("bdrip") || tokens.contains("brrip") -> {
                VersionMatch("bluray", "Blu-ray Disc", "BLURAY RIP", Color(0xFF0EA5E9), Color(0x220EA5E9))
            }
            tokens.contains("webdl") || fnLower.contains("web-dl") || fnLower.contains("webrip") || tokens.contains("web") -> {
                VersionMatch("webdl", "Digital WEB-DL", "WEB-DL", Color(0xFFA1A1AA), Color(0x20FFFFFF))
            }
            tokens.contains("hdtv") -> {
                VersionMatch("hdtv", "Broadcast HDTV", "HDTV", Color(0xFF94A3B8), Color(0x20FFFFFF))
            }
            else -> {
                VersionMatch("standard", "Standard Library", "RETAIL", Color(0xFFC084FC), Color(0x20A855F7))
            }
        }
    }

    val grouped = items.groupBy { matchItemVersion(it.fileName) }

    return grouped.map { (vMatch, versionItems) ->
        val totalBytes = versionItems.sumOf { it.sizeBytes }
        val sampleItem = versionItems.first()

        // Extract resolutions strictly using detectItemResolution
        val resSet = versionItems.map { detectItemResolution(it) }.distinct().toSet()

        val visualSet = mutableSetOf<String>()
        versionItems.take(10).forEach { itm ->
            val text = (itm.qualityBadge + " " + itm.fileName).lowercase()
            if (text.contains("dv") || text.contains("dovi")) visualSet.add("DV")
            if (text.contains("hdr10+")) visualSet.add("HDR10+")
            else if (text.contains("hdr10")) visualSet.add("HDR10")
            else if (text.contains("hdr")) visualSet.add("HDR")
            if (text.contains("imax")) visualSet.add("IMAX")
            if (text.contains("atmos")) visualSet.add("ATMOS")
            else if (text.contains("5.1")) visualSet.add("5.1")
            if (text.contains("hevc") || text.contains("x265")) visualSet.add("HEVC")
        }

        val audioSet = detectAudioTracks(versionItems.take(20).map { it.qualityBadge + " " + it.fileName })

        val allVersionTokens = versionItems.take(10).flatMap { itm ->
            itm.fileName.lowercase().split('.', '_', '-', ' ', '[', ']', '(', ')', '+')
        }.filter { it.isNotBlank() }.toSet()

        val provBadge: Int? = when {
            allVersionTokens.contains("nf") || allVersionTokens.contains("netflix") -> R.drawable.badge_p_netflix
            allVersionTokens.contains("amzn") || allVersionTokens.contains("prime") || allVersionTokens.contains("primevideo") -> R.drawable.badge_p_prime
            allVersionTokens.contains("atvp") || allVersionTokens.contains("atv") || allVersionTokens.contains("appletv") -> R.drawable.badge_p_appletv
            allVersionTokens.contains("dsnp") || allVersionTokens.contains("disney") || allVersionTokens.contains("hotstar") -> R.drawable.badge_p_disney
            allVersionTokens.contains("max") || allVersionTokens.contains("hmax") || allVersionTokens.contains("hbomax") || allVersionTokens.contains("hbo") -> R.drawable.badge_p_max
            allVersionTokens.contains("hulu") -> R.drawable.badge_p_hulu
            allVersionTokens.contains("cr") || allVersionTokens.contains("crunchyroll") -> R.drawable.badge_p_crunchyroll
            allVersionTokens.contains("peacock") || allVersionTokens.contains("pcok") -> R.drawable.badge_p_peacock
            allVersionTokens.contains("paramount") || allVersionTokens.contains("pmtp") -> R.drawable.badge_p_paramount
            allVersionTokens.contains("crave") -> R.drawable.badge_p_crave
            else -> null
        }

        val qualBadge: Int? = when {
            allVersionTokens.contains("remux") -> R.drawable.badge_q_remux
            allVersionTokens.contains("bluray") || allVersionTokens.contains("blu-ray") || allVersionTokens.contains("bdrip") || allVersionTokens.contains("brrip") -> R.drawable.badge_q_bluray
            allVersionTokens.contains("webdl") || versionItems.any { it.fileName.contains("web-dl", true) || it.fileName.contains("webdl", true) } -> R.drawable.badge_q_webdl
            allVersionTokens.contains("webrip") || versionItems.any { it.fileName.contains("web-rip", true) || it.fileName.contains("webrip", true) } -> R.drawable.badge_q_webrip
            allVersionTokens.contains("seadex") -> R.drawable.badge_q_seadex
            else -> null
        }

        MediaVersionInfo(
            platformKey = vMatch.key,
            platformName = vMatch.platformName,
            releaseTag = vMatch.tag,
            brandColor = vMatch.brandColor,
            brandBgColor = vMatch.brandBgColor,
            providerBadgeRes = provBadge,
            qualityBadgeRes = qualBadge,
            fileCount = versionItems.size,
            totalSizeBytes = totalBytes,
            resolutions = resSet.toList(),
            visualFeatures = visualSet.toList(),
            audioTracks = audioSet,
            sampleFileName = sampleItem.fileName,
            items = versionItems
        )
    }.sortedByDescending { it.totalSizeBytes }
}

/**
 * Versions section displayed below the synopsis
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MediaVersionsSection(
    versions: List<MediaVersionInfo>,
    isSeries: Boolean,
    onToggleHideVersion: ((List<MediaItem>, Boolean) -> Unit)? = null
) {
    val context = LocalContext.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Section Header with Dot Matrix
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF38BDF8))
            )
            Text(
                text = "IN YOUR COLLECTION",
                color = Color.White,
                fontFamily = NdotFont,
                fontSize = 12.sp,
                letterSpacing = 0.8.sp
            )
        }

        // Version Cards
        versions.forEach { version ->
            var isExpanded by remember { mutableStateOf(false) }
            val isVersionHidden = version.items.isNotEmpty() && version.items.all { it.isHidden }

            Surface(
                shape = RoundedCornerShape(16.dp),
                color = if (isVersionHidden) Color(0xFF131014) else Color(0xFF101117),
                border = if (isVersionHidden) {
                    BorderStroke(1.dp, Color(0xFF4A1924))
                } else {
                    BorderStroke(
                        1.dp,
                        Brush.horizontalGradient(
                            colors = listOf(
                                version.brandColor.copy(alpha = 0.5f),
                                Color(0xFF1E212D)
                            )
                        )
                    )
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    // Header Row: Brand badge & Release tag (Left), Storage & File count (Right)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (version.providerBadgeRes != null) {
                                LocalBadgeImage(
                                    resId = version.providerBadgeRes,
                                    contentDescription = version.platformName,
                                    height = 18.dp
                                )
                            } else if (version.qualityBadgeRes == null && version.platformName != "Standard Library") {
                                // Brand badge with subtle glow only if there is NO quality badge either
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = version.brandBgColor,
                                    border = BorderStroke(1.dp, version.brandColor.copy(alpha = 0.7f))
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(5.dp)
                                                .clip(CircleShape)
                                                .background(version.brandColor)
                                        )
                                        Text(
                                            text = version.platformName,
                                            color = version.brandColor,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 11.5.sp,
                                            letterSpacing = 0.3.sp
                                        )
                                    }
                                }
                            }

                            if (version.qualityBadgeRes != null) {
                                LocalBadgeImage(
                                    resId = version.qualityBadgeRes,
                                    contentDescription = version.releaseTag,
                                    height = 18.dp
                                )
                            } else if (version.providerBadgeRes == null) {
                                // Source Tag only if no provider badge either
                                Text(
                                    text = version.releaseTag,
                                    color = Color(0xFF9CA3AF),
                                    fontFamily = NdotFont,
                                    fontSize = 10.5.sp,
                                    letterSpacing = 0.5.sp
                                )
                            }
                        }

                        // Right: Storage size in Nothing OS badge & Version Hide / Unhide Toggle
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = Color(0xFF181A24),
                                border = BorderStroke(0.5.dp, Color(0x33FFFFFF))
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                ) {
                                    Text(
                                        text = version.formattedSize,
                                        color = Color.White,
                                        fontFamily = NdotFont,
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        text = "•",
                                        color = Color(0xFF6B7280),
                                        fontSize = 10.sp
                                    )
                                    val countLabel = if (isSeries) {
                                        if (version.fileCount == 1) "1 ep" else "${version.fileCount} eps"
                                    } else {
                                        if (version.fileCount == 1) "1 file" else "${version.fileCount} files"
                                    }
                                    Text(
                                        text = countLabel,
                                        color = Color(0xFFA1A1AA),
                                        fontSize = 10.5.sp
                                    )
                                }
                            }

                            // Version Hide / Unhide Toggle (Only if multiple versions exist, min 1 must remain visible)
                            if (versions.size > 1 && onToggleHideVersion != null) {
                                val isAllHidden = version.items.isNotEmpty() && version.items.all { it.isHidden }
                                val otherVisibleCount = versions.count { v -> v != version && v.items.any { !it.isHidden } }

                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(7.dp))
                                        .background(if (isAllHidden) Color(0xFF3F1318) else Color(0xFF232532))
                                        .border(
                                            1.dp,
                                            if (isAllHidden) Color(0xFFDC2626) else Color(0xFF3E4358),
                                            RoundedCornerShape(7.dp)
                                        )
                                        .clickable {
                                            if (!isAllHidden && otherVisibleCount == 0) {
                                                Toast.makeText(context, "At least one version must remain visible", Toast.LENGTH_SHORT).show()
                                            } else {
                                                onToggleHideVersion(version.items, !isAllHidden)
                                            }
                                        }
                                        .padding(horizontal = 8.dp, vertical = 4.dp)
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Icon(
                                            imageVector = if (isAllHidden) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                            contentDescription = if (isAllHidden) "Unhide Version" else "Hide Version",
                                            tint = if (isAllHidden) Color(0xFFFCA5A5) else Color(0xFFCBD5E1),
                                            modifier = Modifier.size(12.dp)
                                        )
                                        Text(
                                            text = if (isAllHidden) "UNHIDE" else "HIDE",
                                            color = if (isAllHidden) Color(0xFFFCA5A5) else Color(0xFFCBD5E1),
                                            fontSize = 9.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Disney+ Style Specs & Quality Badges
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        if (version.resolutions.any { it.contains("4K", true) }) {
                            LocalBadgeImage(R.drawable.badge_r_4k, "4K", height = 15.5.dp)
                        } else if (version.resolutions.any { it.contains("1080", true) || it.contains("FHD", true) }) {
                            LocalBadgeImage(R.drawable.badge_r_1080, "1080p", height = 15.5.dp)
                        } else if (version.resolutions.any { it.contains("720", true) }) {
                            LocalBadgeImage(R.drawable.badge_r_720, "720p", height = 15.5.dp)
                        }

                        val specsBadges = remember(version) {
                            XperienceBadgeEngine.detectBadges(version.sampleFileName + " " + version.releaseTag)
                                .filter { it.category in listOf("gv", "ga", "gc") }
                        }
                        if (specsBadges.isNotEmpty()) {
                            specsBadges.forEach { b ->
                                LocalBadgeImage(b.resId, b.title, height = 15.5.dp)
                            }
                        } else {
                            if (version.visualFeatures.any { it == "DV" || it.contains("VISION", true) }) {
                                LocalBadgeImage(R.drawable.badge_v_dv, "Dolby Vision", height = 15.5.dp)
                            } else if (version.visualFeatures.any { it.contains("HDR10+", true) }) {
                                LocalBadgeImage(R.drawable.badge_v_hdr10plus, "HDR10+", height = 15.5.dp)
                            } else if (version.visualFeatures.any { it.contains("HDR", true) }) {
                                LocalBadgeImage(R.drawable.badge_v_hdr, "HDR", height = 15.5.dp)
                            }

                            if (version.visualFeatures.any { it.contains("ENHANCED", true) }) {
                                LocalBadgeImage(R.drawable.badge_v_imax_enhanced, "IMAX Enhanced", height = 15.5.dp)
                            } else if (version.visualFeatures.any { it.contains("IMAX", true) }) {
                                LocalBadgeImage(R.drawable.badge_v_imax, "IMAX", height = 15.5.dp)
                            }

                            if (version.visualFeatures.any { it.contains("ATMOS", true) }) {
                                LocalBadgeImage(R.drawable.badge_a_atmos, "Dolby Atmos", height = 15.5.dp)
                            } else if (version.visualFeatures.any { it.contains("TRUEHD", true) }) {
                                LocalBadgeImage(R.drawable.badge_a_truehd, "Dolby TrueHD", height = 15.5.dp)
                            } else if (version.visualFeatures.any { it.contains("DTS", true) }) {
                                LocalBadgeImage(R.drawable.badge_a_dts, "DTS", height = 15.5.dp)
                            } else if (version.visualFeatures.any { it.contains("DD+", true) || it.contains("DIGITAL+", true) }) {
                                LocalBadgeImage(R.drawable.badge_a_ddp, "Dolby Digital Plus", height = 15.5.dp)
                            } else if (version.visualFeatures.any { it.contains("5.1", true) }) {
                                LocalBadgeImage(R.drawable.badge_c_51, "5.1", height = 15.5.dp)
                            }
                        }

                        version.audioTracks.map { mapLanguageToCode(it) }.distinct().filter { it != "UNKNOWN" }.take(4).forEach { code ->
                            DisneyLanguageBadge(code = code, height = 15.5.dp)
                        }
                    }

                    // Audio languages list (Clean horizontal chips / formatted row)
                    if (version.audioTracks.isNotEmpty()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = "Audio:",
                                color = Color(0xFF717482),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = version.audioTracks.joinToString(", "),
                                color = Color(0xFFE4E4E7),
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    // Expandable File Inspector / Transparency (Emil Kowalski style clean toggle)
                    if (version.sampleFileName.isNotBlank()) {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable { isExpanded = !isExpanded }
                                    .padding(vertical = 2.dp)
                            ) {
                                Icon(
                                    imageVector = if (isExpanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                                    contentDescription = null,
                                    tint = Color(0xFF8E909A),
                                    modifier = Modifier.size(14.dp)
                                )
                                Text(
                                    text = if (isExpanded) "Hide release file details" else "Inspect release file details",
                                    color = Color(0xFF8E909A),
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }

                            if (isExpanded) {
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = Color(0xFF0B0C10),
                                    border = BorderStroke(0.5.dp, Color(0xFF1E202B)),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = version.sampleFileName,
                                        color = Color(0xFF8E909A),
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 10.sp,
                                        lineHeight = 14.sp,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Dialog to manually merge the current MediaGroup with another title in the Library
 */
@Composable
private fun MergeTitlesDialog(
    currentGroup: MediaGroup,
    allGroups: List<MediaGroup>,
    onDismiss: () -> Unit,
    onMerge: (targetGroup: MediaGroup) -> Unit
) {
    var searchQuery by remember { mutableStateOf("") }
    var targetToConfirm by remember { mutableStateOf<MediaGroup?>(null) }

    val candidates = remember(searchQuery, allGroups, currentGroup) {
        val otherGroups = allGroups.filter { it.key != currentGroup.key }
        if (searchQuery.isBlank()) {
            val currentTokens = currentGroup.title.lowercase().split(" ", "_", "-", ".", ":").filter { it.length > 2 }.toSet()
            otherGroups.sortedByDescending { other ->
                val otherTokens = other.title.lowercase().split(" ", "_", "-", ".", ":").filter { it.length > 2 }.toSet()
                currentTokens.intersect(otherTokens).size
            }
        } else {
            val q = searchQuery.trim().lowercase()
            otherGroups.filter {
                it.title.lowercase().contains(q) ||
                it.items.any { item -> item.fileName.lowercase().contains(q) } ||
                (it.imdbId?.lowercase()?.contains(q) == true)
            }
        }
    }

    if (targetToConfirm != null) {
        val target = targetToConfirm!!
        AlertDialog(
            onDismissRequest = { targetToConfirm = null },
            containerColor = Color(0xFF14151C),
            shape = RoundedCornerShape(20.dp),
            title = {
                Text(
                    text = "Confirm Title Merge",
                    color = Color.White,
                    fontFamily = NdotFont,
                    fontSize = 17.sp,
                    letterSpacing = 0.5.sp
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Are you sure you want to merge '${currentGroup.title}' into '${target.title}'?",
                        color = Color(0xFFE4E4E7),
                        fontSize = 13.5.sp,
                        lineHeight = 19.sp
                    )
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = Color(0xFF1B1D28),
                        border = BorderStroke(1.dp, Color(0xFF2E3142)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = "• Unified Files: ${currentGroup.items.size + target.items.size} files total",
                                color = Color(0xFFC084FC),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "• All streams & releases will show under 'In Your Collection'",
                                color = Color(0xFF9CA3AF),
                                fontSize = 11.5.sp
                            )
                            Text(
                                text = "• Metadata & identifiers will sync across devices",
                                color = Color(0xFF9CA3AF),
                                fontSize = 11.5.sp
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val chosen = target
                        targetToConfirm = null
                        onMerge(chosen)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFFA855F7),
                        contentColor = Color.White
                    ),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text("Merge Titles", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                }
            },
            dismissButton = {
                TextButton(onClick = { targetToConfirm = null }) {
                    Text("Cancel", color = Color(0xFF9CA3AF), fontSize = 13.sp)
                }
            }
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF101117),
        shape = RoundedCornerShape(22.dp),
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier
            .fillMaxWidth(0.94f)
            .heightIn(max = 620.dp),
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "MERGE WITH ANOTHER TITLE",
                        color = Color.White,
                        fontFamily = NdotFont,
                        fontSize = 14.sp,
                        letterSpacing = 0.8.sp
                    )
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Close",
                            tint = Color(0xFF8E909A),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
                Text(
                    text = "Select a target title from your library to merge '${currentGroup.title}' (${currentGroup.items.size} files) into it.",
                    color = Color(0xFF8E909A),
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp
                )
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Search Field
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = Color(0xFF181A22),
                    border = BorderStroke(1.dp, Color(0xFF282A36)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Search,
                            contentDescription = "Search",
                            tint = Color(0xFF717482),
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        BasicTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            textStyle = TextStyle(color = Color.White, fontSize = 13.sp),
                            singleLine = true,
                            cursorBrush = androidx.compose.ui.graphics.SolidColor(Color(0xFFA855F7)),
                            modifier = Modifier.weight(1f),
                            decorationBox = { innerTextField ->
                                if (searchQuery.isEmpty()) {
                                    Text(
                                        text = "Search library titles...",
                                        color = Color(0xFF555869),
                                        fontSize = 12.5.sp
                                    )
                                }
                                innerTextField()
                            }
                        )
                        if (searchQuery.isNotEmpty()) {
                            IconButton(
                                onClick = { searchQuery = "" },
                                modifier = Modifier.size(20.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "Clear",
                                    tint = Color(0xFF8E909A),
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                        }
                    }
                }

                // Candidates List
                if (candidates.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 32.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "No other matching titles found in library",
                            color = Color(0xFF6B7280),
                            fontSize = 12.5.sp
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 380.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(candidates, key = { it.key }) { target ->
                            MergeCandidateRow(
                                target = target,
                                onSelect = {
                                    targetToConfirm = target
                                }
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {}
    )
}

@Composable
private fun MergeCandidateRow(
    target: MediaGroup,
    onSelect: () -> Unit
) {
    Surface(
        onClick = onSelect,
        shape = RoundedCornerShape(12.dp),
        color = Color(0xFF161822),
        border = BorderStroke(1.dp, Color(0xFF252836)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Poster thumbnail
            RemoteImage(
                url = target.posterUrl,
                contentDescription = target.title,
                modifier = Modifier
                    .width(38.dp)
                    .height(54.dp)
                    .clip(RoundedCornerShape(6.dp)),
                size = PosterSize.THUMBNAIL
            )

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Text(
                    text = target.title,
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (!target.year.isNullOrBlank()) {
                        Text(
                            text = target.year,
                            color = Color(0xFFA855F7),
                            fontFamily = NdotFont,
                            fontSize = 10.sp
                        )
                    }
                    Text(
                        text = "• ${target.type.uppercase()}",
                        color = Color(0xFF717482),
                        fontSize = 10.sp
                    )
                    Text(
                        text = "• ${target.items.size} files",
                        color = Color(0xFF9CA3AF),
                        fontSize = 10.sp
                    )
                }

                if (!target.imdbId.isNullOrBlank()) {
                    Text(
                        text = "IMDb: ${target.imdbId}",
                        color = Color(0xFFFBBF24),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.5.sp
                    )
                }
            }

            // MERGE Action Tag
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color(0xFF2E1547))
                    .border(1.dp, Color(0xFFA855F7), RoundedCornerShape(6.dp))
                    .padding(horizontal = 9.dp, vertical = 5.dp)
            ) {
                Text(
                    text = "MERGE",
                    color = Color(0xFFD8B4FE),
                    fontFamily = NdotFont,
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}
