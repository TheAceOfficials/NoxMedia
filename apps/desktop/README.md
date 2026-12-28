# NoxMedia Desktop

Desktop port of NoxMedia for **Windows, macOS and Linux**, built with
Compose Desktop (Kotlin/JVM) in the same repository as the Android app.

The repository is a monorepo: the Android app lives in `app/`, the desktop
app lives here in `apps/desktop/`, and shared logic (the Python bridge in
`app/src/main/python`, and later the extracted server core) is used by
both. Mobile-only and desktop-only UI changes stay inside their own app
folder and never interfere with each other; shared fixes land once and
reach both.

## Current status (Phase 1)

Working now:

- Compose Desktop window that builds and runs on Windows, macOS and Linux
- OS-appropriate data, cache, config, session and log directories
  (`%APPDATA%\NoxMedia` on Windows, `~/Library/Application Support/NoxMedia`
  on macOS, XDG directories on Linux; `NOXMEDIA_DATA_DIR` overrides)
- Persisted desktop settings (port, parallel stream sessions, Python
  command, bridge directory), kept separate from Android preferences
- Python **sidecar process**: the shared `tg_bridge.py` runs standalone
  (no Chaquopy on desktop) and the app talks to it over JSON-RPC on
  stdin/stdout, with start/stop, health check (`ping`) and bridge
  configuration (cache directory, buffer, session count)

Not yet:

- The Jellyfin/Stremio HTTP server layer (`JellyfinBridge`,
  `LocalHttpServer`, `TelegramClientManager`) is still Android-bound
  (Android `Context`, Chaquopy calls, `SharedPreferences`). It moves into
  a shared core module in the next slice instead of being duplicated here.
- Telegram login UI, channel management and library UI on desktop
- Installers: Windows MSI, macOS DMG with notarization, Linux DEB/AppImage
  (packaging is configured in `build.gradle.kts`, signing comes later)

## Requirements

- JDK 17 or newer
- Python 3.11 or newer on PATH (`python` on Windows, `python3` elsewhere),
  with the bridge dependencies installed:

  ```bash
  pip install pyrogram tgcrypto
  ```

  Without Pyrogram the app still starts and the health check reports
  `bridgeLoaded: false` with the import error, so you can see exactly
  what is missing.

## Build and run

From the repository root:

```bash
# Windows (PowerShell / cmd)
gradlew.bat :apps:desktop:run

# macOS / Linux
./gradlew :apps:desktop:run
```

Compile only (no window):

```bash
./gradlew :apps:desktop:compileKotlin
```

The app auto-detects the Python bridge when run from a source checkout
(it looks for `app/src/main/python` walking up from the working
directory). Override with the settings field in the window or the
`NOXMEDIA_BRIDGE_DIR` environment variable. `NOXMEDIA_PYTHON` overrides
the Python command.

In the window: **Start server** launches the sidecar and runs a health
check, **Health check** pings it again, **Configure bridge** pushes the
cache/buffer/session settings into `tg_bridge`, and **Stop server**
shuts it down cleanly.

## Roadmap

1. Extract the server layer into a shared core module (platform
   interfaces for storage, logging and the Python bridge) so Android and
   desktop run the same Jellyfin/Stremio code.
2. Telegram login and channel/library UI on desktop, reusing the sidecar
   RPC surface (`send_code`, `verify_code`, `sync_channel_media`, stream
   create/read/close over a local socket for chunk data).
3. Packaging and signing: Windows MSI, macOS DMG + notarization, Linux
   DEB/AppImage, plus a desktop CI workflow building all three OSes.
4. Tray icon, autostart and auto-update.
