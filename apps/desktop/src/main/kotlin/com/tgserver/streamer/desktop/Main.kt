package com.tgserver.streamer.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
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

fun main() {
    AppPaths.ensureDirectories()
    application {
        Window(
            onCloseRequest = ::exitApplication,
            title = "NoxMedia Desktop",
            state = rememberWindowState(width = 720.dp, height = 560.dp),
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

    Column(
        modifier = Modifier.fillMaxSize().padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("NoxMedia Desktop", style = MaterialTheme.typography.headlineMedium)
        Text(
            "Desktop port for Windows, macOS and Linux (${AppPaths.osLabel}). " +
                "This first slice provides the app shell, OS-appropriate " +
                "data locations and persisted settings.",
            style = MaterialTheme.typography.bodyMedium,
        )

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
    }
}
