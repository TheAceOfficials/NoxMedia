package com.tgserver.streamer.desktop

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

enum class SidecarState { STOPPED, STARTING, RUNNING, FAILED }

/**
 * Owns the Python sidecar process that hosts the shared tg_bridge on
 * desktop. Communication is one JSON object per line over stdin/stdout;
 * sidecar logs arrive on stderr and are forwarded to [onLog].
 *
 * All methods block, so call them from a background thread, never the UI
 * thread.
 */
class SidecarManager(
    private val onLog: (String) -> Unit,
    private val onStateChanged: (SidecarState) -> Unit,
) {
    @Volatile
    var state: SidecarState = SidecarState.STOPPED
        private set

    private var process: Process? = null
    private var writer: BufferedWriter? = null
    private val nextId = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, PendingRequest>()

    private class PendingRequest {
        val latch = CountDownLatch(1)

        @Volatile
        var response: String? = null
    }

    private fun setState(newState: SidecarState) {
        state = newState
        onStateChanged(newState)
    }

    /** Extracts the bundled sidecar script into the data directory. */
    private fun extractSidecarScript(): File {
        AppPaths.ensureDirectories()
        val target = File(AppPaths.sidecarDir, "nox_sidecar.py")
        val resource = javaClass.getResourceAsStream("/sidecar/nox_sidecar.py")
            ?: error("Bundled sidecar script /sidecar/nox_sidecar.py not found")
        resource.use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        }
        return target
    }

    /**
     * Extracts the bundled Python bridge (/bridge resources, copied from
     * app/src/main/python at build time) into sidecarDir/bridge and
     * returns that directory, or null when the resources are missing
     * (for example an older build without the bridge bundle).
     */
    private fun extractBundledBridge(): File? {
        AppPaths.ensureDirectories()
        val bridgeDir = File(AppPaths.sidecarDir, "bridge")
        bridgeDir.mkdirs()
        for (name in listOf("tg_bridge.py", "media_parser.py")) {
            val resource = javaClass.getResourceAsStream("/bridge/$name")
                ?: return null
            resource.use { input ->
                File(bridgeDir, name).outputStream().use { output ->
                    input.copyTo(output)
                }
            }
        }
        return bridgeDir
    }

    fun start(settings: DesktopSettings): String {
        if (state == SidecarState.RUNNING || state == SidecarState.STARTING) {
            return "Sidecar is already running"
        }
        setState(SidecarState.STARTING)
        return try {
            val script = extractSidecarScript()
            val command = mutableListOf(
                settings.pythonCommand,
                "-u",
                script.absolutePath,
            )
            val bridgeDir = settings.bridgeDir.takeIf { it.isNotBlank() }
                ?: extractBundledBridge()?.absolutePath
            if (bridgeDir != null) {
                command += listOf("--bridge-dir", bridgeDir)
            } else {
                onLog("Bundled Python bridge resources not found; " +
                    "set the bridge directory in settings")
            }
            onLog("Starting sidecar: ${command.joinToString(" ")}")
            val proc = ProcessBuilder(command)
                .directory(AppPaths.dataDir)
                .redirectErrorStream(false)
                .start()
            process = proc
            writer = BufferedWriter(OutputStreamWriter(proc.outputStream, Charsets.UTF_8))

            thread(name = "nox-sidecar-stdout", isDaemon = true) {
                BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))
                    .forEachLine { line -> handleResponseLine(line) }
            }
            thread(name = "nox-sidecar-stderr", isDaemon = true) {
                BufferedReader(InputStreamReader(proc.errorStream, Charsets.UTF_8))
                    .forEachLine { line -> onLog(line) }
            }
            thread(name = "nox-sidecar-exit", isDaemon = true) {
                val code = proc.waitFor()
                if (state == SidecarState.RUNNING || state == SidecarState.STARTING) {
                    onLog("Sidecar exited with code $code")
                    setState(SidecarState.FAILED)
                }
                pending.values.forEach { it.latch.countDown() }
                pending.clear()
            }

            val ping = request("ping", "{}", timeoutSeconds = 15)
            setState(SidecarState.RUNNING)
            "Sidecar running. Health: $ping"
        } catch (e: Exception) {
            onLog("Sidecar failed to start: ${e.message}")
            setState(SidecarState.FAILED)
            stopInternal()
            "Sidecar failed to start: ${e.message}"
        }
    }

    fun stop(): String {
        if (state == SidecarState.STOPPED) return "Sidecar is not running"
        runCatching { request("shutdown", "{}", timeoutSeconds = 3) }
        stopInternal()
        setState(SidecarState.STOPPED)
        return "Sidecar stopped"
    }

    private fun stopInternal() {
        runCatching { writer?.close() }
        writer = null
        process?.let { proc ->
            proc.destroy()
            if (!proc.waitFor(3, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
            }
        }
        process = null
    }

    private fun handleResponseLine(line: String) {
        val id = Regex(""""id"\s*:\s*(\d+)""").find(line)
            ?.groupValues?.get(1)?.toIntOrNull()
        val pendingRequest = id?.let { pending.remove(it) }
        if (pendingRequest != null) {
            pendingRequest.response = line
            pendingRequest.latch.countDown()
        } else {
            onLog("Sidecar: $line")
        }
    }

    /**
     * Sends one JSON-RPC request and waits for the matching response line.
     * [paramsJson] is a raw JSON object; callers build it from escaped
     * values (see [jsonString]).
     */
    fun request(method: String, paramsJson: String, timeoutSeconds: Long = 30): String {
        val out = writer ?: error("Sidecar is not running")
        val id = nextId.getAndIncrement()
        val pendingRequest = PendingRequest()
        pending[id] = pendingRequest
        synchronized(out) {
            out.write("""{"id":$id,"method":"$method","params":$paramsJson}""")
            out.newLine()
            out.flush()
        }
        if (!pendingRequest.latch.await(timeoutSeconds, TimeUnit.SECONDS)) {
            pending.remove(id)
            error("Sidecar did not answer '$method' within ${timeoutSeconds}s")
        }
        return pendingRequest.response ?: error("Sidecar closed the connection")
    }

    /**
     * Typed JSON-RPC call: sends [params] and returns the result object.
     * Throws with the sidecar's error message when the call fails, so
     * bridge errors (including a missing Pyrogram install) surface in
     * the UI instead of being swallowed.
     */
    fun call(
        method: String,
        params: JsonObject = JsonObject(),
        timeoutSeconds: Long = 60,
    ): JsonObject {
        val raw = request(method, GSON.toJson(params), timeoutSeconds)
        val envelope = JsonParser.parseString(raw).asJsonObject
        envelope.get("error")?.takeIf { !it.isJsonNull }?.let {
            error(it.asString)
        }
        val result = envelope.get("result")
        return if (result != null && result.isJsonObject) {
            result.asJsonObject
        } else {
            JsonObject().apply { add("value", result) }
        }
    }

    /** Auth params shared by most bridge calls. Never logged. */
    fun authParams(): JsonObject = JsonObject().apply {
        addProperty("apiId", DesktopStore.account.apiId)
        addProperty("apiHash", DesktopStore.account.apiHash)
        addProperty("session", DesktopStore.sessionString())
    }

    fun configure(settings: DesktopSettings): String {
        val params = "{" +
            "\"cacheDir\":${jsonString(AppPaths.cacheDir.absolutePath)}," +
            "\"maxDiskMb\":1024," +
            "\"bufferMb\":64," +
            "\"sessionCount\":${settings.sessionCount}," +
            "\"logFile\":${jsonString(File(AppPaths.logsDir, "stream.log").absolutePath)}" +
            "}"
        return request("configure", params)
    }

    companion object {
        private val GSON = Gson()
        fun jsonString(value: String): String = buildString {
            append('"')
            for (ch in value) {
                when (ch) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(ch)
                }
            }
            append('"')
        }
    }
}
