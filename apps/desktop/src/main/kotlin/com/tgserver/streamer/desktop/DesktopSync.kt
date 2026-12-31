package com.tgserver.streamer.desktop

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File

/**
 * Cross-device sync payload, format-compatible with the Android app's
 * cloud backup (version 3 JSON in Telegram Saved Messages,
 * #NoxMediaBackup). Channels, library items and portable settings sync;
 * the Telegram session string, API hash and API keys never do — every
 * device logs in on its own.
 */
object DesktopSync {

    fun deviceName(): String =
        "NoxMedia Desktop (${System.getProperty("os.name") ?: "desktop"})"

    fun buildPayload(settings: DesktopSettings): JsonObject {
        val account = DesktopStore.account
        val channels = JsonArray()
        account.channels.forEach { ch ->
            channels.add(JsonObject().apply {
                addProperty("id", ch.id)
                addProperty("title", ch.title)
                if (ch.username.isNotBlank()) addProperty("username", ch.username)
                addProperty("isAnime", ch.isAnime)
                addProperty("isActive", true)
                addProperty("autoIndex", true)
            })
        }
        val media = JsonArray()
        account.items.forEach { item ->
            media.add(JsonObject().apply {
                addProperty("id", item.id)
                addProperty("channelId", item.channelId)
                addProperty("messageId", item.messageId)
                addProperty("title", item.title)
                addProperty("type", item.type)
                item.year?.let { addProperty("year", it) }
                item.season?.let { addProperty("season", it) }
                item.episode?.let { addProperty("episode", it) }
                addProperty("quality", item.quality)
                addProperty("qualityBadge", item.qualityBadge)
                addProperty("sizeBytes", item.sizeBytes)
                addProperty("durationSeconds", item.durationSeconds)
                addProperty("mimeType", item.mimeType)
                addProperty("fileName", item.fileName)
                addProperty("rawFileName", item.rawFileName)
                addProperty("isSplit", item.isSplit)
                item.kitsuId?.let { addProperty("kitsuId", it) }
                item.anilistId?.let { addProperty("anilistId", it) }
                item.malId?.let { addProperty("malId", it) }
                val parts = JsonArray()
                item.parts.forEach { part ->
                    parts.add(JsonObject().apply {
                        addProperty("messageId", part.messageId)
                        addProperty("partNumber", part.partNumber)
                        addProperty("sizeBytes", part.sizeBytes)
                        addProperty("cumStart", part.cumStart)
                    })
                }
                add("parts", parts)
            })
        }
        return JsonObject().apply {
            addProperty("version", 3)
            addProperty("appName", "NoxMedia")
            addProperty("deviceName", deviceName())
            addProperty("timestamp", System.currentTimeMillis())
            add("settings", JsonObject().apply {
                addProperty("port", settings.port)
                addProperty("streamSessionCount", settings.sessionCount)
                addProperty("cloudSyncLibrary", settings.autoSync)
                addProperty("autoBackupEnabled", settings.autoSync)
                // SpatialPosters URL + connected flag only; the sync
                // token never travels in the backup.
                if (settings.spatialPostersUrl.isNotBlank() ||
                    settings.spatialPostersConnected
                ) {
                    add("spatialPosters", JsonObject().apply {
                        addProperty("baseUrl", settings.spatialPostersUrl)
                        addProperty("connected", settings.spatialPostersConnected)
                    })
                }
            })
            add("channels", channels)
            addProperty("mediaCount", account.items.size)
            if (account.items.isNotEmpty()) add("mediaItems", media)
        }
    }

    /** Writes the payload to a timestamped file ready for upload. */
    fun writePayloadFile(settings: DesktopSettings): File {
        AppPaths.ensureDirectories()
        val file = File(
            AppPaths.dataDir,
            "noxmedia_backup_${System.currentTimeMillis()}.json",
        )
        file.writeText(DesktopStore.plainGson.toJson(buildPayload(settings)))
        return file
    }

    /** Local safety copy taken before a restore merges remote data in. */
    fun writePreRestoreBackup(settings: DesktopSettings): File {
        AppPaths.ensureDirectories()
        val file = File(
            AppPaths.dataDir,
            "noxmedia_pre_restore_${System.currentTimeMillis()}.json",
        )
        file.writeText(DesktopStore.plainGson.toJson(buildPayload(settings)))
        return file
    }

    data class RestoreOutcome(
        val settings: DesktopSettings,
        val message: String,
        val payloadTimestamp: Long,
    )

    /**
     * Merges a sync payload into the local store. Channels and library
     * items merge as a union by id (nothing local is deleted except ids
     * the payload explicitly tombstones), so restore is safe on a device
     * that already has data. Portable settings apply only when the
     * payload is newer than the last sync (last-write-wins).
     */
    @Synchronized
    fun applyPayload(json: String, settings: DesktopSettings): RestoreOutcome {
        val root = JsonParser.parseString(json).asJsonObject
        val payloadTs = root.long("timestamp")
        val fromDevice = root.str("deviceName", "another device")
        val account = DesktopStore.account

        var channelsAdded = 0
        root.getAsJsonArray("channels")?.forEach { element ->
            val obj = element.asJsonObject
            val id = obj.long("id")
            if (id == 0L) return@forEach
            val existing = account.channels.firstOrNull { it.id == id }
            if (existing == null) {
                account.channels.add(
                    DesktopChannel(
                        id = id,
                        title = obj.str("title", "Channel $id"),
                        username = obj.str("username"),
                        isAnime = obj.bool("isAnime"),
                    ),
                )
                channelsAdded++
            } else {
                if (existing.title.isBlank()) existing.title = obj.str("title")
                if (existing.username.isBlank()) {
                    existing.username = obj.str("username")
                }
                existing.isAnime = existing.isAnime || obj.bool("isAnime")
            }
        }

        val deletedIds = root.getAsJsonArray("deletedMediaIds")
            ?.mapNotNull { it.takeIf { e -> !e.isJsonNull }?.asString }
            ?.toSet().orEmpty()
        if (deletedIds.isNotEmpty()) {
            account.items.removeAll { it.id in deletedIds }
        }

        val byId = account.items.associateBy { it.id }.toMutableMap()
        var itemsAdded = 0
        root.getAsJsonArray("mediaItems")?.forEach { element ->
            val obj = element.asJsonObject
            val id = obj.str("id")
            if (id.isBlank() || id in deletedIds) return@forEach
            val parts = mutableListOf<DesktopSplitPart>()
            obj.getAsJsonArray("parts")?.forEach { partElement ->
                val part = partElement.asJsonObject
                parts.add(
                    DesktopSplitPart(
                        messageId = part.int("messageId"),
                        partNumber = part.int("partNumber"),
                        sizeBytes = part.long("sizeBytes"),
                        cumStart = part.long("cumStart"),
                    ),
                )
            }
            val item = DesktopMediaItem(
                id = id,
                channelId = obj.long("channelId"),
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
                rawFileName = obj.str("rawFileName", obj.str("fileName")),
                isSplit = obj.bool("isSplit") && parts.isNotEmpty(),
                parts = parts,
                // Anime-only guard: anime provider IDs are accepted
                // only when the item's channel is marked anime, so a
                // live-action title can never gain AniList/Kitsu IDs
                // through sync.
                kitsuId = obj.intOrNull("kitsuId")?.takeIf {
                    it > 0 && account.channels.any { ch ->
                        ch.id == obj.long("channelId") && ch.isAnime
                    }
                },
                anilistId = obj.intOrNull("anilistId")?.takeIf {
                    it > 0 && account.channels.any { ch ->
                        ch.id == obj.long("channelId") && ch.isAnime
                    }
                },
                malId = obj.intOrNull("malId")?.takeIf {
                    it > 0 && account.channels.any { ch ->
                        ch.id == obj.long("channelId") && ch.isAnime
                    }
                },
            )
            if (id !in byId) itemsAdded++
            byId[id] = item
        }
        account.items = byId.values
            .sortedWith(
                compareBy(
                    { it.title.lowercase() },
                    { it.season ?: 0 },
                    { it.episode ?: 0 },
                ),
            )
            .toMutableList()
        DesktopStore.save()

        var updated = settings
        val settingsObj = root.getAsJsonObject("settings")
        if (settingsObj != null && payloadTs >= settings.lastSyncAt) {
            updated = settings.copy(
                port = settingsObj.int("port", settings.port)
                    .takeIf { it in 1024..65535 } ?: settings.port,
                sessionCount = settingsObj
                    .int("streamSessionCount", settings.sessionCount)
                    .coerceIn(3, 8),
                autoSync = settingsObj.bool("cloudSyncLibrary", settings.autoSync),
            )
            // SpatialPosters connection from the backup. Older backups
            // have no such field and leave the local value untouched.
            val spatial = settingsObj.get("spatialPosters")
                ?.takeIf { it.isJsonObject }?.asJsonObject
            if (spatial != null) {
                val restoredUrl = normalizeSpatialUrl(spatial.str("baseUrl"))
                updated = updated.copy(
                    spatialPostersUrl = restoredUrl ?: updated.spatialPostersUrl,
                    spatialPostersConnected = spatial.bool("connected"),
                )
            }
        }
        return RestoreOutcome(
            settings = updated,
            message = "Synced from $fromDevice: " +
                "${account.channels.size} channels " +
                "($channelsAdded new), ${account.items.size} library items " +
                "($itemsAdded new).",
            payloadTimestamp = payloadTs,
        )
    }

    /** Same acceptance rule as the Android app's URL normalizer. */
    private fun normalizeSpatialUrl(input: String): String? {
        val clean = input.trim().trimEnd('/')
        if (clean.isBlank()) return null
        val lower = clean.lowercase()
        if (!lower.startsWith("https://") && !lower.startsWith("http://")) return null
        if (clean.any { it.isWhitespace() }) return null
        val host = clean.substringAfter("://").substringBefore('/').substringBefore(':')
        if (host.isBlank() || !host.contains('.') && host != "localhost") return null
        return clean
    }
}
