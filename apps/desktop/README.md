# NoxMedia Desktop

Desktop port of NoxMedia for **Windows, macOS and Linux**, built with
Compose Desktop (Kotlin/JVM) in the same repository as the Android app.

The repository is a monorepo: the Android app lives in `app/`, the desktop
app lives here in `apps/desktop/`, and the shared Python bridge
(`app/src/main/python/tg_bridge.py` + `media_parser.py`) is used by both.
Mobile-only and desktop-only UI changes stay inside their own app folder
and never interfere with each other; shared bridge fixes land once and
reach both.

## Current status (Phase 2)

Working now:

- Compose Desktop window that builds and runs on Windows, macOS and Linux
- OS-appropriate data, cache, config, session and log directories
  (`%APPDATA%\NoxMedia` on Windows, `~/Library/Application Support/NoxMedia`
  on macOS, XDG directories on Linux; `NOXMEDIA_DATA_DIR` overrides)
- Persisted desktop settings (port, parallel stream sessions, Python
  command, bridge directory), kept separate from Android preferences
- Python **sidecar process**: the shared `tg_bridge.py` is bundled into
  the desktop app as a resource, extracted on start, and run standalone
  (no Chaquopy on desktop). The app talks to it over threaded JSON-RPC on
  stdin/stdout: ping/configure, Telegram login (`send_code`,
  `resend_code`, `verify_code`, `check_password`), `fetch_user_profile`,
  `resolve_channel`, `scan_channel_batch`, and stream
  create/read (base64 chunks)/close
- **Telegram login UI**: API ID/hash, phone, login code and 2FA password.
  The session string is stored in a user-only file in the data
  directory's `session/` folder, never in the library JSON
- **Channels and library**: add a channel by `@username`, t.me link or
  `-100...` ID, scan it in batches of 100 (split/multi-part files are
  merged), and browse the resulting library. Account, channels and items
  persist as JSON in the data directory
- **Jellyfin/Stremio HTTP server** (minimal desktop slice): Start server
  launches the sidecar plus the HTTP server and shows the LAN URL.
  Jellyfin endpoints include `/System/Info/Public`,
  `/Users/AuthenticateByName` (any username, blank password),
  `/UserViews`, `/UserViews/GroupingOptions` (real view ids),
  `/Items` with `ParentId` filtering (Movies / TV Shows / Anime, series
  and season grouping), `/Items/{id}`, `/Users/{id}/Items`,
  `/Videos/{id}/stream` and `/stream/video/{id}` with Range support
  (206/416, HEAD). Stremio: `/manifest.json`,
  `/catalog/movie/noxmedia.json`, `/stream/movie/{id}.json`.
  DTO shapes and fixed server/user/library ids match the Android
  `JellyfinBridge`, but this is not yet the shared core — extracting one
  server core for Android + desktop is still pending, and Infuse on a
  real device still needs testing against this desktop server
- Linux `.deb` packaging configuration (maintainer, menu category,
  shortcut); Windows MSI and macOS DMG targets are configured too

Not yet:

- Shared-core extraction of the Android server layer
  (`JellyfinBridge`, `LocalHttpServer`, `TelegramClientManager`)
- Bundled Python runtime: a system Python with Pyrogram is still needed
  (see Requirements). If it is missing, the window shows the exact
  bridge import error and the `pip install` command
- Signing/notarization for installers, tray icon, autostart, auto-update
- Metadata enrichment (posters/TMDB) on desktop

## Requirements

- JDK 17 or newer (only to build/run from source; packaged builds carry
  their own runtime)
- Python 3.11 or newer on PATH (`python` on Windows, `python3` elsewhere),
  with the bridge dependencies installed:

  ```bash
  pip install pyrogram tgcrypto
  ```

  Without Pyrogram the app still starts and the window reports the bridge
  import error with the install command, so you can see exactly what is
  missing. A bundled Python runtime is planned for a later phase.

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

The Python bridge is bundled, so packaged builds do not need a source
checkout. The bridge-directory setting (or `NOXMEDIA_BRIDGE_DIR`) still
overrides the bundled copy, which is handy when developing the bridge.
`NOXMEDIA_PYTHON` overrides the Python command.

In the window: enter your Telegram API ID/hash and phone number, **Send
code**, verify the code (and 2FA password if asked), add a channel,
**Scan channel**, then **Start server**. Connect Infuse/Vesper as a
Jellyfin server, or Stremio/Nuvio via the manifest URL, using the LAN
URL shown in the status line (for example `http://192.168.1.15:7788`).

## Packaging

Build a native package for the OS you are on:

```bash
# Linux (.deb, needs dpkg/fakeroot tooling on the build machine)
./gradlew :apps:desktop:packageDeb
# -> apps/desktop/build/compose/binaries/main/deb/noxmedia_1.5.0_amd64.deb
sudo apt install ./apps/desktop/build/compose/binaries/main/deb/noxmedia_*.deb

# Windows (.msi, needs WiX)
gradlew.bat :apps:desktop:packageMsi

# macOS (.dmg)
./gradlew :apps:desktop:packageDmg
```

The Desktop CI workflow compiles all three OSes on every beta push. A
packaging workflow that also uploads the `.deb`/`.msi`/`.dmg` as
downloadable GitHub Actions artifacts is prepared separately for the
maintainer to apply (workflow files cannot be pushed by the Muse GitHub
App); after it is applied, packages are downloaded from the workflow
run's **Artifacts** section on the Actions tab.

## Roadmap

1. Extract the server layer into a shared core module (platform
   interfaces for storage, logging and the Python bridge) so Android and
   desktop run the same Jellyfin/Stremio code.
2. Bundle a Python runtime with Pyrogram so no system Python is needed.
3. Signing and notarization, tray icon, autostart and auto-update.
4. Metadata enrichment (posters, ratings) on desktop.


## Sync across devices

Desktop syncs with the Android app through your own Telegram Saved
Messages (`#NoxMediaBackup`, newest snapshot only). Channels, the
scanned library and portable settings (port, parallel sessions) sync;
your Telegram session, API hash and API keys never do - log in on each
device, then use **Settings > Sync across devices > Restore from sync**
on a new computer, and **Sync now** (or auto-sync after scans) to push
changes back to your phone.
