# NoxMedia (TG-Server) — Complete Project Context

> Purpose: Single source of truth containing the full project architecture, implemented features, git branch state, build/CI rules, design constraints, held/rejected experiments, and future roadmap. Use this file to restore 100% context when switching machines or starting a fresh session.

Last Updated: 2026-12-27 14:46:02 +05:30 (IST)
Generated On: 2026-12-27T14:46:02+05:30
Platform / Agent: Antigravity
Repository: `https://github.com/TheAceOfficials/NoxMedia.git`
License: AGPLv3
Author / Org: `TheAceOfficials`
Community: `https://www.reddit.com/r/NoxMedia/s/z2jwRxwK7v`
Docs Site: `https://theaceofficials.github.io/NoxMedia/`
Patreon: `https://www.patreon.com/cw/TheAceOfficials`

---

## 1. Project Overview

**NoxMedia** (local directory / package namespace `TG-Server` / `com.tgserver.streamer`) is a standalone Android application that turns an Android smartphone or tablet (Android 7.0+, `minSdk = 24`, `targetSdk = 36`, `compileSdk = 36`) into a private, self-hosted media streaming server and Jellyfin bridge backed by Telegram cloud storage.

Core value propositions:
- Streams directly from Telegram cloud channels via embedded MTProto (Python 3.11 + Pyrogram via Chaquopy) with zero local video storage waste.
- HTTP 206 byte-range DirectPlay streaming (`:7788`) with zero server transcoding overhead, preserving 4K HDR10, Dolby Vision, and multi-channel audio.
- Low power consumption (under 5W) for 24/7 standby on a spare Android phone/tablet.
- Two independent streaming protocol surfaces running in parallel on the same server:
  1. **Stremio Addon Protocol** (`:7788/manifest.json`) — primarily for **Nuvio**.
  2. **Jellyfin/Emby Bridge** (`:7788` / `:7788/jellyfin`) — for **Firecore Infuse** and **Vesper** (Apple ecosystem).

---

## 2. Tech Stack & Dependencies

- **Android / Kotlin**:
  - Kotlin `2.3.20`, AGP `9.0.1`, JVM toolchain `17`
  - Jetpack Compose (Compose BOM `2026.03.01`), Material 3, `material-icons-extended`
  - Navigation 3 (`1.0.1`), Lifecycle ViewModel Compose (`2.10.0`), Activity Compose (`1.13.0`)
  - Coroutines `1.10.2`
- **Networking & Server**:
  - `org.nanohttpd:nanohttpd:2.3.1` (embedded HTTP server)
  - `com.squareup.okhttp3:okhttp:4.12.0`
  - `com.google.code.gson:gson:2.11.0`
- **Embedded Python (Chaquopy)**:
  - Python `3.11` with `pyc` compilation (`src`, `pip`, `stdlib`)
  - Bundled wheels: `pyaes-1.6.1`, `PySocks-1.7.1`, `Pyrogram-2.0.106`
  - Pip dependency: `tgcrypto`
- **Build Flavors (ABI split)**:
  - `arm64` (`arm64-v8a`) — recommended for modern 64-bit devices
  - `armv7` (`armeabi-v7a`) — older/budget 32-bit devices
  - `universal` (`arm64-v8a`, `armeabi-v7a`, `x86_64`)
- **Signing**: Shared repo keystore (`app/debug.keystore`, password `android`, alias `androiddebugkey`) so in-place APK updates always work cleanly across CI builds.
- **Docs Site**:
  - VitePress `^1.6.4` + Vue `^3.5.45` inside `docs/`
  - Deployed automatically to `gh-pages` branch via GitHub Actions.

---

## 3. Codebase Structure

```text
app/src/main/
├── java/com/tgserver/streamer/
│   ├── MainActivity.kt
│   ├── data/
│   │   ├── ai/CatalogAiService.kt             # Gemini / OpenRouter AI catalog curation
│   │   ├── model/CatalogModels.kt             # Custom/AI catalog models
│   │   ├── model/Models.kt                    # Core MediaItem, Channel, Config models
│   │   └── repository/CatalogRepository.kt    # Persistent catalog storage
│   ├── metadata/
│   │   └── MetadataEnricher.kt                # TMDB/TVDB/Kitsu/IMDb metadata & runtime lookup
│   ├── posters/
│   │   └── SpatialPosterService.kt            # Artwork / logo caching & poster helpers
│   ├── server/
│   │   ├── AlexaVoiceBridge.kt                # Alexa standby voice control bridge
│   │   ├── ClientPlatform.kt                  # Client platform definitions
│   │   ├── JellyfinBridge.kt                  # Emulated Jellyfin/Emby API for Infuse & Vesper
│   │   ├── LocalHttpServer.kt                 # NanoHTTPD server, Stremio routes, HTTP 206 streaming
│   │   ├── StreamLog.kt                       # In-app runtime logging
│   │   └── StreamTrafficStats.kt              # Bandwidth tracking & cloud sync
│   ├── service/
│   │   ├── StreamerForegroundService.kt       # 24/7 foreground service & standby mode
│   │   ├── ServerQuickSettingsTileService.kt  # Android Quick Settings tile (server toggle)
│   │   └── StandbyQuickSettingsTileService.kt # Android Quick Settings tile (standby toggle)
│   ├── telegram/
│   │   ├── TelegramClientManager.kt           # Chaquopy/Pyrogram bridge wrapper & indexer
│   │   └── TgMediaInputStream.kt              # Streaming InputStream backed by Telegram chunks
│   ├── theme/
│   │   ├── Color.kt
│   │   ├── Theme.kt
│   │   └── Type.kt
│   ├── ui/
│   │   ├── AppRootScreen.kt
│   │   ├── MainAppViewModel.kt
│   │   ├── components/
│   │   │   ├── AppUpdateDialog.kt             # In-app GitHub release updater UI
│   │   │   └── NothingComponents.kt           # Nothing-inspired minimal components
│   │   └── screens/
│   │       ├── ApiCredentialsScreen.kt        # Telegram api_id / api_hash setup
│   │       ├── CatalogDetailScreen.kt
│   │       ├── CatalogEditorSheet.kt
│   │       ├── CatalogsScreen.kt              # Custom & AI shelves management
│   │       ├── ChannelsScreen.kt              # Public/private Telegram channel management
│   │       ├── HomeScreen.kt                  # Dashboard, IP/Tailscale URL, server/standby status
│   │       ├── LibraryScreen.kt               # Media browser, series seasons/episodes, overrides
│   │       ├── LogsScreen.kt                  # Live server logs
│   │       ├── SettingsScreen.kt              # All app settings, Media Server switcher, What's New
│   │       ├── SplashScreen.kt
│   │       └── TelegramLoginScreen.kt         # Phone OTP / Pyrogram Session String login
│   └── update/
│       ├── AppUpdateManager.kt                # GitHub Releases update checker/downloader
│       └── WhatsNewData.kt                    # In-app "What's New!" release notes (single release)
└── python/
    ├── media_parser.py                        # Filename parser (resolution, HDR, codec, split parts, season/ep)
    └── tg_bridge.py                           # Pyrogram MTProto client, chunk cache, DC semaphores, byte-range streaming

Root Utility & Dev Files:
├── generate_string.py                         # Local Pyrogram session string generator script
├── string_session.ipynb                       # Google Colab notebook for generating session strings
├── benchmark_m11_32bit.py                     # 32-bit device streaming benchmark script
├── benchmark_oneplus_64bit.py                 # 64-bit device streaming benchmark script
├── server.py                                  # Standalone Python test server helper
└── app/wheels/                                # Offline Python wheels (pyaes, PySocks, Pyrogram 2.0.106)

docs/
├── .vitepress/
│   ├── config.mts                             # Site config, nav, sidebar, base '/NoxMedia/'
│   └── theme/
│       ├── custom.css                         # AMOLED black & purple theme + NDot navbar font
│       ├── DeviceGroup.vue                    # Device icon row component
│       ├── DeviceIcon.vue                     # Custom Apple SF-style SVG device glyphs
│       ├── HomePage.vue                       # Custom hero homepage & version links
│       └── index.ts                           # Scrollspy, accordion sidebar, theme hooks
├── clients/
│   ├── android-tv-kodi.md
│   ├── infuse.md
│   └── stremio-nuvio.md
├── guide/
│   ├── ai-catalogs.md
│   ├── channels-setup.md
│   ├── cloud-sync.md
│   └── getting-started.md
├── public/
│   ├── banner.png
│   ├── logo.png
│   ├── fonts/ndot.ttf                         # Nothing dot-matrix branding font
│   └── icons/*.svg                            # Device vector icons
├── updates/
│   ├── index.md
│   ├── v1-4-318.md
│   ├── v1-4-320.md
│   └── v1-4-325.md
├── faq.md
├── index.md
└── roadmap.md

.github/workflows/
├── build-apk.yml                              # Builds 3 ABI APKs & publishes GitHub Release
└── deploy-docs.yml                            # Builds VitePress docs & deploys to gh-pages
```

---

## 4. Strict Engineering & Design Rules

1. **NEVER run `./gradlew` locally on the host machine.** It causes high host crash risk. All Android APK builds are executed strictly via **GitHub Actions** (`.github/workflows/build-apk.yml`).
2. **NEVER use `--tags` when pushing git commits.** Push branches explicitly only: `git push origin beta` or `git push origin main`.
3. **Zero emojis** in project documentation, UI text, and changelog entries.
4. **Visual Aesthetic**:
   - **AMOLED Pure Black** (`#000000`) backgrounds with subtle dark cards (`#121215` / `#14151B`).
   - **Royal Purple** (`#a855f7` / `#9333ea` / `#7c3aed`) accents.
   - **NDot** dot-matrix font for primary `NoxMedia` branding (in-app and docs site top navbar + hero title).
   - Minimal Apple / Vesper-inspired UI without clutter.
5. **What's New Rule** (`WhatsNewData.kt` & `.github/workflows/build-apk.yml`):
   - Always **wipe and replace** previous release items on every release. Never append old changelog items.
   - Keep entries concise and aligned between in-app `WhatsNewRepository` and GitHub Actions release body.
6. **Versioning**:
   - Current `baseVersion` in `app/build.gradle.kts` is **`"1.5"`** (bumped from `"1.4"`).
   - CI builds tag:
     - `main` / `master`: `v1.5.<run_number>` (Latest, non-prerelease)
     - `beta`: `v1.5.<run_number>-beta` (Prerelease)

---

## 5. Git Branch & Commit State

As of 2026-12-27:
- **Current branch**: `beta` (clean working tree, synced with `origin/beta`)
- **HEAD commit**: `ab5aa25` — `docs(roadmap): add WeTrakr collection and library sync to planned priorities`
- **`main` branch**: Also at `ab5aa25` locally; `origin/main` at `28a9097` (1 docs commit behind `ab5aa25`).
- Total commits in repo: 328
- Backup branches present: `backup-before-revert-90f3caa`, `backup-jellyfin-wip`

Key recent commit timeline (newest first):
- `ab5aa25` — `docs(roadmap): add WeTrakr collection and library sync to planned priorities`
- `28a9097` — `style(docs): apply ndot dot-matrix font to top navbar branding`
- `be7d4a1` — `chore: bump version to 1.5, update in-app Whats New, and align GitHub release notes`
- `f1afb5b` — `refactor: redesign Media Server settings with clean segmented Vesper and Infuse platform switcher`
- `5442706` — `revert: rollback Reefin changes and restore pre-Reefin clean state` (exact restore of `app/` and `docs/` to `46e708a`)
- `00b5122`..`5561eb2` — Reefin integration attempts (reverted by `5442706`)
- `46e708a` — `feat: add reddit community link to README and documentation access card in settings`
- `20eb66e` — `docs: clean and modernize README with purple aesthetic, high-impact highlights, and links to official documentation`
- `7a73c87` — `docs: sync all README technical guides into docs site`
- `bf717cb` — `feat(docs): launch VitePress documentation and updates website for GitHub Pages`
- `a972f06` — `perf(jellyfin): precompute & cache media groups and catalog filters for 0ms instant loading`
- `6545cfc` — `perf(jellyfin): eliminate blocking network runtime calls & paginate catalog items for instant loading`
- `9114889` — `feat(jellyfin): expose NoxMedia custom catalogs to Infuse & return 404 for infusesync`
- `b04680c` — `feat(jellyfin): rewrite TV show pipeline with O(1) in-memory index, Infuse-compliant hierarchy, and locked movie isolation`
- `aea55be` — `feat(server): rebuild isolated media server bridge for Jellyfin and Infuse clients`

---

## 6. Implemented Features Summary

### A. Telegram MTProto Engine & Auth
- Direct in-app Telegram authentication via `api_id` / `api_hash` (`ApiCredentialsScreen`) and phone OTP / 2FA or Pyrogram Session String (`TelegramLoginScreen`, plus `generate_string.py` / `string_session.ipynb`).
- Monitors public (`@channel`) and private (`-100...`) Telegram channels (`ChannelsScreen`) with `autoScanNewContent`, `skipExactDuplicates`, `replaceSameQuality`, and `check_dead_messages`.
- Automated filename parsing (`media_parser.py`) extracts title, year, resolution (4K/2K/1080p/720p/480p), HDR tags, codecs, split parts (`SplitPart`), season/episode, and anime info.
- Direct zero-disk-waste byte-range streaming (`TgMediaInputStream.kt` + `LocalHttpServer.kt` HTTP 206) with multi-part split-file concatenation, per-DC semaphores, media session prewarming, and bounded disk/memory chunk cache (`bufferChunkSizeKb = 512`, `diskCacheMb = 2048`, `bufferPipelineMb = 64`).
- Automated cloud backup to Telegram Saved Messages or custom destination (`#NoxMediaBackup`) on configurable intervals (`autoBackupIntervalHours = 12`) with silent restore on new devices, plus log upload (`#NoxMediaLogs`).

### B. Metadata & Library Management
- Enrichment via TMDB, TVDB, Kitsu, and IMDb (`MetadataEnricher.kt`), including `animeMetadataPreference` (`seasonal` etc.).
- `UnmatchedItem` queue and manual Database ID overrides per title to fix mismatched metadata or episode numbering.
- Spatial poster & logo caching (`SpatialPosterService.kt`) plus optional custom poster URL/key (`customPosterUrl`).
- Redesigned series management (`LibraryScreen.kt`) with edge-to-edge season pills, 16:9 episode accordions, and quick stream copy.
- Core Kotlin models (`Models.kt`): `ChannelInfo`, `SplitPart`, `MediaItem`, `MediaGroup`, `UnmatchedItem`, `ScanProgressState`, `ServerConfig`, `AuthSession`, `ServerTelemetry`.

### C. Custom & AI-Powered Catalogs
- Rule-based custom shelves (resolution, IMDb score, genre, etc.) in `CatalogsScreen.kt` / `CatalogEditorSheet.kt`.
- AI-curated catalogs powered by user-supplied Google Gemini or OpenRouter API keys (`CatalogAiService.kt`).
- Custom catalogs are exposed dynamically inside both Nuvio/Stremio and Infuse/Vesper (Jellyfin Bridge).

### D. Streaming Bridges (Default Port `7788`)
- **Stremio Addon Protocol**: `/manifest.json`, `/catalog/...`, `/meta/...`, `/stream/...` — works seamlessly with **Nuvio** across Android, TV, Windows, Linux, macOS, Smart TVs, iPhone, and Apple TV.
- **Jellyfin/Emby Bridge (`JellyfinBridge.kt`)**:
  - Dedicated support for **Firecore Infuse** and **Vesper** (iPhone, iPad, Mac, Apple TV, Vision Pro).
  - O(1) in-memory TV show/season/episode index with precomputed media groups and catalog filters for instant loading.
  - Passwordless authentication (`HasPassword = false`, username `NoxMedia`, password blank).
  - Multi-version playback presentation for movies and episodes.
  - Serves the InfuseSync checkpoint protocol natively; Library Mode ON is recommended for the better experience.
  - Full isolation between Stremio routes and Jellyfin routes in `LocalHttpServer.kt`.

### E. Redesigned Media Server Settings UI (`SettingsScreen.kt`)
Rebuilt from scratch in commit `f1afb5b`:
- Clean card header subtitle: `"Active"` or `"Disabled"` (removed `:7788/jellyfin` clutter).
- Master enable/disable toggle.
- Sleek segmented pill switcher: **`[ Vesper ]`** | **`[ Infuse ]`** with Royal Purple active styling and smooth fade transition.
  - **Vesper tab**: Single Server URL with port (`http://<IP>:<PORT>`) with copy button, Username (`NoxMedia`), Password (`None (Leave Blank)`), and 3-step quick guide.
  - **Infuse tab**: Split **Address (IP only)** and **Port (in Advanced)** copy fields, purple-bordered notice to change default port `8096` to `7788` in Infuse Advanced settings, Username (`NoxMedia`), Password (`None (Leave Blank)`), and recommendation to turn **Library Mode ON** for the better experience.
- Removed old concept highlight cards, redundant URLs, and horizontal app chips.

### F. 24/7 Operation, Standby & Remote Access
- `StreamerForegroundService.kt` with `startOnBoot` support and battery optimization guidance (Unrestricted + Recent Apps lock).
- `autoSleepEnabled` / `autoSleepTimeoutMinutes` idle sleep management.
- Android Quick Settings tiles for server toggle and standby toggle.
- `AlexaVoiceBridge.kt` standby listening integration (`alexaVoiceControlEnabled`, `alexaDeviceName`); accurate `In Standby Mode` status display on Home screen.
- Automatic Tailscale (`100.x.y.z`) IP detection (`remotePublicUrl`) for worldwide remote access bypassing CGNAT.
- `StreamTrafficStats.kt` for persistent all-time bandwidth tracking with cloud sync.
- Stream filtering settings: `preferredQuality` (`Any`, `4K`, `2K`, `1080p`, `720p`, `480p`) and `hideCamTs`.

### G. In-App Updater & Current v1.5 Release Notes
- `AppUpdateManager.kt` + `AppUpdateDialog.kt` check GitHub Releases directly (with `receiveBetaUpdates` toggle).
- Current `WhatsNewData.kt` & `.github/workflows/build-apk.yml` (v1.5, wiped clean):
  - Added Infuse & Vesper Support (Media Server via Jellyfin)
  - Performance boost
  - Minor bug fixes

### H. Documentation Site (`docs/`)
- VitePress site styled with AMOLED pure black (`#000000`) & royal purple (`#a855f7`).
- `NDot` dot-matrix font applied to both the homepage hero title and the top navbar branding (`.VPNavBarTitle .title`).
- Custom Apple SF-style SVG device icons (`DeviceIcon.vue`, `DeviceGroup.vue`).
- Borderless Vesper-style sidebar with smooth sliding accordion animations and exclusive scrollspy highlighting.
- Homepage footer version links updated to `v1.5.0` (Stable) and `v1.5-beta` (Beta).
- Guides cover: getting started, architecture, channels setup, AI catalogs, cloud sync, Tailscale CGNAT, standby practices, Infuse/Vesper setup, Nuvio setup, FAQ, updates, and roadmap.

---

## 7. Held / Reverted / Not-Recommended Investigations

### 1. Reefin (Android / Android TV Jellyfin Client) — ON HOLD & REVERTED
- **Status**: All Reefin changes were **completely reverted** in commit `5442706` (restored `app/` and `docs/` verbatim to commit `46e708a`).
- **Reason**: Multiple attempts to satisfy Reefin's `jellyfin-sdk-kotlin` + `kotlinx.serialization` client failed:
  - Reefin TV UI blocks blank password submission.
  - Password login with `HasPassword = true` returned `"Unknown error"`.
  - Quick Connect flow successfully displayed code `888888`, polled `Authenticated: true`, then spun indefinitely without entering the home screen even after adding RFC-4122 GUID formatting (`formatGuid`), CORS preflights, explicit `/Users/AuthenticateWithQuickConnect`, `SupportsContentUploading`/`SupportsSync` fields in `ClientCapabilities`, `/Sessions`, `/Users/{id}/Configuration`, and `/Users/{id}/Policy`.
- **Takeaway**: Kept out of the codebase to guarantee zero risk to Infuse, Vesper, and Nuvio. Do not re-attempt without real HTTP/logcat packet capture from a running Reefin device.

### 2. Plex Native Apps Emulation — NOT VIABLE
- **Reason**: Unlike Jellyfin (open, decentralized, direct IP/port), Plex native apps rely on centralized `plex.tv` cloud authentication, server claiming (`plex.tv/api/claim/exchange`), and `*.plex.direct` private TLS certificates. Third-party server emulation cannot cleanly register inside official Plex apps.
- **Decision**: Stick with the open Jellyfin/Emby bridge (`Infuse`, `Vesper`, etc.).

---

## 8. Roadmap & Future Plans

Documented in `docs/roadmap.md`:

1. **Stremio Direct Playback Bridge** (*In Progress*)
   - Fix local HTTP loopback stream limitations on certain Android configurations for direct Stremio playback.
   - Current recommendation: Use **Nuvio**.
2. **Native Android TV & Google TV Client** (*In Development*)
   - Dedicated 10-foot D-pad UI, ExoPlayer native playback, hardware 4K HDR10/Dolby Vision passthrough, and home screen recommendation channels.
3. **Windows Desktop Native & Linux Client/Server** (*Coming Soon*)
4. **Multi-User Support & Profile Isolation** (*Planned*)
   - Distinct viewing profiles, separate watch histories, resume points, and isolated channel permissions.
5. **WeTrakr Collection & Library Sync** (*Planned — added in `ab5aa25`*)
   - Goal: Automatically sync indexed NoxMedia cloud library items into WeTrakr's *My Library* (`https://wetrakr.com`, `https://api.wetrakr.com`) as **Digital / Owned**, mapping `tmdbId`/`imdbId`, parsed resolution (`4K`, `1080p`), HDR (`Dolby Vision`, `HDR10`), and audio channels.
   - **Important API Constraint Discovered**:
     - WeTrakr API is NOT open like public per-user API keys; it uses **OAuth2 with token rotation** (7-day access token + 180-day rotating refresh token) / device-code flow (`wetrakr.com/activate`), OR developer-issued keys.
     - Free WeTrakr accounts have a **100-title limit** (VIP accounts: up to 10,000 titles), so sync must be selective/controlled (e.g., per-channel or manual selection), never an unthrottled dump.
   - **Open Question Before Implementing**: Confirm with WeTrakr founder whether NoxMedia should use an OAuth2 Client ID / Device Code flow or user-pasted Personal Tokens.

---

## 9. Quick Recovery Checklist (When Switching PCs)

1. Clone repo and checkout `beta` (or `main`):
   ```bash
   git clone https://github.com/TheAceOfficials/NoxMedia.git
   cd NoxMedia
   git checkout beta
   ```
2. Remember: **Do not run `./gradlew` locally.** Push to `origin beta` or `origin main` to trigger GitHub Actions APK builds.
3. For docs preview/build locally (safe):
   ```bash
   cd docs && npm ci && npm run dev
   ```
4. Read this file (`PROJECT_CONTEXT.md`), `docs/roadmap.md`, and `app/src/main/java/com/tgserver/streamer/update/WhatsNewData.kt` at the start of any new session to resume seamlessly.
