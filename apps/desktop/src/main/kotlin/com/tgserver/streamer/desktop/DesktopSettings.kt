package com.tgserver.streamer.desktop

import java.util.Properties

/**
 * Desktop settings persisted as a plain properties file in the OS config
 * directory. Deliberately separate from the Android app's preferences:
 * mobile and desktop settings never interfere with each other.
 */
data class DesktopSettings(
    val port: Int = 7788,
    val sessionCount: Int = 6,
    val pythonCommand: String = AppPaths.defaultPythonCommand(),
    val bridgeDir: String = AppPaths.detectBridgeDir()?.absolutePath.orEmpty(),
    val autoSync: Boolean = true,
    val lastSyncAt: Long = 0L,
    // SpatialPosters connection restored from / sent to the cloud
    // backup. URL + connected flag only; the sync token never syncs
    // and desktop does not pair, it just carries the connection so a
    // backup made here does not wipe it for other devices.
    val spatialPostersUrl: String = "",
    val spatialPostersConnected: Boolean = false,
) {
    fun save() {
        AppPaths.ensureDirectories()
        val props = Properties()
        props.setProperty("port", port.toString())
        props.setProperty("sessionCount", sessionCount.toString())
        props.setProperty("pythonCommand", pythonCommand)
        props.setProperty("bridgeDir", bridgeDir)
        props.setProperty("autoSync", autoSync.toString())
        props.setProperty("lastSyncAt", lastSyncAt.toString())
        props.setProperty("spatialPostersUrl", spatialPostersUrl)
        props.setProperty("spatialPostersConnected", spatialPostersConnected.toString())
        AppPaths.settingsFile.outputStream().use { out ->
            props.store(out, "NoxMedia Desktop settings")
        }
    }

    companion object {
        fun load(): DesktopSettings {
            val defaults = DesktopSettings()
            val file = AppPaths.settingsFile
            if (!file.isFile) return defaults
            val props = Properties()
            runCatching { file.inputStream().use { props.load(it) } }
                .onFailure { return defaults }
            return DesktopSettings(
                port = props.getProperty("port")?.toIntOrNull()?.coerceIn(1024, 65535)
                    ?: defaults.port,
                sessionCount = props.getProperty("sessionCount")?.toIntOrNull()
                    ?.coerceIn(3, 8) ?: defaults.sessionCount,
                pythonCommand = props.getProperty("pythonCommand")
                    ?.takeIf { it.isNotBlank() } ?: defaults.pythonCommand,
                bridgeDir = props.getProperty("bridgeDir")
                    ?.takeIf { it.isNotBlank() } ?: defaults.bridgeDir,
                autoSync = props.getProperty("autoSync")?.toBooleanStrictOrNull()
                    ?: defaults.autoSync,
                lastSyncAt = props.getProperty("lastSyncAt")?.toLongOrNull()
                    ?: defaults.lastSyncAt,
                spatialPostersUrl = props.getProperty("spatialPostersUrl")
                    ?: defaults.spatialPostersUrl,
                spatialPostersConnected =
                    props.getProperty("spatialPostersConnected")
                        ?.toBooleanStrictOrNull()
                        ?: defaults.spatialPostersConnected,
            )
        }
    }
}
