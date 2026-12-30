package com.tgserver.streamer.server

import android.content.Context
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Authentication for the management REST API (/api/ endpoints).
 *
 * The HTTP server binds to 0.0.0.0 so players on the LAN can stream, which
 * also means anyone on the same Wi-Fi can reach the management endpoints.
 * Those endpoints can read account state, change channels, change settings
 * and log the Telegram account out, so every /api/ request must carry the
 * per-install token shown in Settings > Media Server, either as the
 * X-NoxMedia-Token header or as an Authorization: Bearer token.
 *
 * Streaming, Stremio and Jellyfin/Infuse routes are intentionally not
 * covered by this token: existing players keep working unchanged.
 *
 * The token lives in its own SharedPreferences entry. It is never part of
 * ServerConfig, so it is never synced, backed up or returned by any API.
 */
object ManagementAuth {

    const val HEADER = "x-noxmedia-token"

    private const val PREFS = "tg_server_prefs"
    private const val KEY = "management_api_token"

    /** Current token, generating and persisting one on first use. */
    @Synchronized
    fun token(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY, null)
        if (!existing.isNullOrBlank()) return existing
        val created = generate()
        prefs.edit().putString(KEY, created).apply()
        return created
    }

    /** Replace the token; the previous one stops working immediately. */
    @Synchronized
    fun regenerate(context: Context): String {
        val created = generate()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, created).apply()
        return created
    }

    fun isAuthorized(context: Context, headers: Map<String, String>): Boolean {
        val presented = headers[HEADER]?.trim()?.takeIf { it.isNotEmpty() }
            ?: headers["authorization"]?.trim()
                ?.removePrefix("Bearer ")?.removePrefix("bearer ")
                ?.trim()?.takeIf { it.isNotEmpty() }
            ?: return false
        val expected = token(context)
        return MessageDigest.isEqual(
            presented.toByteArray(Charsets.UTF_8),
            expected.toByteArray(Charsets.UTF_8)
        )
    }

    private fun generate(): String {
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
