package com.tgserver.streamer.spatialposters

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** UI-facing connection state. Never carries the sync token itself. */
data class SpatialPostersState(
    val isConnected: Boolean = false,
    val baseUrl: String = SpatialPostersSync.DEFAULT_BASE_URL,
    val lastSyncAt: Long = 0L,
    val lastTitleCount: Int = 0,
    val statusText: String = "Not connected",
    val isBusy: Boolean = false
)

/**
 * Pairing and quality sync with a SpatialPosters instance.
 *
 * NoxMedia pushes library quality out over HTTPS; SpatialPosters never
 * reaches into the local network, so posters keep working while this
 * server is off. The sync token lives in its own SharedPreferences file:
 * it is not part of ServerConfig, so it is never synced, backed up or
 * returned by any local API, and it is never logged.
 */
object SpatialPostersSync {

    // No shipped default: each user connects their own SpatialPosters
    // instance, so the URL field starts blank until they enter one.
    const val DEFAULT_BASE_URL = ""

    private const val PREFS = "spatialposters_sync"
    private const val KEY_BASE_URL = "base_url"
    private const val KEY_TOKEN = "sync_token"
    private const val KEY_LAST_SYNC_AT = "last_sync_at"
    private const val KEY_LAST_TITLE_COUNT = "last_title_count"
    private const val KEY_STATUS = "status_text"

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    fun state(context: Context): SpatialPostersState {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val connected = !prefs.getString(KEY_TOKEN, null).isNullOrBlank()
        return SpatialPostersState(
            isConnected = connected,
            baseUrl = prefs.getString(KEY_BASE_URL, DEFAULT_BASE_URL) ?: DEFAULT_BASE_URL,
            lastSyncAt = prefs.getLong(KEY_LAST_SYNC_AT, 0L),
            lastTitleCount = prefs.getInt(KEY_LAST_TITLE_COUNT, 0),
            statusText = prefs.getString(KEY_STATUS, null)
                ?: if (connected) "Connected" else "Not connected"
        )
    }

    /** Exchange a pairing code for a sync token and store it locally. */
    fun pair(context: Context, code: String, baseUrlInput: String): Result<Unit> {
        val cleanCode = code.trim().uppercase()
        if (cleanCode.isBlank()) {
            return Result.failure(IllegalArgumentException("Enter the pairing code from SpatialPosters Settings."))
        }
        val baseUrl = normalizeBaseUrl(baseUrlInput)
            ?: return Result.failure(IllegalArgumentException("Enter a valid SpatialPosters URL starting with https://"))
        return try {
            val body = JSONObject().put("code", cleanCode).toString()
                .toRequestBody("application/json".toMediaType())
            val request = Request.Builder()
                .url("$baseUrl/api/noxmedia/pair")
                .post(body)
                .build()
            client.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return Result.failure(Exception(errorMessage(response.code, text, pairing = true)))
                }
                val token = try {
                    JSONObject(text).optString("token").trim()
                } catch (_: Exception) {
                    ""
                }
                if (token.isBlank()) {
                    return Result.failure(Exception("SpatialPosters did not return a sync token. Generate a new pairing code and try again."))
                }
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString(KEY_BASE_URL, baseUrl)
                    .putString(KEY_TOKEN, token)
                    .putString(KEY_STATUS, "Connected — sync to send library quality")
                    .apply()
                Result.success(Unit)
            }
        } catch (e: Exception) {
            Result.failure(Exception("Could not reach SpatialPosters. Check the URL and your internet connection."))
        }
    }

    /**
     * Send title quality only: TMDB/IMDb id, type, resolution, format and
     * file count. Nothing else about the library leaves the device.
     */
    fun sync(context: Context, titles: List<TitleQuality>): Result<Int> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val token = prefs.getString(KEY_TOKEN, null)?.takeIf { it.isNotBlank() }
            ?: return Result.failure(IllegalStateException("Not connected to SpatialPosters."))
        val baseUrl = prefs.getString(KEY_BASE_URL, DEFAULT_BASE_URL)
            ?.takeIf { it.isNotBlank() }
            ?: return Result.failure(
                IllegalStateException("Enter your SpatialPosters URL and connect again.")
            )
        return try {
            val array = JSONArray()
            for (title in titles) {
                val obj = JSONObject()
                if (title.tmdbId != null) obj.put("tmdbId", title.tmdbId)
                obj.put("type", title.type)
                if (!title.imdbId.isNullOrBlank()) obj.put("imdbId", title.imdbId)
                obj.put("resolution", title.resolution)
                obj.put("format", title.format)
                obj.put("fileCount", title.fileCount)
                array.put(obj)
            }
            val body = JSONObject().put("titles", array).toString()
                .toRequestBody("application/json".toMediaType())
            val request = Request.Builder()
                .url("$baseUrl/api/noxmedia/sync")
                .header("Authorization", "Bearer $token")
                .post(body)
                .build()
            client.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val message = errorMessage(response.code, text, pairing = false)
                    prefs.edit().putString(KEY_STATUS, message).apply()
                    return Result.failure(Exception(message))
                }
                val accepted = try {
                    val json = JSONObject(text)
                    when {
                        json.has("stored") -> json.optInt("stored", titles.size)
                        json.has("count") -> json.optInt("count", titles.size)
                        json.has("synced") -> json.optInt("synced", titles.size)
                        json.has("titles") -> json.optInt("titles", titles.size)
                        else -> titles.size
                    }
                } catch (_: Exception) {
                    titles.size
                }
                prefs.edit()
                    .putLong(KEY_LAST_SYNC_AT, System.currentTimeMillis())
                    .putInt(KEY_LAST_TITLE_COUNT, accepted)
                    .putString(KEY_STATUS, "Synced $accepted titles")
                    .apply()
                Result.success(accepted)
            }
        } catch (e: Exception) {
            val message = "Sync failed: could not reach SpatialPosters. Your library and streaming are unaffected."
            prefs.edit().putString(KEY_STATUS, message).apply()
            Result.failure(Exception(message))
        }
    }

    /** Forget the token on this device. Server-side data stays until it is disconnected there. */
    fun disconnect(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_TOKEN)
            .putLong(KEY_LAST_SYNC_AT, 0L)
            .putInt(KEY_LAST_TITLE_COUNT, 0)
            .putString(KEY_STATUS, "Not connected")
            .apply()
    }

    fun normalizeBaseUrl(input: String): String? {
        val clean = input.trim().trimEnd('/')
        if (clean.isBlank()) return null
        val lower = clean.lowercase()
        if (!lower.startsWith("https://") && !lower.startsWith("http://")) return null
        if (clean.any { it.isWhitespace() }) return null
        val host = clean.substringAfter("://").substringBefore('/').substringBefore(':')
        if (host.isBlank() || !host.contains('.') && host != "localhost") return null
        return clean
    }

    private fun errorMessage(httpCode: Int, body: String, pairing: Boolean): String {
        val serverMessage = try {
            val json = JSONObject(body)
            json.optString("error").ifBlank { json.optString("message") }.trim()
        } catch (_: Exception) {
            ""
        }
        if (serverMessage.isNotBlank() && serverMessage.length <= 160) return serverMessage
        return when (httpCode) {
            400, 404 -> if (pairing) {
                "Pairing code is invalid or expired. Generate a new code in SpatialPosters Settings."
            } else {
                "SpatialPosters rejected the sync (HTTP $httpCode)."
            }
            401, 403 -> if (pairing) {
                "Pairing was rejected. Generate a new code in SpatialPosters Settings."
            } else {
                "Sync token was rejected. Disconnect here, then pair again with a new code."
            }
            429 -> "SpatialPosters is rate-limiting syncs. Try again in a few minutes."
            in 500..599 -> "SpatialPosters server error (HTTP $httpCode). Try again later."
            else -> "SpatialPosters request failed (HTTP $httpCode)."
        }
    }
}
