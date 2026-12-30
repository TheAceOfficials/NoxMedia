package com.tgserver.streamer.telegram

/**
 * Pure login helpers, kept free of Android types so they can be unit
 * tested. The rules here mirror tg_bridge.py: a login error must never
 * be blank (a blank error reached a user as an icon-only toast on
 * 30 Dec 2026), phone numbers are normalized to international format,
 * and every Telegram delivery type gets its own honest label.
 */
object LoginLogic {

    /** Returns the normalized +<digits> number, or null if implausible. */
    fun normalizePhone(raw: String): String? {
        var cleaned = raw.trim().replace(Regex("[\\s\\-().]"), "")
        if (cleaned.startsWith("00")) cleaned = "+" + cleaned.substring(2)
        return if (cleaned.matches(Regex("\\+\\d{7,15}"))) cleaned else null
    }

    fun phoneError(raw: String): String? = when {
        raw.isBlank() -> "Phone number cannot be empty"
        normalizePhone(raw) == null ->
            "Enter the phone number in international format with country code (e.g. +91 98765 43210)"
        else -> null
    }

    /** Canonical delivery type from Pyrogram's SentCode type/next_type. */
    fun deliveryType(rawType: String?): String {
        val t = (rawType ?: "").uppercase()
        return when {
            t.contains("FLASH") -> "FLASH_CALL"
            t.contains("MISSED") -> "MISSED_CALL"
            t.contains("CALL") -> "CALL"
            t.contains("EMAIL") -> "EMAIL"
            t.contains("SMS") -> "SMS"
            t.contains("APP") -> "APP"
            else -> "APP"
        }
    }

    fun deliveryMessage(type: String, resent: Boolean = false): String {
        val verb = if (resent) "Code re-sent" else "Code sent"
        return when (deliveryType(type)) {
            "SMS" -> "$verb via SMS — check your SMS inbox"
            "CALL" -> "$verb by phone call — Telegram will call you and read the code"
            "FLASH_CALL" -> "$verb by flash call — the code is the last digits of the calling number"
            "MISSED_CALL" -> "$verb by missed call — the code is the last digits of the calling number"
            "EMAIL" -> "$verb to your email — check your inbox"
            else -> "$verb to your Telegram app — check the service chat from 'Telegram'"
        }
    }

    /** Label for the resend button, based on Telegram's next_type. */
    fun resendLabel(nextType: String?): String = when {
        nextType.isNullOrBlank() -> "Resend code"
        else -> when (deliveryType(nextType)) {
            "SMS" -> "Resend via SMS"
            "CALL" -> "Resend via call"
            "FLASH_CALL" -> "Resend via flash call"
            "MISSED_CALL" -> "Resend via missed call"
            "EMAIL" -> "Resend via email"
            else -> "Resend to Telegram app"
        }
    }

    /**
     * A login error message that is guaranteed non-blank. Several
     * exceptions on this path (bare ConnectionError from Pyrogram's
     * connection layer, TimeoutError) carry an empty message; the UI
     * must still show something a user can screenshot and report.
     */
    fun errorMessage(error: Throwable?, fallback: String): String {
        val msg = error?.message?.trim().orEmpty()
        if (msg.isNotEmpty()) return msg
        val name = error?.javaClass?.simpleName
        return if (!name.isNullOrBlank()) "$fallback ($name). Please share the app log."
        else "$fallback. Please share the app log."
    }

    fun errorMessage(rawError: String?, fallback: String): String =
        rawError?.trim()?.takeIf { it.isNotEmpty() } ?: "$fallback. Please share the app log."
}
