package com.tgserver.streamer.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import kotlin.concurrent.thread

fun main() {
    AppPaths.ensureDirectories()
    application {
        Window(
            onCloseRequest = ::exitApplication,
            title = "NoxMedia Desktop",
            state = rememberWindowState(width = 760.dp, height = 640.dp),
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

    val sidecar = remember {
        SidecarManager(
            onLog = { line -> logs = (logs + line).takeLast(200) },
            onStateChanged = { newState -> sidecarState = newState },
        )
    }

    fun runInBackground(block: () -> String) {
        thread(name = "nox-desktop-action", isDaemon = true) {
            status = runCatching(block)
                .getOrElse { e -> "Error: ${e.message}" }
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
                "The Python bridge runs as a sidecar process; the Jellyfin " +
                "server layer moves into the shared core in the next slice.",
            style = MaterialTheme.typography.bodyMedium,
        )

        Text(
            "Sidecar: $sidecarState",
            style = MaterialTheme.typography.titleMedium,
        )
        Text(status, style = MaterialTheme.typography.bodyMedium)

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = { runInBackground { sidecar.start(settings) } },
                enabled = sidecarState == SidecarState.STOPPED ||
                    sidecarState == SidecarState.FAILED,
            ) { Text("Start server") }
            OutlinedButton(
                onClick = { runInBackground { sidecar.stop() } },
                enabled = sidecarState == SidecarState.RUNNING,
            ) { Text("Stop server") }
            OutlinedButton(
                onClick = {
                    runInBackground {
                        "Health: " + sidecar.request("ping", "{}", timeoutSeconds = 10)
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
            label = { Text("Python bridge directory (app/src/main/python)") },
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
