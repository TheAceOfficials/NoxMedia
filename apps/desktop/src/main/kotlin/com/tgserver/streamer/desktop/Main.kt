package com.tgserver.streamer.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.google.gson.JsonObject
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import kotlin.concurrent.thread

fun main() {
    AppPaths.ensureDirectories()
    application {
        Window(
            onCloseRequest = ::exitApplication,
            title = "NoxMedia",
            state = rememberWindowState(width = 1180.dp, height = 780.dp),
        ) {
            window.minimumSize = java.awt.Dimension(880, 600)
            NoxDesktopTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = NoxColors.Background,
                    contentColor = NoxColors.TextPrimary,
                ) {
                    DesktopApp()
                }
            }
        }
    }
}

private enum class Page(val label: String, val glyph: String) {
    DASHBOARD("Dashboard", "D"),
    LIBRARY("Library", "L"),
    CHANNELS("Channels", "C"),
    SETTINGS("Settings", "S"),
    LOGS("Logs", ">_"),
}

@Composable
private fun DesktopApp() {
    var settings by remember { mutableStateOf(DesktopSettings.load()) }
    var sidecarState by remember { mutableStateOf(SidecarState.STOPPED) }
    var status by remember { mutableStateOf("Media server is stopped. Start it to stream to Infuse, Jellyfin and Stremio clients.") }
    var statusIsError by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var busyLabel by remember { mutableStateOf("") }
    var logs by remember { mutableStateOf<List<String>>(emptyList()) }
    var accountVersion by remember { mutableStateOf(0) }
    val account = remember(accountVersion) { DesktopStore.account }
    var page by remember { mutableStateOf(Page.DASHBOARD) }

    var apiIdText by remember { mutableStateOf(account.apiId.takeIf { it != 0 }?.toString().orEmpty()) }
    var apiHashText by remember { mutableStateOf(account.apiHash) }
    var phoneText by remember { mutableStateOf(account.phone) }
    var codeText by remember { mutableStateOf("") }
    var passwordText by remember { mutableStateOf("") }
    var channelText by remember { mutableStateOf("") }
    var bridgeError by remember { mutableStateOf<String?>(null) }
    var libraryQuery by remember { mutableStateOf("") }
    var libraryFilter by remember { mutableStateOf("All") }

    val sidecar = remember {
        SidecarManager(
            onLog = { line -> logs = (logs + line).takeLast(400) },
            onStateChanged = { newState -> sidecarState = newState },
        )
    }
    val httpServer = remember {
        DesktopServer(sidecar) { line -> logs = (logs + line).takeLast(400) }
    }

    fun refreshAccount() {
        accountVersion++
    }

    fun runInBackground(label: String, block: () -> String) {
        busy = true
        busyLabel = label
        thread(name = "nox-desktop-action", isDaemon = true) {
            val result = runCatching(block)
                .getOrElse { e -> "Error: ${e.message}" }
            status = result
            statusIsError = result.startsWith("Error")
            busy = false
            busyLabel = ""
            refreshAccount()
        }
    }

    fun ensureSidecar(): String {
        if (sidecar.state != SidecarState.RUNNING) {
            val started = sidecar.start(settings)
            if (sidecar.state != SidecarState.RUNNING) return started
            runCatching { sidecar.configure(settings) }
            val ping = runCatching { sidecar.call("ping", timeoutSeconds = 15) }.getOrNull()
            bridgeError = ping?.get("bridgeError")?.takeIf { !it.isJsonNull }?.asString
        }
        return ""
    }

    fun saveCredentials() {
        DesktopStore.account.apiId = apiIdText.toIntOrNull() ?: 0
        DesktopStore.account.apiHash = apiHashText.trim()
        DesktopStore.account.phone = phoneText.trim()
        DesktopStore.save()
    }

    fun handleAuthResult(result: JsonObject, action: String): String {
        return when (val authStatus = result.str("status")) {
            "success" -> {
                val session = result.str("session_string")
                if (session.isNotBlank()) DesktopStore.saveSession(session)
                DesktopStore.account.userId = result.long("user_id")
                DesktopStore.account.firstName = result.str("first_name")
                DesktopStore.account.username = result.str("username")
                DesktopStore.save()
                "$action successful. Logged in as " +
                    DesktopStore.account.firstName.ifBlank { "Telegram user" } +
                    if (DesktopStore.account.channels.isEmpty()) {
                        ". Go to Settings > Sync and tap Restore from sync " +
                            "to bring your channels and library from your phone."
                    } else {
                        "."
                    }
            }
            "2fa_required" ->
                "Two-step verification is on: enter your 2FA password below and tap Verify password."
            else -> "Error: " + result.str("error", "$action failed ($authStatus)")
        }
    }

    fun startServer() {
        runInBackground("Starting server") {
            val result = sidecar.start(settings)
            if (sidecar.state == SidecarState.RUNNING) {
                runCatching { sidecar.configure(settings) }
                val ping = runCatching {
                    sidecar.call("ping", timeoutSeconds = 15)
                }.getOrNull()
                bridgeError = ping?.get("bridgeError")
                    ?.takeIf { !it.isJsonNull }?.asString
                val httpResult = runCatching {
                    httpServer.start(settings.port)
                }.getOrElse { e ->
                    "HTTP server failed to start: ${e.message}"
                }
                "$result $httpResult"
            } else {
                result
            }
        }
    }

    fun syncUpload(auto: Boolean = false) {
        if (!DesktopStore.isLoggedIn()) {
            if (!auto) {
                status = "Error: log in to Telegram first, then sync."
                statusIsError = true
            }
            return
        }
        runInBackground(if (auto) "Auto-syncing" else "Syncing to Telegram") {
            ensureSidecar().ifBlank {
                val file = DesktopSync.writePayloadFile(settings)
                val params = sidecar.authParams().apply {
                    addProperty("filePath", file.absolutePath)
                    addProperty(
                        "caption",
                        "#NoxMediaBackup NoxMedia sync from " +
                            DesktopSync.deviceName() + " - " +
                            "${DesktopStore.account.channels.size} channels, " +
                            "${DesktopStore.account.items.size} items",
                    )
                    addProperty("destination", "me")
                }
                val result = sidecar.call("upload_backup", params, timeoutSeconds = 90)
                if (result.str("status") == "success") {
                    settings = settings.copy(
                        lastSyncAt = System.currentTimeMillis(),
                    ).also { it.save() }
                    "Synced to Telegram Saved Messages: " +
                        "${DesktopStore.account.channels.size} channels, " +
                        "${DesktopStore.account.items.size} library items. " +
                        "Your phone will pick this up on its next sync."
                } else {
                    "Error: " + result.str("error", "Sync upload failed")
                }
            }
        }
    }

    fun syncRestore() {
        if (!DesktopStore.isLoggedIn()) {
            status = "Error: log in to Telegram first, then restore."
            statusIsError = true
            return
        }
        runInBackground("Restoring from sync") {
            ensureSidecar().ifBlank {
                DesktopSync.writePreRestoreBackup(settings)
                val target = java.io.File(
                    AppPaths.dataDir, "noxmedia_sync_download.json",
                )
                val params = sidecar.authParams().apply {
                    addProperty("filePath", target.absolutePath)
                    addProperty("source", "me")
                    addProperty("minTimestamp", 0)
                }
                val result = sidecar.call("fetch_backup", params, timeoutSeconds = 90)
                when (result.str("status")) {
                    "success" -> {
                        val outcome = DesktopSync.applyPayload(
                            target.readText(), settings,
                        )
                        settings = outcome.settings.copy(
                            lastSyncAt = System.currentTimeMillis(),
                        ).also { it.save() }
                        outcome.message +
                            " Restart the server to apply synced port/sessions."
                    }
                    "not_found" ->
                        "Error: no sync backup found in Saved Messages yet. " +
                            "Open NoxMedia on your phone and run a backup/sync first."
                    else -> "Error: " + result.str("error", "Restore failed")
                }
            }
        }
    }

    fun maybeAutoSync() {
        if (settings.autoSync && DesktopStore.isLoggedIn()) syncUpload(auto = true)
    }

    val serverRunning = sidecarState == SidecarState.RUNNING
    val lanUrl = if (httpServer.isRunning) httpServer.lanUrl() else null

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val compact = maxWidth < 900.dp
        Row(modifier = Modifier.fillMaxSize()) {
            if (!compact) {
                Sidebar(
                    page = page,
                    onPage = { page = it },
                    account = account,
                    libraryCount = account.items.size,
                    channelCount = account.channels.size,
                    serverRunning = serverRunning,
                    sidecarState = sidecarState,
                )
            }
            Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                TopBar(
                    page = page,
                    serverRunning = serverRunning,
                    sidecarState = sidecarState,
                    lanUrl = lanUrl,
                    busy = busy,
                    busyLabel = busyLabel,
                )
                if (compact) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Page.entries.forEach { entry ->
                            Chip(entry.label, page == entry) { page = entry }
                        }
                    }
                }
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 28.dp, vertical = 22.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                ) {
                    MessageBanner(status, statusIsError)
                    bridgeError?.let { error ->
                        MessageBanner(
                            "Python bridge could not load: $error\n" +
                                "Install the bridge dependencies, then restart the server:\n" +
                                "pip install pyrogram tgcrypto",
                            isError = true,
                        )
                    }
                    when (page) {
                        Page.DASHBOARD -> DashboardPage(
                            account = account,
                            settings = settings,
                            sidecarState = sidecarState,
                            serverRunning = serverRunning,
                            lanUrl = lanUrl,
                            busy = busy,
                            onStart = { startServer() },
                            onStop = {
                                runInBackground("Stopping server") {
                                    httpServer.stop()
                                    sidecar.stop() + " HTTP server stopped."
                                }
                            },
                            onHealth = {
                                runInBackground("Checking health") {
                                    val ping = sidecar.call("ping", timeoutSeconds = 15)
                                    bridgeError = ping.get("bridgeError")
                                        ?.takeIf { !it.isJsonNull }?.asString
                                    "Health: $ping"
                                }
                            },
                            onConfigure = {
                                runInBackground("Configuring bridge") {
                                    "Configure: " + sidecar.configure(settings)
                                }
                            },
                            apiIdText = apiIdText,
                            onApiId = { apiIdText = it.filter { ch -> ch.isDigit() } },
                            apiHashText = apiHashText,
                            onApiHash = { apiHashText = it },
                            phoneText = phoneText,
                            onPhone = { phoneText = it },
                            codeText = codeText,
                            onCode = { codeText = it },
                            passwordText = passwordText,
                            onPassword = { passwordText = it },
                            onSendCode = {
                                runInBackground("Sending login code") {
                                    saveCredentials()
                                    ensureSidecar().ifBlank {
                                        val params = JsonObject().apply {
                                            addProperty("apiId", DesktopStore.account.apiId)
                                            addProperty("apiHash", DesktopStore.account.apiHash)
                                            addProperty("phone", DesktopStore.account.phone)
                                        }
                                        // 100s: login may fall back across
                                        // Telegram DCs if one is unreachable.
                                        val result = sidecar.call(
                                            "send_code", params, timeoutSeconds = 100,
                                        )
                                        if (result.str("status") == "success") {
                                            "Login code sent to " +
                                                "${DesktopStore.account.phone}. Enter it below."
                                        } else {
                                            "Error: " + result.str("error")
                                                .ifBlank { "Could not send code. Please share the app log." }
                                        }
                                    }
                                }
                            },
                            onResendCode = {
                                runInBackground("Resending login code") {
                                    ensureSidecar().ifBlank {
                                        val result = sidecar.call(
                                            "resend_code", timeoutSeconds = 60,
                                        )
                                        if (result.str("status") == "success") {
                                            "Login code resent."
                                        } else {
                                            "Error: " + result.str("error")
                                                .ifBlank { "Could not resend code. Please share the app log." }
                                        }
                                    }
                                }
                            },
                            onVerifyCode = {
                                runInBackground("Verifying code") {
                                    ensureSidecar().ifBlank {
                                        val params = JsonObject().apply {
                                            addProperty("code", codeText.trim())
                                        }
                                        handleAuthResult(
                                            sidecar.call(
                                                "verify_code", params, timeoutSeconds = 60,
                                            ),
                                            "Login",
                                        )
                                    }
                                }
                            },
                            onVerifyPassword = {
                                runInBackground("Verifying password") {
                                    ensureSidecar().ifBlank {
                                        val params = JsonObject().apply {
                                            addProperty("password", passwordText)
                                        }
                                        val message = handleAuthResult(
                                            sidecar.call(
                                                "check_password", params, timeoutSeconds = 60,
                                            ),
                                            "Login",
                                        )
                                        passwordText = ""
                                        message
                                    }
                                }
                            },
                        )

                        Page.LIBRARY -> LibraryPage(
                            account = account,
                            query = libraryQuery,
                            onQuery = { libraryQuery = it },
                            filter = libraryFilter,
                            onFilter = { libraryFilter = it },
                            onGoChannels = { page = Page.CHANNELS },
                        )

                        Page.CHANNELS -> ChannelsPage(
                            account = account,
                            channelText = channelText,
                            onChannelText = { channelText = it },
                            busy = busy,
                            onAddChannel = {
                                runInBackground("Adding channel") {
                                    saveCredentials()
                                    ensureSidecar().ifBlank {
                                        val params = sidecar.authParams().apply {
                                            addProperty("identifier", channelText.trim())
                                        }
                                        val result = sidecar.call(
                                            "resolve_channel", params, timeoutSeconds = 60,
                                        )
                                        if (result.str("status") != "success") {
                                            "Error: " +
                                                result.str("error", "Channel not found")
                                        } else {
                                            val channel = DesktopChannel(
                                                id = result.long("id"),
                                                title = result.str("title"),
                                                username = result.str("username"),
                                                type = result.str("type"),
                                            )
                                            val existing = DesktopStore.account.channels
                                                .indexOfFirst { it.id == channel.id }
                                            if (existing >= 0) {
                                                DesktopStore.account.channels[existing] =
                                                    channel
                                            } else {
                                                DesktopStore.account.channels.add(channel)
                                            }
                                            DesktopStore.save()
                                            channelText = ""
                                            maybeAutoSync()
                                            "Channel added: ${channel.title} (${channel.id})"
                                        }
                                    }
                                }
                            },
                            onScanChannel = { channel ->
                                runInBackground("Scanning ${channel.title}") {
                                    ensureSidecar().ifBlank {
                                        // Resume an interrupted scan where
                                        // it stopped instead of restarting
                                        // from the newest message.
                                        val checkpoint =
                                            DesktopStore.loadScanCheckpoint(channel.id)
                                        var offsetId = checkpoint?.nextOffsetId ?: 0
                                        var batches = checkpoint?.batches ?: 0
                                        if (checkpoint != null) {
                                            status = "Resuming scan of " +
                                                "${channel.title} from batch " +
                                                "${batches + 1}..."
                                            statusIsError = false
                                        }
                                        while (true) {
                                            val params = sidecar.authParams().apply {
                                                addProperty("channelId", channel.id)
                                                addProperty("offsetId", offsetId)
                                                addProperty("limit", 100)
                                                addProperty("isAnime", channel.isAnime)
                                                addProperty("minId", 0)
                                            }
                                            val result = sidecar.call(
                                                "scan_channel_batch",
                                                params,
                                                timeoutSeconds = 90,
                                            )
                                            when (result.str("status")) {
                                                "success" -> Unit
                                                "flood_wait" -> {
                                                    val wait = result.int("wait_seconds", 30)
                                                    status = "Telegram rate limit: " +
                                                        "waiting ${wait}s..."
                                                    statusIsError = false
                                                    Thread.sleep((wait + 1) * 1000L)
                                                    continue
                                                }
                                                else -> return@ifBlank "Error: " +
                                                    result.str("error", "Scan failed")
                                            }
                                            DesktopStore.mergeScanBatch(channel, result)
                                            batches++
                                            // Persist progress after every
                                            // batch; cleared on completion.
                                            val nextOffset = result.int("last_msg_id")
                                            if (result.bool("has_more") && nextOffset > 0) {
                                                DesktopStore.saveScanCheckpoint(
                                                    channel.id,
                                                    DesktopStore.ScanCheckpoint(
                                                        nextOffsetId = nextOffset,
                                                        batches = batches,
                                                    ),
                                                )
                                            }
                                            status = "Scanning ${channel.title}: " +
                                                "batch $batches, " +
                                                "${DesktopStore.account.items.size} " +
                                                "items in library..."
                                            statusIsError = false
                                            refreshAccount()
                                            val hasMore = result.bool("has_more")
                                            val lastMsgId = result.int("last_msg_id")
                                            if (!hasMore || lastMsgId <= 0 ||
                                                lastMsgId == offsetId
                                            ) break
                                            offsetId = lastMsgId
                                        }
                                        DesktopStore.saveScanCheckpoint(channel.id, null)
                                        maybeAutoSync()
                                        "Scan complete: ${channel.title}, " +
                                            "${DesktopStore.account.items.count {
                                                it.channelId == channel.id
                                            }} items in library ($batches batches)."
                                    }
                                }
                            },
                            onToggleAnime = { channel, enabled ->
                                channel.isAnime = enabled
                                DesktopStore.save()
                                refreshAccount()
                            },
                        )

                        Page.SETTINGS -> SettingsPage(
                            settings = settings,
                            busy = busy,
                            loggedIn = DesktopStore.isLoggedIn(),
                            channelCount = account.channels.size,
                            itemCount = account.items.size,
                            onSettings = { updated ->
                                settings = updated.also { it.save() }
                            },
                            onSyncUpload = { syncUpload() },
                            onSyncRestore = { syncRestore() },
                        )

                        Page.LOGS -> LogsPage(
                            logs = logs,
                            onClear = { logs = emptyList() },
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                }
            }
        }
    }
}

@Composable
private fun Sidebar(
    page: Page,
    onPage: (Page) -> Unit,
    account: DesktopAccount,
    libraryCount: Int,
    channelCount: Int,
    serverRunning: Boolean,
    sidecarState: SidecarState,
) {
    Column(
        modifier = Modifier
            .width(264.dp)
            .fillMaxHeight()
            .background(NoxColors.Sidebar)
            .border(1.dp, NoxColors.Border)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier.padding(bottom = 6.dp),
        ) {
            NoxLogo(44)
            Column {
                Text("NoxMedia", style = MaterialTheme.typography.titleLarge)
                Text(
                    "DESKTOP · ${AppPaths.osLabel.uppercase()}",
                    style = MaterialTheme.typography.labelSmall,
                    color = NoxColors.TextTertiary,
                )
            }
        }
        Spacer(Modifier.height(14.dp))
        Page.entries.forEach { entry ->
            NavItem(
                label = entry.label,
                glyph = entry.glyph,
                selected = page == entry,
                badge = when (entry) {
                    Page.LIBRARY -> libraryCount.takeIf { it > 0 }?.toString()
                    Page.CHANNELS -> channelCount.takeIf { it > 0 }?.toString()
                    else -> null
                },
                onClick = { onPage(entry) },
            )
        }
        Spacer(Modifier.weight(1f))
        NoxCard(modifier = Modifier.fillMaxWidth(), elevated = true) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                StatusDot(
                    when {
                        serverRunning -> NoxColors.Green
                        sidecarState == SidecarState.FAILED -> NoxColors.Red
                        sidecarState == SidecarState.STARTING -> NoxColors.Amber
                        else -> NoxColors.TextTertiary
                    },
                )
                Column {
                    Text(
                        if (serverRunning) "Server online" else "Server offline",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        if (DesktopStore.isLoggedIn()) {
                            "Logged in as " +
                                account.firstName.ifBlank { account.username }
                        } else {
                            "Telegram not connected"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = NoxColors.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        Text(
            "Jellyfin · Stremio · Infuse",
            style = MaterialTheme.typography.labelSmall,
            color = NoxColors.TextTertiary,
        )
    }
}

@Composable
private fun TopBar(
    page: Page,
    serverRunning: Boolean,
    sidecarState: SidecarState,
    lanUrl: String?,
    busy: Boolean,
    busyLabel: String,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(NoxColors.Background)
            .border(1.dp, NoxColors.Border)
            .padding(horizontal = 28.dp, vertical = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(page.label, style = MaterialTheme.typography.headlineMedium)
            Text(
                when (page) {
                    Page.DASHBOARD -> "Your Telegram channels, served to every screen at home."
                    Page.LIBRARY -> "Everything scanned from your channels."
                    Page.CHANNELS -> "Add channels and scan them into the library."
                    Page.SETTINGS -> "Server, streaming and Python bridge preferences."
                    Page.LOGS -> "Sidecar and HTTP server activity."
                },
                style = MaterialTheme.typography.bodySmall,
                color = NoxColors.TextSecondary,
            )
        }
        if (busy) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    color = NoxColors.Silver,
                    strokeWidth = 2.dp,
                )
                Text(
                    busyLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = NoxColors.TextSecondary,
                )
            }
        }
        if (lanUrl != null) {
            StatusPill(lanUrl, NoxColors.Blue)
        }
        StatusPill(
            text = when {
                serverRunning -> "Online"
                sidecarState == SidecarState.STARTING -> "Starting"
                sidecarState == SidecarState.FAILED -> "Failed"
                else -> "Offline"
            },
            color = when {
                serverRunning -> NoxColors.Green
                sidecarState == SidecarState.STARTING -> NoxColors.Amber
                sidecarState == SidecarState.FAILED -> NoxColors.Red
                else -> NoxColors.TextTertiary
            },
        )
    }
}

@Composable
private fun DashboardPage(
    account: DesktopAccount,
    settings: DesktopSettings,
    sidecarState: SidecarState,
    serverRunning: Boolean,
    lanUrl: String?,
    busy: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onHealth: () -> Unit,
    onConfigure: () -> Unit,
    apiIdText: String,
    onApiId: (String) -> Unit,
    apiHashText: String,
    onApiHash: (String) -> Unit,
    phoneText: String,
    onPhone: (String) -> Unit,
    codeText: String,
    onCode: (String) -> Unit,
    passwordText: String,
    onPassword: (String) -> Unit,
    onSendCode: () -> Unit,
    onResendCode: () -> Unit,
    onVerifyCode: () -> Unit,
    onVerifyPassword: () -> Unit,
) {
    // Hero server card
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(
                Brush.linearGradient(
                    listOf(Color(0xFF1C1C22), Color(0xFF101014)),
                ),
            )
            .border(1.dp, NoxColors.BorderSilver, RoundedCornerShape(24.dp))
            .padding(26.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                NoxLogo(52)
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        if (serverRunning) "Media server is live" else "Media server",
                        style = MaterialTheme.typography.headlineMedium,
                    )
                    Text(
                        if (serverRunning) {
                            "Infuse, Jellyfin and Stremio clients can connect now."
                        } else {
                            "Start the server to stream your Telegram library " +
                                "to Infuse, Jellyfin and Stremio."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = NoxColors.TextSecondary,
                    )
                }
                StatusPill(
                    text = sidecarState.name.lowercase()
                        .replaceFirstChar { it.uppercase() },
                    color = when {
                        serverRunning -> NoxColors.Green
                        sidecarState == SidecarState.FAILED -> NoxColors.Red
                        sidecarState == SidecarState.STARTING -> NoxColors.Amber
                        else -> NoxColors.TextTertiary
                    },
                )
            }
            if (lanUrl != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(NoxColors.Background.copy(alpha = 0.55f))
                        .border(1.dp, NoxColors.Border, RoundedCornerShape(16.dp))
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "CONNECT YOUR PLAYER",
                            style = MaterialTheme.typography.labelSmall,
                            color = NoxColors.TextTertiary,
                        )
                        Text(
                            lanUrl,
                            style = MaterialTheme.typography.titleMedium,
                            fontFamily = FontFamily.Monospace,
                        )
                        Text(
                            "Jellyfin server · port ${settings.port} · " +
                                "any username · blank password · Library Mode ON",
                            style = MaterialTheme.typography.bodySmall,
                            color = NoxColors.TextSecondary,
                        )
                    }
                    SecondaryButton(
                        text = "Copy URL",
                        onClick = {
                            runCatching {
                                Toolkit.getDefaultToolkit().systemClipboard
                                    .setContents(StringSelection(lanUrl), null)
                            }
                        },
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (serverRunning) {
                    PrimaryButton(
                        text = "Stop server",
                        onClick = onStop,
                        busy = busy,
                    )
                } else {
                    PrimaryButton(
                        text = "Start server",
                        onClick = onStart,
                        enabled = sidecarState == SidecarState.STOPPED ||
                            sidecarState == SidecarState.FAILED,
                        busy = busy,
                    )
                }
                SecondaryButton(
                    text = "Health check",
                    onClick = onHealth,
                    enabled = serverRunning && !busy,
                )
                SecondaryButton(
                    text = "Configure bridge",
                    onClick = onConfigure,
                    enabled = serverRunning && !busy,
                )
            }
        }
    }

    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        StatTile(
            label = "Library",
            value = account.items.size.toString(),
            hint = "titles ready to stream",
            modifier = Modifier.weight(1f),
        )
        StatTile(
            label = "Channels",
            value = account.channels.size.toString(),
            hint = "Telegram sources connected",
            modifier = Modifier.weight(1f),
        )
        StatTile(
            label = "Sessions",
            value = settings.sessionCount.toString(),
            hint = "parallel stream connections",
            modifier = Modifier.weight(1f),
        )
        StatTile(
            label = "Port",
            value = settings.port.toString(),
            hint = "Jellyfin + Stremio server",
            modifier = Modifier.weight(1f),
        )
    }

    // Telegram account / login
    NoxCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    SectionTitle(
                        "Telegram account",
                        "Your channels become the library. Credentials stay on this computer.",
                    )
                }
                if (DesktopStore.isLoggedIn()) {
                    StatusPill(
                        "Logged in as " +
                            account.firstName.ifBlank { account.username } +
                            if (account.username.isNotBlank()) {
                                " (@${account.username})"
                            } else {
                                ""
                            },
                        NoxColors.Green,
                    )
                } else {
                    StatusPill("Not connected", NoxColors.Amber)
                }
            }

            StepLabel(1, "API credentials from my.telegram.org")
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                NoxTextField(
                    value = apiIdText,
                    onValueChange = onApiId,
                    label = "API ID",
                    placeholder = "12345678",
                    keyboardType = KeyboardType.Number,
                    modifier = Modifier.weight(1f),
                )
                NoxTextField(
                    value = apiHashText,
                    onValueChange = onApiHash,
                    label = "API hash",
                    placeholder = "Your API hash",
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.weight(1f),
                )
            }

            StepLabel(2, "Phone number and login code")
            Row(
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                NoxTextField(
                    value = phoneText,
                    onValueChange = onPhone,
                    label = "Phone number",
                    placeholder = "+91 98765 43210",
                    supportingText = "With country code",
                    keyboardType = KeyboardType.Phone,
                    modifier = Modifier.weight(1f),
                )
                PrimaryButton(
                    text = "Send code",
                    onClick = onSendCode,
                    busy = busy,
                )
                SecondaryButton(
                    text = "Resend",
                    onClick = onResendCode,
                    enabled = !busy,
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                NoxTextField(
                    value = codeText,
                    onValueChange = onCode,
                    label = "Login code",
                    placeholder = "Code from Telegram",
                    keyboardType = KeyboardType.Number,
                    modifier = Modifier.weight(1f),
                )
                PrimaryButton(
                    text = "Verify code",
                    onClick = onVerifyCode,
                    busy = busy,
                )
            }

            StepLabel(3, "Two-step verification (only if enabled)")
            Row(
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                NoxTextField(
                    value = passwordText,
                    onValueChange = onPassword,
                    label = "2FA password",
                    placeholder = "Only needed when Telegram asks",
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.weight(1f),
                )
                SecondaryButton(
                    text = "Verify password",
                    onClick = onVerifyPassword,
                    enabled = !busy,
                )
            }
        }
    }
}

@Composable
private fun StepLabel(number: Int, text: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(24.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(NoxColors.Yellow),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                number.toString(),
                color = NoxColors.Background,
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp,
            )
        }
        Text(text, style = MaterialTheme.typography.titleSmall)
    }
}

@Composable
private fun LibraryPage(
    account: DesktopAccount,
    query: String,
    onQuery: (String) -> Unit,
    filter: String,
    onFilter: (String) -> Unit,
    onGoChannels: () -> Unit,
) {
    val filters = listOf("All", "Movies", "Series", "Anime")
    val visible = account.items.filter { item ->
        val matchesFilter = when (filter) {
            "Movies" -> !item.isSeriesLike && item.type != "anime"
            "Series" -> item.isSeriesLike && item.type != "anime"
            "Anime" -> item.type == "anime"
            else -> true
        }
        val matchesQuery = query.isBlank() ||
            item.title.contains(query, ignoreCase = true)
        matchesFilter && matchesQuery
    }

    NoxCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    SectionTitle(
                        "${account.items.size} titles",
                        "Scanned from ${account.channels.size} channel" +
                            if (account.channels.size == 1) "." else "s.",
                    )
                }
                StatusPill("${visible.size} shown", NoxColors.Blue)
            }
            NoxTextField(
                value = query,
                onValueChange = onQuery,
                label = "Search library",
                placeholder = "Search titles...",
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                filters.forEach { entry ->
                    Chip(entry, filter == entry) { onFilter(entry) }
                }
            }
        }
    }

    if (account.items.isEmpty()) {
        EmptyState(
            title = "Your library is empty",
            message = "Add a Telegram channel and scan it — titles will appear here " +
                "and in Infuse, Jellyfin and Stremio.",
            glyph = "L",
        )
        Row {
            PrimaryButton(text = "Add a channel", onClick = onGoChannels)
        }
    } else if (visible.isEmpty()) {
        EmptyState(
            title = "Nothing matches",
            message = "Try a different search or filter.",
            glyph = "?",
        )
    } else {
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 220.dp),
            modifier = Modifier.fillMaxWidth().height(560.dp),
            contentPadding = PaddingValues(bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            items(visible.take(300), key = { it.id }) { item ->
                LibraryCard(item)
            }
        }
        if (visible.size > 300) {
            Text(
                "Showing first 300 of ${visible.size} titles. Search to narrow down.",
                style = MaterialTheme.typography.bodySmall,
                color = NoxColors.TextSecondary,
            )
        }
    }
}

@Composable
private fun LibraryCard(item: DesktopMediaItem) {
    val accent = when {
        item.type == "anime" -> NoxColors.Purple
        item.isSeriesLike -> NoxColors.Blue
        else -> NoxColors.Yellow
    }
    NoxCard {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(104.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(
                        Brush.linearGradient(
                            listOf(
                                accent.copy(alpha = 0.32f),
                                NoxColors.CardElevated,
                            ),
                        ),
                    )
                    .border(1.dp, NoxColors.Border, RoundedCornerShape(16.dp))
                    .padding(16.dp),
            ) {
                Text(
                    item.title.firstOrNull()?.uppercase() ?: "N",
                    color = NoxColors.TextPrimary,
                    fontWeight = FontWeight.Black,
                    fontSize = 40.sp,
                    modifier = Modifier.align(Alignment.BottomStart),
                )
                if (item.qualityBadge.isNotBlank()) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .clip(RoundedCornerShape(999.dp))
                            .background(NoxColors.Background.copy(alpha = 0.65f))
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                    ) {
                        Text(
                            item.qualityBadge,
                            style = MaterialTheme.typography.labelMedium,
                            color = NoxColors.Silver,
                        )
                    }
                }
            }
            Text(
                item.title.ifBlank { "Untitled" },
                style = MaterialTheme.typography.titleSmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val meta = buildList {
                item.year?.let { add(it) }
                if (item.season != null && item.episode != null) {
                    add("S${item.season}E${item.episode}")
                }
                add(
                    when {
                        item.type == "anime" -> "Anime"
                        item.isSeriesLike -> "Series"
                        else -> "Movie"
                    },
                )
                if (item.isSplit) add("Split file")
            }.joinToString(" · ")
            Text(
                meta,
                style = MaterialTheme.typography.bodySmall,
                color = NoxColors.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ChannelsPage(
    account: DesktopAccount,
    channelText: String,
    onChannelText: (String) -> Unit,
    busy: Boolean,
    onAddChannel: () -> Unit,
    onScanChannel: (DesktopChannel) -> Unit,
    onToggleAnime: (DesktopChannel, Boolean) -> Unit,
) {
    NoxCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            SectionTitle(
                "Add a channel",
                "Use an @username, a t.me link, or a -100... channel ID. " +
                    "You must be a member of the channel.",
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                NoxTextField(
                    value = channelText,
                    onValueChange = onChannelText,
                    label = "Channel",
                    placeholder = "@channelname",
                    modifier = Modifier.weight(1f),
                )
                PrimaryButton(
                    text = "Add channel",
                    onClick = onAddChannel,
                    busy = busy,
                )
            }
        }
    }

    if (account.channels.isEmpty()) {
        EmptyState(
            title = "No channels yet",
            message = "Add your first Telegram channel above, then scan it to " +
                "build the library.",
            glyph = "C",
        )
    } else {
        account.channels.forEach { channel ->
            val itemCount = account.items.count { it.channelId == channel.id }
            NoxCard(modifier = Modifier.fillMaxWidth()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(52.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(
                                Brush.linearGradient(
                                    listOf(
                                        NoxColors.Blue.copy(alpha = 0.35f),
                                        NoxColors.CardElevated,
                                    ),
                                ),
                            )
                            .border(1.dp, NoxColors.Border, RoundedCornerShape(16.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            channel.title.firstOrNull()?.uppercase() ?: "C",
                            fontWeight = FontWeight.Black,
                            fontSize = 22.sp,
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            channel.title.ifBlank { "Channel ${channel.id}" },
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            buildString {
                                if (channel.username.isNotBlank()) {
                                    append("@${channel.username} · ")
                                }
                                append("$itemCount items · ID ${channel.id}")
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = NoxColors.TextSecondary,
                        )
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Switch(
                            checked = channel.isAnime,
                            onCheckedChange = { onToggleAnime(channel, it) },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = NoxColors.Background,
                                checkedTrackColor = NoxColors.Purple,
                                uncheckedThumbColor = NoxColors.Silver,
                                uncheckedTrackColor = NoxColors.CardActive,
                                uncheckedBorderColor = NoxColors.BorderSilver,
                            ),
                        )
                        Text(
                            "Anime",
                            style = MaterialTheme.typography.labelSmall,
                            color = NoxColors.TextTertiary,
                        )
                    }
                    PrimaryButton(
                        text = if (itemCount == 0) "Scan channel" else "Rescan",
                        onClick = { onScanChannel(channel) },
                        busy = busy,
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsPage(
    settings: DesktopSettings,
    busy: Boolean,
    loggedIn: Boolean,
    channelCount: Int,
    itemCount: Int,
    onSettings: (DesktopSettings) -> Unit,
    onSyncUpload: () -> Unit,
    onSyncRestore: () -> Unit,
) {
    var portText by remember(settings.port) { mutableStateOf(settings.port.toString()) }
    var restoreArmed by remember { mutableStateOf(false) }

    NoxCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            SectionTitle(
                "Sync across devices",
                "Channels, library and portable settings sync through your " +
                    "own Telegram Saved Messages. Your session and API keys " +
                    "never sync - every device logs in on its own.",
            )
            Text(
                when {
                    !loggedIn ->
                        "Log in to Telegram on the Dashboard first."
                    settings.lastSyncAt > 0L ->
                        "Last synced: " + java.text.SimpleDateFormat(
                            "d MMM, h:mm a", java.util.Locale.getDefault(),
                        ).format(java.util.Date(settings.lastSyncAt)) +
                            " - $channelCount channels, $itemCount items here."
                    else ->
                        "Not synced yet on this computer - " +
                            "$channelCount channels, $itemCount items here."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = NoxColors.TextSecondary,
            )
            if (settings.spatialPostersUrl.isNotBlank()) {
                Text(
                    "SpatialPosters: ${settings.spatialPostersUrl}" +
                        if (settings.spatialPostersConnected) {
                            " (connected on your other device)"
                        } else {
                            ""
                        },
                    style = MaterialTheme.typography.bodySmall,
                    color = NoxColors.TextTertiary,
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Auto-sync",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        "Upload after adding a channel or finishing a scan.",
                        style = MaterialTheme.typography.bodySmall,
                        color = NoxColors.TextTertiary,
                    )
                }
                Switch(
                    checked = settings.autoSync,
                    onCheckedChange = {
                        onSettings(settings.copy(autoSync = it))
                    },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = NoxColors.Background,
                        checkedTrackColor = NoxColors.Purple,
                        uncheckedThumbColor = NoxColors.Silver,
                        uncheckedTrackColor = NoxColors.CardActive,
                        uncheckedBorderColor = NoxColors.BorderSilver,
                    ),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                PrimaryButton(
                    text = "Sync now",
                    enabled = !busy && loggedIn,
                    onClick = onSyncUpload,
                )
                SecondaryButton(
                    text = if (restoreArmed) {
                        "Tap again to restore (merges, keeps local)"
                    } else {
                        "Restore from sync"
                    },
                    enabled = !busy && loggedIn,
                    onClick = {
                        if (restoreArmed) {
                            restoreArmed = false
                            onSyncRestore()
                        } else {
                            restoreArmed = true
                        }
                    },
                )
            }
        }
    }

    NoxCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
            SectionTitle(
                "Media server",
                "Changes save automatically. Restart the server to apply a new port.",
            )
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                NoxTextField(
                    value = portText,
                    onValueChange = { value ->
                        portText = value.filter { it.isDigit() }
                        portText.toIntOrNull()
                            ?.takeIf { it in 1024..65535 }
                            ?.let { onSettings(settings.copy(port = it)) }
                    },
                    label = "Server port",
                    placeholder = "7788",
                    supportingText = "Jellyfin + Stremio listen here",
                    keyboardType = KeyboardType.Number,
                    modifier = Modifier.weight(1f),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "PARALLEL STREAM SESSIONS",
                        style = MaterialTheme.typography.labelSmall,
                        color = NoxColors.TextSecondary,
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Slider(
                            value = settings.sessionCount.toFloat(),
                            onValueChange = { value ->
                                onSettings(
                                    settings.copy(
                                        sessionCount = value.toInt().coerceIn(3, 8),
                                    ),
                                )
                            },
                            valueRange = 3f..8f,
                            steps = 4,
                            modifier = Modifier.weight(1f),
                            colors = SliderDefaults.colors(
                                thumbColor = NoxColors.Accent,
                                activeTrackColor = NoxColors.Silver,
                                inactiveTrackColor = NoxColors.CardActive,
                            ),
                        )
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(NoxColors.CardElevated)
                                .border(1.dp, NoxColors.Border, RoundedCornerShape(12.dp)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                settings.sessionCount.toString(),
                                style = MaterialTheme.typography.titleMedium,
                            )
                        }
                    }
                    Text(
                        "More sessions = faster sustained streaming. " +
                            "6 is recommended; try 8 for high-bitrate files.",
                        style = MaterialTheme.typography.bodySmall,
                        color = NoxColors.TextTertiary,
                    )
                }
            }
        }
    }

    NoxCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
            SectionTitle(
                "Python bridge",
                "The Telegram bridge runs as a Python sidecar process.",
            )
            NoxTextField(
                value = settings.pythonCommand,
                onValueChange = { onSettings(settings.copy(pythonCommand = it)) },
                label = "Python command",
                placeholder = "python3",
                supportingText = "Point this at a venv python if you installed " +
                    "pyrogram + tgcrypto in a virtual environment",
            )
            NoxTextField(
                value = settings.bridgeDir,
                onValueChange = { onSettings(settings.copy(bridgeDir = it)) },
                label = "Bridge directory",
                placeholder = "Blank = bundled bridge",
                supportingText = "Leave blank unless you are developing the bridge",
            )
        }
    }

    NoxCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SectionTitle("Storage", "Where NoxMedia keeps its data on this computer.")
            PathRow("Data", AppPaths.dataDir.absolutePath)
            PathRow("Cache", AppPaths.cacheDir.absolutePath)
            PathRow("Settings file", AppPaths.settingsFile.absolutePath)
            PathRow("Logs", AppPaths.logsDir.absolutePath)
        }
    }
}

@Composable
private fun PathRow(label: String, path: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(NoxColors.CardElevated)
            .border(1.dp, NoxColors.Border, RoundedCornerShape(14.dp))
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(
            label.uppercase(),
            style = MaterialTheme.typography.labelSmall,
            color = NoxColors.TextTertiary,
            modifier = Modifier.width(110.dp),
        )
        Text(
            path,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = NoxColors.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        SecondaryButton(
            text = "Copy",
            onClick = {
                runCatching {
                    Toolkit.getDefaultToolkit().systemClipboard
                        .setContents(StringSelection(path), null)
                }
            },
        )
    }
}

@Composable
private fun LogsPage(logs: List<String>, onClear: () -> Unit) {
    NoxCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    SectionTitle(
                        "Activity log",
                        "Latest sidecar and HTTP server events. " +
                            "Share these lines when reporting a problem.",
                    )
                }
                StatusPill("${logs.size} lines", NoxColors.Blue)
                SecondaryButton(text = "Clear", onClick = onClear, enabled = logs.isNotEmpty())
            }
            if (logs.isEmpty()) {
                EmptyState(
                    title = "Nothing logged yet",
                    message = "Start the server and activity will appear here.",
                    glyph = ">_",
                )
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(520.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0xFF0A0A0D))
                        .border(1.dp, NoxColors.Border, RoundedCornerShape(16.dp))
                        .verticalScroll(rememberScrollState())
                        .padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    logs.forEach { line ->
                        Text(
                            line,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = when {
                                line.contains("error", ignoreCase = true) ||
                                    line.contains("failed", ignoreCase = true) ->
                                    NoxColors.Red
                                line.contains("listening", ignoreCase = true) ||
                                    line.contains("running", ignoreCase = true) ->
                                    NoxColors.Green
                                else -> NoxColors.TextSecondary
                            },
                        )
                    }
                }
            }
        }
    }
}
