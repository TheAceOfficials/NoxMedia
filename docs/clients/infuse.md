# Infuse & Vesper Setup (Apple Ecosystem)

NoxMedia features native high-performance integration with both [Firecore Infuse](https://firecore.com/infuse) and [Vesper](https://watchvesper.app), providing an Apple-grade home theater experience across Apple TV, iPhone, iPad, Mac, and Apple Vision Pro.

Through NoxMedia's **Emulated Jellyfin Bridge**, both players receive full DirectPlay capabilities, 4K HDR10, Dolby Vision passthrough, Spatial Audio, and instant metadata resolution.

---

## Supported Apple Platforms

| Player | Supported Devices | Recommended Mode |
| :--- | :--- | :--- |
| **Firecore Infuse** | Apple TV (tvOS), iPhone & iPad (iOS), Mac (macOS), Apple Vision Pro (visionOS) | Jellyfin Share (Library Mode ON recommended) |
| **Vesper** | Mac (macOS), iPhone & iPad (iOS), Apple TV (tvOS) | Jellyfin Server Connection |

---

## Infuse Setup Guide

### 1. Identify Server IP
1. Open NoxMedia on your Android host device.
2. Ensure the server toggle is active.
3. Note the local address displayed on the dashboard (e.g., `http://192.168.1.15:7788`).

### 2. Connect in Infuse
1. Open **Infuse** on your Apple TV, iPhone, iPad, or Mac.
2. Navigate to **Settings** (Gear icon) -> **Shares** -> **Add Media...**
3. Choose **Other...** or select **Jellyfin**.
4. Enter the connection parameters:
   - **Protocol**: `Jellyfin` (or `Emby`)
   - **Address**: `192.168.1.15` *(enter your device's actual IP)*
   - **Port**: `7788`
   - **Username**: `NoxMedia` *(or any username)*
   - **Password**: *(leave blank)*
   - **Library Mode**: **ON** *(recommended for the better experience)*
   - **Install InfuseSync Plugin**: **ON** *(supported natively by the NoxMedia bridge)*
5. Tap **Add**. Infuse will connect, validate the libraries and sync your shelves.

### 3. Library Mode (Recommended)

> [!IMPORTANT]
> **Turn Library Mode ON in Infuse server settings for the better experience.**
> The NoxMedia Jellyfin bridge fully supports Infuse Library Mode and the InfuseSync checkpoint protocol, so Infuse gets proper library sync, shelves, watched-state sync and fast incremental updates instead of slow recursive crawling. Direct Mode (browsing via the **Files** tab) still works if you prefer it.

### 4. Custom Shelves & Home Screen Favorites
1. Open Infuse and navigate to the **Library** (or the **Files** tab in Direct Mode).
2. Select the **NoxMedia** server.
3. You will see default libraries (**Movies**, **TV Shows**, **Anime**) alongside all your custom AI-curated catalogs (e.g., *Murder Mystery Dark*, *Oscar Winners*, *Sci-Fi Universe*).
4. Long-press or select the **Star** icon on any custom shelf to mark it as a **Favorite**.
5. Starred shelves appear as dedicated horizontal rows on your Apple TV and iOS Home Screen.

---

## Vesper Setup Guide

[Vesper](https://watchvesper.app) is an ultra-fast, modern media player designed specifically for macOS, iOS, and tvOS with a streamlined, minimalist interface.

### Connection Steps:
1. Open **Vesper** on your Mac, iPhone, iPad, or Apple TV.
2. Go to **Settings** -> **Servers** -> **Add Server**.
3. Select **Jellyfin**.
4. Enter your host server details:
   - **Server URL**: `http://192.168.1.15:7788`
   - **Username**: `NoxMedia`
   - **Password**: *(leave blank)*
5. Confirm the connection. Vesper will synchronize your libraries and display posters, episode layouts, and custom shelves.

---

## Codec & Audio Capabilities

- **DirectPlay Everything**: Infuse and Vesper handle HEVC/H.265, AV1, VP9, H.264, DTS-HD, Dolby TrueHD Atmos, and EAC3 natively without server-side transcoding.
- **Embedded Tracks**: Switch between multiple audio streams and subtitle tracks on the fly.
- **Dolby Vision & HDR10+**: Automatically mapped to match display profiles on Apple TV 4K, ProMotion iPads, and Liquid Retina XDR displays.
