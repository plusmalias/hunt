# Hunt Desktop Companion (macOS / Linux / Windows)

Cross-platform desktop companion for **Hunt** built directly on the shared Kotlin `:core` engine.

## What it does
1. **Unattended Overnight HackRF Watch:** Plug a HackRF One into your Mac, Linux, or Windows machine and leave it running while you sleep. In **Overnight Full Guard** mode, one HackRF automatically cycles across:
   - Wideband RF sweeps (`HuntEngine`: Drones & FPV, 400 MHz Police/Gov radio, VHF/UHF CB, Cellular anomalies)
   - **1090 MHz ADS-B** aircraft radar (`AdsbRx` + `AdsbTracker`: police/military tags, circling/orbiting alerts, flight trails)
   - **2.4 GHz HackRF Long-Range BLE** (`BleRx` + `FingerprintDb` + `RemoteId` + `BleCadenceAnalyzer`: trackers away from owners, police bodycams/Axon bursts, camera glasses, drone Remote ID, BLE spam)
   - Periodic **L/S/C-band Directed Energy & Radar** (`DirectedEnergyDetector`)
   - Watchdog auto-reconnect on USB hiccups + automatic sleep prevention (`caffeinate` on macOS, `systemd-inhibit` on Linux)
2. **Morning Briefing & Sleep Timeline Heatmap:** Wake up to an hourly sleep activity chart, headline status, grouped repeat emitters, notable aviation summary, and one-click Markdown `.md` report export.
3. **Android Walk & Capture Companion:**
   - One-click read-only **Pull from Android Phone (ADB)** (imports `map.db` and `sessions/`)
   - Open any Android walk folder, `map.db` SQLite database, `.zip` walk archive, Desktop overnight session, or `.rec.gz` / PortaPack `.SRF` RF capture
   - Full interactive **Capture Map** (Earth-locked clustering, 2D Trilateration v2 accuracy rings & walk guidance, offline grid toggle), **All 40 Hunt Categories** device browser, **Walk Diff**, and **WiGLE CSV / GeoJSON / KML** exports.

## Build & Run (macOS / Linux / Windows)

Requires JDK 17+ and HackRF tools (`hackrf_info`, `hackrf_sweep`, `hackrf_transfer`) on `PATH` or in `HACKRF_BIN`. Strictly **receive-only** and binds strictly to `127.0.0.1`.

```bash
# Build distribution (works 100% offline with cached Gradle dependencies)
./gradlew :desktop:installDist

# macOS / Linux — launches local UI on http://127.0.0.1:8765 and opens browser
./desktop/build/install/hunt-desktop/bin/hunt-desktop

# Windows
desktop\build\install\hunt-desktop\bin\hunt-desktop.bat
```

### Headless Overnight Mode (macOS / Linux / SSH / Raspberry Pi)
```bash
./desktop/build/install/hunt-desktop/bin/hunt-desktop \
  --headless --overnight --mode overnight_full \
  --lat -33.8688 --lon 151.2093
```

### Standalone Native Desktop Apps (No Browser Tabs)
- **macOS (`Hunt Desktop.app` — native Swift/AppKit + WKWebView window, radar app icon, native Finder Browse/Save dialogs):**
  ```bash
  ./desktop/packaging/build-macos-app.sh "$HOME/Desktop"
  open "$HOME/Desktop/Hunt Desktop.app"
  ```
- **Linux (native GTK3 + WebKit2GTK window):**
  ```bash
  gcc -O2 desktop/packaging/linux/hunt-desktop-app.c $(pkg-config --cflags --libs gtk+-3.0 webkit2gtk-4.1) -o hunt-desktop-app
  ./hunt-desktop-app
  ```
- **Windows (standalone chromeless window):**
  Double-click `desktop\packaging\windows\Hunt Desktop.cmd` after running `gradlew.bat :desktop:installDist`.
