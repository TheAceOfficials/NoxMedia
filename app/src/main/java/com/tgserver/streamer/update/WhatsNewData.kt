package com.tgserver.streamer.update

/**
 * Categorization for changelog entries.
 * hexColor defines the accent tint for badges and bullet indicators.
 */
enum class ChangeCategory(
    val label: String,
    val hexColor: Long
) {
    NEW("New Features", 0xFF22C55E),       // Vibrant Green
    IMPROVEMENT("Improvements", 0xFF38BDF8), // Cyan / Sky Blue
    FIX("Bug Fixes", 0xFFF59E0B),           // Amber
    CHANGE("Changes", 0xFFA855F7)           // Modern Purple
}

/**
 * Individual changelog line item.
 */
data class WhatsNewItem(
    val category: ChangeCategory,
    val title: String,
    val description: String? = null
)

/**
 * Represents a release version with metadata and structured changes.
 */
data class WhatsNewRelease(
    val version: String,
    val releaseTitle: String,
    val releaseDate: String,
    val items: List<WhatsNewItem>
)

/**
 * Central repository for NoxMedia "What's New!" release notes.
 *
 * NOTE FOR COMMITS & RELEASES:
 * Whenever new features, improvements, or fixes are pushed,
 * completely REPLACE [items] with ONLY the changes in that specific release.
 * Do NOT append to the old list — past release notes are wiped on every update
 * so that users only see what's newly added/fixed in the current version.
 * If a category has no items in a release, it will automatically NOT be shown in the UI.
 */
object WhatsNewRepository {

    val currentRelease: WhatsNewRelease = WhatsNewRelease(
        version = "1.5",
        releaseTitle = "Streaming Pipeline Upgrade & Better Infuse Support",
        releaseDate = "December 2026",
        items = listOf(
            WhatsNewItem(
                category = ChangeCategory.IMPROVEMENT,
                title = "Major streaming pipeline upgrade",
                description = "Faster, steadier sustained playback speeds with smarter buffering, so high-bitrate files keep the player buffer healthy instead of draining it."
            ),
            WhatsNewItem(
                category = ChangeCategory.NEW,
                title = "Configurable parallel sessions",
                description = "New Sessions setting (3-8, default 6) in Settings. More parallel Telegram sessions means higher streaming throughput on fast connections."
            ),
            WhatsNewItem(
                category = ChangeCategory.IMPROVEMENT,
                title = "Smoother seeking and pause-resume",
                description = "Rapid seeks, long pauses and reconnects are handled cleanly without orphan streams competing for bandwidth."
            ),
            WhatsNewItem(
                category = ChangeCategory.FIX,
                title = "Infuse fresh-connect fixed",
                description = "Adding NoxMedia as a new Jellyfin server in Infuse works reliably again, including Library Mode and InfuseSync."
            ),
            WhatsNewItem(
                category = ChangeCategory.IMPROVEMENT,
                title = "Library Mode now recommended in Infuse",
                description = "Turn Library Mode ON in Infuse server settings for the better experience, with full library sync and shelves."
            ),
            WhatsNewItem(
                category = ChangeCategory.FIX,
                title = "Privacy: sensitive headers redacted in logs",
                description = "Exported logs no longer contain player authorization tokens."
            )
        )
    )

    /**
     * Groups items by category preserving insertion order.
     * Only categories that actually contain items will exist in the returned map.
     */
    fun getItemsByCategory(release: WhatsNewRelease = currentRelease): Map<ChangeCategory, List<WhatsNewItem>> {
        return release.items.groupBy { it.category }
    }
}
