# TurboTorrent

High-speed, zero-throttling BitTorrent downloader powered by the native C++ **Rasterbar `libtorrent`** engine (the same core used by qBittorrent and Deluge), available as a **standalone Windows desktop app (`TurboTorrent.exe`)**, a **local Web UI / CLI**, and a **native Android app (`TurboTorrent.apk`)**.

## Features
- **Max Throughput by Default (`Turbo` profile):** Built on `libtorrent.high_performance_seed()` with uncapped download/upload (`0`), 1500 max connections on desktop (600 on mobile), deep request pipelines (`max_out_request_queue=1500`), TCP-preferred mixed mode (`mixed_mode_algorithm=0`), multi-threaded hashing & disk I/O, and multi-tracker announces (`announce_to_all_trackers` & `announce_to_all_tiers`).
- **Full Peer Discovery:** DHT (bootstrapped with multiple public routers), PEX, Local Service Discovery (LSD), and UPnP / NAT-PMP port mapping.
- **Public Tracker Booster:** One-click (or automatic) public tracker injection for public magnets/torrents (strictly skipped on private torrents).
- **Downloads Folder by Default:** Saves directly into your `Downloads` directory on both Windows and Android, with full file & folder cleanup when deleting a torrent (`🗑`).
- **Complete Controls:** Drag-and-drop `.torrent` files, paste Magnet URIs or `.torrent` URLs, inspect peers/trackers/piece maps, prioritize individual files, toggle sequential download, persist `.fastresume` state across restarts, and cleanly stop the background service.

## Windows Desktop App (`TurboTorrent.exe`)
* Prebuilt standalone executable: **[TurboTorrent.exe](TurboTorrent.exe)** (powered by `pywebview` + Edge WebView2 — opens directly as a native desktop window with no browser redirect or console window).
* Double-click `TurboTorrent.exe` to launch.
* Click **⏻ Stop Service** (or close the window) to save resume state and exit cleanly, or run:
  ```powershell
  .\TurboTorrent.exe stop
  ```
* Settings and `.fastresume` state are persisted in `%LOCALAPPDATA%\TurboTorrent\data`.

### Build `TurboTorrent.exe` from Source
```powershell
.\.venv\Scripts\pyinstaller.exe --noconfirm --clean --onefile --windowed --name TurboTorrent --add-data "turbotorrent\static;turbotorrent\static" --collect-all libtorrent --collect-all webview --collect-all clr_loader --collect-all pythonnet --hidden-import uvicorn.logging --hidden-import uvicorn.loops.auto --hidden-import uvicorn.protocols.http.auto --hidden-import uvicorn.protocols.websockets.auto --hidden-import uvicorn.lifespan.on run_app.py
```

## Running from Python Source (Desktop Window, Browser, or CLI)
* **Desktop window:** `.\.venv\Scripts\python.exe -m turbotorrent gui`
* **Browser mode:** Double-click `launch.bat` or run `.\.venv\Scripts\python.exe -m turbotorrent serve` (`http://127.0.0.1:8765`)
* **Stop running service:** Click **⏻ Stop Service**, run `.\.venv\Scripts\python.exe -m turbotorrent stop`, or double-click `stop.bat`
* **Terminal download mode:**
  ```powershell
  .\.venv\Scripts\python.exe -m turbotorrent download "magnet:?xt=urn:btih:..." -o "D:\Downloads"
  ```

## Android App (`TurboTorrent.apk` & `android/`)
* Native Android project in [android/](android/) powered by **`org.libtorrent4j:libtorrent4j:2.1.0-39`** (`arm64-v8a`, `armeabi-v7a`, `x86_64`) with `PosixDiskIO`, Foreground Service (`WakeLock` + `WifiLock`), first-launch storage permission prompt, public `Downloads` default folder, magnet intent handling, and **Stop Service** notification + UI controls.
* Prebuilt APK: **[TurboTorrent.apk](TurboTorrent.apk)**
* Build from source:
  ```powershell
  cd android
  gradle :app:assembleDebug
  ```
