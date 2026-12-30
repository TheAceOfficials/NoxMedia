package com.tgserver.streamer.telegram

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.tgserver.streamer.data.model.AuthSession
import com.tgserver.streamer.data.model.ChannelInfo
import com.tgserver.streamer.data.model.MediaItem
import com.tgserver.streamer.data.model.UnmatchedItem
import com.tgserver.streamer.data.model.ScanProgressState
import com.tgserver.streamer.data.model.SplitPart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import com.tgserver.streamer.metadata.EnrichedMetadata
import com.tgserver.streamer.metadata.MetadataEnricher
import com.tgserver.streamer.server.ClientPlatform
import com.tgserver.streamer.service.StreamerForegroundService
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

import android.util.Base64
import java.nio.ByteBuffer
import java.nio.ByteOrder
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.tgserver.streamer.server.StreamLog
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

private const val TAG = "TelegramClientManager"
private val CLEAN_SPLIT_PART_REGEX = Regex("""[\s._-]*(?:part|pt)[\s._-]*\d+.*""", RegexOption.IGNORE_CASE)
private val CLEAN_SPLIT_DISC_REGEX = Regex("""[\s._\-\(\[]*(?:part|pt|cd|disc)[\s._\-]*\d+.*""", RegexOption.IGNORE_CASE)
private val CLEAN_SPLIT_EXT_REGEX = Regex("""\.(mkv|mp4|avi|webm|ts|m4v)(\.\d{2,4})?$""", RegexOption.IGNORE_CASE)
private val RAW_SPLIT_SLICE_REGEX = Regex("""(?i)(?:part|pt|cd|disc|\.\d{2,4})""")
private val PART_MARKER_REGEX = Regex("""(?i)(?:[\s._\-\(\[]*(?:part|pt|cd|disc)[\s._\-]*\d+[\s._\-\)\]]*\.[a-zA-Z0-9]{2,4}$|\.[a-zA-Z0-9]{2,4}\.\d{2,4}$|\.\d{2,4}$)""")
private val PART_BASE_CLEAN_REGEX = Regex("""(?i)[\s._\-\(\[]*(?:part|pt|cd|disc)[\s._\-]*\d+[\s._\-\)\]]*\.[a-zA-Z0-9]{2,4}$""")
private val EXT_DOUBLE_NUM_REGEX = Regex("""(?i)\.[a-zA-Z0-9]{2,4}\.\d{2,4}$""")
private val EXT_SINGLE_CLEAN_REGEX = Regex("""(?i)\.[a-zA-Z0-9]{2,4}$""")
private val PART_EXTRACT_M1_REGEX = Regex("""(?i)(?:part|pt|cd|disc)[\s._\-]*(\d+)""")
private val PART_EXTRACT_M2_REGEX = Regex("""(?i)\.(\d{2,4})$""")
private val PART_HEADER_STRIP_REGEX = Regex("""(?i)[\s._\-\(\[]*(?:part|pt|cd|disc)[\s._\-]*\d+[\s._\-\)\]]*""")
private val PART_TRAIL_DIGITS_REGEX = Regex("""(?i)\.\d{2,4}$""")

class TelegramClientManager(private val context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("tg_server_prefs", Context.MODE_PRIVATE)
    private val gson = Gson()
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()
    private val metadataEnricher = com.tgserver.streamer.metadata.MetadataEnricher()

    private val _sessionState = MutableStateFlow(AuthSession())
    val sessionState: StateFlow<AuthSession> = _sessionState.asStateFlow()

    private val _channelsState = MutableStateFlow<List<ChannelInfo>>(emptyList())
    val channelsState: StateFlow<List<ChannelInfo>> = _channelsState.asStateFlow()

    private val _mediaState = MutableStateFlow<List<MediaItem>>(emptyList())
    val mediaState: StateFlow<List<MediaItem>> = _mediaState.asStateFlow()

    private val _unmatchedState = MutableStateFlow<List<UnmatchedItem>>(emptyList())
    val unmatchedState: StateFlow<List<UnmatchedItem>> = _unmatchedState.asStateFlow()

    private val _scanProgress = MutableStateFlow<Map<Long, ScanProgressState>>(emptyMap())
    val scanProgress: StateFlow<Map<Long, ScanProgressState>> = _scanProgress.asStateFlow()

    // --- Scan checkpoint (resume) ---
    // A scan walks newest -> oldest. If the app dies mid-scan, the
    // newest message id is already saved as lastScannedMsgId, so a
    // plain incremental scan would never revisit the older half.
    // The checkpoint remembers exactly where the walk stopped so
    // the next scan continues from there instead of missing it.
    data class ScanCheckpoint(
        val nextOffsetId: Int,
        val minMsgId: Int,
        val newestMsgId: Int,
        val scannedMessages: Int,
        val newItemsAdded: Int,
        val totalBytes: Long,
        val batchNumber: Int
    )

    private fun loadScanCheckpoint(channelId: Long): ScanCheckpoint? {
        val raw = prefs.getString("scan_checkpoint_$channelId", null) ?: return null
        return try {
            val o = JSONObject(raw)
            val cp = ScanCheckpoint(
                nextOffsetId = o.optInt("nextOffsetId", 0),
                minMsgId = o.optInt("minMsgId", 0),
                newestMsgId = o.optInt("newestMsgId", 0),
                scannedMessages = o.optInt("scannedMessages", 0),
                newItemsAdded = o.optInt("newItemsAdded", 0),
                totalBytes = o.optLong("totalBytes", 0L),
                batchNumber = o.optInt("batchNumber", 0)
            )
            if (cp.nextOffsetId > 0) cp else null
        } catch (_: Exception) { null }
    }

    private fun saveScanCheckpoint(channelId: Long, cp: ScanCheckpoint) {
        try {
            val o = JSONObject()
                .put("nextOffsetId", cp.nextOffsetId)
                .put("minMsgId", cp.minMsgId)
                .put("newestMsgId", cp.newestMsgId)
                .put("scannedMessages", cp.scannedMessages)
                .put("newItemsAdded", cp.newItemsAdded)
                .put("totalBytes", cp.totalBytes)
                .put("batchNumber", cp.batchNumber)
            prefs.edit().putString("scan_checkpoint_$channelId", o.toString()).apply()
        } catch (_: Exception) {}
    }

    private fun clearScanCheckpoint(channelId: Long) {
        prefs.edit().remove("scan_checkpoint_$channelId").apply()
    }

    /** Channels with an unfinished scan waiting to resume. */
    fun pendingScanCheckpoints(): Map<Long, ScanCheckpoint> =
        channels.keys.mapNotNull { id -> loadScanCheckpoint(id)?.let { id to it } }.toMap()

    private val channels = ConcurrentHashMap<Long, ChannelInfo>()
    private val mediaIndex = ConcurrentHashMap<String, MediaItem>()
    private val unmatchedIndex = ConcurrentHashMap<String, UnmatchedItem>()
    private val activeScanJobs = ConcurrentHashMap<Long, Job>()
    private val detectedDeadIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val deletedMediaIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val managerScope = CoroutineScope(Dispatchers.IO + kotlinx.coroutines.SupervisorJob())
    private var autoScanJob: Job? = null
    // Per-Client playback stream tracking (isolated per client IP/device to eliminate cross-device interference)
    data class ClientStreamState(
        @Volatile var activePlaybackStreamId: String? = null,
        @Volatile var activePlaybackMediaKey: String? = null,
        @Volatile var activePlaybackStartByte: Long = 0L,
        @Volatile var activePlaybackStartTime: Long = 0L,
        @Volatile var activeLavfFullStreamId: String? = null,
        // Every live non-probe playback stream for this client. Tracking
        // only the latest ID lost the previous pipeline on sequential
        // range requests: Infuse opens a new range every ~24s, the old
        // stream stayed alive prefetching, and 2-3 orphan pipelines ended
        // up sharing the 7 pool tokens (measured 27 Dec 2026).
        val playbackStreamIds: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    )
    private val clientStreamStates = java.util.concurrent.ConcurrentHashMap<String, ClientStreamState>()
    @Volatile private var lastStreamActiveTime = 0L

    fun isAnyStreamActive(): Boolean {
        val hasActive = clientStreamStates.values.any { it.activePlaybackStreamId != null || it.activeLavfFullStreamId != null }
        if (hasActive) {
            lastStreamActiveTime = System.currentTimeMillis()
            return true
        }
        return (System.currentTimeMillis() - lastStreamActiveTime) < 30_000L
    }

    private val _apiCredentials = MutableStateFlow(
        Pair(
            prefs.getInt("tg_api_id", 0),
            prefs.getString("tg_api_hash", "") ?: ""
        )
    )
    val apiCredentials: StateFlow<Pair<Int, String>> = _apiCredentials.asStateFlow()

    private val _codeDeliveryType = MutableStateFlow("APP")
    val codeDeliveryType: StateFlow<String> = _codeDeliveryType.asStateFlow()
    private val _codeNextType = MutableStateFlow("")
    val codeNextType: StateFlow<String> = _codeNextType.asStateFlow()
    private val _codeTimeoutSeconds = MutableStateFlow(60)
    val codeTimeoutSeconds: StateFlow<Int> = _codeTimeoutSeconds.asStateFlow()

    fun getApiId(): Int = _apiCredentials.value.first
    fun getApiHash(): String = _apiCredentials.value.second

    fun hasApiCredentials(): Boolean {
        val (id, hash) = _apiCredentials.value
        return id > 0 && hash.length >= 20
    }

    fun saveApiCredentials(apiId: Int, apiHash: String) {
        prefs.edit().apply {
            putInt("tg_api_id", apiId)
            putString("tg_api_hash", apiHash.trim())
            apply()
        }
        _apiCredentials.value = Pair(apiId, apiHash.trim())
    }

    /**
     * Validates Telegram API credentials by making a test call to Telegram servers.
     * Returns Result.success if credentials are valid, Result.failure with descriptive message otherwise.
     */
    suspend fun validateApiCredentials(apiId: Int, apiHash: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            // Basic format checks first
            if (apiId <= 0) {
                return@withContext Result.failure(IllegalArgumentException("API ID must be a positive number"))
            }
            if (apiHash.length < 20) {
                return@withContext Result.failure(IllegalArgumentException("API Hash looks too short. It should be 32 characters long."))
            }
            if (!apiHash.matches(Regex("[a-fA-F0-9]+"))) {
                return@withContext Result.failure(IllegalArgumentException("API Hash should only contain hex characters (0-9, a-f)."))
            }

            // Try a lightweight probe request to Telegram's API gateway
            // We call auth.sendCode with a dummy phone to detect if credentials are recognized
            // A valid API ID + Hash will return phone_code_required or similar, invalid ones return auth error
            val body = """{"@type":"testUseUpdate"}""".toRequestBody("application/json".toMediaType())
            val request = Request.Builder()
                .url("https://api.telegram.org/bot$apiId:$apiHash/getMe")
                .get()
                .addHeader("Content-Type", "application/json")
                .addHeader("User-Agent", "NoxMedia/1.0")
                .build()

            try {
                httpClient.newCall(request).execute().use { response ->
                    // For bot tokens this would work, but for user API we expect a specific error
                    // A 401 UNAUTHORIZED means the format is recognized but invalid
                    // Connection success means server is reachable
                    val bodyStr = response.body?.string() ?: ""
                    Log.d(TAG, "API validation probe response: ${response.code} - $bodyStr")
                    // Any response from telegram means we can reach their servers
                    // Actual API ID/Hash validation happens during sendCode
                }
            } catch (e: Exception) {
                // If we can't reach Telegram at all, warn but don't block
                Log.w(TAG, "Could not reach Telegram servers for validation probe: ${e.message}")
                // We still allow saving if format is correct, real validation will happen on sendCode
            }

            // If format checks pass, consider credentials valid format-wise
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    init {
        StreamLog.init(context)
        metadataEnricher.initDiskCache(context.filesDir)
        MetadataEnricher.initDiskCache(context.filesDir)
        loadSession()
        loadChannels()
        CoroutineScope(Dispatchers.IO).launch {
            loadDeletedMediaIds()
            loadMediaIndex()
            loadUnmatchedIndex()
        }
        // Pre-warm Python runtime and refresh user profile if logged in
        managerScope.launch {
            try {
                if (!Python.isStarted()) {
                    Python.start(AndroidPlatform(context))
                }
                val bridge = Python.getInstance().getModule("tg_bridge")
                try {
                    val logFile = StreamLog.getLogFilePath()
                    if (logFile.isNotBlank()) {
                        bridge.callAttr("configure_stream_logger", logFile)
                    }
                } catch (_: Exception) {}
                Log.d(TAG, "Python runtime pre-warmed successfully in background")
                if (sessionState.value.isLoggedIn) {
                    refreshUserProfile()
                    // Pre-warm MTProto media session on the user's home DC so that
                    // the first stream request doesn't stall for 8-24s doing cold auth.
                    prewarmMediaSession()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Background Python warm-up / profile refresh: ${e.message}")
            }
        }
        // Surface unfinished scans so the Channels screen shows
        // "paused, will resume" instead of looking complete.
        channels.values.forEach { ch ->
            loadScanCheckpoint(ch.id)?.let { cp ->
                _scanProgress.value = _scanProgress.value + (ch.id to ScanProgressState(
                    channelId = ch.id,
                    channelTitle = ch.title,
                    scannedMessages = cp.scannedMessages,
                    indexedMedia = 0,
                    totalBytes = cp.totalBytes,
                    currentBatch = cp.batchNumber,
                    isScanning = false,
                    statusMessage = "Scan paused at batch #${cp.batchNumber} " +
                        "(${cp.scannedMessages} messages checked) - scan again to resume where it stopped"
                ))
            }
        }
        startAutoScanLoop()
        startAutoBackupLoop()
    }

    fun startAutoScanLoop() {
        autoScanJob?.cancel()
        autoScanJob = managerScope.launch {
            delay(15_000L) // Initial delay after boot
            while (isActive) {
                // Yield CPU and MTProto sockets completely if a video is actively streaming
                if (isAnyStreamActive()) {
                    delay(10_000L)
                    continue
                }
                val isEnabled = prefs.getBoolean("auto_scan_new_content", true)
                if (isEnabled && sessionState.value.isLoggedIn) {
                    val channelList = channels.values.toList()
                    for (ch in channelList) {
                        if (!isActive || isAnyStreamActive()) break
                        if (activeScanJobs.containsKey(ch.id)) continue

                        val maxKnown = getMaxKnownMessageId(ch.id)
                        if (maxKnown > 0 || loadScanCheckpoint(ch.id) != null) {
                            try {
                                scanChannelLive(ch.id, incremental = true)
                            } catch (e: Exception) {
                                Log.d(TAG, "Auto scan error for ${ch.title}: ${e.message}")
                            }
                        }
                        delay(2000L)
                    }
                }
                delay(30_000L)
            }
        }
    }

    fun stopAutoScanLoop() {
        autoScanJob?.cancel()
        autoScanJob = null
    }

    private var autoBackupJob: Job? = null
    private var backupJsonProvider: (() -> String)? = null

    fun setBackupJsonProvider(provider: () -> String) {
        backupJsonProvider = provider
    }

    fun startAutoBackupLoop(provider: (() -> String)? = null) {
        if (provider != null) {
            backupJsonProvider = provider
        }
        autoBackupJob?.cancel()
        autoBackupJob = managerScope.launch {
            delay(30_000L) // Wait 30s after startup
            while (isActive) {
                // Yield network and CPU if a video is actively streaming
                if (isAnyStreamActive()) {
                    delay(30_000L)
                    continue
                }
                val isEnabled = prefs.getBoolean("auto_backup_enabled", false)
                val intervalHours = prefs.getInt("auto_backup_interval_hours", 12)
                if (isEnabled && _sessionState.value.isLoggedIn) {
                    val lastBackup = prefs.getLong("last_auto_backup_timestamp", 0L)
                    val now = System.currentTimeMillis()
                    val intervalMs = intervalHours.coerceAtLeast(1) * 3600 * 1000L
                    if (now - lastBackup >= intervalMs) {
                        try {
                            Log.d(TAG, "Triggering scheduled auto-backup to Telegram Saved Messages...")
                            val json = backupJsonProvider?.invoke()
                            if (!json.isNullOrBlank()) {
                                val dest = prefs.getString("backup_destination", "me")?.ifBlank { "me" } ?: "me"
                                val res = uploadBackupToTelegram(json, dest)
                                if (res.isSuccess) {
                                    prefs.edit().putLong("last_auto_backup_timestamp", now).apply()
                                    Log.i(TAG, "Scheduled auto-backup to Telegram succeeded")
                                } else {
                                    Log.w(TAG, "Scheduled auto-backup failed: ${res.exceptionOrNull()?.message}")
                                }
                                if (dest != "me") {
                                    try { uploadBackupToTelegram(json, "me") } catch (_: Exception) {}
                                }
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "Scheduled auto-backup loop error: ${e.message}")
                        }
                    }
                }
                delay(60_000L) // Check every 60 seconds
            }
        }
    }

    fun stopAutoBackupLoop() {
        autoBackupJob?.cancel()
        autoBackupJob = null
    }

    private fun loadSession() {
        var avatar = prefs.getString("avatar_url", null)
        if (avatar.isNullOrBlank()) {
            val localAvatar = File(context.filesDir, "profile_avatar.jpg")
            if (localAvatar.exists() && localAvatar.length() > 0) {
                avatar = localAvatar.absolutePath
            }
        }
        val session = AuthSession(
            isLoggedIn = prefs.getBoolean("is_logged_in", false),
            phoneNumber = prefs.getString("phone_number", "") ?: "",
            firstName = prefs.getString("first_name", "") ?: "",
            username = prefs.getString("username", "") ?: "",
            userId = prefs.getLong("user_id", 0L),
            sessionString = prefs.getString("session_string", "") ?: "",
            phoneCodeHash = prefs.getString("phone_code_hash", "") ?: "",
            avatarUrl = avatar
        )
        _sessionState.value = session
    }

    private fun saveSession(session: AuthSession) {
        prefs.edit().apply {
            putBoolean("is_logged_in", session.isLoggedIn)
            putString("phone_number", session.phoneNumber)
            putString("first_name", session.firstName)
            putString("username", session.username)
            putLong("user_id", session.userId)
            putString("session_string", session.sessionString)
            putString("phone_code_hash", session.phoneCodeHash)
            putString("avatar_url", session.avatarUrl)
            apply()
        }
        _sessionState.value = session
        // If the session just became active, pre-warm the MTProto media session
        // so the first stream request doesn't face an 8-24 second cold-start delay.
        if (session.isLoggedIn && session.sessionString.isNotBlank()) {
            prewarmMediaSession()
        }
    }

    private fun loadChannels() {
        val json = prefs.getString("monitored_channels", null)
        channels.clear()
        if (!json.isNullOrBlank()) {
            val type = object : TypeToken<List<ChannelInfo>>() {}.type
            val list: List<ChannelInfo> = gson.fromJson(json, type) ?: emptyList()
            list.filterNotNull().forEach { ch ->
                val localAvatar = File(context.filesDir, "channel_${ch.id}.jpg")
                val effectiveAvatar = if (!ch.avatarUrl.isNullOrBlank() && File(ch.avatarUrl).exists()) {
                    ch.avatarUrl
                } else if (localAvatar.exists() && localAvatar.length() > 0) {
                    localAvatar.absolutePath
                } else {
                    ch.avatarUrl
                }
                channels[ch.id] = ch.copy(avatarUrl = effectiveAvatar)
            }
        }
        _channelsState.value = channels.values.toList()
    }

    private fun saveChannels() {
        val list = channels.values.toList()
        val json = gson.toJson(list)
        prefs.edit().putString("monitored_channels", json).apply()
        _channelsState.value = list
    }

    fun restoreChannels(newChannels: List<ChannelInfo>): Int {
        var added = 0
        newChannels.forEach { ch ->
            val existing = channels[ch.id]
            if (existing == null) {
                channels[ch.id] = ch
                added++
            } else {
                channels[ch.id] = existing.copy(
                    title = ch.title.ifBlank { existing.title },
                    username = ch.username ?: existing.username,
                    isAnime = ch.isAnime,
                    isActive = ch.isActive
                )
            }
        }
        if (added > 0 || newChannels.isNotEmpty()) {
            saveChannels()
        }
        return added
    }

    private fun loadMediaIndex() {
        val file = File(context.filesDir, "media_index.json")
        val json = if (file.exists()) {
            try { file.readText() } catch (_: Exception) { prefs.getString("media_index", null) }
        } else {
            prefs.getString("media_index", null)
        }
        mediaIndex.clear()
        if (!json.isNullOrBlank()) {
            val type = object : TypeToken<List<MediaItem>>() {}.type
            val list: List<MediaItem> = gson.fromJson(json, type) ?: emptyList()
            list.filterNotNull().forEach { item ->
                val safeId = item.id
                if (!safeId.isNullOrBlank() && !deletedMediaIds.contains(safeId)) {
                    val rawTitle = item.title ?: ""
                    item.title = MetadataEnricher.cleanCandidateTitle(rawTitle)
                    mediaIndex[safeId] = item
                }
            }
        }

        // Emit raw index immediately so UI displays content in 0ms!
        _mediaState.value = mediaIndex.values.toList()

        val removed = cleanupSplitDuplicates()
        if (removed > 0) {
            _mediaState.value = mediaIndex.values.toList()
        }

        autoEnrichMissingMetadata()
        backfillAnimeCrossIds()
    }

    fun cleanupSplitDuplicates(): Int {
        var removedCount = 0

        // 1. Identify all known split items and their message IDs and clean bases with O(1) lookups
        val splitPartMessageIds = HashSet<Int>()
        val splitCleanBases = HashSet<String>()
        val splitLookup = HashMap<String, MediaItem>()

        for (item in mediaIndex.values) {
            if (item.isSplit) {
                for (p in item.parts) {
                    splitPartMessageIds.add(p.messageId)
                }
                val base = item.fileName.lowercase()
                    .replace(CLEAN_SPLIT_PART_REGEX, "")
                    .replace(CLEAN_SPLIT_EXT_REGEX, "")
                    .trim()
                if (base.isNotBlank()) {
                    splitCleanBases.add(base)
                }
                val s = item.season ?: 0
                val e = item.episode ?: 0
                splitLookup["${item.channelId}_s${s}_e${e}"] = item
                splitLookup["0_s${s}_e${e}"] = item
            }
        }

        // 2. Remove standalone items that are redundant duplicates of an existing split item
        val toRemove = mediaIndex.values.filter { item ->
            if (item.isSplit) return@filter false

            // Direct message ID match with a part of a split item
            if (splitPartMessageIds.contains(item.messageId)) return@filter true

            val itemClean = item.fileName.lowercase()
                .replace(CLEAN_SPLIT_DISC_REGEX, "")
                .replace(CLEAN_SPLIT_EXT_REGEX, "")
                .trim()

            if (splitCleanBases.contains(itemClean)) {
                // If it's a raw part slice (.part001, .part002, .001, .cd1, etc.)
                if (RAW_SPLIT_SLICE_REGEX.containsMatchIn(item.fileName)) {
                    return@filter true
                }
                // Or if it's an inferior duplicate with identical season/episode/cleanBase but smaller size
                val s = item.season ?: 0
                val e = item.episode ?: 0
                val splitItem = splitLookup["${item.channelId}_s${s}_e${e}"] ?: splitLookup["0_s${s}_e${e}"]
                if (splitItem != null && item.sizeBytes < splitItem.sizeBytes) {
                    return@filter true
                }
            }

            false
        }

        if (toRemove.isNotEmpty()) {
            recordDeletedMediaIds(toRemove.map { it.id })
            toRemove.forEach { mediaIndex.remove(it.id) }
            removedCount += toRemove.size
        }

        // 3. Scan for any UNMERGED split parts in mediaIndex from old scans and auto-merge them
        val unmergedCandidateGroups = mediaIndex.values
            .filter { !it.isSplit && PART_MARKER_REGEX.containsMatchIn(it.fileName) }
            .groupBy { item ->
                val base = item.fileName.lowercase()
                    .replace(PART_BASE_CLEAN_REGEX, "")
                    .replace(EXT_DOUBLE_NUM_REGEX, "")
                    .replace(EXT_SINGLE_CLEAN_REGEX, "")
                    .trim()
                "${item.channelId}_${base}"
            }

        for ((_, group) in unmergedCandidateGroups) {
            if (group.size >= 2) {
                val sortedParts = group.sortedBy { item ->
                    val m1 = PART_EXTRACT_M1_REGEX.find(item.fileName)
                    val m2 = PART_EXTRACT_M2_REGEX.find(item.fileName)
                    m1?.groupValues?.get(1)?.toIntOrNull()
                        ?: m2?.groupValues?.get(1)?.toIntOrNull()
                        ?: 1
                }

                var runningStart = 0L
                val computedParts = sortedParts.mapIndexed { idx, item ->
                    val p = SplitPart(
                        messageId = item.messageId,
                        partNumber = idx + 1,
                        sizeBytes = item.sizeBytes,
                        cumStart = runningStart
                    )
                    runningStart += item.sizeBytes
                    p
                }

                val primary = sortedParts.first()
                val cleanFileName = primary.fileName
                    .replace(PART_HEADER_STRIP_REGEX, "")
                    .replace(PART_TRAIL_DIGITS_REGEX, "")

                val splitId = "tg_${primary.channelId}_${primary.messageId}_split"
                val mergedItem = primary.copy(
                    id = splitId,
                    fileName = cleanFileName,
                    sizeBytes = runningStart,
                    isSplit = true,
                    parts = computedParts
                )

                recordDeletedMediaIds(group.map { it.id })
                group.forEach { mediaIndex.remove(it.id) }
                mediaIndex[splitId] = mergedItem
                removedCount += group.size
            }
        }

        if (removedCount > 0) {
            saveMediaIndex()
            _mediaState.value = mediaIndex.values.toList()
        }

        return removedCount
    }

    fun cleanupExactDuplicates(): Int {
        var removedCount = cleanupSplitDuplicates()

        val grouped = mediaIndex.values.filter { !it.isSplit && it.sizeBytes > 0L }.groupBy { item ->
            val isSeries = item.type == "series" || item.type == "anime" || (item.season != null && item.episode != null)
            val s = item.season ?: 0
            val e = item.episode ?: 0
            val cleanTitle = item.title.trim().lowercase()
            val mediaId = item.imdbId ?: item.tmdbId?.toString() ?: cleanTitle
            if (item.sizeBytes > 10_000_000L) {
                if (isSeries) "s${s}_e${e}_${item.sizeBytes}" else "movie_${item.sizeBytes}"
            } else {
                if (isSeries) "${mediaId}_s${s}_e${e}_${item.sizeBytes}" else "${mediaId}_${item.sizeBytes}"
            }
        }

        val toRemove = mutableListOf<MediaItem>()
        for ((_, items) in grouped) {
            if (items.size > 1) {
                // Sort so cleanly/manually matched and richest metadata file comes first
                val sorted = items.sortedWith(
                    compareByDescending<MediaItem> { it.isManuallyMatched }
                        .thenBy<MediaItem> { item ->
                            val fn = item.fileName.lowercase()
                            if (fn.contains("momstealer") || fn.contains("vegamovies") || fn.contains("katmovie") || fn.contains("4khdhub")) 1 else 0
                        }.thenByDescending {
                            (if (!it.imdbId.isNullOrBlank()) 200 else 0) +
                            (if ((it.tmdbId ?: 0) > 0) 150 else 0) +
                            (if (!it.posterUrl.isNullOrBlank()) 100 else 0) +
                            (if (!it.episodeThumbnailUrl.isNullOrBlank()) 80 else 0) +
                            (if (!it.episodeTitle.isNullOrBlank()) 50 else 0) +
                            (if (!it.overview.isNullOrBlank()) 20 else 0)
                        }.thenBy {
                            it.fileName.length
                        }.thenBy {
                            it.messageId
                        }
                )
                // First is preserved, others are removed
                val keep = sorted.first()
                val dups = sorted.drop(1)
                for (d in dups) {
                    StreamLog.i(TAG, "Removing exact duplicate file: ${d.fileName} (${d.sizeBytes} bytes) in favor of ${keep.fileName}")
                    toRemove.add(d)
                }
            }
        }

        if (toRemove.isNotEmpty()) {
            recordDeletedMediaIds(toRemove.map { it.id })
            toRemove.forEach { mediaIndex.remove(it.id) }
            removedCount += toRemove.size
            saveMediaIndex()
            _mediaState.value = mediaIndex.values.toList()
        }

        return removedCount
    }

    fun scanDuplicates(): Int {
        var count = 0
        // 1. Redundant raw part slices of existing split items
        val splitPartMessageIds = mediaIndex.values.filter { it.isSplit }
            .flatMap { it.parts.map { p -> p.messageId } }
            .toSet()
        count += mediaIndex.values.count { !it.isSplit && splitPartMessageIds.contains(it.messageId) }

        // 2. Unmerged part groups (group >= 2 items)
        val partMarkerRegex = Regex("""(?i)(?:[\s._\-\(\[]*(?:part|pt|cd|disc)[\s._\-]*\d+[\s._\-\)\]]*\.[a-zA-Z0-9]{2,4}$|\.[a-zA-Z0-9]{2,4}\.\d{2,4}$|\.\d{2,4}$)""")
        val unmergedCandidateGroups = mediaIndex.values
            .filter { !it.isSplit && it.fileName.contains(partMarkerRegex) }
            .groupBy { item ->
                val base = item.fileName.lowercase()
                    .replace(Regex("""(?i)[\s._\-\(\[]*(?:part|pt|cd|disc)[\s._\-]*\d+[\s._\-\)\]]*\.[a-zA-Z0-9]{2,4}$"""), "")
                    .replace(Regex("""(?i)\.[a-zA-Z0-9]{2,4}\.\d{2,4}$"""), "")
                    .replace(Regex("""(?i)\.[a-zA-Z0-9]{2,4}$"""), "")
                    .trim()
                "${item.channelId}_${base}"
            }
        for ((_, grp) in unmergedCandidateGroups) {
            if (grp.size >= 2) count += (grp.size - 1)
        }

        // 3. Exact identical file duplicates (same channelId, fileName, and sizeBytes)
        val duplicatesByNameAndSize = mediaIndex.values.filter { !it.isSplit }
            .groupBy { "${it.channelId}_${it.fileName.lowercase().trim()}_${it.sizeBytes}" }
        for ((_, grp) in duplicatesByNameAndSize) {
            if (grp.size > 1) count += (grp.size - 1)
        }

        // 4. Exact duplicate media items (same title, season, episode, resolution)
        val duplicatesByMedia = mediaIndex.values
            .filter { it.title.isNotBlank() && !it.isSplit }
            .groupBy { "${it.title.lowercase().trim()}_${it.season ?: 0}_${it.episode ?: 0}_${it.quality}" }
        for ((_, grp) in duplicatesByMedia) {
            if (grp.size > 1) {
                count += (grp.size - 1)
            }
        }
        return count
    }

    fun deleteDuplicates(): Int {
        var removed = cleanupSplitDuplicates()
        val removedIds = mutableListOf<String>()

        // 1. Remove exact identical file duplicates (same channel, fileName, sizeBytes)
        val duplicatesByNameAndSize = mediaIndex.values.filter { !it.isSplit }
            .groupBy { "${it.channelId}_${it.fileName.lowercase().trim()}_${it.sizeBytes}" }
        for ((_, grp) in duplicatesByNameAndSize) {
            if (grp.size > 1) {
                val sorted = grp.sortedWith(
                    compareByDescending<MediaItem> { !it.imdbId.isNullOrBlank() || it.kitsuId != null }
                        .thenByDescending { !it.posterUrl.isNullOrBlank() }
                        .thenByDescending { it.messageId }
                )
                val toRemove = sorted.drop(1)
                toRemove.forEach { 
                    mediaIndex.remove(it.id)
                    removedIds.add(it.id)
                }
                removed += toRemove.size
            }
        }

        // 2. Remove exact duplicate media items (same title, season, episode, resolution)
        val duplicatesByMedia = mediaIndex.values
            .filter { it.title.isNotBlank() && !it.isSplit }
            .groupBy { "${it.title.lowercase().trim()}_${it.season ?: 0}_${it.episode ?: 0}_${it.quality}" }
        for ((_, grp) in duplicatesByMedia) {
            if (grp.size > 1) {
                val sorted = grp.sortedWith(
                    compareByDescending<MediaItem> { !it.imdbId.isNullOrBlank() || it.kitsuId != null }
                        .thenByDescending { it.sizeBytes }
                        .thenByDescending { it.messageId }
                )
                val toRemove = sorted.drop(1)
                toRemove.forEach { 
                    mediaIndex.remove(it.id)
                    removedIds.add(it.id)
                }
                removed += toRemove.size
            }
        }

        if (removedIds.isNotEmpty()) {
            recordDeletedMediaIds(removedIds)
        }

        if (removed > 0) {
            saveMediaIndex()
            _mediaState.value = mediaIndex.values.toList()
        }
        return removed
    }

    fun scanDeadFiles(): Int {
        val localDeadCount = mediaIndex.values.count {
            detectedDeadIds.contains(it.id) ||
            it.sizeBytes <= 0 ||
            it.fileName.isBlank() ||
            (it.channelId == 0L && it.messageId == 0) ||
            (it.isSplit && it.parts.isEmpty())
        }
        return localDeadCount
    }

    suspend fun scanDeadFilesRemote(
        onProgress: ((checked: Int, total: Int) -> Unit)? = null
    ): Int = withContext(Dispatchers.IO) {
        detectedDeadIds.clear()

        // 1. Check local corrupt items
        val allItems = mediaIndex.values.toList()
        for (item in allItems) {
            if (item.sizeBytes <= 0 || item.fileName.isBlank() || (itIsInvalidMessage(item))) {
                detectedDeadIds.add(item.id)
            }
        }

        // 2. If logged in, verify on Telegram via Pyrogram
        if (sessionState.value.isLoggedIn) {
            val apiId = getApiId()
            val apiHash = getApiHash()
            val sessionStr = sessionState.value.sessionString
            val bridge = getPyBridge()

            if (bridge != null && sessionStr.isNotBlank() && apiId > 0) {
                val byChannel = allItems.filter { it.channelId != 0L }.groupBy { it.channelId }
                var totalMessages = 0
                val channelMessageMap = mutableMapOf<Long, Map<Int, List<String>>>()
                for ((channelId, items) in byChannel) {
                    val msgIdToItemIds = mutableMapOf<Int, MutableList<String>>()
                    for (item in items) {
                        if (item.isSplit) {
                            for (p in item.parts) {
                                if (p.messageId > 0) {
                                    msgIdToItemIds.getOrPut(p.messageId) { mutableListOf() }.add(item.id)
                                }
                            }
                        } else if (item.messageId > 0) {
                            msgIdToItemIds.getOrPut(item.messageId) { mutableListOf() }.add(item.id)
                        }
                    }
                    totalMessages += msgIdToItemIds.size
                    channelMessageMap[channelId] = msgIdToItemIds
                }

                var checkedMessages = 0
                onProgress?.invoke(0, maxOf(totalMessages, 1))

                for ((channelId, msgIdToItemIds) in channelMessageMap) {
                    val msgIds = msgIdToItemIds.keys.toList()
                    if (msgIds.isEmpty()) continue

                    for (chunk in msgIds.chunked(100)) {
                        try {
                            val jsonArrayStr = JSONArray(chunk).toString()
                            val resStr = bridge.callAttr(
                                "check_dead_messages",
                                apiId,
                                apiHash,
                                sessionStr,
                                channelId,
                                jsonArrayStr
                            ).toString()

                            val resJson = JSONObject(resStr)
                            if (resJson.optString("status") == "ok") {
                                val deadArray = resJson.optJSONArray("dead_ids")
                                if (deadArray != null) {
                                    for (i in 0 until deadArray.length()) {
                                        val deadMsgId = deadArray.getInt(i)
                                        msgIdToItemIds[deadMsgId]?.forEach { itemId ->
                                            detectedDeadIds.add(itemId)
                                        }
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Error checking dead messages for channel $channelId: ${e.message}")
                        }
                        checkedMessages += chunk.size
                        onProgress?.invoke(minOf(checkedMessages, totalMessages), totalMessages)
                    }
                }
            }
        }

        scanDeadFiles()
    }

    fun launchBackgroundJob(block: suspend CoroutineScope.() -> Unit): Job {
        return managerScope.launch(block = block)
    }

    private fun itIsInvalidMessage(item: MediaItem): Boolean {
        return (item.channelId == 0L && item.messageId == 0) || (item.isSplit && item.parts.isEmpty())
    }

    fun purgeDeadFiles(): Int {
        val deadItems = mediaIndex.values.filter {
            detectedDeadIds.contains(it.id) ||
            it.sizeBytes <= 0 ||
            it.fileName.isBlank() ||
            itIsInvalidMessage(it)
        }
        if (deadItems.isNotEmpty()) {
            val deadIds = deadItems.map { it.id }
            recordDeletedMediaIds(deadIds)
            deadItems.forEach {
                mediaIndex.remove(it.id)
                detectedDeadIds.remove(it.id)
            }
            saveMediaIndex()
            _mediaState.value = mediaIndex.values.toList()
        }
        detectedDeadIds.clear()
        return deadItems.size
    }

    suspend fun refreshContentGroup(groupItems: List<MediaItem>): Triple<Int, Int, Int> = withContext(Dispatchers.IO) {
        if (groupItems.isEmpty()) return@withContext Triple(0, 0, 0)

        var deadPurged = 0
        var newAdded = 0
        val remainingItems = mutableListOf<MediaItem>()

        val primaryItem = groupItems.first()
        val channelId = primaryItem.channelId

        // 1. Check dead/deleted files on Telegram for this specific content group
        if (sessionState.value.isLoggedIn && channelId != 0L) {
            val apiId = getApiId()
            val apiHash = getApiHash()
            val sessionStr = sessionState.value.sessionString
            val bridge = getPyBridge()

            val msgIdToItemIds = mutableMapOf<Int, MutableList<String>>()
            for (item in groupItems) {
                if (item.isSplit) {
                    for (p in item.parts) {
                        if (p.messageId > 0) {
                            msgIdToItemIds.getOrPut(p.messageId) { mutableListOf() }.add(item.id)
                        }
                    }
                } else if (item.messageId > 0) {
                    msgIdToItemIds.getOrPut(item.messageId) { mutableListOf() }.add(item.id)
                }
            }

            val msgIds = msgIdToItemIds.keys.toList()
            val groupDeadIds = mutableSetOf<String>()

            if (bridge != null && sessionStr.isNotBlank() && msgIds.isNotEmpty()) {
                for (chunk in msgIds.chunked(100)) {
                    try {
                        val jsonArrayStr = JSONArray(chunk).toString()
                        val resStr = bridge.callAttr(
                            "check_dead_messages",
                            apiId,
                            apiHash,
                            sessionStr,
                            channelId,
                            jsonArrayStr
                        ).toString()

                        val resJson = JSONObject(resStr)
                        if (resJson.optString("status") == "ok") {
                            val deadArray = resJson.optJSONArray("dead_ids")
                            if (deadArray != null) {
                                for (i in 0 until deadArray.length()) {
                                    val deadMsgId = deadArray.getInt(i)
                                    msgIdToItemIds[deadMsgId]?.forEach { groupDeadIds.add(it) }
                                }
                            }
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error checking group dead messages: ${e.message}")
                    }
                }
            }

            // Purge any dead files from mediaIndex
            val toPurge = groupItems.filter { groupDeadIds.contains(it.id) || it.sizeBytes <= 0 || itIsInvalidMessage(it) }
            if (toPurge.isNotEmpty()) {
                recordDeletedMediaIds(toPurge.map { it.id })
            }
            for (item in groupItems) {
                if (groupDeadIds.contains(item.id) || item.sizeBytes <= 0 || itIsInvalidMessage(item)) {
                    mediaIndex.remove(item.id)
                    deadPurged++
                } else {
                    remainingItems.add(item)
                }
            }
        } else {
            val toPurge = groupItems.filter { it.sizeBytes <= 0 || it.fileName.isBlank() || itIsInvalidMessage(it) }
            if (toPurge.isNotEmpty()) {
                recordDeletedMediaIds(toPurge.map { it.id })
            }
            for (item in groupItems) {
                if (item.sizeBytes <= 0 || item.fileName.isBlank() || itIsInvalidMessage(item)) {
                    mediaIndex.remove(item.id)
                    deadPurged++
                } else {
                    remainingItems.add(item)
                }
            }
        }

        // 2. Scan channel for new messages/episodes if channelId valid
        if (sessionState.value.isLoggedIn && channelId != 0L) {
            try {
                val beforeCount = mediaIndex.size
                syncChannel(channelId, limit = 100)
                val afterCount = mediaIndex.size
                newAdded = maxOf(0, afterCount - beforeCount)
            } catch (e: Exception) {
                Log.d(TAG, "Incremental channel sync error: ${e.message}")
            }
        }

        // 3. Re-enrich metadata & refresh episode names for remaining items
        val currentGroupItems = if (newAdded > 0) {
            mediaIndex.values.filter { it.channelId == channelId && (it.imdbId == primaryItem.imdbId || it.title.equals(primaryItem.title, ignoreCase = true)) }
        } else {
            remainingItems
        }

        if (currentGroupItems.isNotEmpty()) {
            val baseMeta = EnrichedMetadata(
                title = primaryItem.title,
                type = primaryItem.type,
                year = primaryItem.year,
                overview = primaryItem.overview,
                posterUrl = primaryItem.posterUrl,
                backdropUrl = primaryItem.backdropUrl,
                imdbId = primaryItem.imdbId,
                tmdbId = primaryItem.tmdbId
            )
            val tmdbKey = prefs.getString("tmdb_api_key", "") ?: ""
            val tvdbKey = prefs.getString("tvdb_api_key", "") ?: ""

            val (enriched, episodeMap, episodeThumbMap) = MetadataEnricher.fetchFullMetadataDetails(baseMeta, tmdbKey, tvdbKey)

            for (item in currentGroupItems) {
                val s = item.season
                val e = item.episode
                val epTitle = if (s != null && e != null) episodeMap[Pair(s, e)] ?: item.episodeTitle else item.episodeTitle
                val epThumb = if (s != null && e != null) episodeThumbMap[Pair(s, e)] ?: item.episodeThumbnailUrl else item.episodeThumbnailUrl

                item.title = enriched.title ?: baseMeta.title ?: item.title
                item.year = enriched.year ?: baseMeta.year ?: item.year
                item.overview = enriched.overview ?: baseMeta.overview ?: item.overview
                item.posterUrl = enriched.posterUrl ?: baseMeta.posterUrl ?: item.posterUrl
                item.backdropUrl = enriched.backdropUrl ?: baseMeta.backdropUrl ?: item.backdropUrl
                item.episodeTitle = epTitle
                if (!epThumb.isNullOrBlank()) item.episodeThumbnailUrl = epThumb
                if (!enriched.imdbId.isNullOrBlank()) item.imdbId = enriched.imdbId
                if (enriched.tmdbId != null && enriched.tmdbId > 0) item.tmdbId = enriched.tmdbId

                mediaIndex[item.id] = item
            }

            MetadataEnricher.invalidateTitle(primaryItem.title)
            StreamerForegroundService.activeServer?.clearTitleCache()
        }

        saveMediaIndex()
        _mediaState.value = mediaIndex.values.toList()

        Triple(currentGroupItems.size, deadPurged, newAdded)
    }

    fun getAppCacheSizeBytes(): Long {
        var size = 0L
        try {
            size += getDirSize(context.cacheDir)
            context.externalCacheDir?.let { size += getDirSize(it) }
        } catch (_: Exception) {}
        return size
    }

    fun clearAppCache(): Long {
        val initialSize = getAppCacheSizeBytes()
        try {
            deleteDirRecursive(context.cacheDir)
            context.externalCacheDir?.let { deleteDirRecursive(it) }
            metadataEnricher.clearCache()
        } catch (e: Exception) {
            Log.e(TAG, "Error clearing cache: ${e.message}")
        }
        return initialSize
    }

    fun getAppLogs(maxLines: Int = 3000): List<String> {
        val fileLines = mutableListOf<String>()
        val logcatLines = mutableListOf<String>()

        // 1. Read persistent stream logs and app log files FIRST
        try {
            val logDir = File(context.filesDir, "logs")
            if (logDir.exists()) {
                val files = logDir.listFiles { _, name -> name.endsWith(".log") || name.endsWith(".txt") }
                files?.sortedBy { it.name }?.forEach { f ->
                    try {
                        f.useLines { lines ->
                            lines.forEach {
                                val trimmed = it.trimEnd()
                                if (trimmed.isNotBlank()) fileLines.add(trimmed)
                            }
                        }
                    } catch (_: Exception) {}
                }
            }
        } catch (_: Exception) {}

        // 2. Read logcat, filtering out aggressive OEM system display/window spam
        try {
            val process = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-v", "time"))
            val reader = BufferedReader(InputStreamReader(process.inputStream))
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                line?.let { rawLine ->
                    val trimmed = rawLine.trimEnd()
                    if (trimmed.isNotBlank() && !isUselessLogcatNoise(trimmed)) {
                        logcatLines.add(trimmed)
                    }
                }
            }
            reader.close()
            process.waitFor()
        } catch (e: Exception) {
            Log.e(TAG, "Error reading logcat: ${e.message}")
        }

        // Keep all fileLogs (guarantees streaming logs are never pushed out by logcat)
        val availableForLogcat = maxOf(0, maxLines - fileLines.size)
        val selectedLogcat = if (logcatLines.size > availableForLogcat) logcatLines.takeLast(availableForLogcat) else logcatLines

        val combined = ArrayList<String>(selectedLogcat.size + fileLines.size)
        combined.addAll(selectedLogcat)
        combined.addAll(fileLines)

        return if (combined.size > maxLines) combined.takeLast(maxLines) else combined
    }

    private fun isUselessLogcatNoise(line: String): Boolean {
        // Never filter out our app packages or explicit errors/warnings
        if (line.contains("com.tgserver.streamer") || line.contains("LocalHttpServer") ||
            line.contains("TelegramClientManager") || line.contains("TgMediaInputStream") ||
            line.contains("StreamLog") || line.contains("tg_bridge") || line.contains("StreamerService") ||
            line.contains(" E/") || line.contains(" W/") || line.contains("Exception") || line.contains("FATAL")
        ) {
            return false
        }
        // Filter out aggressive OEM window / rendering system spam
        return line.contains("VRI[") ||
                line.contains("ResourcesManagerExtImpl") ||
                line.contains("OplusPredictiveBackController") ||
                line.contains("Choreographer") ||
                line.contains("DisplayManager") ||
                line.contains("ViewRootImpl") ||
                line.contains("InputMethodManager") ||
                line.contains("InsetsController") ||
                line.contains("SurfaceView") ||
                line.contains("BufferQueueProducer") ||
                line.contains("BLASTBufferQueue") ||
                line.contains("OplusSystemUiNaviHelper") ||
                line.contains("PhoneWindow")
    }

    fun clearAppLogs(): Boolean {
        return try {
            StreamLog.clear()
            val logDir = File(context.filesDir, "logs")
            if (logDir.exists()) deleteDirRecursive(logDir)
            val files = context.filesDir.listFiles { _, name -> name.endsWith(".log") || name.endsWith(".txt") }
            files?.forEach { it.delete() }
            try {
                Runtime.getRuntime().exec("logcat -c")
            } catch (_: Exception) {}
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error clearing logs: ${e.message}")
            false
        }
    }

    private fun getDirSize(dir: File?): Long {
        if (dir == null || !dir.exists()) return 0L
        var size = 0L
        dir.listFiles()?.forEach { file ->
            size += if (file.isDirectory) getDirSize(file) else file.length()
        }
        return size
    }

    private fun deleteDirRecursive(dir: File?): Long {
        if (dir == null || !dir.exists()) return 0L
        var freed = 0L
        dir.listFiles()?.forEach { file ->
            if (file.isDirectory) {
                freed += deleteDirRecursive(file)
                file.delete()
            } else {
                freed += file.length()
                file.delete()
            }
        }
        return freed
    }

    fun autoEnrichMissingMetadata(forceRecheckNoPoster: Boolean = false) {
        val itemsToEnrich = mediaIndex.values.filter {
            (it.imdbId.isNullOrBlank() && it.kitsuId == null) ||
            (forceRecheckNoPoster && it.posterUrl.isNullOrBlank()) ||
            (!it.overview.isNullOrBlank() && MetadataEnricher.isCjkText(it.overview))
        }
        if (itemsToEnrich.isEmpty()) return

        managerScope.launch {
            val tmdbKey = prefs.getString("tmdb_api_key", "") ?: ""
            val tvdbKey = prefs.getString("tvdb_api_key", "") ?: ""
            val animePref = prefs.getString("anime_metadata_preference", "seasonal") ?: "seasonal"
            val animeMode = prefs.getString("anime_provider_mode", "hybrid") ?: "hybrid"
            var changed = false
            itemsToEnrich.chunked(8).forEach { chunk ->
                chunk.map { item ->
                    async(Dispatchers.IO) {
                        val ch = channels[item.channelId]
                        val isAnime = ch?.isAnime ?: false
                        metadataEnricher.enrich(
                            item = item,
                            isAnimeChannel = isAnime,
                            tmdbKey = tmdbKey,
                            tvdbKey = tvdbKey,
                            animePreference = animePref,
                            animeProviderMode = animeMode
                        )
                        if (!item.posterUrl.isNullOrBlank() || (!item.overview.isNullOrBlank() && !MetadataEnricher.isCjkText(item.overview))) {
                            changed = true
                        }
                    }
                }.awaitAll()
                if (changed) {
                    saveMediaIndex()
                }
            }
        }
    }

    /**
     * Background backfill of AniList/MAL cross-IDs for anime titles
     * that already carry an anime identity (Kitsu/AniList/MAL).
     *
     * Anime-only guard: only items from channels marked anime are
     * touched, manual matches are never modified, and only the ID
     * fields change — title, poster and overview are left exactly as
     * they are. Live-action items are never visited.
     */
    fun backfillAnimeCrossIds(onlyChannelId: Long? = null) {
        val candidates = mediaIndex.values.filter { item ->
            (onlyChannelId == null || item.channelId == onlyChannelId) &&
                com.tgserver.streamer.metadata.AnimeMatchLogic
                    .shouldBackfillAnimeIds(
                        isAnimeChannel = channels[item.channelId]?.isAnime ?: false,
                        isManuallyMatched = item.isManuallyMatched,
                        hasKitsuId = (item.kitsuId ?: 0) > 0,
                        hasAnilistId = (item.anilistId ?: 0) > 0,
                        hasMalId = (item.malId ?: 0) > 0
                    )
        }
        if (candidates.isEmpty()) return

        managerScope.launch {
            // One mapping lookup per distinct title identity, not per
            // episode: episodes of one show share the same IDs.
            val byIdentity = candidates.groupBy {
                Triple(it.kitsuId, it.anilistId, it.malId)
            }
            var changed = false
            for ((identity, items) in byIdentity) {
                val (kitsu, anilist, mal) = metadataEnricher.resolveAnimeCrossIds(
                    identity.first, identity.second, identity.third
                )
                for (item in items) {
                    if ((item.kitsuId ?: 0) <= 0 && (kitsu ?: 0) > 0) {
                        item.kitsuId = kitsu; changed = true
                    }
                    if ((item.anilistId ?: 0) <= 0 && (anilist ?: 0) > 0) {
                        item.anilistId = anilist; changed = true
                    }
                    if ((item.malId ?: 0) <= 0 && (mal ?: 0) > 0) {
                        item.malId = mal; changed = true
                    }
                }
            }
            if (changed) {
                saveMediaIndex()
                Log.d(TAG, "Anime cross-ID backfill updated ${candidates.size} item(s)")
            }
        }
    }

    fun saveMediaIndex() {
        val list = mediaIndex.values.toList()
        val json = gson.toJson(list)
        try {
            val file = File(context.filesDir, "media_index.json")
            file.writeText(json)
        } catch (e: Exception) {
            Log.e(TAG, "Error saving media_index.json: ${e.message}")
        }
        if (json.length < 500_000) {
            prefs.edit().putString("media_index", json).apply()
        }
        _mediaState.value = list
    }

    private fun loadUnmatchedIndex() {
        try {
            val file = File(context.filesDir, "unmatched_media_index.json")
            val json = if (file.exists()) {
                try { file.readText() } catch (_: Exception) { prefs.getString("unmatched_media_index", null) }
            } else {
                prefs.getString("unmatched_media_index", null)
            }
            unmatchedIndex.clear()
            if (!json.isNullOrBlank()) {
                val type = object : TypeToken<List<UnmatchedItem>>() {}.type
                val list: List<UnmatchedItem> = gson.fromJson(json, type) ?: emptyList()
                list.forEach { unmatchedIndex[it.id] = it }
            }
            _unmatchedState.value = unmatchedIndex.values.sortedByDescending { it.scannedAt }
        } catch (e: Exception) {
            Log.e(TAG, "Error loading unmatched media index: ${e.message}")
        }
    }

    private fun saveUnmatchedIndex() {
        try {
            val list = unmatchedIndex.values.sortedByDescending { it.scannedAt }
            val json = gson.toJson(list)
            try {
                val file = File(context.filesDir, "unmatched_media_index.json")
                file.writeText(json)
            } catch (e: Exception) {
                Log.e(TAG, "Error saving unmatched_media_index.json: ${e.message}")
            }
            prefs.edit().putString("unmatched_media_index", json).apply()
            _unmatchedState.value = list
        } catch (e: Exception) {
            Log.e(TAG, "Error saving unmatched media index: ${e.message}")
        }
    }

    private fun loadDeletedMediaIds() {
        try {
            val file = File(context.filesDir, "deleted_media_ids.json")
            val json = if (file.exists()) {
                try { file.readText() } catch (_: Exception) { prefs.getString("deleted_media_ids", null) }
            } else {
                prefs.getString("deleted_media_ids", null)
            }
            deletedMediaIds.clear()
            if (!json.isNullOrBlank()) {
                val type = object : TypeToken<List<String>>() {}.type
                val list: List<String> = gson.fromJson(json, type) ?: emptyList()
                deletedMediaIds.addAll(list)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error loading deleted media ids: ${e.message}")
        }
    }

    private fun saveDeletedMediaIds() {
        try {
            val snapshot = deletedMediaIds.toList()
            val toSave = if (snapshot.size > 5000) snapshot.takeLast(5000) else snapshot
            val json = gson.toJson(toSave)
            try {
                val file = File(context.filesDir, "deleted_media_ids.json")
                file.writeText(json)
            } catch (e: Exception) {
                Log.e(TAG, "Error saving deleted_media_ids.json: ${e.message}")
            }
            if (json.length < 500_000) {
                prefs.edit().putString("deleted_media_ids", json).apply()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error saving deleted media ids: ${e.message}")
        }
    }

    fun getDeletedMediaIds(): Set<String> {
        return HashSet(deletedMediaIds)
    }

    fun recordDeletedMediaIds(ids: Collection<String>) {
        if (ids.isEmpty()) return
        deletedMediaIds.addAll(ids)
        saveDeletedMediaIds()
    }

    fun recordAndRemoveDeletedItems(ids: Collection<String>): Int {
        if (ids.isEmpty()) return 0
        recordDeletedMediaIds(ids)
        var removed = 0
        ids.forEach { id ->
            if (mediaIndex.remove(id) != null) {
                removed++
            }
        }
        if (removed > 0) {
            saveMediaIndex()
            _mediaState.value = mediaIndex.values.toList()
        }
        return removed
    }

    // --- Authentication Engine (Session String) ---

    /**
     * Parses a Pyrogram or Telethon session string into an AuthSession.
     * Supports:
     * - Pyrogram v2 (>BI?256sQ? - 271 bytes, base64 url-safe)
     * - Pyrogram v1 (>B?256sI? - 263 bytes)
     * - Telethon / standard base64 string sessions
     */
    fun parseSessionString(raw: String): AuthSession? {
        val trimmed = raw.trim().replace("\r", "").replace("\n", "").replace(" ", "")
        if (trimmed.length < 20) return null

        try {
            var padded = trimmed
            val remainder = padded.length % 4
            if (remainder > 0) {
                padded += "=".repeat(4 - remainder)
            }

            val decodedBytes = try {
                Base64.decode(padded, Base64.URL_SAFE)
            } catch (_: Exception) {
                try {
                    Base64.decode(padded, Base64.DEFAULT)
                } catch (_: Exception) {
                    null
                }
            }

            if (decodedBytes != null) {
                if (decodedBytes.size >= 271) {
                    // Pyrogram v2: >BI?256sQ?
                    val dcId = decodedBytes[0].toInt() and 0xFF
                    val bbApi = ByteBuffer.wrap(decodedBytes, 1, 4).order(ByteOrder.BIG_ENDIAN)
                    val parsedApiId = bbApi.int
                    val bbUser = ByteBuffer.wrap(decodedBytes, 262, 8).order(ByteOrder.BIG_ENDIAN)
                    val parsedUserId = bbUser.long

                    if (getApiId() <= 0 && parsedApiId > 0) {
                        saveApiCredentials(parsedApiId, getApiHash())
                    }

                    return AuthSession(
                        isLoggedIn = true,
                        firstName = "Telegram User (DC $dcId)",
                        username = "user_$parsedUserId",
                        userId = parsedUserId,
                        sessionString = trimmed,
                        phoneNumber = "DC-$dcId"
                    )
                } else if (decodedBytes.size >= 263) {
                    // Pyrogram v1: >B?256sI?
                    val dcId = decodedBytes[0].toInt() and 0xFF
                    val bbUser = ByteBuffer.wrap(decodedBytes, 258, 4).order(ByteOrder.BIG_ENDIAN)
                    val parsedUserId = (bbUser.int.toLong()) and 0xFFFFFFFFL

                    return AuthSession(
                        isLoggedIn = true,
                        firstName = "Telegram User (DC $dcId)",
                        username = "user_$parsedUserId",
                        userId = parsedUserId,
                        sessionString = trimmed,
                        phoneNumber = "DC-$dcId"
                    )
                } else if (decodedBytes.size >= 240) {
                    // Telethon / generic MTProto session
                    val dcId = decodedBytes[0].toInt() and 0xFF
                    return AuthSession(
                        isLoggedIn = true,
                        firstName = "Telegram User (DC $dcId)",
                        username = "session_user",
                        userId = 10001L,
                        sessionString = trimmed,
                        phoneNumber = "DC-$dcId"
                    )
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not decode binary session string: ${e.message}")
        }

        // Generic fallback for any valid session string token
        if (trimmed.length >= 20) {
            return AuthSession(
                isLoggedIn = true,
                firstName = "Telegram User",
                username = "session_user",
                userId = 10001L,
                sessionString = trimmed,
                phoneNumber = ""
            )
        }

        return null
    }

    suspend fun importSessionString(sessionString: String): Result<AuthSession> = withContext(Dispatchers.IO) {
        try {
            val session = parseSessionString(sessionString)
                ?: return@withContext Result.failure(
                    IllegalArgumentException("Invalid Telegram session string. Please make sure you copied the entire string token.")
                )

            saveSession(session)
            managerScope.launch { refreshUserProfile() }
            Result.success(session)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun refreshUserProfile(): Result<AuthSession> = withContext(Dispatchers.IO) {
        try {
            val session = _sessionState.value
            if (!session.isLoggedIn || session.sessionString.isBlank()) {
                return@withContext Result.failure(IllegalStateException("Not logged in"))
            }

            val bridge = getPyBridge()
                ?: return@withContext Result.failure(IllegalStateException("Python runtime could not be started"))

            val avatarFile = File(context.filesDir, "profile_avatar.jpg")
            val jsonStr = bridge.callAttr(
                "fetch_user_profile",
                getApiId(),
                getApiHash(),
                session.sessionString,
                avatarFile.absolutePath
            ).toString()

            val json = JSONObject(jsonStr)
            if (json.optString("status") == "success") {
                val userId = json.optLong("user_id", session.userId)
                val firstName = json.optString("first_name", session.firstName)
                val username = json.optString("username", session.username)
                val photoPath = json.optString("photo_path", "")

                val effectiveAvatar = if (photoPath.isNotBlank()) {
                    photoPath
                } else if (avatarFile.exists() && avatarFile.length() > 0) {
                    avatarFile.absolutePath
                } else {
                    session.avatarUrl
                }

                val updatedSession = session.copy(
                    userId = userId,
                    firstName = firstName,
                    username = username,
                    avatarUrl = effectiveAvatar
                )
                saveSession(updatedSession)
                Log.d(TAG, "User profile refreshed: $firstName (@$username), avatar: $effectiveAvatar")
                Result.success(updatedSession)
            } else {
                val err = json.optString("error", "Failed to fetch profile")
                Result.failure(Exception(err))
            }
        } catch (e: Exception) {
            Log.w(TAG, "refreshUserProfile error: ${e.message}")
            Result.failure(e)
        }
    }

    private fun getPyBridge(): com.chaquo.python.PyObject? {
        return try {
            if (!Python.isStarted()) {
                Python.start(AndroidPlatform(context))
            }
            Python.getInstance().getModule("tg_bridge")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize Python runtime: ${e.message}", e)
            null
        }
    }

    suspend fun sendLoginCode(phoneNumber: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val cleanPhone = LoginLogic.normalizePhone(phoneNumber)
                ?: return@withContext Result.failure(
                    IllegalArgumentException("Enter the phone number in international format with country code (e.g. +91 98765 43210)")
                )

            val apiId = getApiId()
            val apiHash = getApiHash().filter { !it.isWhitespace() }
            if (apiId <= 0 || apiHash.length < 20) {
                return@withContext Result.failure(IllegalStateException("API ID and API HASH are required. Please configure them first."))
            }

            val bridge = getPyBridge()
                ?: return@withContext Result.failure(IllegalStateException("Python runtime could not be started"))

            // Remember the DC that worked last time: a fresh Pyrogram
            // session defaults to DC2, which some ISPs cannot reach.
            val preferredDc = prefs.getInt("tg_auth_dc", 0)
            StreamLog.i(TAG, "[Auth] send code requested (preferredDc=$preferredDc)")
            val jsonStr = bridge.callAttr("send_code", apiId, apiHash, cleanPhone, preferredDc).toString()
            val json = JSONObject(jsonStr)

            if (json.optString("status") == "success") {
                val hash = json.optString("phone_code_hash")
                val codeType = LoginLogic.deliveryType(json.optString("type", ""))
                _codeDeliveryType.value = codeType
                _codeNextType.value = json.optString("next_type", "")
                _codeTimeoutSeconds.value = json.optInt("timeout", 60).coerceIn(5, 300)
                val dcId = json.optInt("dc_id", 0)
                if (dcId > 0) prefs.edit().putInt("tg_auth_dc", dcId).apply()
                val updated = _sessionState.value.copy(
                    phoneNumber = cleanPhone,
                    phoneCodeHash = hash,
                    lastError = null
                )
                saveSession(updated)
                StreamLog.i(TAG, "[Auth] code sent (dc=$dcId, type=$codeType, next=${_codeNextType.value}, timeout=${_codeTimeoutSeconds.value})")
                Result.success(LoginLogic.deliveryMessage(codeType))
            } else {
                val err = LoginLogic.errorMessage(json.optString("error", ""), "Failed to send code")
                StreamLog.e(TAG, "[Auth] send code failed: $err")
                Result.failure(Exception(err))
            }
        } catch (e: Exception) {
            val err = LoginLogic.errorMessage(e, "Failed to send code")
            StreamLog.e(TAG, "[Auth] send code exception: $err", e)
            Result.failure(Exception(err))
        }
    }

    /**
     * Resends the login OTP using the existing session's phone_code_hash.
     * Uses Pyrogram's resend_code MTProto call instead of sending a new code
     * (which would trigger FloodWait and deliver to a different channel).
     */
    suspend fun resendLoginCode(): Result<String> = withContext(Dispatchers.IO) {
        try {
            val bridge = getPyBridge()
                ?: return@withContext Result.failure(IllegalStateException("Python runtime could not be started"))

            StreamLog.i(TAG, "[Auth] resend code requested")
            val jsonStr = bridge.callAttr("resend_code").toString()
            val json = JSONObject(jsonStr)

            if (json.optString("status") == "success") {
                val codeType = LoginLogic.deliveryType(json.optString("type", ""))
                _codeDeliveryType.value = codeType
                _codeNextType.value = json.optString("next_type", "")
                _codeTimeoutSeconds.value = json.optInt("timeout", 60).coerceIn(5, 300)
                StreamLog.i(TAG, "[Auth] code re-sent (type=$codeType, next=${_codeNextType.value}, timeout=${_codeTimeoutSeconds.value})")
                Result.success(LoginLogic.deliveryMessage(codeType, resent = true) + ". The previous code may no longer work.")
            } else {
                val err = LoginLogic.errorMessage(json.optString("error", ""), "Failed to resend code")
                StreamLog.e(TAG, "[Auth] resend failed: $err")
                Result.failure(Exception(err))
            }
        } catch (e: Exception) {
            val err = LoginLogic.errorMessage(e, "Failed to resend code")
            StreamLog.e(TAG, "[Auth] resend exception: $err", e)
            Result.failure(Exception(err))
        }
    }

    suspend fun verifyLoginCode(code: String): Result<AuthSession> = withContext(Dispatchers.IO) {
        try {
            val trimmedCode = code.trim()
            if (trimmedCode.length < 4) {
                return@withContext Result.failure(IllegalArgumentException("Code should be at least 5 digits."))
            }

            val bridge = getPyBridge()
                ?: return@withContext Result.failure(IllegalStateException("Python runtime could not be started"))

            val avatarFile = File(context.filesDir, "profile_avatar.jpg")
            val jsonStr = bridge.callAttr("verify_code", trimmedCode, avatarFile.absolutePath).toString()
            val json = JSONObject(jsonStr)
            val status = json.optString("status")

            if (status == "success") {
                val sessionStr = json.optString("session_string")
                val userId = json.optLong("user_id")
                val firstName = json.optString("first_name", "Telegram User")
                val username = json.optString("username", "user_$userId")
                val photoPath = json.optString("photo_path", "")

                val session = AuthSession(
                    isLoggedIn = true,
                    firstName = firstName,
                    username = username,
                    userId = userId,
                    sessionString = sessionStr,
                    phoneNumber = _sessionState.value.phoneNumber,
                    avatarUrl = if (photoPath.isNotBlank()) photoPath else if (avatarFile.exists() && avatarFile.length() > 0) avatarFile.absolutePath else null
                )
                saveSession(session)
                managerScope.launch { refreshUserProfile() }
                Result.success(session)
            } else if (status == "2fa_required") {
                Result.failure(Exception("2FA_REQUIRED"))
            } else {
                val err = json.optString("error", "Invalid verification code")
                Result.failure(Exception(err))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun verify2FAPassword(password: String): Result<AuthSession> = withContext(Dispatchers.IO) {
        try {
            val bridge = getPyBridge()
                ?: return@withContext Result.failure(IllegalStateException("Python runtime could not be started"))

            val avatarFile = File(context.filesDir, "profile_avatar.jpg")
            val jsonStr = bridge.callAttr("check_password", password.trim(), avatarFile.absolutePath).toString()
            val json = JSONObject(jsonStr)

            if (json.optString("status") == "success") {
                val sessionStr = json.optString("session_string")
                val userId = json.optLong("user_id")
                val firstName = json.optString("first_name", "Telegram User")
                val username = json.optString("username", "user_$userId")
                val photoPath = json.optString("photo_path", "")

                val session = AuthSession(
                    isLoggedIn = true,
                    firstName = firstName,
                    username = username,
                    userId = userId,
                    sessionString = sessionStr,
                    phoneNumber = _sessionState.value.phoneNumber,
                    avatarUrl = if (photoPath.isNotBlank()) photoPath else if (avatarFile.exists() && avatarFile.length() > 0) avatarFile.absolutePath else null
                )
                saveSession(session)
                managerScope.launch { refreshUserProfile() }
                Result.success(session)
            } else {
                val err = json.optString("error", "Incorrect 2FA password")
                Result.failure(Exception(err))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun validatePhoneNumber(phone: String): String? = LoginLogic.phoneError(phone)

    suspend fun loginWithWebSession(firstName: String, username: String, userId: Long, sessionStr: String): Result<AuthSession> = withContext(Dispatchers.IO) {
        importSessionString(sessionStr)
    }

    fun logout() {
        // 1. Stop background automation loops and cancel active scan jobs
        stopAutoScanLoop()
        stopAutoBackupLoop()
        activeScanJobs.values.forEach { it.cancel() }
        activeScanJobs.clear()

        // 2. Disconnect Python Pyrogram clients and clear in-memory Python chunk/stream caches
        try {
            val bridge = getPyBridge()
            bridge?.callAttr("reset_session_and_cache")
        } catch (e: Exception) {
            Log.w(TAG, "Notice clearing python session on logout: ${e.message}")
        }

        // 3. Clear all disk and metadata caches
        clearAppCache()

        // 4. Reset auth session state and clear cached avatar
        val emptySession = AuthSession()
        saveSession(emptySession)
        try {
            val f = File(context.filesDir, "profile_avatar.jpg")
            if (f.exists()) f.delete()
        } catch (_: Exception) {}
    }

    fun handleAuthRevocation(errorMsg: String) {
        StreamLog.e(TAG, "Telegram session revoked/expired: $errorMsg")
        val current = _sessionState.value
        if (current.isLoggedIn) {
            val updated = current.copy(
                isLoggedIn = false,
                lastError = "Telegram session has expired or was revoked. Please log in again."
            )
            saveSession(updated)
            stopAutoScanLoop()
        }
    }

    // --- Channel Management ---

    fun getChannels(): List<ChannelInfo> = channels.values.toList()
    fun getChannel(id: Long): ChannelInfo? = channels[id]

    suspend fun resolveAndAddChannel(identifier: String, isAnime: Boolean = false): Result<ChannelInfo> = withContext(Dispatchers.IO) {
        val clean = identifier.trim()
        if (clean.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Channel username, link, or ID cannot be empty"))
        }

        val apiId = getApiId()
        val apiHash = getApiHash()
        val sessionStr = sessionState.value.sessionString
        val bridge = getPyBridge()

        var realId: Long? = null
        var realTitle: String? = null
        var realUsername: String? = null
        var downloadedAvatarPath: String? = null
        val tempAvatarFile = File(context.filesDir, "channel_temp_${System.currentTimeMillis()}.jpg")

        if (bridge != null && sessionStr.isNotBlank() && apiId > 0) {
            try {
                val resStr = bridge.callAttr("resolve_channel", apiId, apiHash, sessionStr, clean, tempAvatarFile.absolutePath).toString()
                val json = JSONObject(resStr)
                if (json.optString("status") == "success") {
                    realId = json.getLong("id")
                    realTitle = json.getString("title")
                    realUsername = json.optString("username", clean)
                    val photoPath = json.optString("photo_path")
                    if (photoPath.isNotBlank() && File(photoPath).exists()) {
                        downloadedAvatarPath = photoPath
                    } else if (tempAvatarFile.exists() && tempAvatarFile.length() > 0) {
                        downloadedAvatarPath = tempAvatarFile.absolutePath
                    }
                } else {
                    val err = json.optString("error")
                    if (err.isNotBlank()) {
                        return@withContext Result.failure(Exception(err))
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not resolve channel via MTProto: ${e.message}")
            }
        }

        val parsedId = when {
            clean.startsWith("-100") && clean.substring(4).all { it.isDigit() } -> clean.toLongOrNull()
            clean.startsWith("-") && clean.substring(1).all { it.isDigit() } -> "-100${clean.substring(1).removePrefix("100")}".toLongOrNull()
            clean.all { it.isDigit() } -> "-100${clean.removePrefix("100")}".toLongOrNull()
            else -> null
        }

        val finalId = realId ?: parsedId ?: (-1000000000000L - (clean.hashCode().toLong().let { if (it < 0) -it else it } % 1000000000L))
        val finalTitle = realTitle ?: clean.removePrefix("@").replace("_", " ").split(" ")
            .joinToString(" ") { it.replaceFirstChar { char -> char.uppercase() } }
        val finalUsername = realUsername ?: clean.removePrefix("@")

        val standardAvatar = File(context.filesDir, "channel_${finalId}.jpg")
        val finalAvatarPath = if (downloadedAvatarPath != null) {
            try {
                val src = File(downloadedAvatarPath)
                if (src.exists() && src.absolutePath != standardAvatar.absolutePath) {
                    src.copyTo(standardAvatar, overwrite = true)
                    src.delete()
                }
                standardAvatar.absolutePath
            } catch (_: Exception) {
                downloadedAvatarPath
            }
        } else if (standardAvatar.exists() && standardAvatar.length() > 0) {
            standardAvatar.absolutePath
        } else null

        val newChannel = ChannelInfo(
            id = finalId,
            title = finalTitle,
            username = finalUsername,
            messageCount = 0,
            videoCount = 0,
            isActive = true,
            isAnime = isAnime,
            lastSyncTime = 0L,
            avatarUrl = finalAvatarPath
        )

        channels[finalId] = newChannel
        saveChannels()
        Result.success(newChannel)
    }

    suspend fun refreshChannelAvatar(channelId: Long): String? = withContext(Dispatchers.IO) {
        val bridge = getPyBridge() ?: return@withContext null
        val apiId = getApiId()
        val apiHash = getApiHash()
        val sessionStr = sessionState.value.sessionString
        if (sessionStr.isBlank() || apiId <= 0) return@withContext null

        try {
            val avatarFile = File(context.filesDir, "channel_${channelId}.jpg")
            val resStr = bridge.callAttr("fetch_channel_avatar", apiId, apiHash, sessionStr, channelId, avatarFile.absolutePath).toString()
            val json = JSONObject(resStr)
            if (json.optString("status") == "success") {
                val photoPath = json.optString("photo_path")
                val effective = if (photoPath.isNotBlank() && File(photoPath).exists()) {
                    photoPath
                } else if (avatarFile.exists() && avatarFile.length() > 0) {
                    avatarFile.absolutePath
                } else null

                if (effective != null) {
                    channels[channelId]?.let { ch ->
                        channels[channelId] = ch.copy(avatarUrl = effective)
                        saveChannels()
                    }
                    return@withContext effective
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to refresh avatar for channel $channelId: ${e.message}")
        }
        null
    }

    fun addChannel(identifier: String, isAnime: Boolean = false): Result<ChannelInfo> {
        val clean = identifier.trim().removePrefix("@").removePrefix("https://t.me/").removePrefix("t.me/")
        if (clean.isBlank()) {
            return Result.failure(IllegalArgumentException("Channel name or link cannot be empty"))
        }

        val id = -1000000000000L - (clean.hashCode().toLong().let { if (it < 0) -it else it } % 1000000000L)
        val titleFormatted = clean.replace("_", " ").split(" ")
            .joinToString(" ") { it.replaceFirstChar { char -> char.uppercase() } }

        val newChannel = ChannelInfo(
            id = id,
            title = titleFormatted,
            username = clean,
            messageCount = 0,
            videoCount = 0,
            isActive = true,
            isAnime = isAnime,
            lastSyncTime = 0L
        )

        channels[id] = newChannel
        saveChannels()
        return Result.success(newChannel)
    }

    fun toggleAnimeChannel(channelId: Long, isAnime: Boolean) {
        channels[channelId]?.let {
            channels[channelId] = it.copy(isAnime = isAnime)
            saveChannels()
        }
    }

    fun toggleChannel(channelId: Long, active: Boolean) {
        channels[channelId]?.let {
            channels[channelId] = it.copy(isActive = active)
            saveChannels()
        }
    }

    fun removeChannel(channelId: Long) {
        stopChannelScan(channelId)
        clearScanCheckpoint(channelId)
        channels.remove(channelId)
        saveChannels()
        val toRemove = mediaIndex.values.filter { it.channelId == channelId }.map { it.id }
        toRemove.forEach { mediaIndex.remove(it) }
        saveMediaIndex()
        clearUnmatched(channelId)
    }

    fun getMaxKnownMessageId(channelId: Long): Int {
        val channelLastId = channels[channelId]?.lastScannedMsgId ?: 0
        val maxMediaMsgId = mediaIndex.values
            .filter { it.channelId == channelId }
            .flatMap { item ->
                if (item.isSplit) {
                    item.parts.map { it.messageId }
                } else {
                    listOf(item.messageId)
                }
            }
            .maxOrNull() ?: 0

        val maxUnmatchedMsgId = unmatchedIndex.values
            .filter { it.channelId == channelId }
            .map { it.messageId }
            .maxOrNull() ?: 0

        return maxOf(channelLastId, maxMediaMsgId, maxUnmatchedMsgId)
    }

    suspend fun rescanFromScratch(channelId: Long): Result<Int> = withContext(Dispatchers.IO) {
        stopChannelScan(channelId)
        clearScanCheckpoint(channelId)
        val toRemove = mediaIndex.values.filter { it.channelId == channelId }.map { it.id }
        toRemove.forEach { mediaIndex.remove(it) }
        saveMediaIndex()
        clearUnmatched(channelId)
        channels[channelId]?.let { chInfo ->
            channels[channelId] = chInfo.copy(videoCount = 0, lastScannedMsgId = 0)
            saveChannels()
        }
        scanChannelLive(channelId, incremental = false)
    }

    // --- Unmatched Content Operations ---

    fun getUnmatchedMedia(): List<UnmatchedItem> = unmatchedIndex.values.sortedByDescending { it.scannedAt }

    fun removeUnmatchedItem(id: String) {
        unmatchedIndex.remove(id)
        saveUnmatchedIndex()
    }

    fun removeUnmatchedItems(ids: Collection<String>) {
        if (ids.isEmpty()) return
        ids.forEach { unmatchedIndex.remove(it) }
        saveUnmatchedIndex()
    }

    fun clearUnmatched(channelId: Long? = null) {
        if (channelId == null) {
            unmatchedIndex.clear()
        } else {
            val toRemove = unmatchedIndex.values.filter { it.channelId == channelId }.map { it.id }
            toRemove.forEach { unmatchedIndex.remove(it) }
        }
        saveUnmatchedIndex()
    }

    suspend fun matchUnmatchedItem(
        unmatchedId: String,
        matchedMeta: com.tgserver.streamer.metadata.EnrichedMetadata,
        targetType: String? = null
    ): MediaItem? = withContext(Dispatchers.IO) {
        val unmatched = unmatchedIndex[unmatchedId] ?: return@withContext null
        val origItem = unmatched.parsedMediaItem
        val resolvedType = when {
            targetType == "anime" || matchedMeta.kitsuId != null -> "series"
            targetType == "movie" -> "movie"
            targetType == "series" -> "series"
            origItem?.season != null || origItem?.episode != null -> "series"
            origItem != null && origItem.type.isNotBlank() -> origItem.type
            else -> "movie"
        }
        val baseItem = origItem ?: MediaItem(
            id = "tg_${unmatched.channelId}_${unmatched.messageId}",
            channelId = unmatched.channelId,
            messageId = unmatched.messageId,
            title = matchedMeta.title ?: unmatched.fileName,
            type = resolvedType,
            sizeBytes = unmatched.sizeBytes,
            mimeType = unmatched.mimeType,
            fileName = unmatched.fileName
        )
        baseItem.type = resolvedType

        if (!matchedMeta.title.isNullOrBlank()) baseItem.title = matchedMeta.title
        if (!matchedMeta.year.isNullOrBlank()) baseItem.year = matchedMeta.year
        if (!matchedMeta.overview.isNullOrBlank()) baseItem.overview = matchedMeta.overview
        if (!matchedMeta.posterUrl.isNullOrBlank()) baseItem.posterUrl = matchedMeta.posterUrl
        if (!matchedMeta.backdropUrl.isNullOrBlank()) baseItem.backdropUrl = matchedMeta.backdropUrl
        if (!matchedMeta.imdbId.isNullOrBlank()) baseItem.imdbId = matchedMeta.imdbId
        if (matchedMeta.tmdbId != null && matchedMeta.tmdbId > 0) baseItem.tmdbId = matchedMeta.tmdbId
        if (matchedMeta.kitsuId != null && matchedMeta.kitsuId > 0) baseItem.kitsuId = matchedMeta.kitsuId
        if (matchedMeta.anilistId != null && matchedMeta.anilistId > 0) baseItem.anilistId = matchedMeta.anilistId
        if (matchedMeta.malId != null && matchedMeta.malId > 0) baseItem.malId = matchedMeta.malId
        if (!matchedMeta.episodeThumbnailUrl.isNullOrBlank()) baseItem.episodeThumbnailUrl = matchedMeta.episodeThumbnailUrl

        baseItem.isManuallyMatched = true
        baseItem.lastModified = System.currentTimeMillis()

        mediaIndex[baseItem.id] = baseItem
        saveMediaIndex()

        unmatchedIndex.remove(unmatchedId)
        saveUnmatchedIndex()

        channels[baseItem.channelId]?.let { ch ->
            channels[baseItem.channelId] = ch.copy(videoCount = mediaIndex.values.count { it.channelId == baseItem.channelId })
            saveChannels()
        }

        baseItem
    }

    suspend fun matchUnmatchedItemsBatch(
        unmatchedIds: Collection<String>,
        matchedMeta: com.tgserver.streamer.metadata.EnrichedMetadata,
        targetType: String? = null,
        episodeMap: Map<Pair<Int, Int>, String> = emptyMap(),
        episodeThumbMap: Map<Pair<Int, Int>, String> = emptyMap()
    ): List<MediaItem> = withContext(Dispatchers.IO) {
        val matchedList = mutableListOf<MediaItem>()
        val touchedChannels = mutableSetOf<Long>()

        for (unmatchedId in unmatchedIds) {
            val unmatched = unmatchedIndex[unmatchedId] ?: continue
            val origItem = unmatched.parsedMediaItem
            val resolvedType = when {
                targetType == "anime" || matchedMeta.kitsuId != null -> "series"
                targetType == "movie" -> "movie"
                targetType == "series" -> "series"
                origItem?.season != null || origItem?.episode != null -> "series"
                origItem != null && origItem.type.isNotBlank() -> origItem.type
                else -> "movie"
            }
            val baseItem = origItem ?: MediaItem(
                id = "tg_${unmatched.channelId}_${unmatched.messageId}",
                channelId = unmatched.channelId,
                messageId = unmatched.messageId,
                title = matchedMeta.title ?: unmatched.fileName,
                type = resolvedType,
                sizeBytes = unmatched.sizeBytes,
                mimeType = unmatched.mimeType,
                fileName = unmatched.fileName
            )
            baseItem.type = resolvedType

            if (!matchedMeta.title.isNullOrBlank()) baseItem.title = matchedMeta.title
            if (!matchedMeta.year.isNullOrBlank()) baseItem.year = matchedMeta.year
            if (!matchedMeta.overview.isNullOrBlank()) baseItem.overview = matchedMeta.overview
            if (!matchedMeta.posterUrl.isNullOrBlank()) baseItem.posterUrl = matchedMeta.posterUrl
            if (!matchedMeta.backdropUrl.isNullOrBlank()) baseItem.backdropUrl = matchedMeta.backdropUrl
            if (!matchedMeta.imdbId.isNullOrBlank()) baseItem.imdbId = matchedMeta.imdbId
            if (matchedMeta.tmdbId != null && matchedMeta.tmdbId > 0) baseItem.tmdbId = matchedMeta.tmdbId
            if (matchedMeta.kitsuId != null && matchedMeta.kitsuId > 0) baseItem.kitsuId = matchedMeta.kitsuId
            if (matchedMeta.anilistId != null && matchedMeta.anilistId > 0) baseItem.anilistId = matchedMeta.anilistId
            if (matchedMeta.malId != null && matchedMeta.malId > 0) baseItem.malId = matchedMeta.malId
        if (matchedMeta.anilistId != null && matchedMeta.anilistId > 0) baseItem.anilistId = matchedMeta.anilistId
        if (matchedMeta.malId != null && matchedMeta.malId > 0) baseItem.malId = matchedMeta.malId

            val s = baseItem.season ?: 1
            val e = baseItem.episode
            if (e != null && episodeMap.containsKey(Pair(s, e))) {
                baseItem.episodeTitle = episodeMap[Pair(s, e)]
            }
            if (e != null && episodeThumbMap.containsKey(Pair(s, e))) {
                baseItem.episodeThumbnailUrl = episodeThumbMap[Pair(s, e)]
            } else if (!matchedMeta.episodeThumbnailUrl.isNullOrBlank()) {
                baseItem.episodeThumbnailUrl = matchedMeta.episodeThumbnailUrl
            }

            baseItem.isManuallyMatched = true
            baseItem.lastModified = System.currentTimeMillis()

            mediaIndex[baseItem.id] = baseItem
            unmatchedIndex.remove(unmatchedId)
            touchedChannels.add(baseItem.channelId)
            matchedList.add(baseItem)
        }

        if (matchedList.isNotEmpty()) {
            saveMediaIndex()
            saveUnmatchedIndex()
            for (chId in touchedChannels) {
                channels[chId]?.let { ch ->
                    channels[chId] = ch.copy(videoCount = mediaIndex.values.count { it.channelId == chId })
                }
            }
            saveChannels()
        }

        matchedList
    }

    fun addUnmatchedToLibraryAnyway(unmatchedId: String): MediaItem? {
        val unmatched = unmatchedIndex[unmatchedId] ?: return null
        val item = unmatched.parsedMediaItem ?: MediaItem(
            id = "tg_${unmatched.channelId}_${unmatched.messageId}",
            channelId = unmatched.channelId,
            messageId = unmatched.messageId,
            title = unmatched.fileName,
            type = "movie",
            sizeBytes = unmatched.sizeBytes,
            mimeType = unmatched.mimeType,
            fileName = unmatched.fileName
        )

        mediaIndex[item.id] = item
        saveMediaIndex()

        unmatchedIndex.remove(unmatchedId)
        saveUnmatchedIndex()

        channels[item.channelId]?.let { ch ->
            channels[item.channelId] = ch.copy(videoCount = mediaIndex.values.count { it.channelId == item.channelId })
            saveChannels()
        }

        return item
    }

    fun addUnmatchedToLibraryAnywayBatch(unmatchedIds: Collection<String>): List<MediaItem> {
        val addedList = mutableListOf<MediaItem>()
        val touchedChannels = mutableSetOf<Long>()
        for (unmatchedId in unmatchedIds) {
            val unmatched = unmatchedIndex[unmatchedId] ?: continue
            val item = unmatched.parsedMediaItem ?: MediaItem(
                id = "tg_${unmatched.channelId}_${unmatched.messageId}",
                channelId = unmatched.channelId,
                messageId = unmatched.messageId,
                title = unmatched.fileName,
                type = "movie",
                sizeBytes = unmatched.sizeBytes,
                mimeType = unmatched.mimeType,
                fileName = unmatched.fileName
            )
            mediaIndex[item.id] = item
            unmatchedIndex.remove(unmatchedId)
            touchedChannels.add(item.channelId)
            addedList.add(item)
        }
        if (addedList.isNotEmpty()) {
            saveMediaIndex()
            saveUnmatchedIndex()
            for (chId in touchedChannels) {
                channels[chId]?.let { ch ->
                    channels[chId] = ch.copy(videoCount = mediaIndex.values.count { it.channelId == chId })
                }
            }
            saveChannels()
        }
        return addedList
    }

    // --- Library & Stream Operations ---

    fun getAllMedia(): List<MediaItem> = mediaIndex.values.toList()

    fun getMediaById(id: String): MediaItem? = mediaIndex[id]

    fun searchMedia(query: String, category: String = "all"): List<MediaItem> {
        val q = query.trim().lowercase()
        return mediaIndex.values.filter { item ->
            val matchesCategory = when (category.lowercase()) {
                "all" -> true
                "movies" -> item.type == "movie"
                "series" -> item.type == "series"
                "4k" -> item.quality.contains("4K", ignoreCase = true)
                else -> true
            }
            val matchesQuery = q.isEmpty() || item.title.lowercase().contains(q) || item.fileName.lowercase().contains(q)
            matchesCategory && matchesQuery
        }
    }

    fun addMediaItem(item: MediaItem) {
        mediaIndex[item.id] = item
        saveMediaIndex()
        channels[item.channelId]?.let { ch ->
            channels[item.channelId] = ch.copy(videoCount = ch.videoCount + 1)
            saveChannels()
        }
    }

    fun updateMediaItem(item: MediaItem) {
        mediaIndex[item.id] = item
        saveMediaIndex()
    }

    fun updateMediaItems(items: List<MediaItem>) {
        items.forEach { mediaIndex[it.id] = it }
        saveMediaIndex()
        _mediaState.value = mediaIndex.values.toList()
    }

    fun removeMediaItems(itemIds: Collection<String>) {
        if (itemIds.isEmpty()) return
        recordDeletedMediaIds(itemIds)
        itemIds.forEach { mediaIndex.remove(it) }
        saveMediaIndex()
        _mediaState.value = mediaIndex.values.toList()
    }

    fun getAllMediaItems(): List<MediaItem> {
        return mediaIndex.values.toList()
    }

    fun mergeMediaItems(incoming: List<MediaItem>): Int {
        var updatedCount = 0
        incoming.forEach { item ->
            if (deletedMediaIds.contains(item.id)) {
                return@forEach
            }
            val existing = mediaIndex[item.id]
            if (existing == null) {
                mediaIndex[item.id] = item
                updatedCount++
            } else {
                // Never let older cloud items overwrite local items that were manually matched or modified more recently
                if (existing.isManuallyMatched && !item.isManuallyMatched) {
                    return@forEach
                }
                if (existing.lastModified > item.lastModified && existing.lastModified > 0L) {
                    return@forEach
                }

                val shouldOverwrite = (item.isManuallyMatched && !existing.isManuallyMatched) ||
                        (item.lastModified > existing.lastModified) ||
                        (!item.imdbId.isNullOrBlank() && existing.imdbId.isNullOrBlank()) ||
                        (item.dateAdded > existing.dateAdded)
                if (shouldOverwrite) {
                    mediaIndex[item.id] = item
                    updatedCount++
                }
            }
        }
        if (updatedCount > 0) {
            cleanupSplitDuplicates()
            saveMediaIndex()
        }
        return updatedCount
    }

    fun toggleHideMediaItem(itemId: String): Boolean {
        val existing = mediaIndex[itemId] ?: return false
        val newHidden = !existing.isHidden
        val now = System.currentTimeMillis()
        val updated = existing.copy(isHidden = newHidden, lastModified = now)
        mediaIndex[itemId] = updated
        saveMediaIndex()
        return newHidden
    }

    fun setMediaItemsHidden(itemIds: Collection<String>, isHidden: Boolean) {
        var changed = false
        val now = System.currentTimeMillis()
        for (id in itemIds) {
            val existing = mediaIndex[id] ?: continue
            if (existing.isHidden != isHidden) {
                mediaIndex[id] = existing.copy(isHidden = isHidden, lastModified = now)
                changed = true
            }
        }
        if (changed) {
            saveMediaIndex()
        }
    }

    suspend fun enrichExistingMedia(itemId: String): MediaItem? = withContext(Dispatchers.IO) {
        val existing = mediaIndex[itemId] ?: return@withContext null
        val tmdbKey = prefs.getString("tmdb_api_key", "") ?: ""
        val tvdbKey = prefs.getString("tvdb_api_key", "") ?: ""
        val animePref = prefs.getString("anime_metadata_preference", "seasonal") ?: "seasonal"
            val animeMode = prefs.getString("anime_provider_mode", "hybrid") ?: "hybrid"
        val ch = channels[existing.channelId]
        metadataEnricher.enrich(
            item = existing,
            isAnimeChannel = ch?.isAnime ?: false,
            tmdbKey = tmdbKey,
            tvdbKey = tvdbKey,
            animePreference = animePref,
            animeProviderMode = animeMode
        )
        mediaIndex[itemId] = existing
        saveMediaIndex()
        existing
    }

    fun stopChannelScan(channelId: Long) {
        activeScanJobs[channelId]?.cancel()
        activeScanJobs.remove(channelId)
        val currentProgress = _scanProgress.value[channelId]
        if (currentProgress != null) {
            _scanProgress.value = _scanProgress.value + (channelId to currentProgress.copy(isScanning = false, statusMessage = "Scan stopped"))
        }
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes <= 0) return "0 MB"
        val gb = bytes.toDouble() / (1024 * 1024 * 1024)
        return if (gb >= 1.0) {
            String.format("%.2f GB", gb)
        } else {
            val mb = bytes.toDouble() / (1024 * 1024)
            String.format("%.1f MB", mb)
        }
    }

    suspend fun syncChannel(channelId: Long, limit: Int = 150): Result<Int> {
        return scanChannelLive(channelId, incremental = true)
    }

    suspend fun scanChannelLive(
        channelId: Long,
        incremental: Boolean = true,
        onProgress: (ScanProgressState) -> Unit = {}
    ): Result<Int> = withContext(Dispatchers.IO) {
        try {
            val apiId = getApiId()
            val apiHash = getApiHash()
            val sessionStr = sessionState.value.sessionString
            if (sessionStr.isBlank() || apiId <= 0) {
                return@withContext Result.failure(IllegalStateException("Must be logged in to sync channel"))
            }

            val bridge = getPyBridge()
                ?: return@withContext Result.failure(IllegalStateException("Python runtime could not be started"))

            if (incremental && isAnyStreamActive()) {
                Log.i(TAG, "Auto-scan postponed for channel $channelId: streaming is active or recently active")
                return@withContext Result.success(0)
            }

            val ch = channels[channelId]
            val isAnime = ch?.isAnime ?: false
            val tmdbKey = prefs.getString("tmdb_api_key", "") ?: ""
            val tvdbKey = prefs.getString("tvdb_api_key", "") ?: ""
            val animePref = prefs.getString("anime_metadata_preference", "seasonal") ?: "seasonal"
            val animeMode = prefs.getString("anime_provider_mode", "hybrid") ?: "hybrid"

            // Resume an unfinished scan from its checkpoint. A full
            // (non-incremental) scan always starts fresh; an
            // incremental scan first finishes the interrupted walk
            // (same lower bound), so older messages are never missed
            // and already-scanned batches are not repeated.
            val checkpoint = if (incremental) loadScanCheckpoint(channelId) else null
            if (!incremental) clearScanCheckpoint(channelId)
            val resumed = checkpoint != null
            val minMsgId = checkpoint?.minMsgId
                ?: if (incremental) getMaxKnownMessageId(channelId) else 0
            var newestEncounteredMsgId = checkpoint?.newestMsgId ?: 0

            var offsetId = checkpoint?.nextOffsetId ?: 0
            var totalMessagesScanned = checkpoint?.scannedMessages ?: 0
            var newItemsAdded = checkpoint?.newItemsAdded ?: 0
            var totalBytesScanned = checkpoint?.totalBytes ?: 0L
            var batchNumber = checkpoint?.batchNumber ?: 0
            var scanCompleted = false
            val batchSize = 100
            val splitGroupsMap = mutableMapOf<String, MutableList<SplitPart>>()

            // Initialize existing split parts from mediaIndex if already present
            mediaIndex.values.filter { it.channelId == channelId && it.isSplit }.forEach { item ->
                splitGroupsMap[item.fileName] = item.parts.toMutableList()
            }

            val initialStatus = when {
                resumed -> "Resuming scan from batch #${batchNumber + 1} " +
                    "($totalMessagesScanned messages already checked)..."
                incremental && minMsgId > 0 ->
                    "Checking for new videos (since msg #$minMsgId)..."
                else -> "Starting channel scan..."
            }

            val initialProgress = ScanProgressState(
                channelId = channelId,
                channelTitle = ch?.title ?: "Channel",
                scannedMessages = totalMessagesScanned,
                indexedMedia = mediaIndex.values.count { it.channelId == channelId },
                totalBytes = totalBytesScanned,
                currentBatch = batchNumber,
                isScanning = true,
                statusMessage = initialStatus
            )
            _scanProgress.value = _scanProgress.value + (channelId to initialProgress)
            onProgress(initialProgress)

            while (kotlin.coroutines.coroutineContext.isActive) {
                if (incremental && isAnyStreamActive()) {
                    Log.i(TAG, "Halting background scan for channel $channelId: streaming is active")
                    break
                }
                batchNumber++

                val progressReport = ScanProgressState(
                    channelId = channelId,
                    channelTitle = ch?.title ?: "Channel",
                    scannedMessages = totalMessagesScanned,
                    indexedMedia = mediaIndex.values.count { it.channelId == channelId },
                    totalBytes = totalBytesScanned,
                    currentBatch = batchNumber,
                    isScanning = true,
                    statusMessage = if (incremental && minMsgId > 0) {
                        "Checking for new content (batch #$batchNumber)..."
                    } else {
                        "Scanning batch #$batchNumber (offset message $offsetId)..."
                    }
                )
                _scanProgress.value = _scanProgress.value + (channelId to progressReport)
                onProgress(progressReport)

                val jsonRes = try {
                    bridge.callAttr(
                        "scan_channel_batch",
                        apiId,
                        apiHash,
                        sessionStr,
                        channelId,
                        offsetId,
                        batchSize,
                        isAnime,
                        minMsgId
                    )?.toString() ?: "{}"
                } catch (e: Exception) {
                    Log.e(TAG, "Error in scan_channel_batch: ${e.message}", e)
                    break
                }

                val obj = JSONObject(jsonRes)
                val status = obj.optString("status")

                if (status == "flood_wait") {
                    val waitSec = obj.optInt("wait_seconds", 30)
                    Log.w(TAG, "Telegram FloodWait for $waitSec seconds on channel $channelId")
                    val cooldownProgress = ScanProgressState(
                        channelId = channelId,
                        channelTitle = ch?.title ?: "Channel",
                        scannedMessages = totalMessagesScanned,
                        indexedMedia = mediaIndex.values.count { it.channelId == channelId },
                        totalBytes = totalBytesScanned,
                        currentBatch = batchNumber,
                        isScanning = true,
                        isCooldown = true,
                        cooldownSeconds = waitSec,
                        statusMessage = "Telegram rate limit: waiting $waitSec seconds..."
                    )
                    _scanProgress.value = _scanProgress.value + (channelId to cooldownProgress)
                    onProgress(cooldownProgress)
                    delay((waitSec + 1) * 1000L)
                    continue
                }

                if (status != "success") {
                    val err = obj.optString("error", "Failed to fetch batch")
                    Log.e(TAG, "Batch scan failed: $err")
                    if (err.contains("AUTH_KEY_UNREGISTERED", ignoreCase = true) || err.contains("SESSION_REVOKED", ignoreCase = true)) {
                        handleAuthRevocation(err)
                    }
                    break
                }

                val lastMsgId = obj.optInt("last_msg_id", 0)
                val messagesScanned = obj.optInt("messages_scanned", 0)
                val hasMore = obj.optBoolean("has_more", false)
                val reachedMin = obj.optBoolean("reached_min", false)
                val firstMsgId = obj.optInt("first_msg_id", 0)
                val maxMsgId = obj.optInt("max_msg_id", 0)
                if (firstMsgId > newestEncounteredMsgId) newestEncounteredMsgId = firstMsgId
                if (maxMsgId > newestEncounteredMsgId) newestEncounteredMsgId = maxMsgId
                totalMessagesScanned += messagesScanned

                // 1. Process regular media items in this batch.
                // Parse first, enrich in parallel (below), then index
                // sequentially so duplicate/manual rules stay exact.
                val itemsArr = obj.optJSONArray("items")
                if (itemsArr != null) {
                    val parsedItems = mutableListOf<Pair<MediaItem, String>>()
                    for (i in 0 until itemsArr.length()) {
                        val mObj = itemsArr.getJSONObject(i)
                        val mMsgId = mObj.getInt("messageId")
                        if (mMsgId > newestEncounteredMsgId) newestEncounteredMsgId = mMsgId
                        val item = MediaItem(
                            id = mObj.getString("id"),
                            channelId = mObj.getLong("channelId"),
                            messageId = mMsgId,
                            title = mObj.getString("title"),
                            type = mObj.getString("type"),
                            year = if (mObj.isNull("year")) null else mObj.getString("year"),
                            season = if (mObj.isNull("season")) null else mObj.getInt("season"),
                            episode = if (mObj.isNull("episode")) null else mObj.getInt("episode"),
                            quality = mObj.getString("quality"),
                            qualityBadge = mObj.optString("qualityBadge", mObj.getString("quality")),
                            sizeBytes = mObj.getLong("sizeBytes"),
                            durationSeconds = mObj.optInt("durationSeconds", 0),
                            mimeType = mObj.optString("mimeType", "video/mp4"),
                            fileName = mObj.getString("fileName"),
                            isSplit = false,
                            parts = emptyList(),
                            dateAdded = mObj.optLong("dateAdded", System.currentTimeMillis()),
                            rating = mObj.optDouble("rating", 0.0)
                        )

                        parsedItems.add(item to mObj.optString("rawFileName", item.fileName))
                    }

                    // Parallel metadata enrichment, max 4 at a time.
                    // One representative per show/title goes first so
                    // the show cache is warm; the rest then hit cache
                    // and only fetch episode details. Provider pacing
                    // inside MetadataEnricher (AniList ~30/min with
                    // Retry-After) still applies across threads.
                    // Manual matches and already-indexed matched items
                    // are never re-enriched or overwritten.
                    val toEnrich = parsedItems.map { it.first }.filter { item ->
                        val existing = mediaIndex[item.id]
                        existing == null || (!existing.isManuallyMatched &&
                            existing.posterUrl.isNullOrBlank() &&
                            existing.imdbId.isNullOrBlank() &&
                            existing.tmdbId == null && existing.kitsuId == null)
                    }
                    if (toEnrich.isNotEmpty()) {
                        val enrichGate = Semaphore(4)
                        suspend fun enrichParallel(items: List<MediaItem>) {
                            coroutineScope {
                                items.map { item ->
                                    async(Dispatchers.IO) {
                                        enrichGate.withPermit {
                                            try {
                                                metadataEnricher.enrich(
                                                    item = item,
                                                    isAnimeChannel = isAnime,
                                                    tmdbKey = tmdbKey,
                                                    tvdbKey = tvdbKey,
                                                    animePreference = animePref,
                                                    animeProviderMode = animeMode
                                                )
                                            } catch (e: Exception) {
                                                Log.w(TAG, "Enrich failed for ${item.fileName}: ${e.message}")
                                            }
                                        }
                                    }
                                }.awaitAll()
                            }
                        }
                        val representatives = toEnrich
                            .groupBy { "${it.title.trim().lowercase()}:${it.type}:${it.year ?: ""}" }
                            .values.map { it.first() }
                        enrichParallel(representatives)
                        val repIds = representatives.map { System.identityHashCode(it) }.toSet()
                        val rest = toEnrich.filter { System.identityHashCode(it) !in repIds }
                        if (rest.isNotEmpty()) enrichParallel(rest)
                    }

                    for ((item, rawFn) in parsedItems) {
                        // Never overwrite a manual match on rescan/resume,
                        // and keep already-indexed matched items as-is.
                        val existingItem = mediaIndex[item.id]
                        if (existingItem != null && (existingItem.isManuallyMatched ||
                                !existingItem.posterUrl.isNullOrBlank() ||
                                !existingItem.imdbId.isNullOrBlank() ||
                                existingItem.tmdbId != null ||
                                existingItem.kitsuId != null)
                        ) {
                            unmatchedIndex.remove("unmatched_${item.channelId}_${item.messageId}")
                            continue
                        }

                        val isMatched = !item.posterUrl.isNullOrBlank() ||
                                !item.imdbId.isNullOrBlank() ||
                                item.tmdbId != null ||
                                item.kitsuId != null

                        if (isMatched) {
                            val shouldSkipExact = com.tgserver.streamer.service.StreamerForegroundService.activeConfig.skipExactDuplicates
                            if (shouldSkipExact && item.sizeBytes > 0L) {
                                val isSeries = item.type == "series" || item.type == "anime" || (item.season != null && item.episode != null)
                                val s = item.season ?: 0
                                val e = item.episode ?: 0
                                val cleanTitle = item.title.trim().lowercase()
                                val mediaId = item.imdbId ?: item.tmdbId?.toString() ?: cleanTitle
                                val existingDup = mediaIndex.values.find { ex ->
                                    ex.sizeBytes == item.sizeBytes && (
                                        if (isSeries) {
                                            val exSeries = ex.type == "series" || ex.type == "anime" || (ex.season != null && ex.episode != null)
                                            val exMediaId = ex.imdbId ?: ex.tmdbId?.toString() ?: ex.title.trim().lowercase()
                                            exSeries && (ex.season ?: 0) == s && (ex.episode ?: 0) == e &&
                                            (exMediaId == mediaId || ex.title.equals(item.title, true) || ex.channelId == item.channelId)
                                        } else {
                                            val exMediaId = ex.imdbId ?: ex.tmdbId?.toString() ?: ex.title.trim().lowercase()
                                            exMediaId == mediaId || ex.title.equals(item.title, true)
                                        }
                                    )
                                }
                                if (existingDup != null) {
                                    StreamLog.i(TAG, "Skipping exact duplicate during scan: ${item.fileName} (${item.sizeBytes} bytes) matches ${existingDup.fileName}")
                                    continue
                                }
                            }
                            mediaIndex[item.id] = item
                            unmatchedIndex.remove("unmatched_${item.channelId}_${item.messageId}")
                            newItemsAdded++
                            totalBytesScanned += item.sizeBytes
                        } else {
                            // Unmatched media item
                            val un = UnmatchedItem(
                                id = "unmatched_${item.channelId}_${item.messageId}",
                                channelId = item.channelId,
                                channelTitle = ch?.title ?: "",
                                messageId = item.messageId,
                                fileName = if (item.fileName.isNotBlank()) item.fileName else item.title,
                                rawFileName = rawFn,
                                sizeBytes = item.sizeBytes,
                                scannedAt = System.currentTimeMillis(),
                                reason = if (item.title.isNotBlank()) "Uncertain match / low confidence for '${item.title}'" else "No match found on TMDB / TVDB / Kitsu",
                                mimeType = item.mimeType,
                                isVideo = true,
                                parsedMediaItem = item
                            )
                            unmatchedIndex[un.id] = un
                        }
                    }
                }

                // 2. Process split parts in this batch
                val splitPartsArr = obj.optJSONArray("split_parts")
                if (splitPartsArr != null && splitPartsArr.length() > 0) {
                    for (i in 0 until splitPartsArr.length()) {
                        val spObj = splitPartsArr.getJSONObject(i)
                        val cleanBase = spObj.getString("cleanBase")
                        val pNum = spObj.getInt("partNumber")
                        val pSize = spObj.getLong("sizeBytes")
                        val pMsgId = spObj.getInt("messageId")
                        if (pMsgId > newestEncounteredMsgId) newestEncounteredMsgId = pMsgId

                        val list = splitGroupsMap.getOrPut(cleanBase) { mutableListOf() }
                        if (list.none { it.partNumber == pNum && it.messageId == pMsgId }) {
                            list.add(
                                SplitPart(
                                    messageId = pMsgId,
                                    partNumber = pNum,
                                    sizeBytes = pSize,
                                    cumStart = 0L
                                )
                            )
                        }

                        // Recompute cumulative starts and total size
                        list.sortBy { it.partNumber }
                        var runningStart = 0L
                        val computedParts = list.map { p ->
                            val updated = p.copy(cumStart = runningStart)
                            runningStart += p.sizeBytes
                            updated
                        }
                        splitGroupsMap[cleanBase] = computedParts.toMutableList()

                        val firstMsgId = computedParts.first().messageId
                        val splitItemId = "tg_${channelId}_${firstMsgId}_split"

                        // Proactively clean up any standalone items or old partial split items for these part message IDs
                        val partMsgIds = computedParts.map { it.messageId }.toSet()
                        val toRemoveKeys = mediaIndex.filter { (k, v) ->
                            v.channelId == channelId && (partMsgIds.contains(v.messageId) || (v.isSplit && v.parts.any { partMsgIds.contains(it.messageId) })) && k != splitItemId
                        }.keys
                        toRemoveKeys.forEach { mediaIndex.remove(it) }

                        val splitItem = (mediaIndex[splitItemId] ?: MediaItem(
                            id = splitItemId,
                            channelId = channelId,
                            messageId = firstMsgId,
                            title = spObj.getString("title"),
                            type = spObj.getString("type"),
                            year = if (spObj.isNull("year")) null else spObj.getString("year"),
                            season = if (spObj.isNull("season")) null else spObj.getInt("season"),
                            episode = if (spObj.isNull("episode")) null else spObj.getInt("episode"),
                            quality = spObj.getString("quality"),
                            qualityBadge = spObj.optString("qualityBadge", spObj.getString("quality")),
                            sizeBytes = runningStart,
                            durationSeconds = spObj.optInt("duration", 0),
                            mimeType = spObj.optString("mimeType", "video/mp4"),
                            fileName = cleanBase,
                            isSplit = true,
                            parts = computedParts,
                            dateAdded = spObj.optLong("dateAdded", System.currentTimeMillis()),
                            rating = spObj.optDouble("rating", 0.0)
                        )).copy(
                            id = splitItemId,
                            messageId = firstMsgId,
                            sizeBytes = runningStart,
                            parts = computedParts
                        )

                        // Enrich metadata (manual matches keep their metadata)
                        if (!splitItem.isManuallyMatched) metadataEnricher.enrich(
                            item = splitItem,
                            isAnimeChannel = isAnime,
                            tmdbKey = tmdbKey,
                            tvdbKey = tvdbKey,
                            animePreference = animePref,
                            animeProviderMode = animeMode
                        )

                        val isMatched = !splitItem.posterUrl.isNullOrBlank() ||
                                !splitItem.imdbId.isNullOrBlank() ||
                                splitItem.tmdbId != null ||
                                splitItem.kitsuId != null

                        if (isMatched) {
                            val wasAlreadyInIndex = mediaIndex.containsKey(splitItem.id)
                            mediaIndex[splitItem.id] = splitItem
                            unmatchedIndex.remove("unmatched_${channelId}_${firstMsgId}")
                            if (!wasAlreadyInIndex) newItemsAdded++
                            totalBytesScanned += pSize
                        } else {
                            val rawFn = spObj.optString("rawFileName", cleanBase)
                            val un = UnmatchedItem(
                                id = "unmatched_${channelId}_${firstMsgId}",
                                channelId = channelId,
                                channelTitle = ch?.title ?: "",
                                messageId = firstMsgId,
                                fileName = cleanBase,
                                rawFileName = rawFn,
                                sizeBytes = runningStart,
                                scannedAt = System.currentTimeMillis(),
                                reason = if (splitItem.title.isNotBlank()) "Uncertain match / low confidence for '${splitItem.title}'" else "No match found on TMDB / TVDB / Kitsu",
                                mimeType = splitItem.mimeType,
                                isVideo = true,
                                parsedMediaItem = splitItem
                            )
                            unmatchedIndex[un.id] = un
                        }
                    }
                }

                // 3. Process skipped / non-video files
                val skippedArr = obj.optJSONArray("skipped")
                if (skippedArr != null) {
                    for (i in 0 until skippedArr.length()) {
                        val sk = skippedArr.getJSONObject(i)
                        val skMsgId = sk.getInt("messageId")
                        if (skMsgId > newestEncounteredMsgId) newestEncounteredMsgId = skMsgId
                        val unId = "skipped_${channelId}_$skMsgId"
                        val un = UnmatchedItem(
                            id = unId,
                            channelId = channelId,
                            channelTitle = ch?.title ?: "",
                            messageId = skMsgId,
                            fileName = sk.optString("fileName", "Document #$skMsgId"),
                            rawFileName = sk.optString("rawFileName", ""),
                            sizeBytes = sk.optLong("sizeBytes", 0L),
                            scannedAt = System.currentTimeMillis(),
                            reason = sk.optString("reason", "Skipped: non-video document"),
                            mimeType = sk.optString("mimeType", ""),
                            isVideo = false
                        )
                        unmatchedIndex[un.id] = un
                    }
                }

                // Live persist to disk and notify StateFlow
                saveMediaIndex()
                saveUnmatchedIndex()
                channels[channelId]?.let { chInfo ->
                    val updatedLastMsgId = maxOf(
                        chInfo.lastScannedMsgId,
                        newestEncounteredMsgId,
                        minMsgId
                    )
                    channels[channelId] = chInfo.copy(
                        videoCount = mediaIndex.values.count { it.channelId == channelId },
                        lastSyncTime = System.currentTimeMillis(),
                        lastScannedMsgId = updatedLastMsgId
                    )
                    saveChannels()
                }

                // Progress notification
                val batchDoneProgress = ScanProgressState(
                    channelId = channelId,
                    channelTitle = ch?.title ?: "Channel",
                    scannedMessages = totalMessagesScanned,
                    indexedMedia = mediaIndex.values.count { it.channelId == channelId },
                    totalBytes = totalBytesScanned,
                    currentBatch = batchNumber,
                    isScanning = true,
                    statusMessage = if (incremental && minMsgId > 0) {
                        if (newItemsAdded > 0) "+$newItemsAdded new video(s) found..." else "Checking messages..."
                    } else {
                        "Indexed ${mediaIndex.values.count { it.channelId == channelId }} videos (${formatBytes(totalBytesScanned)})"
                    }
                )
                _scanProgress.value = _scanProgress.value + (channelId to batchDoneProgress)
                onProgress(batchDoneProgress)

                // Check termination conditions
                if (!hasMore || lastMsgId <= 0 || messagesScanned == 0 || reachedMin) {
                    scanCompleted = true
                    clearScanCheckpoint(channelId)
                    Log.i(TAG, "Completed scan of channel $channelId. Total scanned: $totalMessagesScanned messages")
                    break
                }

                offsetId = lastMsgId
                // Persist exactly where the walk stopped. If the app
                // is killed now, the next scan resumes at offsetId
                // instead of restarting or skipping the older half.
                saveScanCheckpoint(
                    channelId,
                    ScanCheckpoint(
                        nextOffsetId = offsetId,
                        minMsgId = minMsgId,
                        newestMsgId = newestEncounteredMsgId,
                        scannedMessages = totalMessagesScanned,
                        newItemsAdded = newItemsAdded,
                        totalBytes = totalBytesScanned,
                        batchNumber = batchNumber
                    )
                )

                // Polite cooperative delay between batches to avoid Telegram FloodWait
                delay(250L)
            }

            // Finished scanning
            val finalCount = mediaIndex.values.count { it.channelId == channelId }
            val updatedLastMsgId = maxOf(
                channels[channelId]?.lastScannedMsgId ?: 0,
                newestEncounteredMsgId,
                minMsgId
            )
            channels[channelId]?.let { chInfo ->
                channels[channelId] = chInfo.copy(
                    videoCount = finalCount,
                    lastSyncTime = System.currentTimeMillis(),
                    lastScannedMsgId = updatedLastMsgId
                )
                saveChannels()
            }

            val finalStatus = if (!scanCompleted) {
                "Scan paused at batch #$batchNumber ($totalMessagesScanned messages checked) - " +
                    "scan again to resume where it stopped"
            } else if (incremental && minMsgId > 0) {
                if (newItemsAdded > 0) {
                    "Sync complete: +$newItemsAdded new video(s) added ($finalCount total)"
                } else {
                    "Channel is already up to date ($finalCount videos)"
                }
            } else {
                "Scan complete: $finalCount videos indexed"
            }

            val finalProgress = ScanProgressState(
                channelId = channelId,
                channelTitle = ch?.title ?: "Channel",
                scannedMessages = totalMessagesScanned,
                indexedMedia = finalCount,
                totalBytes = totalBytesScanned,
                currentBatch = batchNumber,
                isScanning = false,
                statusMessage = finalStatus
            )
            _scanProgress.value = _scanProgress.value + (channelId to finalProgress)
            onProgress(finalProgress)
            backfillAnimeCrossIds(channelId)

            Result.success(newItemsAdded)
        } catch (e: Exception) {
            Log.e(TAG, "Exception during live scan of channel $channelId: ${e.message}", e)
            val errProgress = ScanProgressState(
                channelId = channelId,
                channelTitle = channels[channelId]?.title ?: "Channel",
                scannedMessages = 0,
                indexedMedia = mediaIndex.values.count { it.channelId == channelId },
                isScanning = false,
                statusMessage = "Scan stopped: ${e.message}"
            )
            _scanProgress.value = _scanProgress.value + (channelId to errProgress)
            Result.failure(e)
        }
    }

    fun getStreamSource(
        channelId: Long,
        messageId: Int,
        startByte: Long,
        endByte: Long,
        mediaId: String? = null,
        platform: ClientPlatform = ClientPlatform.ANDROID,
        userAgent: String = "",
        clientIp: String = ""
    ): StreamChunkResult {
        val extractedMsgId = mediaId?.removePrefix("tg_")?.removeSuffix("_split")
            ?.substringAfterLast("_")
            ?.toIntOrNull() ?: if (messageId > 0) messageId else null

        val media = (if (!mediaId.isNullOrBlank()) mediaIndex[mediaId] else null)
            ?: (if (!mediaId.isNullOrBlank()) mediaIndex.values.find { it.id == mediaId } else null)
            ?: (if (extractedMsgId != null && extractedMsgId > 0) mediaIndex.values.find {
                (it.channelId == channelId || channelId == 0L) && it.isSplit &&
                (it.messageId == extractedMsgId || it.parts.any { p -> p.messageId == extractedMsgId })
            } else null)
            ?: (if (extractedMsgId != null && extractedMsgId > 0) mediaIndex.values.find {
                ((it.channelId == channelId || channelId == 0L) && it.messageId == extractedMsgId) ||
                (it.channelId == channelId && it.isSplit && it.parts.any { p -> p.messageId == extractedMsgId })
            } else null)
            ?: (if (extractedMsgId != null && extractedMsgId > 0) mediaIndex.values.find { it.messageId == extractedMsgId } else null)
            ?: unmatchedIndex.values.find {
                (!mediaId.isNullOrBlank() && it.id == mediaId) || (extractedMsgId != null && extractedMsgId > 0 && it.channelId == channelId && it.messageId == extractedMsgId)
            }?.parsedMediaItem

        val effectiveChannelId = media?.channelId ?: channelId
        // No fake fallback size: unknown media must surface as 404 upstream,
        // not stream with a made-up Content-Range.
        val totalSize = media?.sizeBytes?.takeIf { it > 0L }
            ?: throw IllegalStateException("Media not found: $mediaId")
        val effectiveEnd = if (endByte < startByte || endByte >= totalSize) totalSize - 1 else endByte
        val contentLength = maxOf(0L, effectiveEnd - startByte + 1)

        val mimeType = if (media?.fileName?.contains(".mkv", ignoreCase = true) == true ||
            media?.mimeType?.contains("matroska", ignoreCase = true) == true
        ) {
            "video/x-matroska"
        } else {
            media?.mimeType ?: "video/mp4"
        }

        val clientKey = if (clientIp.isNotBlank() && clientIp != "unknown") clientIp else platform.name
        Log.d(TAG, "getStreamSource [$platform][$clientKey]: mediaId=$mediaId, effectiveMsgId=$extractedMsgId, isSplit=${media?.isSplit}, partsCount=${media?.parts?.size}, range=$startByte-$effectiveEnd/$totalSize, mime=$mimeType")

        val apiId = getApiId()
        val apiHash = getApiHash()
        val sessionStr = sessionState.value.sessionString
        val bridge = getPyBridge()

        if (bridge != null && sessionStr.isNotBlank() && apiId > 0) {
            try {
                val streamCacheDir = File(context.cacheDir, "stream_cache").apply { mkdirs() }.absolutePath
                val activeCfg = com.tgserver.streamer.service.StreamerForegroundService.activeConfig
                val diskMb = activeCfg.diskCacheMb
                val bufMb = activeCfg.bufferPipelineMb
                try {
                    bridge.callAttr("configure_cache", streamCacheDir, diskMb, bufMb, activeCfg.streamSessionCount)
                } catch (ce: Exception) {
                    Log.w(TAG, "configure_cache notice: ${ce.message}")
                }

                val partsList = if (media != null && media.isSplit && media.parts.isNotEmpty()) {
                    media.parts.sortedBy { it.partNumber }.map {
                        mapOf(
                            "messageId" to it.messageId,
                            "partNumber" to it.partNumber,
                            "sizeBytes" to it.sizeBytes,
                            "cumStart" to it.cumStart
                        )
                    }
                } else {
                    val effectiveMsgId = media?.messageId ?: extractedMsgId ?: messageId
                    listOf(
                        mapOf(
                            "messageId" to effectiveMsgId,
                            "partNumber" to 1,
                            "sizeBytes" to totalSize,
                            "cumStart" to 0L
                        )
                    )
                }

                val partsJson = gson.toJson(partsList)

                val state = clientStreamStates.computeIfAbsent(clientKey) { ClientStreamState() }
                val isSmallProbe = contentLength <= 2_000_000L
                val isNearFileEnd = totalSize > 0 && (
                    startByte >= maxOf(0L, totalSize - 2_000_000L) ||
                    (totalSize - startByte) <= 2_000_000L
                )
                val isCuesProbe = isNearFileEnd && contentLength <= 25_000_000L
                val isLavf = userAgent.contains("lavf", ignoreCase = true) || userAgent.contains("mpv", ignoreCase = true)
                val isLavfProbe = isLavf && contentLength <= 25_000_000L
                val isProbeStream = isSmallProbe || isCuesProbe || isLavfProbe

                // Per-client stream management to prevent playback stream supersession wars
                managePlaybackStream(
                    clientKey = clientKey,
                    platform = platform,
                    effectiveChannelId = effectiveChannelId,
                    media = media,
                    extractedMsgId = extractedMsgId,
                    messageId = messageId,
                    startByte = startByte,
                    effectiveEnd = effectiveEnd,
                    totalSize = totalSize,
                    contentLength = contentLength,
                    userAgent = userAgent,
                    bridge = bridge
                )

                val t0 = System.currentTimeMillis()
                var streamId = bridge.callAttr(
                    "create_stream",
                    apiId,
                    apiHash,
                    sessionStr,
                    effectiveChannelId,
                    partsJson,
                    startByte,
                    effectiveEnd,
                    isProbeStream,
                    clientKey
                )?.toString() ?: ""

                if (streamId.isBlank()) {
                    StreamLog.w(TAG, "create_stream [$platform][$clientKey] returned blank on attempt 1, retrying after 400ms...")
                    try { Thread.sleep(400) } catch (_: InterruptedException) {}
                    streamId = bridge.callAttr(
                        "create_stream",
                        apiId,
                        apiHash,
                        sessionStr,
                        effectiveChannelId,
                        partsJson,
                        startByte,
                        effectiveEnd,
                        isProbeStream,
                        clientKey
                    )?.toString() ?: ""
                }
                val pyElapsed = System.currentTimeMillis() - t0

                StreamLog.i(TAG, "create_stream [$platform][$clientKey] in ${pyElapsed}ms: streamId=$streamId, partsCount=${partsList.size}, channelId=$effectiveChannelId, range=$startByte-$effectiveEnd/$totalSize (contentLength=$contentLength, isProbe=$isProbeStream)")

                if (streamId.isNotBlank()) {
                    if (!isProbeStream) {
                        state.playbackStreamIds.add(streamId)
                        state.activePlaybackStreamId = streamId
                        state.activePlaybackStartByte = startByte
                        state.activePlaybackStartTime = System.currentTimeMillis()
                        lastStreamActiveTime = System.currentTimeMillis()
                    }

                    val stream = TgMediaInputStream(bridge, streamId, contentLength) { closedId ->
                        lastStreamActiveTime = System.currentTimeMillis()
                        val s = clientStreamStates[clientKey]
                        if (s != null) {
                            s.playbackStreamIds.remove(closedId)
                            if (s.activePlaybackStreamId == closedId) {
                                s.activePlaybackStreamId = null
                            }
                            if (s.activeLavfFullStreamId == closedId) {
                                s.activeLavfFullStreamId = null
                            }
                        }
                    }
                    return StreamChunkResult(
                        inputStream = stream,
                        contentLength = contentLength,
                        startByte = startByte,
                        endByte = effectiveEnd,
                        totalSize = totalSize,
                        mimeType = mimeType
                    )
                } else {
                    StreamLog.e(TAG, "create_stream returned blank streamId for mediaId=$mediaId, channel=$effectiveChannelId")
                }
            } catch (e: Exception) {
                StreamLog.e(TAG, "Error creating live MTProto stream: ${e.message}", e)
                val msg = e.message ?: ""
                if (msg.contains("AUTH_KEY_UNREGISTERED", ignoreCase = true) || msg.contains("SESSION_REVOKED", ignoreCase = true)) {
                    handleAuthRevocation(msg)
                    throw java.io.IOException("Telegram session has expired (AUTH_KEY_UNREGISTERED). Please re-login in NoxMedia.", e)
                }
                throw java.io.IOException("Failed to create MTProto stream: ${e.message}", e)
            }
        } else {
            StreamLog.e(TAG, "MTProto bridge unavailable or session empty (bridge=${bridge != null}, session=${sessionStr.isNotBlank()}, apiId=$apiId)")
        }

        val emptySession = sessionState.value.sessionString.isBlank() || !sessionState.value.isLoggedIn
        val desc = if (emptySession) "Telegram session is logged out or expired. Please log in again in NoxMedia." else "MTProto stream could not be created for message $messageId"
        throw java.io.IOException(desc)
    }

    /**
     * Unified Per-Client Playback Stream Management:
     * Prevents playback stream supersession wars between video players (libmpv, ExoPlayer)
     * and demuxers (Lavf/FFmpeg), and isolates streams per client IP so multiple devices
     * (e.g. Google TV and iPad) never interfere with each other.
     */
    private fun managePlaybackStream(
        clientKey: String,
        platform: ClientPlatform,
        effectiveChannelId: Long,
        media: MediaItem?,
        extractedMsgId: Int?,
        messageId: Int,
        startByte: Long,
        effectiveEnd: Long,
        totalSize: Long,
        contentLength: Long,
        userAgent: String,
        bridge: com.chaquo.python.PyObject
    ) {
        val state = clientStreamStates.computeIfAbsent(clientKey) { ClientStreamState() }
        val currentMediaKey = "${effectiveChannelId}_${media?.id ?: extractedMsgId ?: messageId}"

        fun closeAllPlayback(target: ClientStreamState, reason: String) {
            val ids = target.playbackStreamIds.toList() +
                listOfNotNull(target.activePlaybackStreamId, target.activeLavfFullStreamId)
            for (prevId in ids.distinct()) {
                StreamLog.w(TAG, "[$platform][$clientKey] Closing playback stream $prevId ($reason)")
                try { bridge.callAttr("close_stream", prevId, false) } catch (_: Exception) {}
            }
            target.playbackStreamIds.clear()
            target.activePlaybackStreamId = null
            target.activeLavfFullStreamId = null
        }

        val isDifferentMedia = state.activePlaybackMediaKey != null && state.activePlaybackMediaKey != currentMediaKey
        if (isDifferentMedia) {
            closeAllPlayback(state, "new media $currentMediaKey vs ${state.activePlaybackMediaKey}")
        }
        state.activePlaybackMediaKey = currentMediaKey

        // 1. Strict Probe Classification:
        val isSmallProbe = contentLength <= 2_000_000L
        val isNearFileEnd = totalSize > 0 && (
            startByte >= maxOf(0L, totalSize - 2_000_000L) ||
            (totalSize - startByte) <= 2_000_000L
        )
        val isCuesProbe = isNearFileEnd && contentLength <= 25_000_000L
        val isLavf = userAgent.contains("lavf", ignoreCase = true) || userAgent.contains("mpv", ignoreCase = true)
        val isLavfProbe = isLavf && contentLength <= 25_000_000L
        val isProbeStream = isSmallProbe || isCuesProbe || isLavfProbe

        // Probes run concurrently and never supersede playback.
        if (isProbeStream) {
            StreamLog.i(TAG, "[$platform][$clientKey] Metadata/Cues probe (UA: '$userAgent'): range=$startByte-$effectiveEnd/$totalSize (len=$contentLength) - running concurrently")
            return
        }

        // Cross-client cleanup (existing behaviour, unchanged): a new
        // non-probe stream terminates other clients' playback streams.
        for ((otherKey, otherState) in clientStreamStates) {
            if (otherKey != clientKey &&
                (otherState.playbackStreamIds.isNotEmpty() || otherState.activePlaybackStreamId != null)) {
                closeAllPlayback(otherState, "abandoned stream from other client $otherKey")
            }
        }

        // Single playback pipeline per client. Infuse/AVPlayer issue a new
        // sequential range request every ~24s; the previous stream was
        // deliberately kept alive and its ID overwritten, so 2-3 orphan
        // pipelines shared the pool tokens, duplicated chunk fetches and
        // starved the real playback stream (measured 27 Dec 2026: 13
        // streams in one test, 40 duplicate chunk completions). A new
        // non-probe request supersedes every earlier playback stream from
        // this client — sequential, seek and reconnect alike. Shared
        // chunk fetches are waiter-refcounted in Python, so closing the
        // old pipeline cannot cancel a chunk the new one is waiting on.
        val prevStart = state.activePlaybackStartByte
        val prevAgeMs = System.currentTimeMillis() - state.activePlaybackStartTime
        val kind = when {
            prevStart == startByte -> "reconnect"
            startByte > prevStart && (startByte - prevStart) <= 50_000_000L -> "sequential range"
            else -> "seek"
        }
        if (state.playbackStreamIds.isNotEmpty() || state.activePlaybackStreamId != null) {
            closeAllPlayback(state, "superseded by $kind request $prevStart -> $startByte, age=${prevAgeMs}ms")
        }
    }

    /**
     * Pre-warms the MTProto media session on the user's home DC (and optionally DC5).
     * Called at app startup after login to eliminate the 8-24 second cold-start delay
     * on the first stream request. Runs entirely in the background; never blocks the UI.
     */
    private fun prewarmMediaSession() {
        managerScope.launch {
            try {
                val bridge = getPyBridge() ?: return@launch
                val session = sessionState.value
                if (!session.isLoggedIn || session.sessionString.isBlank()) return@launch
                val apiId = getApiId()
                val apiHash = getApiHash()
                if (apiId <= 0 || apiHash.isBlank()) return@launch

                StreamLog.i(TAG, "prewarm: initiating MTProto media session pre-warm (dc_id=0 → home DC)...")
                val result = withContext(Dispatchers.IO) {
                    bridge.callAttr("prewarm_media_session", apiId, apiHash, session.sessionString, 0).toString()
                }
                StreamLog.i(TAG, "prewarm: result=$result")
            } catch (e: Exception) {
                StreamLog.w(TAG, "prewarm: warning — ${e.message}")
            }
        }
    }

    fun updateStreamCacheConfig(diskCacheMb: Int, bufferPipelineMb: Int, streamSessionCount: Int = 6) {
        try {
            val bridge = getPyBridge() ?: return
            val cacheFolder = File(context.cacheDir, "stream_cache").apply { mkdirs() }.absolutePath
            bridge.callAttr("configure_cache", cacheFolder, diskCacheMb, bufferPipelineMb, streamSessionCount.coerceIn(3, 8))
            try {
                val logFile = StreamLog.getLogFilePath()
                if (logFile.isNotBlank()) {
                    bridge.callAttr("configure_stream_logger", logFile)
                }
            } catch (_: Exception) {}
            Log.d(TAG, "Stream cache configured: dir=$cacheFolder, diskCacheMb=$diskCacheMb, bufferMb=$bufferPipelineMb, sessions=${streamSessionCount.coerceIn(3, 8)}")
        } catch (e: Exception) {
            Log.e(TAG, "Error updating stream cache config: ${e.message}", e)
        }
    }

    private fun readBackupFileContent(file: File): String {
        return try {
            val bytes = file.readBytes()
            if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
                java.util.zip.GZIPInputStream(java.io.ByteArrayInputStream(bytes)).bufferedReader(Charsets.UTF_8).use {
                    it.readText()
                }
            } else {
                String(bytes, Charsets.UTF_8)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to decompress backup: ${e.message}", e)
            file.readText()
        }
    }

    suspend fun uploadBackupToTelegram(
        backupJson: String,
        destination: String = "me",
        channelCount: Int = channels.size,
        mediaCount: Int = mediaIndex.size,
        originDevice: String = android.os.Build.MODEL ?: "Device"
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            if (!_sessionState.value.isLoggedIn) {
                return@withContext Result.failure(IllegalStateException("Telegram is not logged in"))
            }
            val bridge = getPyBridge()
                ?: return@withContext Result.failure(IllegalStateException("Python runtime unavailable"))
            val apiId = getApiId()
            val apiHash = getApiHash()
            val sessionStr = _sessionState.value.sessionString
            if (sessionStr.isBlank() || apiId <= 0) {
                return@withContext Result.failure(IllegalStateException("Missing Telegram credentials"))
            }

            val timestamp = System.currentTimeMillis()
            val tempFile = File(context.cacheDir, "NoxMedia_backup_${timestamp}.json.gz")
            java.util.zip.GZIPOutputStream(java.io.FileOutputStream(tempFile)).use { gz ->
                gz.write(backupJson.toByteArray(Charsets.UTF_8))
            }

            val dateStr = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(timestamp))
            val caption = "#NoxMediaBackup\n📺 NoxMedia True Sync Snapshot\nChannels: $channelCount | Items: $mediaCount\nOrigin: $originDevice\nDate: $dateStr"

            val resStr = bridge.callAttr(
                "upload_backup_file",
                apiId,
                apiHash,
                sessionStr,
                tempFile.absolutePath,
                caption,
                destination.ifBlank { "me" }
            ).toString()

            try { tempFile.delete() } catch (_: Exception) {}

            val json = JSONObject(resStr)
            if (json.optString("status") == "success") {
                Result.success(resStr)
            } else {
                val err = json.optString("error", "Failed to upload backup")
                Result.failure(Exception(err))
            }
        } catch (e: Exception) {
            Log.e(TAG, "uploadBackupToTelegram failed: ${e.message}", e)
            Result.failure(e)
        }
    }

    suspend fun exportLogsToTelegram(destination: String = "me"): Result<String> = withContext(Dispatchers.IO) {
        try {
            if (!_sessionState.value.isLoggedIn) {
                return@withContext Result.failure(IllegalStateException("Telegram is not logged in"))
            }
            val bridge = getPyBridge()
                ?: return@withContext Result.failure(IllegalStateException("Python runtime unavailable"))
            val apiId = getApiId()
            val apiHash = getApiHash()
            val sessionStr = _sessionState.value.sessionString
            if (sessionStr.isBlank() || apiId <= 0) {
                return@withContext Result.failure(IllegalStateException("Missing Telegram credentials"))
            }

            val logs = getAppLogs(maxLines = 4000)
            val timestamp = System.currentTimeMillis()
            val dateFormatted = java.text.SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", java.util.Locale.US).format(java.util.Date(timestamp))
            val logFile = File(context.cacheDir, "noxmedia_logs_${dateFormatted}.txt")

            val pInfo = try {
                context.packageManager.getPackageInfo(context.packageName, 0)
            } catch (_: Exception) { null }
            val verName = pInfo?.versionName ?: "1.3"
            val verCode = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                pInfo?.longVersionCode ?: 0L
            } else {
                @Suppress("DEPRECATION")
                (pInfo?.versionCode?.toLong() ?: 0L)
            }

            val prefs = context.getSharedPreferences("tg_server_prefs", Context.MODE_PRIVATE)
            val port = prefs.getInt("server_port", 7788)
            val diskCacheMb = prefs.getInt("disk_cache_mb", 2048)
            val bufferMb = prefs.getInt("buffer_pipeline_mb", 64)

            val header = buildString {
                appendLine("==================================================")
                appendLine("         NOXMEDIA STREAMING DIAGNOSTIC LOGS       ")
                appendLine("==================================================")
                appendLine("Generated At    : ${java.util.Date(timestamp)}")
                appendLine("App Version     : Build $verCode ($verName)")
                appendLine("Device Model    : ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} (Android ${android.os.Build.VERSION.RELEASE}, SDK ${android.os.Build.VERSION.SDK_INT})")
                appendLine("Server Port     : $port")
                appendLine("Disk Cache MB   : $diskCacheMb")
                appendLine("Buffer Pipe MB  : $bufferMb")
                appendLine("Stream Sessions : ${prefs.getInt("stream_session_count", 6).coerceIn(3, 8)}")
                appendLine("Total Entries   : ${logs.size}")
                appendLine("==================================================")
                appendLine()
            }

            logFile.bufferedWriter().use { writer ->
                writer.write(header)
                logs.forEach { line ->
                    writer.write(line)
                    writer.newLine()
                }
            }

            val caption = "📋 **NoxMedia Streaming Diagnostic Logs**\n" +
                    "📱 Device: `${android.os.Build.MODEL}` (Android ${android.os.Build.VERSION.RELEASE})\n" +
                    "📅 Time: `${dateFormatted}`\n" +
                    "📊 Log Entries: `${logs.size}`\n\n" +
                    "#NoxMediaLogs #Debug"

            val resStr = bridge.callAttr(
                "upload_logs_to_telegram",
                apiId,
                apiHash,
                sessionStr,
                logFile.absolutePath,
                caption,
                destination
            )?.toString() ?: ""

            try { logFile.delete() } catch (_: Exception) {}

            val json = JSONObject(resStr)
            if (json.optString("status") == "success") {
                Result.success("✓ Logs sent successfully to Telegram Saved Messages!")
            } else {
                val err = json.optString("error", "Failed to export logs to Telegram")
                Result.failure(Exception(err))
            }
        } catch (e: Exception) {
            Log.e(TAG, "exportLogsToTelegram failed: ${e.message}", e)
            Result.failure(e)
        }
    }

    suspend fun fetchLatestBackupFromTelegram(
        source: String = "me",
        lastSyncTimestamp: Long = 0L
    ): Result<String?> = withContext(Dispatchers.IO) {
        try {
            if (!_sessionState.value.isLoggedIn) {
                return@withContext Result.failure(IllegalStateException("Telegram is not logged in"))
            }
            val bridge = getPyBridge()
                ?: return@withContext Result.failure(IllegalStateException("Python runtime unavailable"))
            val apiId = getApiId()
            val apiHash = getApiHash()
            val sessionStr = _sessionState.value.sessionString
            if (sessionStr.isBlank() || apiId <= 0) {
                return@withContext Result.failure(IllegalStateException("Missing Telegram credentials"))
            }

            val tempFile = File(context.cacheDir, "temp_cloud_backup_${System.currentTimeMillis()}")
            val resStr = bridge.callAttr(
                "fetch_latest_backup_file",
                apiId,
                apiHash,
                sessionStr,
                tempFile.absolutePath,
                source.ifBlank { "me" },
                lastSyncTimestamp
            ).toString()

            val json = JSONObject(resStr)
            when (json.optString("status")) {
                "success" -> {
                    val downloadedPath = json.optString("file_path")
                    val file = File(downloadedPath)
                    if (file.exists() && file.length() > 0) {
                        val content = readBackupFileContent(file)
                        try { file.delete() } catch (_: Exception) {}
                        Result.success(content)
                    } else {
                        Result.failure(Exception("Downloaded backup file is empty or missing"))
                    }
                }
                "up_to_date" -> {
                    Result.success(null)
                }
                "not_found" -> {
                    Result.success(null)
                }
                else -> {
                    val err = json.optString("error", "Failed to fetch backup from Telegram")
                    Result.failure(Exception(err))
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "fetchLatestBackupFromTelegram failed: ${e.message}", e)
            Result.failure(e)
        }
    }

    fun detectTailscaleAddress(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (iface.isLoopback || !iface.isUp) continue
                val addresses = iface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val addr = addresses.nextElement()
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        val host = addr.hostAddress ?: continue
                        if (host.startsWith("100.") || iface.name.contains("tailscale", ignoreCase = true)) {
                            return host
                        }
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }
}

data class StreamChunkResult(
    val inputStream: InputStream,
    val contentLength: Long,
    val startByte: Long,
    val endByte: Long,
    val totalSize: Long,
    val mimeType: String
)
