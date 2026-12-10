# TurboTorrent

High-speed, zero-throttling BitTorrent downloader powered by the native C++ **Rasterbar `libtorrent`** engine (the same core used by qBittorrent and Deluge), paired with a modern dark-mode Web Dashboard and CLI.

## Features
- **Max Throughput by Default (`Turbo` profile):** Uses `libtorrent.high_performance_seed()` tuning with uncapped download/upload, 1500 max connections, deep request pipelines (`max_out_request_queue=1500`), TCP-preferred mixed mode, multi-threaded hashing & disk I/O, and multi-tracker announces (`announce_to_all_trackers` & `announce_to_all_tiers`).
- **Full Peer Discovery:** DHT (bootstrapped with multiple public routers), PEX, Local Service Discovery (LSD), and UPnP / NAT-PMP port mapping.
- **Public Tracker Booster:** One-click (or automatic) public tracker injection for public magnets/torrents (strictly skipped on private torrents).
- **Web Dashboard & CLI:** Drag-and-drop `.torrent` files, paste Magnet URIs or `.torrent` URLs, inspect peers/trackers/piece maps, prioritize individual files, toggle sequential download, and persist resume data across restarts.

## Quick Start
Double-click `launch.bat` or run:
```powershell
.\.venv\Scripts\python.exe -m turbotorrent serve
```
Then open `http://127.0.0.1:8765` (opens automatically).

### Stopping the App Service
* Click **⏻ Stop Service** in the top-right of the Web UI, **or**
* Double-click `stop.bat` (gracefully shuts down the service, saves `.fastresume` state, and stops any remaining `turbotorrent` Python processes).

### Terminal Download Mode
```powershell
.\.venv\Scripts\python.exe -m turbotorrent download "magnet:?xt=urn:btih:..." -o "D:\Downloads"
```

## Android App (`TurboTorrent.apk` & `android/`)
* Native Android project in [android/](android/) powered by **`org.libtorrent4j:libtorrent4j:2.1.0-39`** (`arm64-v8a`, `armeabi-v7a`, `x86_64`) with `PosixDiskIO`, Foreground Service (`WakeLock` + `WifiLock`), public `Downloads` default folder, magnet intent handling, and **Stop Service** notification + UI controls.
* Prebuilt APK: [TurboTorrent.apk](TurboTorrent.apk)
* Build from source:
  ```powershell
  cd android
  gradle :app:assembleDebug
  ```

