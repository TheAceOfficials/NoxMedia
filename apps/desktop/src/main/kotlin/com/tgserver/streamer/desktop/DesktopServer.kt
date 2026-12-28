package com.tgserver.streamer.desktop

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import fi.iki.elonen.NanoHTTPD
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64

/**
 * Minimal desktop Jellyfin/Stremio HTTP server.
 *
 * This is a desktop slice, not the shared core: DTO shapes and the fixed
 * server/user/library ids deliberately match the Android JellyfinBridge
 * (including GroupingOptions returning real view ids, never slugs, which
 * was a log-confirmed Infuse fresh-connect bug on Android), but the full
 * Android bridge is not duplicated here. Extracting one shared server
 * core for Android + desktop is still pending.
 */
class DesktopServer(
    private val sidecar: SidecarManager,
    private val onLog: (String) -> Unit,
) {
    private var http: HttpServer? = null

    @Volatile
    var port: Int = 0
        private set

    val isRunning: Boolean get() = http != null

    fun start(requestedPort: Int): String {
        if (http != null) return "HTTP server already running at ${lanUrl()}"
        val server = HttpServer(requestedPort)
        server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        http = server
        port = requestedPort
        onLog("Desktop HTTP server listening on port $requestedPort")
        return "Server running at ${lanUrl()} (Jellyfin + Stremio manifest.json)"
    }

    fun stop() {
        http?.stop()
        http = null
        port = 0
    }

    fun lanUrl(): String = "http://${lanIp()}:$port"

    private fun lanIp(): String {
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addresses = iface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val address = addresses.nextElement()
                    if (address is Inet4Address && address.isSiteLocalAddress) {
                        return address.hostAddress
                    }
                }
            }
        }
        return "127.0.0.1"
    }

    private inner class HttpServer(port: Int) : NanoHTTPD(port) {
        override fun serve(session: IHTTPSession): Response {
            val uri = session.uri.orEmpty().trimEnd('/').ifBlank { "/" }
            val lower = uri.lowercase()
            val params = session.parameters.mapValues { it.value.firstOrNull().orEmpty() }
            return try {
                route(session, uri, lower, params)
            } catch (e: Exception) {
                onLog("HTTP ${session.method} $uri failed: ${e.message}")
                json(mapOf("error" to (e.message ?: "Internal Server Error")),
                    Response.Status.INTERNAL_ERROR)
            }
        }
    }

    private fun route(
        session: NanoHTTPD.IHTTPSession,
        uri: String,
        lower: String,
        params: Map<String, String>,
    ): NanoHTTPD.Response {
        val host = session.headers["host"]?.takeIf { it.isNotBlank() }
            ?: "${lanIp()}:$port"
        val base = "http://$host"
        return when {
            lower == "/" -> json(mapOf(
                "name" to "NoxMedia Desktop",
                "jellyfin" to base,
                "stremioManifest" to "$base/manifest.json",
                "items" to DesktopStore.account.items.size,
            ))
            lower == "/system/info/public" -> json(systemInfo(base, public = true))
            lower == "/system/info" -> json(systemInfo(base, public = false))
            lower == "/users/authenticatebyname" -> authenticate(session, params)
            lower == "/users/public" -> json(listOf(userDto(DEFAULT_USER_NAME)))
            lower == "/userviews" || lower.endsWith("/views") ->
                json(mapOf("Items" to views(), "TotalRecordCount" to views().size, "StartIndex" to 0))
            lower == "/userviews/groupingoptions" -> json(groupingOptions())
            lower == "/library/virtualfolders" -> json(virtualFolders())
            lower == "/items" -> items(params, base)
            lower.startsWith("/items/") -> singleItem(uri.substringAfterLast('/'), base)
            lower.matches(Regex("/users/[^/]+/items")) -> items(params, base)
            lower.matches(Regex("/users/[^/]+/items/[^/]+")) ->
                singleItem(uri.substringAfterLast('/'), base)
            lower.matches(Regex("/users/[^/]+")) -> json(userDto(DEFAULT_USER_NAME))
            lower.startsWith("/videos/") -> {
                val id = uri.removePrefix("/Videos/").removePrefix("/videos/")
                    .substringBefore('/')
                redirect("$base/stream/video/$id")
            }
            lower.startsWith("/stream/video/") ->
                stream(session, uri.substringAfterLast('/'))
            lower == "/manifest.json" -> json(stremioManifest())
            lower == "/catalog/movie/noxmedia.json" -> json(stremioCatalog())
            lower.startsWith("/stream/movie/") && lower.endsWith(".json") -> {
                val id = uri.removePrefix("/stream/movie/").removeSuffix(".json")
                json(stremioStream(id, base))
            }
            lower == "/system/ping" -> text("NoxMedia")
            else -> json(mapOf("error" to "Not found: $uri"), NanoHTTPD.Response.Status.NOT_FOUND)
        }
    }

    // --- Jellyfin DTOs (shapes matched to the Android JellyfinBridge) ---

    private fun systemInfo(base: String, public: Boolean): Map<String, Any?> {
        val info = mutableMapOf<String, Any?>(
            "LocalAddress" to base,
            "ServerName" to "NoxMedia",
            "Version" to SERVER_VERSION,
            "ProductName" to "Jellyfin Server",
            "OperatingSystem" to AppPaths.osLabel,
            "Id" to SERVER_ID,
            "StartupWizardCompleted" to true,
        )
        if (!public) {
            info["OperatingSystemDisplayName"] = AppPaths.osLabel
            info["PackageName"] = "Jellyfin.Server"
            info["HasPendingRestart"] = false
            info["IsShuttingDown"] = false
            info["SupportsLibraryMonitor"] = true
            info["WebSocketPortNumber"] = port
            info["CompletedInstallations"] = emptyList<String>()
            info["CanSelfRestart"] = false
            info["CanSelfUpdate"] = false
            info["CanLaunchWebBrowser"] = false
            info["HasUpdateAvailable"] = false
            info["EncoderLocation"] = "System"
        }
        return info
    }

    private fun userDto(username: String): Map<String, Any?> {
        val now = Instant.now().toString()
        return mapOf(
            "Name" to username,
            "ServerId" to SERVER_ID,
            "ServerName" to "NoxMedia",
            "Id" to USER_ID,
            "HasPassword" to false,
            "HasConfiguredPassword" to false,
            "HasConfiguredEasyPassword" to false,
            "EnableAutoLogin" to true,
            "LastLoginDate" to now,
            "LastActivityDate" to now,
            "Configuration" to mapOf(
                "PlayDefaultAudioTrack" to true,
                "SubtitleLanguagePreference" to "eng",
                "DisplayMissingEpisodes" to false,
                "GroupedFolders" to emptyList<String>(),
                "SubtitleMode" to "Default",
                "DisplayCollectionsView" to false,
                "OrderedViews" to emptyList<String>(),
                "LatestItemsExcludes" to emptyList<String>(),
                "MyMediaExcludes" to emptyList<String>(),
                "HidePlayedInLatest" to false,
                "RememberAudioSelections" to true,
                "RememberSubtitleSelections" to true,
                "EnableNextEpisodeAutoPlay" to true,
                "EnableLocalPassword" to false,
                "AudioLanguagePreference" to "eng",
                "CastReceiverId" to "",
            ),
            // Full policy shape: the EnableAll* flags matter, otherwise a
            // strict client concludes the user can see no libraries.
            "Policy" to mapOf(
                "IsAdministrator" to true,
                "IsHidden" to false,
                "EnableCollectionManagement" to true,
                "EnableSubtitleManagement" to true,
                "EnableLyricManagement" to true,
                "IsDisabled" to false,
                "BlockedTags" to emptyList<String>(),
                "AllowedTags" to emptyList<String>(),
                "EnableUserPreferenceAccess" to true,
                "AccessSchedules" to emptyList<String>(),
                "BlockUnratedItems" to emptyList<String>(),
                "EnableRemoteControlOfOtherUsers" to true,
                "EnableSharedDeviceControl" to true,
                "EnableRemoteAccess" to true,
                "EnableLiveTvManagement" to true,
                "EnableLiveTvAccess" to true,
                "EnableMediaPlayback" to true,
                "EnableAudioPlaybackTranscoding" to true,
                "EnableVideoPlaybackTranscoding" to true,
                "EnablePlaybackRemuxing" to true,
                "ForceRemoteSourceTranscoding" to false,
                "EnableContentDeletion" to false,
                "EnableContentDeletionFromFolders" to emptyList<String>(),
                "EnableContentDownloading" to true,
                "EnableSyncTranscoding" to false,
                "EnableMediaConversion" to false,
                "EnabledDevices" to emptyList<String>(),
                "EnableAllDevices" to true,
                "EnabledChannels" to emptyList<String>(),
                "EnableAllChannels" to true,
                "EnabledFolders" to emptyList<String>(),
                "EnableAllFolders" to true,
                "InvalidLoginAttemptCount" to 0,
                "LoginAttemptsBeforeLockout" to -1,
                "MaxActiveSessions" to 0,
                "EnablePublicSharing" to false,
                "BlockedMediaFolders" to emptyList<String>(),
                "BlockedChannels" to emptyList<String>(),
                "PublicChannels" to emptyList<String>(),
                "RemoteClientBitrateLimit" to 0,
                "AuthenticationProviderId" to
                    "Jellyfin.Server.Implementations.Users.DefaultAuthenticationProvider",
                "PasswordResetProviderId" to
                    "Jellyfin.Server.Implementations.Users.DefaultPasswordResetProvider",
                "SyncPlayAccess" to "CreateAndJoinGroups",
                "SimultaneousStreamLimit" to 0,
                "DeviceAccessMode" to "All",
            ),
            "SupportedCommands" to emptyList<String>(),
            "HasCustomTheme" to false,
        )
    }

    private fun sessionInfo(username: String, remoteIp: String?): Map<String, Any?> {
        val now = Instant.now().toString()
        return mapOf(
            "PlayState" to mapOf(
                "CanSeek" to true, "IsPaused" to false, "IsMuted" to false,
                "VolumeLevel" to 100, "PositionTicks" to 0L,
                "RepeatMode" to "RepeatNone", "PlaybackOrder" to "Default",
                "SubtitleStreamIndex" to -1, "AudioStreamIndex" to -1,
                "PlayMethod" to "DirectPlay",
            ),
            "AdditionalUsers" to emptyList<String>(),
            "Capabilities" to mapOf(
                "PlayableMediaTypes" to listOf("Audio", "Video"),
                "SupportedCommands" to emptyList<String>(),
                "SupportsMediaControl" to true,
                "SupportsContentUploading" to false,
                "SupportsPersistentIdentifier" to true,
            ),
            "RemoteEndPoint" to (remoteIp ?: "127.0.0.1"),
            "PlayableMediaTypes" to listOf("Audio", "Video"),
            "Id" to SESSION_ID,
            "UserId" to USER_ID,
            "UserName" to username,
            "Client" to "Infuse",
            "LastActivityDate" to now,
            "LastPlaybackCheckIn" to now,
            "DeviceName" to "Client Device",
            "DeviceType" to "Client Device",
            "NowPlayingQueue" to emptyList<String>(),
            "NowPlayingQueueFullItems" to emptyList<String>(),
            "DeviceId" to "nox_device_1",
            "ApplicationVersion" to "1.0.0",
            "IsActive" to true,
            "SupportsMediaControl" to true,
            "SupportsRemoteControl" to true,
            "HasCustomDeviceName" to false,
            "ServerId" to SERVER_ID,
            "SupportedCommands" to emptyList<String>(),
            "HasCustomTheme" to false,
        )
    }

    private fun authenticate(
        session: NanoHTTPD.IHTTPSession,
        params: Map<String, String>,
    ): NanoHTTPD.Response {
        // Any username with a blank password is accepted, same as Android.
        var username = params["Username"] ?: params["username"] ?: DEFAULT_USER_NAME
        runCatching {
            val body = HashMap<String, String>()
            session.parseBody(body)
            val postData = body["postData"].orEmpty()
            if (postData.isNotBlank()) {
                val obj = JsonParser.parseString(postData).asJsonObject
                val name = obj.get("Username")?.asString ?: obj.get("username")?.asString
                if (!name.isNullOrBlank()) username = name
            }
        }
        return json(mapOf(
            "User" to userDto(username),
            "SessionInfo" to sessionInfo(username, session.remoteIpAddress),
            "AccessToken" to ACCESS_TOKEN,
            "ServerId" to SERVER_ID,
        ))
    }

    private fun viewDto(name: String, hex: String, collectionType: String, count: Int) =
        mapOf(
            "Name" to name,
            "ServerId" to SERVER_ID,
            "Id" to hex,
            "CollectionType" to collectionType,
            "Type" to "CollectionFolder",
            "IsFolder" to true,
            "CanDelete" to false,
            "CanDownload" to false,
            "UserData" to mapOf(
                "UnplayedItemCount" to count,
                "PlaybackPositionTicks" to 0L,
                "PlayCount" to 0,
                "IsFavorite" to false,
                "Played" to false,
            ),
            "ImageTags" to mapOf("Primary" to hex),
            "BackdropImageTags" to emptyList<String>(),
        )

    private fun views(): List<Map<String, Any?>> {
        val all = DesktopStore.account.items
        return listOf(
            viewDto("Movies", LIB_MOVIES, "movies", all.count { !it.isSeriesLike }),
            viewDto("TV Shows", LIB_SERIES, "tvshows",
                all.filter { it.isSeriesLike && it.type != "anime" }
                    .distinctBy { it.title.lowercase() }.size),
            viewDto("Anime", LIB_ANIME, "tvshows",
                all.filter { it.type == "anime" }.distinctBy { it.title.lowercase() }.size),
        )
    }

    private fun groupingOptions(): List<Map<String, Any?>> = listOf(
        // Ids must be the real view ids: Infuse follows up with
        // GET /Items/{id} for each option during fresh-connect
        // validation, so a slug here aborts the whole server add.
        mapOf("Name" to "Movies", "Id" to LIB_MOVIES),
        mapOf("Name" to "TV Shows", "Id" to LIB_SERIES),
        mapOf("Name" to "Anime", "Id" to LIB_ANIME),
    )

    private fun virtualFolders(): List<Map<String, Any?>> =
        listOf(
            Triple("Movies", "movies", LIB_MOVIES),
            Triple("TV Shows", "tvshows", LIB_SERIES),
            Triple("Anime", "tvshows", LIB_ANIME),
        ).map { (name, type, hex) ->
            mapOf(
                "Name" to name,
                "Locations" to listOf("/$name"),
                "CollectionType" to type,
                "ItemId" to hex,
                "LibraryOptions" to mapOf(
                    "Enabled" to true,
                    "EnablePhotos" to true,
                    "EnableInternetProviders" to false,
                    "EnableLUFSScan" to false,
                    "SaveTrickplayWithMedia" to false,
                    "AutomaticallyAddToCollection" to false,
                    "PreferNonstandardArtistsTag" to false,
                    "UseCustomTagDelimiters" to false,
                    "CustomTagDelimiters" to emptyList<String>(),
                    "DelimiterWhitelist" to emptyList<String>(),
                    "EnableRealtimeMonitor" to false,
                    "EnableChapterImageExtraction" to false,
                    "ExtractChapterImagesDuringLibraryScan" to false,
                    "EnableTrickplayImageExtraction" to false,
                    "ExtractTrickplayImagesDuringLibraryScan" to false,
                    "PathInfos" to listOf(mapOf("Path" to "/$name", "NetworkPath" to "")),
                    "SaveLocalMetadata" to false,
                    "EnableAutomaticSeriesGrouping" to true,
                    "PreferredMetadataLanguage" to "en",
                    "MetadataCountryCode" to "US",
                    "SeasonZeroDisplayName" to "Specials",
                    "AutomaticRefreshIntervalDays" to 0,
                    "EnableEmbeddedTitles" to false,
                    "EnableEmbeddedExtrasTitles" to false,
                    "EnableEmbeddedEpisodeInfos" to false,
                    "AllowEmbeddedSubtitles" to "AllowAll",
                ),
            )
        }

    // --- Library items ---

    private fun hexId(raw: String): String =
        MessageDigest.getInstance("MD5").digest(raw.toByteArray())
            .joinToString("") { "%02x".format(it) }

    private fun findItem(id: String): DesktopMediaItem? {
        val clean = id.replace("-", "").lowercase()
        return DesktopStore.account.items.firstOrNull {
            it.id == id || hexId(it.id) == clean
        }
    }

    private fun seriesKey(item: DesktopMediaItem): String =
        (if (item.type == "anime") "anime_" else "series_") + item.title.lowercase().trim()

    private fun mediaSource(item: DesktopMediaItem, base: String): Map<String, Any?> {
        val hex = hexId(item.id)
        val container = item.fileName.substringAfterLast('.', "mkv").lowercase()
            .takeIf { it.length in 2..5 } ?: "mkv"
        val streamUrl = "$base/stream/video/$hex"
        return mapOf(
            "Id" to hex,
            "Name" to item.title,
            "Path" to streamUrl,
            "DirectStreamUrl" to streamUrl,
            "Protocol" to "Http",
            "Type" to "Default",
            "Container" to container,
            "Size" to item.sizeBytes,
            "RunTimeTicks" to item.durationSeconds * 10_000_000L,
            "SupportsDirectPlay" to true,
            "SupportsDirectStream" to true,
            "SupportsTranscoding" to false,
            "IsRemote" to false,
            "MediaStreams" to listOf(mapOf(
                "Index" to 0,
                "Type" to "Video",
                "Codec" to if (container == "mp4") "h264" else "hevc",
                "IsDefault" to true,
                "IsForced" to false,
                "IsExternal" to false,
            )),
        )
    }

    private fun itemDto(item: DesktopMediaItem, base: String): Map<String, Any?> {
        val hex = hexId(item.id)
        val isEpisode = item.isSeriesLike
        val seasonNum = item.season ?: 1
        val dto = mutableMapOf<String, Any?>(
            "Name" to if (isEpisode) {
                "${item.title} S${seasonNum}E${item.episode ?: 1}"
            } else {
                item.title
            },
            "SortName" to item.title,
            "ForcedSortName" to item.title,
            "ServerId" to SERVER_ID,
            "Id" to hex,
            "ParentId" to when {
                item.type == "anime" -> LIB_ANIME
                isEpisode -> hexId(seriesKey(item) + "_s" + seasonNum)
                else -> LIB_MOVIES
            },
            "Type" to if (isEpisode) "Episode" else "Movie",
            "MediaType" to "Video",
            "IsFolder" to false,
            "ProductionYear" to (item.year?.toIntOrNull() ?: 2024),
            "Overview" to "",
            "CommunityRating" to 8.0,
            "Genres" to if (item.type == "anime") listOf("Animation", "Anime") else listOf("Drama"),
            "Container" to item.fileName.substringAfterLast('.', "mkv").lowercase(),
            "LocationType" to "FileSystem",
            "Path" to "$base/stream/video/$hex",
            "DirectStreamUrl" to "$base/stream/video/$hex",
            "CanDelete" to false,
            "CanDownload" to true,
            "SupportsDirectPlay" to true,
            "SupportsDirectStream" to true,
            "SupportsTranscoding" to false,
            "ImageTags" to mapOf("Primary" to hex, "Thumb" to hex),
            "BackdropImageTags" to listOf(hex),
            "ProviderIds" to emptyMap<String, String>(),
            "UserData" to mapOf(
                "PlaybackPositionTicks" to 0L,
                "PlayCount" to 0,
                "IsFavorite" to false,
                "Played" to false,
            ),
            "MediaSources" to listOf(mediaSource(item, base)),
        )
        if (item.durationSeconds > 0) {
            dto["RunTimeTicks"] = item.durationSeconds * 10_000_000L
        }
        if (isEpisode) {
            dto["IndexNumber"] = item.episode ?: 1
            dto["ParentIndexNumber"] = seasonNum
            dto["SeriesId"] = hexId(seriesKey(item))
            dto["SeriesName"] = item.title
            dto["SeasonId"] = hexId(seriesKey(item) + "_s" + seasonNum)
            dto["SeasonName"] = "Season $seasonNum"
        }
        return dto
    }

    private fun seriesDto(key: String, episodes: List<DesktopMediaItem>): Map<String, Any?> {
        val first = episodes.first()
        val hex = hexId(key)
        val seasons = episodes.map { it.season ?: 1 }.distinct().size
        return mapOf(
            "Name" to first.title,
            "OriginalTitle" to first.title,
            "SortName" to first.title,
            "ForcedSortName" to first.title,
            "ServerId" to SERVER_ID,
            "Id" to hex,
            "ParentId" to if (first.type == "anime") LIB_ANIME else LIB_SERIES,
            "Type" to "Series",
            "IsFolder" to true,
            "Status" to "Continuing",
            "ProductionYear" to (first.year?.toIntOrNull() ?: 2024),
            "Overview" to "",
            "CommunityRating" to 8.0,
            "Genres" to if (first.type == "anime") listOf("Animation", "Anime") else listOf("Drama"),
            "ChildCount" to seasons,
            "SeasonCount" to seasons,
            "EpisodeCount" to episodes.size,
            "RecursiveItemCount" to episodes.size,
            "PrimaryImageAspectRatio" to 0.6666667,
            "ImageTags" to mapOf("Primary" to hex, "Thumb" to hex),
            "BackdropImageTags" to listOf(hex),
            "ProviderIds" to emptyMap<String, String>(),
            "CanDelete" to false,
            "CanDownload" to false,
            "UserData" to mapOf(
                "PlaybackPositionTicks" to 0L,
                "PlayCount" to 0,
                "IsFavorite" to false,
                "Played" to false,
                "UnplayedItemCount" to episodes.size,
            ),
        )
    }

    private fun seasonDto(
        key: String,
        seasonNum: Int,
        episodes: List<DesktopMediaItem>,
    ): Map<String, Any?> {
        val hex = hexId(key + "_s" + seasonNum)
        return mapOf(
            "Name" to "Season $seasonNum",
            "SeasonName" to "Season $seasonNum",
            "SortName" to "Season $seasonNum",
            "ForcedSortName" to "Season $seasonNum",
            "ServerId" to SERVER_ID,
            "Id" to hex,
            "ParentId" to hexId(key),
            "SeriesId" to hexId(key),
            "SeriesName" to episodes.first().title,
            "IndexNumber" to seasonNum,
            "Type" to "Season",
            "IsFolder" to true,
            "ChildCount" to episodes.size,
            "RecursiveItemCount" to episodes.size,
            "PrimaryImageAspectRatio" to 0.6666667,
            "ImageTags" to mapOf("Primary" to hex, "Thumb" to hex),
            "BackdropImageTags" to listOf(hex),
            "CanDelete" to false,
            "CanDownload" to false,
            "UserData" to mapOf(
                "UnplayedItemCount" to episodes.size,
                "PlaybackPositionTicks" to 0L,
                "PlayCount" to 0,
                "IsFavorite" to false,
                "Played" to false,
            ),
        )
    }

    private fun items(params: Map<String, String>, base: String): NanoHTTPD.Response {
        val parentId = (params["ParentId"] ?: params["parentId"] ?: "")
            .replace("-", "").lowercase()
        val all = DesktopStore.account.items
        val result: List<Map<String, Any?>> = when {
            parentId == LIB_MOVIES ->
                all.filter { !it.isSeriesLike }.map { itemDto(it, base) }
            parentId == LIB_SERIES || parentId == LIB_ANIME -> {
                val wantAnime = parentId == LIB_ANIME
                all.filter { it.isSeriesLike && (it.type == "anime") == wantAnime }
                    .groupBy { seriesKey(it) }
                    .map { (key, episodes) -> seriesDto(key, episodes) }
            }
            parentId.isNotBlank() -> {
                val series = all.filter { it.isSeriesLike }
                    .groupBy { seriesKey(it) }
                val seriesEntry = series.entries.firstOrNull { hexId(it.key) == parentId }
                if (seriesEntry != null) {
                    seriesEntry.value.groupBy { it.season ?: 1 }
                        .entries.sortedBy { it.key }
                        .map { (seasonNum, episodes) ->
                            seasonDto(seriesEntry.key, seasonNum, episodes)
                        }
                } else {
                    // Season id, or an unknown parent: episodes under it.
                    all.filter {
                        it.isSeriesLike &&
                            hexId(seriesKey(it) + "_s" + (it.season ?: 1)) == parentId
                    }.sortedBy { it.episode ?: 0 }.map { itemDto(it, base) }
                }
            }
            else -> all.map { itemDto(it, base) }
        }
        val limit = params["Limit"]?.toIntOrNull()
        val limited = if (limit != null && limit > 0) result.take(limit) else result
        return json(mapOf(
            "Items" to limited,
            "TotalRecordCount" to result.size,
            "StartIndex" to 0,
        ))
    }

    private fun singleItem(id: String, base: String): NanoHTTPD.Response {
        val clean = id.replace("-", "").lowercase()
        views().firstOrNull { (it["Id"] as String) == clean }?.let { return json(it) }
        findItem(id)?.let { return json(itemDto(it, base)) }
        val series = DesktopStore.account.items.filter { it.isSeriesLike }
            .groupBy { seriesKey(it) }
        series.entries.firstOrNull { hexId(it.key) == clean }?.let {
            return json(seriesDto(it.key, it.value))
        }
        for ((key, episodes) in series) {
            episodes.groupBy { it.season ?: 1 }.entries
                .firstOrNull { hexId(key + "_s" + it.key) == clean }
                ?.let { return json(seasonDto(key, it.key, it.value)) }
        }
        return json(mapOf("error" to "Item not found"), NanoHTTPD.Response.Status.NOT_FOUND)
    }

    // --- Streaming ---

    private fun stream(
        session: NanoHTTPD.IHTTPSession,
        id: String,
    ): NanoHTTPD.Response {
        val item = findItem(id)
            ?: return json(mapOf("error" to "Item not found"),
                NanoHTTPD.Response.Status.NOT_FOUND)
        val total = item.sizeBytes
        val rangeHeader = session.headers["range"]
        var start = 0L
        var end = total - 1
        var partial = false
        if (!rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=")) {
            val spec = rangeHeader.removePrefix("bytes=").substringBefore(',').trim()
            val parts = spec.split("-", limit = 2)
            val startText = parts.getOrNull(0).orEmpty()
            val endText = parts.getOrNull(1).orEmpty()
            when {
                startText.isNotBlank() -> {
                    start = startText.toLongOrNull() ?: -1
                    end = endText.toLongOrNull() ?: (total - 1)
                }
                endText.isNotBlank() -> {
                    val suffix = endText.toLongOrNull() ?: 0
                    start = maxOf(0, total - suffix)
                    end = total - 1
                }
            }
            partial = true
            if (start < 0 || start >= total || end < start) {
                val response = NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.RANGE_NOT_SATISFIABLE,
                    "text/plain", "Range not satisfiable",
                )
                response.addHeader("Content-Range", "bytes */$total")
                response.addHeader("Accept-Ranges", "bytes")
                return response
            }
            end = minOf(end, total - 1)
        }
        val length = end - start + 1
        val mime = item.mimeType.ifBlank { "video/mp4" }

        if (session.method == NanoHTTPD.Method.HEAD) {
            val response = NanoHTTPD.newFixedLengthResponse(
                if (partial) NanoHTTPD.Response.Status.PARTIAL_CONTENT
                else NanoHTTPD.Response.Status.OK,
                mime, ByteArrayInputStream(ByteArray(0)), length,
            )
            response.addHeader("Accept-Ranges", "bytes")
            if (partial) response.addHeader("Content-Range", "bytes $start-$end/$total")
            return response
        }

        val params = sidecar.authParams().apply {
            addProperty("chatId", item.channelId)
            addProperty("partsJson", item.partsJson(Gson()))
            addProperty("start", start)
            addProperty("end", end)
            addProperty("isProbe", length <= 2_000_000L)
            addProperty(
                "clientKey",
                (session.remoteIpAddress ?: "") + "|" +
                    (session.headers["user-agent"] ?: ""),
            )
        }
        val created = sidecar.call("create_stream", params, timeoutSeconds = 60)
        val streamId = created.str("streamId")
        if (streamId.isBlank()) {
            return json(mapOf("error" to "Could not create stream"),
                NanoHTTPD.Response.Status.INTERNAL_ERROR)
        }
        val input = SidecarStreamInput(streamId, length)
        val response = NanoHTTPD.newFixedLengthResponse(
            if (partial) NanoHTTPD.Response.Status.PARTIAL_CONTENT
            else NanoHTTPD.Response.Status.OK,
            mime, input, length,
        )
        response.addHeader("Accept-Ranges", "bytes")
        if (partial) response.addHeader("Content-Range", "bytes $start-$end/$total")
        return response
    }

    /** Pulls bytes from the sidecar stream, one base64 chunk at a time. */
    private inner class SidecarStreamInput(
        private val streamId: String,
        private var remaining: Long,
    ) : InputStream() {
        private var buffer = ByteArray(0)
        private var pos = 0
        private var closed = false

        private fun fill(): Boolean {
            if (pos < buffer.size) return true
            if (remaining <= 0 || closed) return false
            val want = minOf(1024L * 1024, remaining).toInt()
            val params = JsonObject().apply {
                addProperty("streamId", streamId)
                addProperty("maxBytes", want)
            }
            val result = runCatching {
                sidecar.call("read_stream_chunk", params, timeoutSeconds = 60)
            }.getOrElse {
                onLog("read_stream_chunk failed: ${it.message}")
                return false
            }
            val data = result.str("dataBase64")
            if (data.isBlank()) return false
            buffer = Base64.getDecoder().decode(data)
            if (buffer.size > remaining) buffer = buffer.copyOf(remaining.toInt())
            pos = 0
            return buffer.isNotEmpty()
        }

        override fun read(): Int {
            if (!fill()) return -1
            remaining--
            return buffer[pos++].toInt() and 0xFF
        }

        override fun read(target: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (!fill()) return -1
            val count = minOf(length, buffer.size - pos)
            System.arraycopy(buffer, pos, target, offset, count)
            pos += count
            remaining -= count
            return count
        }

        override fun close() {
            if (closed) return
            closed = true
            runCatching {
                val params = JsonObject().apply {
                    addProperty("streamId", streamId)
                    addProperty("isSeek", remaining > 0)
                }
                sidecar.call("close_stream", params, timeoutSeconds = 15)
            }
        }
    }

    // --- Stremio (basic) ---

    private fun stremioManifest(): Map<String, Any?> = mapOf(
        "id" to "com.noxmedia.desktop",
        "version" to "1.5.0",
        "name" to "NoxMedia Desktop",
        "description" to "Stream your Telegram library with NoxMedia",
        "resources" to listOf("catalog", "stream"),
        "types" to listOf("movie"),
        "catalogs" to listOf(mapOf(
            "type" to "movie",
            "id" to "noxmedia",
            "name" to "NoxMedia Library",
        )),
        "idPrefixes" to listOf("nox_"),
        "behaviorHints" to mapOf("configurable" to false),
    )

    private fun stremioCatalog(): Map<String, Any?> = mapOf(
        "metas" to DesktopStore.account.items.map { item ->
            mapOf(
                "id" to "nox_" + hexId(item.id),
                "type" to "movie",
                "name" to item.title + if (item.isSeriesLike) {
                    " S${item.season ?: 1}E${item.episode ?: 1}"
                } else {
                    ""
                },
                "releaseInfo" to (item.year ?: ""),
            )
        },
    )

    private fun stremioStream(id: String, base: String): Map<String, Any?> {
        val item = findItem(id.removePrefix("nox_"))
            ?: return mapOf("streams" to emptyList<Any>())
        return mapOf(
            "streams" to listOf(mapOf(
                "name" to "NoxMedia",
                "title" to item.title +
                    if (item.qualityBadge.isNotBlank()) " ${item.qualityBadge}" else "",
                "url" to "$base/stream/video/${hexId(item.id)}",
                "behaviorHints" to mapOf("notWebReady" to false),
            )),
        )
    }

    // --- Response helpers ---

    private fun json(
        body: Any,
        status: NanoHTTPD.Response.Status = NanoHTTPD.Response.Status.OK,
    ): NanoHTTPD.Response {
        val response = NanoHTTPD.newFixedLengthResponse(
            status, "application/json", Gson().toJson(body),
        )
        response.addHeader("Access-Control-Allow-Origin", "*")
        response.addHeader("Access-Control-Allow-Headers", "*")
        return response
    }

    private fun text(body: String): NanoHTTPD.Response =
        NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "text/plain", body)

    private fun redirect(url: String): NanoHTTPD.Response {
        val response = NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.REDIRECT, "text/plain", "",
        )
        response.addHeader("Location", url)
        return response
    }

    companion object {
        // Same fixed ids as the Android JellyfinBridge.
        private const val SERVER_VERSION = "12.0.0"
        private const val SERVER_ID = "48b6c8d76c67429bbad58923a1a9e871"
        private const val USER_ID = "a1b2c3d4e5f64789a0b1c2d3e4f5a6b7"
        private const val SESSION_ID = "e1f2a3b4c5d64789a0b1c2d3e4f5a6b8"
        private const val ACCESS_TOKEN = "a94a8fe5ccb19ba61c4c0873d391e987"
        private const val DEFAULT_USER_NAME = "NoxMedia"
        private const val LIB_MOVIES = "10000000000000000000000000000001"
        private const val LIB_SERIES = "20000000000000000000000000000002"
        private const val LIB_ANIME = "30000000000000000000000000000003"
    }
}
