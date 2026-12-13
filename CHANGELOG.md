# Changelog

All notable updates to **Hunt** since the initial GitHub release (`2026-11-21`).

---

## 2026-12-13 (v0.1.4) — Full App Audit, Cross-Tab Polish & Tab-by-Tab SIGINT Upgrades

- **App shell, multi-hardware status & Classic BT pipeline (`MainActivity.kt`, `HuntService.kt`, `MapStore.kt`, `MapAgg.kt`, `FlipperLink.kt`):**
  - Live bottom-bar status badges (`Alerts` active count, `Devices` Track lock, `Map` live aircraft, `Scope` active focused mission, `ESP` connected/TX-armed, `Flipper` connected/live mirror), multi-hardware `TopBar` reflecting wireless Flipper BLE RPC alongside HackRF/ESP32, automatic Flipper USB hotplug/unplug handling, and unified cross-tab `Show on Map` / `Tune HackRF Listen` jumps.
  - Fixed `MapAgg.importSession` dropping Bluetooth Classic (`btc`) sightings during walk imports, and wired live `ClassicScanner` hits into `Devices` (`All`/`BT`) and `MapStore`.
- **Alerts (`AlertsScreen.kt`, `RfPresets.kt`):** Added one-tap AU/global field Listen presets (`UHF CB 40`, `UHF CB 5`, `433.92 ISM`, `Marine 16`, `Air 121.5`, `915 ISM`), live `AM`/`NFM` modulation override & `±12.5 kHz` fine-step controls while listening, `Map` jump buttons on findings, and a collapsible **Earlier this session** alert history list.
- **Devices, Radar & Track (`DevicesScreen.kt`, `RadarScreen.kt`, `Screens.kt`):** Added instant search & sort (`Strongest` / `Newest` / `A–Z`), interactive `WifiInspectorSheet` (exact 2.4/5/6 GHz channel, co-channel AP congestion, Remote ID, ESP target select) and `CellInspectorSheet` (3GPP EARFCN MHz + physical `eNodeB` & `Sector` breakdown), direct `＋ Make Rule` inside `BleInspectorSheet`, Wi-Fi target support + search in `Track` picker, and a 2-minute signal sparkline + peak-hold + `↺ Reset DF` in `Track`.
- **Map (`MapScreen.kt`, `WalkDiff.kt`):** Made imported `CameraPoiOverlay` fixed speed/ANPR/CCTV diamonds tappable to inspect, added a `Known cameras` layer switch + `<250 m` approaching-camera HUD chip, live walked-distance readout, and an in-map `⬇ Export` menu (`GeoJSON`, `KML`, `WiGLE CSV`) scoped to the selected time period.
- **Scope (`ScopeScreen.kt`, `Screens.kt`):** Embedded live `SpectrumCard` + tap-to-listen waterfall inside active narrow-band RF scopes (`Police`, `Drones`, `Cameras`, `Cells`, `DEW`, `Works`), added ADS-B role filters/sorting & max RX range telemetry, Room Sweep peak-hold + strong hidden Wi-Fi & camera-glasses checks, and `SAME SITE` eNodeB neighbour correlation in `Fake cell towers`.
- **ESP & Phish (`EspScreen.kt`, `EspIntel.kt`):** Added `TARGETS` search/security/client filters & `Track in Hunt` / `Show on Map` actions, a passive **Airspace Hygiene & Evil-Twin Encryption-Mismatch Audit** card in `DEFEND`, and one-tap URL copy buttons in `PHISH`.
- **Flipper & Settings (`FlipperScreen.kt`, `FlipperSignalParser.kt`, `Screens.kt`):** Added read-only `.sub`/`.nfc`/`.rfid`/`.ir` signal decoding in `FILES` with one-tap **Tune HackRF Listen** & **★ Bookmark MHz** on `.sub` files and `RADIO` frequency chips, `FILES` search & extension filters, BLE GATT battery refresh, structured USB `Installed Apps` inventory, a `Field Readiness & Permissions` card in Settings, and `.md` Walk Diff export + tap-to-map.

## 2026-12-13 (v0.1.3) — Cell-site-simulator detection hardening

- **Fewer false positives (`CellDowngradeWatch.kt`):** The phone-only IMSI-catcher watcher no longer raises constant "LTE PCI collision" alerts for a phone sitting on its own serving tower. PCI (0–503) is heavily reused in real LTE networks and the sectors/carriers of one eNodeB legitimately share it, so PCI reuse is now evaluated per eNodeB (`ECI >> 8`) and demoted to a corroborating factor rather than its own alert.
- **Reliable cell sampling (`Sensors.kt`):** Serving-cell polling no longer feeds the detector from both the fresh modem callback and the stale cache (which manufactured phantom "0 s" cell changes); the serving cell is chosen deterministically, and snapshots whose reported band and EARFCN disagree are dropped as untrusted.
- **Site-aware heuristics:** Timing-advance, neighbour-starvation and stationary-jump checks now compare physical sites. The hard, well-grounded signals (2G, Australian 3G, foreign PLMN, unallocated EARFCN) are unchanged.
- **Verification:** Added regression coverage including the real captured values (same-eNodeB → no alert), corroboration-only, untrusted-drop, and same-site strong-jump suppression.

## 2026-12-09 (v0.1.2) — Radar bearing retention and category sectors

- **Radar tracking (`RadarTracker.kt`):** Extended heading/RSSI accumulation from 40 seconds to 2 minutes, smoothed validated bearing updates, and held a confirmed bearing while its device remains active. The compass view no longer asks for another full turn every short window.
- **Radar interface (`RadarScreen.kt`, `DevicesScreen.kt`):** Removed the `NO BEARING` strip from the scope and added a separate **Sectors** tab that starts in All mode and plots the full category set using the familiar 8-sector radar. The compass Radar tab retains its HDG/N-UP toggle.
- **Verification:** Added tracker coverage for a slow sweep across two minutes, bearing retention during stationary use, and lock expiry after a target goes quiet.

## 2026-12-09 (v0.1.1) — Android compass radar visibility

- **RadarScreen (`RadarScreen.kt`):** Compass devices now keep detected devices visible in a color-coded `NO BEARING` pip strip until a real bearing is available. The live/locked-bearing counters and sweep guidance distinguish detections from compass positions; pending targets are never given a fabricated direction.
- **Verified:** `:app:assembleFullDebug` succeeded offline; installed with `adb install -r` on a compass-equipped Android test device and confirmed version `0.1.1` plus the bearing indicators on-device.

## 2026-12-02 (v2) — Tactical Radar HUD, Long-Range BLE Coded PHY/DSP, Full Drone Remote ID, Modern 4G/5G CSS & 3,297-Rule DB

- **Tactical Radar HUD (`RadarScreen.kt`, `RadarTracker.kt`):**
  - High-contrast dark phosphor scope with 42° animated sweep cone, pulsing threat diamonds, top-2 auto threat labels, 30° bezel compass scan-coverage ring, and 8-sector updated-DB layouts (dedicated `WI-FI / NETS` wedge at 135° separate from `PHONES / PC` at 180°, plus 8 Threat sectors in Threats mode).
  - Collapsible category-grouped proximity list below the radar (threats first, closest-first within each category), shared 48-category `CategoryPickerSheet`, and one-tap `BleInspectorSheet` (Advert Decoder, Drone Telemetry, GATT Inspector, Tracker Ringer).
- **Long-Range Bluetooth (HackRF) DSP & Coded PHY (`BleRx.kt`, `BleTables.kt`, `BleAgc.kt`, `DevicesScreen.kt`):**
  - 15-tap symmetric linear-phase Hamming-sinc FIR at 4 Msps (`fc = 580 kHz`: `-39.0 dB` DC image / `-58.8 dB` adjacent Wi-Fi), soft-tolerant Access Address (`<= 2` bit errors) + Chase 1-bit CRC-24 recovery (`0` false packets on 12M pure-noise samples), 260-byte whitening tables + BLE 5 `ADV_EXT_IND` (PDU type 7), parallel **BLE 5 LE Coded PHY (`S=8` 125 kbps & `S=2` 500 kbps)** 8-state soft Viterbi decoder, pure-Kotlin **`BleAgc`**, and live zero-drop advertising channel lock (`Hop 37-39` | `Lock Ch 39` | `Ch 37` | `Ch 38`).
- **Full Drone Remote ID, Deep BLE Decoders, GNSS C/N0 Gating & Modern 4G/5G CSS (`RemoteIdParser.kt`, `BleFingerprinter.kt`, `AdvDecoder.kt`, `CellDowngradeWatch.kt`, `LocationFilter.kt`, `MapAgg.kt`):**
  - Full ASTM F3411-22a (`0x0`–`0x5`, `0xF`) + French DGAC Drone ID (`6A:5C:35`) + DJI DroneID v1/v2 Wi-Fi IE (`26:37:12`) + passive Wi-Fi NAN OpenDroneID (`org.opendroneid.remoteid`).
  - Deep passive BLE decoders (Apple Continuity `0x07`/`0x0E`/`0x09`/`0x03`/`0x10`/`0x12`, GATT `0x180F`, Govee `0xEC88`, BLE TPMS `0x0100`, AltBeacon `0xBEAC`, Fast Pair battery), address privacy classifier, calibrated TX1m ranging, and RPA-resilient structural fingerprint (`FP-XXXXXXXX`).
  - Android `GnssStatus` satellite/C/N0 multipath gating in `LocationFilter`, calibrated BLE TX1m `P0` prior in 2D trilateration, and modern 4G/5G CSS detection (AU post-2024 3G alert, ACMA LTE EARFCN validation, neighbor-cell starvation, LTE Timing Advance vs RSRP physics, stationary TAC thrashing, PCI collision).
- **Expanded 3,297-Rule Database & Public Release Clean-up:**
  - **3,297** fingerprints, **1,454** brands, **775** SIG CIDs, **507** SIG 16-bit UUIDs, **2,918** Fast Pair models across Emergency, Military, Surveillance Hubs, Drones, Agriculture, Marine, Environment & Infrastructure; added GPL-3.0 `LICENSE`, `app/proguard-rules.pro`, sanitized all test fixtures, and verified **376/376 passing JVM unit tests** (`359` `:core` + `17` `:desktop`).

---

## 2026-12-02 — Verbose Street/Retail/Safe Fingerprint DB, Long-Range BLE DSP Fix, Detection Audit, QLD Police Passive Detection & Indoor GNSS Stabilization

### 1. Verbose Street, Shopping-Centre & Safe/Vault Fingerprint Database (**3,166** Fingerprints · **1,369** Brands)
- **SIG-validated device lookup tables (`sig_cids.tsv`, `sig_svc16.tsv`, `ibeacons.tsv`, `uuid128.tsv`, `brands.tsv`, `fingerprints.tsv`):**
  - Expanded to **3,166** SIG/IEEE-validated fingerprints (`2,286` everyday `INFO` identities so rich identification never creates false alerts), **763** SIG Company IDs, **506** SIG 16-bit member & standard GATT UUIDs, **134** curated 128-bit BLE service UUIDs, **22** public iBeacon Proximity UUIDs, and **1,369** unique brands (0 duplicates).
  - Broad coverage for **street & AU everyday devices** (4WD/caravan/marine/solar/EV/hearing/mobility/watches), **shopping centres & retail infrastructure** (POS terminals, display locks, vending/reverse-vending, EAS/RFID gates, parking barriers, elevators, mall BMS/HVAC/lighting, digital signage, Auracast/LE Audio), and **safes, gun safes, vaults & lockboxes** (Gunnebo/Chubbsafes, Vaultek, SecuRam, Lockdown, Hornady RAPiD, Liberty, SentrySafe, S&G, La Gard, AU gun safes, real-estate/commercial lockboxes).
- **Binary BLE & verbose Wi-Fi decoders (`BleFingerprinter.kt`, `WifiFingerprinter.kt`, `AdvDecoder.kt`, `DeviceDb.kt`):**
  - Added Apple HomeKit `0x06` HAP `ACID` category decoding, SwitchBot `0xFD3D` model + battery decoding, Victron `0x02E1` Instant Readout record decoding, Samsung `0x0075` Smart TV / Soundbar (`42 04 01 20`) & SmartThings (`42 01`) decoding, public iBeacon resolution, and automatic `DeviceDb` enrichment in `AdvDecoder`.
  - Upgraded `WifiFingerprinter` + `MapAgg.wifiCategory` to identify safes, solar inverters, EV chargers, retail/POS/ESL/vending/parking/elevator OUIs/SSIDs, and shopping centre / ISP Wi-Fi verbosely.

### 2. Long-Range Bluetooth (HackRF) DSP & Fingerprinting Fix (`BleRx.kt`, `BleAdvertMerger.kt`, `Sensors.kt`, `HuntService.kt`, `DevicesScreen.kt`, `OvernightController.kt`)
- **+1.0 MHz IF offset demodulator & zero-bias CFO lock (`BleRx.kt`):** Tunes HackRF `1.0 MHz` below each advertising channel (`37/38/39`, `IF_FILTER_HZ = 3.5 MHz`) with an exact `+fs/4` integer mixer + linear-phase boxcar LPF (exact null at ±1.0 MHz removing HackRF LO/DC spike & adjacent Wi-Fi) and exact zero-bias frequency-offset estimation over the 32-bit Access Address (`0x8E89BED6`) handling ±120 kHz crystal offset cleanly.
- **`ADV_IND` + `SCAN_RSP` recombining (`BleAdvertMerger.kt`):** Merges split over-the-air HackRF advertising and scan-response packets into a single rich `BleAdvertisement` + raw AD payload before fingerprinting and Advert Inspector display.
- **Pipeline fixes:** Offloaded HackRF BLE processing off the 4 Msps USB reader thread, used exact over-the-air `!p.randomAddress` (`TxAdd`), wired HackRF packets into Radar + `BleCadenceAnalyzer`, preserved richer HackRF fingerprints alongside phone BLE, hopped ch 37/38/39 every 1.5 s, and added live channel + packet counters in `DevicesScreen`.

### 3. Detection Pipeline Audit, QLD Police Passive Detection & Android Smoothness
- **Engine, detector & compatibility fixes:** Restored 166 Wi-Fi `mac_oui` rules (`Vendors.isPublicWifi`), fixed multi-TLV Apple Continuity walking, `HuntEngine` `NOTIFY -> LOUD` escalation delivery & cooldown handling, instant `Mode.GOV`/`WORKS` baseline seeding, `SurveillanceKitCorrelator` single-device deduplication, `CameraDetector`/`CellDetector`/`DroneDetector`/`DirectedEnergyDetector`/`SweepAssembler` edge cases, screen-off priority BLE `ScanFilter`s, API 26–34 cell guards, and background executor offloading.
- **QLD / AU passive police & emergency upgrades (`GovRadioDetector.kt`, `HuntIdent.kt`, `AdsbTracker.kt`):** Added ACMA RALI MS22 / QLD GWN mobile uplink vs base downlink awareness, paired duplex correlation (`+9.45 MHz` / `-5.20 MHz`), 433.92 MHz ISM HackRF I/Q mirror rejection, MAC-independent Axon BLE payload tag detection (`BWCDEVICE`/`METROPOLISDEVICE`) on rotating RPAs, QLD PolAir Bell 429 civil registrations, and AU roadside enforcement signatures.

### 4. Indoor GNSS Drift Elimination, Android Map Polish & Desktop Overhaul
- **Indoor GNSS stabilization (`LocationFilter.kt`, `TrackBuilder.kt`, `Sensors.kt`):** Switched Android 12+ primary location to `LocationManager.FUSED_PROVIDER` (`QUALITY_HIGH_ACCURACY`, with GPS fallback) backed by pure-Kotlin `LocationFilter` (accelerometer ZUPT, stationary Wi-Fi BSSID anchoring, GNSS Doppler contradiction rejection, and 3-fix kinematic jump confirmation) plus hairpin spike pruning in `TrackBuilder`.
- **Android Map & alerts (`MapAgg.kt`, `MapCluster.kt`, `MapScreen.kt`, `MapStore.kt`, `HuntService.kt`):** Hardened 2D trilateration with Bayesian ridge prior & coherent-cluster pruning, density-scaled clustering with direct cluster-list tap without camera jumps, optional rotating-BLE clutter grouping, and migrated alerts to high-importance `alert_v2` with alarm-usage vibration.
- **Hunt Desktop overhaul & overnight reliability:** Standalone native window shells (macOS Swift/AppKit + WKWebView + CoreLocation, Linux/Windows wrappers), 60 FPS HiDPI dark-OSM map with My Location & capture forensics, live BLE RPA coalescing (`LiveBleDeduplicator`), `caffeinate -dims` sleep-gap detection, and **353 passing JVM unit tests** (336 `:core` + 17 `:desktop`).

---

## 2026-11-24 (r3) — Hunt Desktop Companion (`:desktop`) for macOS, Linux & Windows

### 1. Unattended Overnight HackRF Scanning (`HackRfCli.kt`, `OvernightController.kt`, `KeepAwake.kt`)
- **Cross-platform receive-only HackRF One engine:** New pure-Kotlin JVM module `:desktop` reusing 100% of Hunt's `:core` detection, DSP, ADS-B, BLE, trilateration, clustering, and export engines on **macOS, Linux, and Windows** (builds offline with JDK 17 + `sqlite-jdbc`, zero external JS/CDN dependencies).
- **Overnight Full Guard multi-sensor cycling:** One USB-attached HackRF automatically rotates through:
  - Wideband RF sweeps (`HuntEngine`: Drones & FPV, 400 MHz Police/Gov radio, VHF/UHF CB, Cellular anomalies)
  - Time-sliced **1090 MHz ADS-B** aircraft radar (`AdsbRx` + `AdsbTracker`)
  - Time-sliced **2.4 GHz HackRF Long-Range BLE** hopping ch 37/38/39 (`BleRx` + `FingerprintDb` + `RemoteId` + `BleCadenceAnalyzer`)
  - Periodic **L/S/C-band Directed Energy & Radar** sweeps (`DirectedEnergyDetector`)
  - Plus 10 focused scope profiles (`All + ADS-B`, `All RF`, `Drones`, `Police/Gov`, `Works/CB`, `DEW/Radar`, `Room Cameras`, `Cell`, `Continuous ADS-B`, `Continuous BLE`) and a clearly badged **Simulation Mode**.
- **Sleep-safe unattended operation:** Automatic USB watchdog reconnects, sleep inhibition (`caffeinate -di -w` on macOS, `systemd-inhibit` on Linux), disk-capped sync-flushed `sweeps.rec.gz` + Android-compatible `events.jsonl`, `radios.csv`, `track.csv`, and `aircraft.jsonl`.

### 2. Morning Briefing, Sleep Timeline Heatmap & Android Capture Companion (`OvernightReport.kt`, `CaptureReviewStore.kt`, `DesktopServer.kt`)
- **Morning Briefing:** Generates a 24-hour Sleep Timeline Heatmap, headline status (`QUIET` / `NOTICE` / `ALERT`), peak activity hour, longest quiet stretch, grouped repeat emitters, notable aviation summary, and one-click Markdown `.md` export (saved automatically on stop as `morning-briefing.md`).
- **Android & RF Capture Review:** Opens Android `map.db` SQLite databases (read-only temp copy preserving full v2 2D trilateration & walk guidance), walk folders, `.zip` exports, Desktop overnight sessions, and `.rec.gz` / PortaPack `.SRF` RF replays, plus **one-click read-only ADB Pull** from a plugged-in Android phone.
- **Tactical Desktop Web UI (`127.0.0.1` loopback-only) & Packaging:** 5 workspaces (Overnight & Briefing, Live Spectrum & Waterfall, Earth-locked Capture Map with Offline Grid toggle, All 40 Hunt Categories Device Browser, and Captures & Walk Diff + WiGLE/GeoJSON/KML exports), CLI `--headless --overnight` daemon mode, `hunt-desktop` / `hunt-desktop.bat` launchers, and `desktop/packaging/build-macos-app.sh` for a double-clickable macOS `Hunt Desktop.app`.
- **Tests:** Added 8 desktop JVM unit tests (`HackRfCliTest`, `OvernightReportTest`, `CaptureReviewStoreTest`, `DesktopServerTest`) bringing the suite to **300 passing JVM tests**.

---

## 2026-11-24 (r2) — Live 1090 MHz ADS-B Aircraft Radar, 2D RF Trilateration v2, Earth-Locked Map Clustering & UI Overhaul

### 1. Live 1090 MHz ADS-B Aircraft Detection (All Capture + Dedicated Scope + Map Overlay)
- **Off-the-air 1090 MHz Mode S Extended Squitter receiver (`AdsbRx.kt`, `AdsbDecoder.kt`, `AdsbTracker.kt`):**
  - Real-time 2 Msps HackRF IQ demodulator with 64 KB integer magnitude LUT, DC removal, cross-chunk carry-over, 8 µs preamble gating, 112-bit PPM decode, strict 24-bit Mode S CRC, and safe 1-bit syndrome recovery restricted to already CRC-confirmed ICAOs (zero phantom ghosts).
  - Decodes DF17/DF18 Identification & Emitter Category (TC 1–4), Airborne & Surface Position via **both Global Even+Odd CPR and single-frame Local CPR** (TC 5–18, 20–22), Velocity / Heading / Vertical Rate (TC 19), Emergency Status & Mode A Squawk (TC 28), and ICAO 24-bit country + military blocks (Australia `7C0000–7FFFFF`, RAAF/ADF `7CF800–7CFFFF`, US/UK/NZ military, etc.).
  - Classifies **Police** (`POLAIR`, `AIRWING`, `QPOL`/`NPOL`/`WPOL`/`VPOL`, `AFP`, `BORDER`, etc.), **Military**, **Rescue/Medevac/RFDS**, **Helicopters**, **Commercial**, and **GA**, and alerts on low-altitude orbiting/circling aircraft (`>= 270°` turn below 6,500 ft), close Police aircraft, or emergency squawks (`7700`/`7600`/`7500`) without spamming on normal airliners.
  - 100% passive RF (zero internet/GPS leakage — catches LADD/blocked police & military transponders).
- **Automatic in `All` capture + dedicated `Aircraft (ADS-B)` Scope (`HackRf.kt`, `HuntService.kt`, `ScopeScreen.kt`):**
  - In `All` mode, the single HackRF thread automatically slices **2.5 s of 1090 MHz ADS-B every 12 s** between wideband sweeps (toggleable in Settings, ON by default).
  - Added the **✈ Aircraft (ADS-B)** mission tile in Scope for 100% continuous 1090 MHz radar with a live sorted aircraft list and one-tap **Map** jump.
- **Tactical Aircraft Map Overlay & Persistent Storage (`MapScreen.kt`, `MapStore.kt`, `MapExports.kt`):**
  - Renders heading-rotated jet & helicopter silhouettes, flight breadcrumb trails, nose velocity vectors, alert rings, and dark-glass callsign + altitude/speed tags on top of ground pins; tapping opens full flight telemetry in the Inspector Card.
  - Persists positioned flights under `Layer.AIRCRAFT` (zero SQLite migration) and exports them to WiGLE CSV, GeoJSON, and KML.

### 2. Accurate 2D RF Trilateration v2 (`MapAgg.kt`, `MapStore.kt`, `MapScreen.kt`)
- **Adaptive path-loss & unknown-TX-power solver:** Replaced top-8 centroid estimation with **6-seed multi-start damped Levenberg-Marquardt + Cauchy redescending IRLS** jointly fitting both physically-clamped unknown TX power $P_0$ and environment path-loss exponent $n$ (frequency-aware priors: `3.1` 5 GHz Wi-Fi, `2.65` 2.4 GHz Wi-Fi, `2.5` BLE, `3.2` macro Cell).
- **Cramér-Rao uncertainty, mirror check & live walk guidance:** Inverts the 2×2 Fisher Information matrix to compute real geometric accuracy radii, detects road left/right mirror ambiguity, and shows actionable compass tips in the Map Inspector Card (*"Tip: Walk ~20 m E or W…"*), fitted `n`, and up to 8 dashed bearing rays.
- **6 m anti-fade spatial bucketing (32 spots) + Cell-tower 2D trilateration:** Deduplicates BLE/Wi-Fi into 6 m cells (100 m for Cell towers) with anti-fade RSSI blending (keeps top 16 peak + 16 farthest-point flank spots, records on `>= 2 s` OR `>= 6 m` movement) so both indoor devices and off-road cellular masts triangulate cleanly across `map.db` with zero migration.

### 3. Calm Earth-Locked Map Clustering, Scope Mission Grid & Devices Category Overhaul
- **Earth-locked Map clustering (`MapCluster.kt`, `MapScreen.kt`):** Supercluster-style deterministic world-radius clustering anchored strictly to real lat/lon per discrete integer zoom tier with ±0.18 zoom hysteresis — **0.0 m jitter on pan**, smooth in-place unpacking on pinch-zoom, threats always individual on top, smart `ClusterPickerCard`, clean 2-row top HUD (`Threats | Live | All | Track`), minimal `Fit`/`Centre` controls, quick Hide/Show eye button in Inspector, and Android Back dismissal.
- **Scope Tab 2-Column Tactical Mission Grid (`ScopeScreen.kt`):** Replaced the horizontal sliding pill bar with an all-at-once 2-column Mission Grid showing all 9 scopes with live alert/hit badges and an Active Scan banner; tapping any tile opens a dedicated full-screen Mission Console with `← Scopes` and Back-gesture navigation.
- **Devices Tab Category Grid & Full Map Parity (`DevicesScreen.kt`, `Sensors.kt`, `Common.kt`):** Replaced the horizontal category slider with a clean Category Selector bar + zero-scroll wrapped active chips + **2-column Tactical Category Grid sheet** covering all **40 Map categories** (19 Threats & Alerts + 21 Everyday/Infrastructure) across **`All | BT | Wi-Fi | Cells | Air`** plus active RF emitters.
- **Test suite:** Expanded from 280 to **292 passing JVM unit tests** (`0` failures — including ICAO DF17 ADS-B + 2 Msps IQ loopback tests, Earth-locked clustering/hysteresis tests, adaptive 5 GHz brick-wall & cell-mast trilateration tests, Cauchy +18 dB multipath rejection, and full category parity).

---

## 2026-11-24 — Major Detection, Fingerprint DB, Tactical Map & DEW Suite Update

### 1. Directed Energy & High-Power RF Detection (`DirectedEnergyDetector` & `Scope → Directed energy`)
- **Physics-grounded L/S/C-band RF detector (`DirectedEnergyDetector.kt` + `SweepPlans.dew`):**
  - Dedicated HackRF sweep over **L-band (1215–1400 MHz)**, **S-band (2700–3500 MHz)**, and **C-band (5250–5650 MHz)** — cleanly above 2.45 GHz ISM/microwave ovens & B7 LTE, with visible 5 GHz DFS Wi-Fi, HackRF comb artefacts, and the 5.64–5.65 GHz IF zone masked out.
  - **`hpm_pulse`:** Detects repeated high-power pulsed RF bursts (`+20 dB` NOTIFY / `+30 dB` LOUD) requiring genuine pulsed ON/OFF duty across sweeps (rejects steady flat carriers and known Wi-Fi).
  - **`radar_sweep`:** Detects periodic target-acquisition / tracking radar sweeps (`>= 4` regular illuminations, `0.8–12s` period, `CV <= 0.35`, rejecting random traffic).
  - **`rf_frontend_shock`:** Detects repeated transient broadband RF overload surges (`+18 dB` with recovery between pulses) and simultaneous multi-band floor shocks across non-adjacent L/S/C bands.
- **DEW / C-UAS Kill-Chain Correlation (`SurveillanceKitCorrelator`):**
  - Fuses active high-power RF / radar / jammer detections with co-located tactical or defence subsystems within 90 s into a `LOUD` *"Possible C-UAS / directed-energy kill-chain"* alert.
- **Honest RF assessments (`Describe.kt` & `Scope.DEW`):**
  - Added `Category.DIRECTED_ENERGY` (`Tile.JAMMING`) and plain-English assessments explicitly naming fixed alternatives (BoM S-band 2.8 GHz weather radar, airport ATC radar, marine radar) and noting the 6 GHz SDR ceiling (1 µm optical lasers & 95 GHz mmWave are tracked via their RF cueing radars & C2 support kit).

### 2. Massive Fingerprint & Brand Database Expansion (**2,136** Fingerprints · **1,142** Brands · **74** 128-bit UUIDs)
All identifiers validated against official Bluetooth SIG registers (`company_identifiers.yaml`, `member_uuids.yaml`, `sdo_uuids.yaml`) and the IEEE MA-L OUI registry via `tools/fingerprints/build_db.py`:
- **Bluetooth SIG refresh & 128-bit UUID engine:** Refreshed SIG registers (4,082 CIDs, 824 member UUIDs + 17 SDOs including Matter, Aliro, FiRa UWB, FIDO2, Digital Car Key), added 128-bit BLE service UUID parsing (`AdvParser`, `DeviceDb`, `FingerprintDb`), and ported `BrandDb` (**1,142** entries) with live BLE vendor/sensor telemetry decoders (Xiaomi MiBeacon, RuuviTag RAWv2, BTHome v2, ATC1441, Apple Nearby Info + Find My battery, Eddystone-URL).
- **5 new everyday categories:** `Health & medical`, `Locks & access`, `Retail & POS`, `Tools & trade`, and `Solar & energy` — surfaced across Map Layers, Map Captures, Devices filter chips, and historical `map.db` re-bucketing.
- **Australian & global police, ALPR & emergency upgrades:** Added AU/global roadside enforcement & emergency signatures (Redflex, Sensys Gatso, Acusensus AI trailers, Safety Lighting Research lightbars, Tait P25, Simoco, Omnitronics, Motorola V700/M500/MXP600/APX, Axon TASER 10 / Fleet 3, Getac Video, Reveal K7, Rhombus, ShotSpotter, Miovision) plus multi-unit police convergence correlation (`kit-police-multi`) and Wi-Fi / `surveillance_kit` coverage in Police Scope.
- **Covert surveillance, cameras, drones & skimmers:** Expanded hidden/mini/spy/trail/dash/thermal cameras (V380 `MVxxxxxxx`, GardePro/Suntek `CAM_`, P2P UID APs, iWFCam, LittleStars, HIKMICRO, Imou, Reecam, Yi/Kami, Insta360, 70mai, VIOFO, Tactacam), wearable AI recorders & smart glasses (PLAUD Note/NotePin, Humane AI Pin, Even Realities, Brilliant Labs, Omi/Bee/Limitless), drones/FPV (HoverAir, Freefly, uAvionix, Holy Stone, Walksnail, ExpressLRS), covert GPS/ankle monitors (3SI, Invoxia, SCRAM, Fi, Concox, Katch AU, GPSI AU, Atuvos), and bare-UART card-skimmer modules (Bolutek, Feasycom, HC-0x, JDY-xx, RNBT).
- **Counter-surveillance RF gaps (6 domains):**
  - RTLS / AoA direction-finding people trackers & overhead venue people counters (Quuppa, PLUS AU, ELA, BlueUp, MokoSmart, AeroScout, CenTrak, AiRISTA, Pozyx, Guard RFID, Wirepas, Ubisense, Xovis 3D, RetailNext, ShopperTrak, Gimbal, Kontakt.io, Juniper Mist).
  - Commercial fleet AI dashcams & OBD-II vehicle-sweep port trackers (Lytx DriveCam, SmartDrive, Motive/KeepTruckin, Automatic Labs, OBDLink, Veepeak, Vgate/vLinker, Carista, OBDeleven, FIXD, BlueDriver, Gofar AU, ELM327).
  - Smart IP video door intercoms (DoorBird, 2N, Comelit, Aiphone, Akuvox, Bticino) & OpenGoPro 128-bit UUIDs.
  - Pro pocket audio recorders & concealed wireless bodypack mics (`INFO`-only: Tentacle Sync Track E, Deity PR-2, Wisycom, TEAC/Tascam, Sound Devices A20-Mini, Lectrosonics).
  - Off-grid satcom backhaul & travel drop-box routers (Iridium, Inmarsat, GL.iNet, Robustel, InHand, MultiTech, BandRich).
  - Tactical MANET mesh, covert COFDM & C-UAS/DF gear (Domo Tactical/DTC, D-Fend EnforceAir, Echodyne, Persistent Systems MPU5, Rajant Kinetic Mesh, Bittium, Rohde & Schwarz, Elbit, Cobham, Saab).
- **Household items (AU & global, `INFO`-only — zero false alerts during sweeps):**
  - Kitchen & whitegoods (Miele, BSH Bosch/Siemens, Electrolux/Westinghouse, Whirlpool/KitchenAid, Haier/Fisher & Paykel, Liebherr, SharkNinja, Vorwerk Thermomix, Nespresso, Jura, Weber Connect/iGrill, MEATER, Anova, Hestan, Fotile), cleaning/HVAC (iRobot Roomba, Roborock, Dreame, Dyson, Rinnai, Rheem AU, Midea, Daikin, Gree, Mitsubishi Electric, Resideo, Nest, ecobee, tado, Netatmo, IQAir, Blueair, Molekule), smart lighting/blinds (Signify/Philips Hue, Nanoleaf, Govee, Aqara, SwitchBot, Shelly, Lutron, Leviton, Somfy, Hunter Douglas, Rollease Acmeda AU, VELUX, OSRAM, LEDVANCE, Sengled, Casambi, Crestron, Savant), garden/pool/pet/baby/bedding/office (Holman AU, Rachio, Hunter Hydrawise, Maytronics Dolphin, Hayward, Litter-Robot, PetSafe, PitPat, Purina Petivity, Happiest Baby SNOO, Hatch Rest, Medela, Eight Sleep, Sleep Number, Tempur-Pedic, LINAK, TOTO Washlet, Kohler, Delta Faucet, Oral-B, Peloton, Zwift, Cricut, Bambu Lab, Prusa, Brother, Epson, Canon, Synology, QNAP, Starlink, MikroTik, AVM FRITZ!Box, Sonos, Denon/Marantz, Yamaha, Klipsch, Devialet, Tempo AU, TEAC AU).
- **Military, defence, government & weapon/firearm RF sensors:**
  - Weapon/holster/ballistic optics: Yardarm police firearm holster telemetry sensor (`police` `ALERT`), SIG SAUER BDX scopes/KILO rangefinders, Leupold, Steiner-Optik, SureFire, MantisX, Tactica Defense, Kestrel ballistics, ATN/Pulsar/InfiRay thermal scope Wi-Fi.
  - Military/defence primes, EW/SIGINT, tactical MANET, UAVs & DEW subsystems: BAE Systems Australia, Boeing Defence Australia, CSIRO, Lockheed Martin Tactical/Sanders, General Dynamics Mission/Land Systems, Northrop Grumman, Raytheon, Thales, Rafael, Rheinmetall, Hensoldt, MBDA, Diehl Defence, Aselsan, Kongsberg, Leonardo DRS, L3Harris EO/IR/Linkabit, Ultra Electronics, TrellisWare TW-950 MANET, Prox Dynamics Black Hornet nano-UAV, Mobilicom SkyHopper, CRFS RFeye, PLATH COMINT/DF, CACI/Ticom Geomatics, Rinicom, Gentex/Ops-Core, INVISIO, Weibel Doppler radar, Simrad Optronics, Electro-Optical Imaging, IPG Laser, TRUMPF Laser, Coherent, Ophir Optronics, DroneShield/DroneGun, and Genasys LRAD.

### 3. Active BLE Tools, Threat Analyzers & Interoperability
- **BLE 5 / GATT Inspector & Active Tracker Ringer (`BleActiveTools.kt`):** On-demand GATT service/characteristic probing plus active chime/ring trigger for AirTag/Find My, Tile, and Chipolo trackers.
- **BLE Cadence & Pairing-Flood Analyzer (`BleCadenceAnalyzer.kt`):** Detects Apple/Android proximity-pairing BLE spam floods across rotating MACs, Axon activation bursts (with honesty caveats), and engineered beacon cadences.
- **Cell-Downgrade Watch (`CellDowngradeWatch.kt`):** Flags 2G/GSM serving-cell downgrades and stationary TAC/LAC anomalies.
- **Cross-Domain Surveillance-Kit Correlator (`SurveillanceKitCorrelator.kt`):** Fuses patrol/vehicle kits, multi-unit police convergence, roadside ALPR/gunshot clusters, co-travel + cell anomalies, and DEW/C-UAS kill-chains.
- **RSI-1 Rule Codec & Map Exports (`RsiCodec.kt`, `MapExports.kt`, `WalkDiff.kt`):** Import/export RSI-1 rule overlays, export captured map databases to WiGLE CSV, GeoJSON, and KML, and diff repeated walks.

### 4. Tactical Map Redesign, UI & Stability
- **Tactical Map overhaul (`MapScreen.kt`, `MapAgg.kt`):** Full-bleed map, 1-tap quick filter chips, Floating Inspector Card with RSSI hearing dots & Track/Mine/Copy, unified 3-detent bottom sheet, folding category tabs with eye toggles inside Captures, and per-specific-device visibility toggles in both Live and Captures.
- **Unified Devices + Track tab (`DevicesScreen.kt`):** Merged Devices & Track into one List / Radar / Track view with location-source badge and ESP guided RUN stepper.
- **Hardware arbitration & reliability (`UsbRadioPolicy.kt`, `MapStore.kt`, `Recorder.kt`):** Strict one-at-a-time HackRF vs ESP32 USB arbitration, live ESP32 wardrive capture pipeline into MapStore, crash-safe walk recovery, and fix for map GC thrash / LMK kills.
- **Dual build editions (`app/build.gradle.kts`):** `full` (with ESP workspace) and `lite` (ESP tab hidden), side-by-side installable.
- **Research documentation:** Added [`docs/surveillance-tech-research.md`](docs/surveillance-tech-research.md).
- **Test suite:** Expanded from 215 to **280 passing JVM unit tests** (`0` failures, `HomeCorpusTest` zero false alarms).
