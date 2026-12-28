package com.tgserver.streamer.desktop

import java.io.File

/**
 * OS-appropriate locations for desktop state.
 *
 * Windows: %APPDATA%\NoxMedia (data), %LOCALAPPDATA%\NoxMedia\Cache
 * macOS:   ~/Library/Application Support/NoxMedia, ~/Library/Caches/NoxMedia
 * Linux:   $XDG_DATA_HOME/NoxMedia or ~/.local/share/NoxMedia,
 *          $XDG_CACHE_HOME/NoxMedia or ~/.cache/NoxMedia
 *
 * NOXMEDIA_DATA_DIR overrides the data directory on every OS, which is
 * handy for portable installs and tests.
 */
object AppPaths {

    private val osName: String = System.getProperty("os.name").orEmpty().lowercase()
    val isWindows: Boolean = osName.contains("win")
    val isMac: Boolean = osName.contains("mac") || osName.contains("darwin")

    val osLabel: String = when {
        isWindows -> "Windows"
        isMac -> "macOS"
        else -> "Linux"
    }

    private fun env(name: String): String? =
        System.getenv(name)?.takeIf { it.isNotBlank() }

    private val home: File = File(System.getProperty("user.home").orEmpty())

    val dataDir: File = run {
        env("NOXMEDIA_DATA_DIR")?.let { return@run File(it) }
        when {
            isWindows -> File(env("APPDATA") ?: File(home, "AppData/Roaming").path, "NoxMedia")
            isMac -> File(home, "Library/Application Support/NoxMedia")
            else -> File(env("XDG_DATA_HOME") ?: File(home, ".local/share").path, "NoxMedia")
        }
    }

    val cacheDir: File = when {
        isWindows -> File(env("LOCALAPPDATA") ?: File(home, "AppData/Local").path, "NoxMedia/Cache")
        isMac -> File(home, "Library/Caches/NoxMedia")
        else -> File(env("XDG_CACHE_HOME") ?: File(home, ".cache").path, "NoxMedia")
    }

    val configDir: File = when {
        isWindows -> dataDir
        isMac -> dataDir
        else -> File(env("XDG_CONFIG_HOME") ?: File(home, ".config").path, "NoxMedia")
    }

    val settingsFile: File get() = File(configDir, "desktop.properties")
    val sessionDir: File get() = File(dataDir, "session")
    val logsDir: File get() = File(dataDir, "logs")
    val sidecarDir: File get() = File(dataDir, "sidecar")

    fun ensureDirectories() {
        listOf(dataDir, cacheDir, configDir, sessionDir, logsDir, sidecarDir)
            .forEach { it.mkdirs() }
    }

    /**
     * Locates the shared Python bridge (app/src/main/python) in a source
     * checkout. Packaged builds will bundle the bridge next to the app;
     * until then NOXMEDIA_BRIDGE_DIR or running from the repo root works.
     */
    fun detectBridgeDir(): File? {
        env("NOXMEDIA_BRIDGE_DIR")?.let { candidate ->
            val dir = File(candidate)
            if (File(dir, "tg_bridge.py").isFile) return dir
        }
        var dir: File? = File(System.getProperty("user.dir").orEmpty()).absoluteFile
        while (dir != null) {
            val candidate = File(dir, "app/src/main/python")
            if (File(candidate, "tg_bridge.py").isFile) return candidate
            dir = dir.parentFile
        }
        return null
    }

    fun defaultPythonCommand(): String =
        env("NOXMEDIA_PYTHON") ?: if (isWindows) "python" else "python3"
}
