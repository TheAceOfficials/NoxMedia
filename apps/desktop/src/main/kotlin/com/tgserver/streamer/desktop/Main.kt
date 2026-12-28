package com.tgserver.streamer.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.google.gson.JsonObject
import kotlin.concurrent.thread

fun main() {
    AppPaths.ensureDirectories()
    application {
        Window(
            onCloseRequest = ::exitApplication,
            title = "NoxMedia Desktop",
            state = rememberWindowState(width = 820.dp, height = 720.dp),
        ) {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    DesktopApp()
                }
            }
        }
    }
}

@Composable
private fun DesktopApp() {
    var settings by remember { mutableStateOf(DesktopSettings.load()) }
    var sidecarState by remember { mutableStateOf(SidecarState.STOPPED) }
    var status by remember { mutableStateOf("Media server sidecar is stopped.") }
    var logs by remember { mutableStateOf<List<String>>(emptyList()) }
    var accountVersion by remember { mutableStateOf(0) }
    val account = remember(accountVersion) { DesktopStore.account }

    var apiIdText by remember { mutableStateOf(account.apiId.takeIf { it != 0 }?.toString().orEmpty()) }
    var apiHashText by remember { mutableStateOf(account.apiHash) }
    var phoneText by remember { mutableStateOf(account.phone) }
    var codeText by remember { mutableStateOf("") }
    var passwordText by remember { mutableStateOf("") }
    var channelText by remember { mutableStateOf("") }
    var bridgeError by remember { mutableStateOf<String?>(null) }

    val sidecar = remember {
        SidecarManager(
            onLog = { line -> logs = (logs + line).takeLast(200) },
            onStateChanged = { newState -> sidecarState = newState },
        )
    }
    val httpServer = remember {
        DesktopServer(sidecar) { line -> logs = (logs + line).takeLast(200) }
    }

    fun refreshAccount() {
        accountVersion++
    }

    fun runInBackground(block: () -> String) {
        thread(name = "nox-desktop-action", isDaemon = true) {
            status = runCatching(block)
                .getOrElse { e -> "Error: ${e.message}" }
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
                    DesktopStore.account.firstName.ifBlank { "Telegram user" } + "."
            }
            "2fa_required" ->
                "Two-step verification is on: enter your 2FA password below and tap Verify password."
            else -> "Error: " + result.str("error", "$action failed ($authStatus)")
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(20.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("NoxMedia Desktop", style = MaterialTheme.typography.headlineMedium)
        Text(
            "Desktop port for Windows, macOS and Linux (${AppPaths.osLabel}). " +
                "The Python bridge runs as a sidecar process.",
            style = MaterialTheme.typography.bodyMedium,
        )

        Text("Sidecar: $sidecarState", style = MaterialTheme.typography.titleMedium)
        Text(status, style = MaterialTheme.typography.bodyMedium)
        bridgeError?.let { error ->
            Text(
                "Python bridge could not load: $error\n" +
                    "Install the bridge dependencies, then restart the server:\n" +
                    "pip install pyrogram tgcrypto",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = {
                    runInBackground {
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
                },
                enabled = sidecarState == SidecarState.STOPPED ||
                    sidecarState == SidecarState.FAILED,
            ) { Text("Start server") }
            OutlinedButton(
                onClick = {
                    runInBackground {
                        httpServer.stop()
                        sidecar.stop() + " HTTP server stopped."
                    }
                },
                enabled = sidecarState == SidecarState.RUNNING,
            ) { Text("Stop server") }
            OutlinedButton(
                onClick = {
                    runInBackground {
                        val ping = sidecar.call("ping", timeoutSeconds = 15)
                        bridgeError = ping.get("bridgeError")
                            ?.takeIf { !it.isJsonNull }?.asString
                        "Health: $ping"
                    }
                },
                enabled = sidecarState == SidecarState.RUNNING,
            ) { Text("Health check") }
            OutlinedButton(
                onClick = {
                    runInBackground { "Configure: " + sidecar.configure(settings) }
                },
                enabled = sidecarState == SidecarState.RUNNING,
            ) { Text("Configure bridge") }
        }

        Text("Telegram login", style = MaterialTheme.typography.titleMedium)
        if (DesktopStore.isLoggedIn()) {
            Text(
                "Logged in as ${account.firstName.ifBlank { account.username }}" +
                    if (account.username.isNotBlank()) " (@${account.username})" else "",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        OutlinedTextField(
            value = apiIdText,
            onValueChange = { apiIdText = it.filter { ch -> ch.isDigit() } },
            label = { Text("Telegram API ID (my.telegram.org)") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = apiHashText,
            onValueChange = { apiHashText = it },
            label = { Text("Telegram API hash") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = phoneText,
            onValueChange = { phoneText = it },
            label = { Text("Phone number with country code (e.g. +91...)") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
            modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(onClick = {
                runInBackground {
                    saveCredentials()
                    ensureSidecar().ifBlank {
                        val params = JsonObject().apply {
                            addProperty("apiId", DesktopStore.account.apiId)
                            addProperty("apiHash", DesktopStore.account.apiHash)
                            addProperty("phone", DesktopStore.account.phone)
                        }
                        val result = sidecar.call("send_code", params, timeoutSeconds = 60)
                        if (result.str("status") == "success") {
                            "Login code sent to ${DesktopStore.account.phone}. Enter it below."
                        } else {
                            "Error: " + result.str("error", "Could not send code")
                        }
                    }
                }
            }) { Text("Send code") }
            OutlinedButton(onClick = {
                runInBackground {
                    ensureSidecar().ifBlank {
                        val result = sidecar.call("resend_code", timeoutSeconds = 60)
                        if (result.str("status") == "success") {
                            "Login code resent."
                        } else {
                            "Error: " + result.str("error", "Could not resend code")
                        }
                    }
                }
            }) { Text("Resend code") }
        }
        OutlinedTextField(
            value = codeText,
            onValueChange = { codeText = it },
            label = { Text("Login code") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
        )
        Button(onClick = {
            runInBackground {
                ensureSidecar().ifBlank {
                    val params = JsonObject().apply {
                        addProperty("code", codeText.trim())
                    }
                    handleAuthResult(
                        sidecar.call("verify_code", params, timeoutSeconds = 60),
                        "Login",
                    )
                }
            }
        }) { Text("Verify code") }
        OutlinedTextField(
            value = passwordText,
            onValueChange = { passwordText = it },
            label = { Text("2FA password (only if two-step verification is on)") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedButton(onClick = {
            runInBackground {
                ensureSidecar().ifBlank {
                    val params = JsonObject().apply {
                        addProperty("password", passwordText)
                    }
                    val message = handleAuthResult(
                        sidecar.call("check_password", params, timeoutSeconds = 60),
                        "Login",
                    )
                    passwordText = ""
                    message
                }
            }
        }) { Text("Verify password") }

        Text("Channels and library", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(
            value = channelText,
            onValueChange = { channelText = it },
            label = { Text("Channel @username, t.me link or -100... ID") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(onClick = {
            runInBackground {
                saveCredentials()
                ensureSidecar().ifBlank {
                    val params = sidecar.authParams().apply {
                        addProperty("identifier", channelText.trim())
                    }
                    val result = sidecar.call("resolve_channel", params, timeoutSeconds = 60)
                    if (result.str("status") != "success") {
                        "Error: " + result.str("error", "Channel not found")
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
                            DesktopStore.account.channels[existing] = channel
                        } else {
                            DesktopStore.account.channels.add(channel)
                        }
                        DesktopStore.save()
                        channelText = ""
                        "Channel added: ${channel.title} (${channel.id})"
                    }
                }
            }
        }) { Text("Add channel") }

        account.channels.forEach { channel ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "${channel.title} (${channel.id}) — " +
                        "${account.items.count { it.channelId == channel.id }} items",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(onClick = {
                    runInBackground {
                        ensureSidecar().ifBlank {
                            var offsetId = 0
                            var batches = 0
                            var total = 0
                            while (true) {
                                val params = sidecar.authParams().apply {
                                    addProperty("channelId", channel.id)
                                    addProperty("offsetId", offsetId)
                                    addProperty("limit", 100)
                                    addProperty("isAnime", channel.isAnime)
                                    addProperty("minId", 0)
                                }
                                val result = sidecar.call(
                                    "scan_channel_batch", params, timeoutSeconds = 90,
                                )
                                when (result.str("status")) {
                                    "success" -> Unit
                                    "flood_wait" -> {
                                        val wait = result.int("wait_seconds", 30)
                                        status = "Telegram rate limit: waiting ${wait}s..."
                                        Thread.sleep((wait + 1) * 1000L)
                                        continue
                                    }
                                    else -> return@ifBlank "Error: " +
                                        result.str("error", "Scan failed")
                                }
                                total += DesktopStore.mergeScanBatch(channel, result)
                                batches++
                                status = "Scanning ${channel.title}: batch $batches, " +
                                    "${DesktopStore.account.items.size} items in library..."
                                refreshAccount()
                                val hasMore = result.bool("has_more")
                                val lastMsgId = result.int("last_msg_id")
                                if (!hasMore || lastMsgId <= 0 || lastMsgId == offsetId) break
                                offsetId = lastMsgId
                            }
                            "Scan complete: ${channel.title}, " +
                                "${DesktopStore.account.items.count { it.channelId == channel.id }} " +
                                "items in library ($batches batches)."
                        }
                    }
                }) { Text("Scan channel") }
            }
        }

        Text(
            "Library: ${account.items.size} items",
            style = MaterialTheme.typography.titleSmall,
        )
        account.items.take(100).forEach { item ->
            val suffix = buildString {
                item.year?.let { append(" ($it)") }
                if (item.season != null && item.episode != null) {
                    append(" S${item.season}E${item.episode}")
                }
                if (item.qualityBadge.isNotBlank()) append(" ${item.qualityBadge}")
            }
            Text("• ${item.title}$suffix", style = MaterialTheme.typography.bodySmall)
        }
        if (account.items.size > 100) {
            Text("... and ${account.items.size - 100} more", style = MaterialTheme.typography.bodySmall)
        }

        Text("Settings", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(
            value = settings.port.toString(),
            onValueChange = { value ->
                value.toIntOrNull()?.let { port ->
                    settings = settings.copy(port = port).also { it.save() }
                }
            },
            label = { Text("Media server port") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = settings.sessionCount.toString(),
            onValueChange = { value ->
                value.toIntOrNull()?.let { count ->
                    settings = settings.copy(
                        sessionCount = count.coerceIn(3, 8),
                    ).also { it.save() }
                }
            },
            label = { Text("Parallel stream sessions (3-8)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = settings.pythonCommand,
            onValueChange = { value ->
                settings = settings.copy(pythonCommand = value).also { it.save() }
            },
            label = { Text("Python command (sidecar runtime)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = settings.bridgeDir,
            onValueChange = { value ->
                settings = settings.copy(bridgeDir = value).also { it.save() }
            },
            label = { Text("Python bridge directory (blank = bundled bridge)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        Text("Data: ${AppPaths.dataDir.absolutePath}", style = MaterialTheme.typography.bodySmall)
        Text("Cache: ${AppPaths.cacheDir.absolutePath}", style = MaterialTheme.typography.bodySmall)
        Text("Config: ${AppPaths.settingsFile.absolutePath}", style = MaterialTheme.typography.bodySmall)

        if (logs.isNotEmpty()) {
            Text("Sidecar log", style = MaterialTheme.typography.titleSmall)
            Column(
                modifier = Modifier.fillMaxWidth().height(160.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                logs.forEach { line ->
                    Text(line, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
