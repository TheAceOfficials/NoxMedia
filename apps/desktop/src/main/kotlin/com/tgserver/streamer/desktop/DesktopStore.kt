package com.tgserver.streamer.desktop

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission

/** One Telegram channel added on desktop. */
data class DesktopChannel(
    var id: Long = 0,
    var title: String = "",
    var username: String = "",
    var type: String = "",
    var isAnime: Boolean = false,
)

/** One physical file of a split (multi-part) media item. */
data class DesktopSplitPart(
    var messageId: Int = 0,
    var partNumber: Int = 0,
    var sizeBytes: Long = 0,
    var cumStart: Long = 0,
)

/**
 * One library item. Field names mirror the scan_channel_batch JSON items
 * from tg_bridge.py (id, channelId, messageId, title, type, year, season,
 * episode, quality, qualityBadge, sizeBytes, durationSeconds, mimeType,
 * fileName, rawFileName, isSplit, parts) so scan results map 1:1.
 * Split items are merged from the scan's split_parts entries
 * (messageId, partNumber, sizeBytes, cleanBase, ...) the same way the
 * Android client merges them.
 */
data class DesktopMediaItem(
    var id: String = "",
    var channelId: Long = 0,
    var messageId: Int = 0,
    var title: String = "",
    var type: String = "movie",
    var year: String? = null,
    var season: Int? = null,
    var episode: Int? = null,
    var quality: String = "",
    var qualityBadge: String = "",
    var sizeBytes: Long = 0,
    var durationSeconds: Int = 0,
    var mimeType: String = "video/mp4",
    var fileName: String = "",
    var rawFileName: String = "",
    var isSplit: Boolean = false,
    var parts: MutableList<DesktopSplitPart> = mutableListOf(),
    // Anime provider IDs. Only ever set for anime-channel content;
    // they arrive via sync from Android or future desktop detection.
    var kitsuId: Int? = null,
    var anilistId: Int? = null,
    var malId: Int? = null,
) {
    val isSeriesLike: Boolean
        get() = type == "series" || type == "anime" ||
            (season != null && episode != null)

    /** parts_json payload for the bridge create_stream call. */
    fun partsJson(gson: Gson): String {
        val list = if (isSplit && parts.isNotEmpty()) {
            parts.sortedBy { it.partNumber }.map {
                mapOf(
                    "messageId" to it.messageId,
                    "partNumber" to it.partNumber,
                    "sizeBytes" to it.sizeBytes,
                    "cumStart" to it.cumStart,
                )
            }
        } else {
            listOf(
                mapOf(
                    "messageId" to messageId,
                    "partNumber" to 1,
                    "sizeBytes" to sizeBytes,
                    "cumStart" to 0L,
                ),
            )
        }
        return gson.toJson(list)
    }
}

/**
 * Desktop account + library store, persisted as JSON in the data
 * directory. The Telegram session string is deliberately NOT in this
 * file: it lives in its own user-only file (see [sessionFile]) so the
 * library JSON can be shared for debugging without leaking the session.
 */
data class DesktopAccount(
    var apiId: Int = 0,
    var apiHash: String = "",
    var phone: String = "",
    var userId: Long = 0,
    var firstName: String = "",
    var username: String = "",
    var channels: MutableList<DesktopChannel> = mutableListOf(),
    var items: MutableList<DesktopMediaItem> = mutableListOf(),
)

object DesktopStore {
    private val gson: Gson = GsonBuilder().setPrettyPrinting().create()
    val plainGson: Gson = Gson()

    private val storeFile: File get() = File(AppPaths.dataDir, "desktop-account.json")
    private val checkpointFile: File get() = File(AppPaths.dataDir, "scan-checkpoints.json")

    /**
     * Unfinished channel scan checkpoint: where the newest-to-oldest
     * walk stopped. Kept in its own file, never synced - it is local
     * progress, not library data.
     */
    data class ScanCheckpoint(
        var nextOffsetId: Int = 0,
        var batches: Int = 0,
    )

    @Synchronized
    fun loadScanCheckpoint(channelId: Long): ScanCheckpoint? {
        if (!checkpointFile.isFile) return null
        return runCatching {
            val type = object :
                com.google.gson.reflect.TypeToken<Map<String, ScanCheckpoint>>() {}.type
            val map: Map<String, ScanCheckpoint> =
                gson.fromJson(checkpointFile.readText(), type) ?: emptyMap()
            map[channelId.toString()]?.takeIf { it.nextOffsetId > 0 }
        }.getOrNull()
    }

    @Synchronized
    fun saveScanCheckpoint(channelId: Long, checkpoint: ScanCheckpoint?) {
        runCatching {
            AppPaths.ensureDirectories()
            val type = object :
                com.google.gson.reflect.TypeToken<MutableMap<String, ScanCheckpoint>>() {}.type
            val map: MutableMap<String, ScanCheckpoint> =
                if (checkpointFile.isFile) {
                    gson.fromJson(checkpointFile.readText(), type) ?: mutableMapOf()
                } else mutableMapOf()
            if (checkpoint == null) map.remove(channelId.toString())
            else map[channelId.toString()] = checkpoint
            val tmp = File(checkpointFile.parentFile, checkpointFile.name + ".tmp")
            tmp.writeText(gson.toJson(map))
            if (!tmp.renameTo(checkpointFile)) {
                tmp.copyTo(checkpointFile, overwrite = true)
                tmp.delete()
            }
        }
    }
    private val sessionFile: File get() = File(AppPaths.sessionDir, "session.txt")

    @Volatile
    var account: DesktopAccount = load()
        private set

    private fun load(): DesktopAccount {
        val file = storeFile
        if (!file.isFile) return DesktopAccount()
        return runCatching {
            gson.fromJson(file.readText(), DesktopAccount::class.java)
                ?: DesktopAccount()
        }.getOrElse { DesktopAccount() }
    }

    @Synchronized
    fun save() {
        AppPaths.ensureDirectories()
        val tmp = File(storeFile.parentFile, storeFile.name + ".tmp")
        tmp.writeText(gson.toJson(account))
        if (!tmp.renameTo(storeFile)) {
            tmp.copyTo(storeFile, overwrite = true)
            tmp.delete()
        }
    }

    fun sessionString(): String =
        if (sessionFile.isFile) sessionFile.readText().trim() else ""

    fun saveSession(session: String) {
        AppPaths.ensureDirectories()
        sessionFile.writeText(session)
        // User-only permissions where the OS supports them (Linux/macOS).
        runCatching {
            Files.setPosixFilePermissions(
                sessionFile.toPath(),
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            )
        }
        runCatching { sessionFile.setReadable(false, false) }
        runCatching { sessionFile.setReadable(true, true) }
        runCatching { sessionFile.setWritable(false, false) }
        runCatching { sessionFile.setWritable(true, true) }
    }

    fun isLoggedIn(): Boolean = sessionString().isNotBlank() && account.apiId != 0

    /**
     * Merges one scan_channel_batch result object into the library.
     * Returns the number of regular items seen in this batch.
     */
    @Synchronized
    fun mergeScanBatch(channel: DesktopChannel, result: JsonObject): Int {
        val byId = account.items.associateBy { it.id }.toMutableMap()
        var seen = 0

        result.getAsJsonArray("items")?.forEach { element ->
            val obj = element.asJsonObject
            val item = DesktopMediaItem(
                id = obj.str("id"),
                channelId = obj.long("channelId", channel.id),
                messageId = obj.int("messageId"),
                title = obj.str("title"),
                type = obj.str("type", "movie"),
                year = obj.strOrNull("year"),
                season = obj.intOrNull("season"),
                episode = obj.intOrNull("episode"),
                quality = obj.str("quality"),
                qualityBadge = obj.str("qualityBadge", obj.str("quality")),
                sizeBytes = obj.long("sizeBytes"),
                durationSeconds = obj.int("durationSeconds"),
                mimeType = obj.str("mimeType", "video/mp4"),
                fileName = obj.str("fileName"),
                rawFileName = obj.str("rawFileName"),
                isSplit = false,
                parts = mutableListOf(),
            )
            if (item.id.isNotBlank()) {
                byId[item.id]?.let { existing ->
                    item.kitsuId = existing.kitsuId
                    item.anilistId = existing.anilistId
                    item.malId = existing.malId
                }
                byId[item.id] = item
                seen++
            }
        }

        // Split parts arrive separately, grouped by cleanBase.
        val splitGroups = mutableMapOf<String, MutableList<DesktopSplitPart>>()
        val splitMeta = mutableMapOf<String, JsonObject>()
        account.items.filter { it.isSplit && it.channelId == channel.id }
            .forEach { existing ->
                splitGroups[existing.fileName] =
                    existing.parts.map { it.copy() }.toMutableList()
            }
        result.getAsJsonArray("split_parts")?.forEach { element ->
            val obj = element.asJsonObject
            val cleanBase = obj.str("cleanBase")
            if (cleanBase.isBlank()) return@forEach
            splitMeta[cleanBase] = obj
            val list = splitGroups.getOrPut(cleanBase) { mutableListOf() }
            val part = DesktopSplitPart(
                messageId = obj.int("messageId"),
                partNumber = obj.int("partNumber"),
                sizeBytes = obj.long("sizeBytes"),
            )
            if (list.none { it.partNumber == part.partNumber && it.messageId == part.messageId }) {
                list.add(part)
            }
        }
        for ((cleanBase, rawParts) in splitGroups) {
            val meta = splitMeta[cleanBase] ?: continue
            var running = 0L
            val computed = rawParts.sortedBy { it.partNumber }.map { part ->
                part.copy(cumStart = running).also { running += part.sizeBytes }
            }.toMutableList()
            val firstMsgId = computed.firstOrNull()?.messageId ?: continue
            val splitId = "tg_${channel.id}_${firstMsgId}_split"
            // Drop stale split items for this group under an older id.
            byId.keys.filter {
                it != splitId && byId[it]?.isSplit == true &&
                    byId[it]?.fileName == cleanBase && byId[it]?.channelId == channel.id
            }.forEach { byId.remove(it) }
            byId[splitId] = DesktopMediaItem(
                id = splitId,
                channelId = channel.id,
                messageId = firstMsgId,
                title = meta.str("title"),
                type = meta.str("type", "movie"),
                year = meta.strOrNull("year"),
                season = meta.intOrNull("season"),
                episode = meta.intOrNull("episode"),
                quality = meta.str("quality"),
                qualityBadge = meta.str("qualityBadge", meta.str("quality")),
                sizeBytes = running,
                durationSeconds = meta.int("duration"),
                mimeType = meta.str("mimeType", "video/mp4"),
                fileName = cleanBase,
                rawFileName = meta.str("rawFileName"),
                isSplit = true,
                parts = computed,
            )
            seen++
        }

        account.items = byId.values
            .sortedWith(compareBy({ it.title.lowercase() }, { it.season ?: 0 }, { it.episode ?: 0 }))
            .toMutableList()
        save()
        return seen
    }
}

internal fun JsonObject.str(name: String, default: String = ""): String =
    get(name)?.takeIf { !it.isJsonNull }?.asString ?: default

internal fun JsonObject.strOrNull(name: String): String? =
    get(name)?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }

internal fun JsonObject.int(name: String, default: Int = 0): Int =
    get(name)?.takeIf { !it.isJsonNull }?.asInt ?: default

internal fun JsonObject.intOrNull(name: String): Int? =
    get(name)?.takeIf { !it.isJsonNull }?.asInt

internal fun JsonObject.long(name: String, default: Long = 0): Long =
    get(name)?.takeIf { !it.isJsonNull }?.asLong ?: default

internal fun JsonObject.bool(name: String, default: Boolean = false): Boolean =
    get(name)?.takeIf { !it.isJsonNull }?.asBoolean ?: default
