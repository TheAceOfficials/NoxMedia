# Desktop App (Windows, macOS, Linux)

NoxMedia is being ported to desktop in the same repository as the Android
app. The desktop build uses Compose Desktop (Kotlin/JVM), and the shared
Python bridge (`tg_bridge.py`) runs as a standalone **sidecar process**
instead of the embedded Chaquopy runtime used on Android.

::: warning Early development
Phase 1 is a runnable shell: window, settings, OS-appropriate data
directories and the Python sidecar with start/stop and health check. The
Jellyfin/Stremio server layer, Telegram login UI and installers arrive in
later phases. The Android app remains the stable way to run NoxMedia.
:::

## Requirements

- JDK 17 or newer
- Python 3.11 or newer, with the bridge dependencies:

  ```bash
  pip install pyrogram tgcrypto
  ```

## Run from source

Clone the repository and run from its root:

```bash
# Windows
gradlew.bat :apps:desktop:run

# macOS / Linux
./gradlew :apps:desktop:run
```

The app finds the Python bridge automatically inside a source checkout.
Use **Start server** in the window to launch the sidecar and run its
health check; **Configure bridge** applies the cache, buffer and
parallel-session settings, and **Stop server** shuts it down.

## Where desktop data lives

| OS | Data directory |
| :--- | :--- |
| Windows | `%APPDATA%\NoxMedia` |
| macOS | `~/Library/Application Support/NoxMedia` |
| Linux | `$XDG_DATA_HOME/NoxMedia` or `~/.local/share/NoxMedia` |

Set `NOXMEDIA_DATA_DIR` to override, `NOXMEDIA_BRIDGE_DIR` to point at a
bridge checkout, and `NOXMEDIA_PYTHON` to choose the Python command.

## Roadmap

1. Shared core module for the Jellyfin/Stremio server layer, used by both
   Android and desktop
2. Telegram login, channels and library UI on desktop
3. Installers: Windows MSI, macOS DMG with notarization, Linux
   DEB/AppImage
4. Tray icon, autostart and auto-update
