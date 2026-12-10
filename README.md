<div align="center">

# Hunt

### A pocket signals-intelligence & wireless-security platform

**One Android phone drives a HackRF, a PortaPack and an ESP32 through a single engine** — hunt drones, trackers,
hidden cameras, cell-site anomalies and emergency-service radio; run a full Wi-Fi/Bluetooth red-and-blue lab; and study
modern phishing end to end. On hardware that fits in a bag.

![Platform](https://img.shields.io/badge/platform-Android%20%C2%B7%20macOS%20%C2%B7%20Linux%20%C2%B7%20Windows-3DDC84)
![Kotlin](https://img.shields.io/badge/Kotlin-7F52FF?logo=kotlin&logoColor=white)
![Jetpack Compose](https://img.shields.io/badge/Jetpack%20Compose-4285F4?logo=jetpackcompose&logoColor=white)
![Tests](https://img.shields.io/badge/tests-378%20green-2ea44f)
![License](https://img.shields.io/badge/license-GPL--3.0-blue)
![Offline](https://img.shields.io/badge/offline-first-0B7285)
![Radios](https://img.shields.io/badge/radios-HackRF%20%C2%B7%20PortaPack%20%C2%B7%20ESP32-8957e5)
![Use](https://img.shields.io/badge/use-authorised%20research%20only-important)

<img src="docs/screenshots/esp-overview.png" width="30%" alt="ESP workspace overview"/>
<img src="docs/screenshots/esp-defend.png" width="30%" alt="Blue-team monitor"/>
<img src="docs/screenshots/phish-study.png" width="30%" alt="Phishing study"/>

</div>

---

> **Receive-first, transmit-gated.** The HackRF/PortaPack side is receive-only. Every transmitting feature — the ESP32
> Wi-Fi attacks and the phishing lab — is locked behind an **Arm TX** switch that is off by default. Use transmit and
> phishing features only on networks, devices and accounts you own or are explicitly authorised to test. A tool for
> authorised testing, blue-team training and research.

## Why it's capable

- **Three radios, one brain.** HackRF wideband sweeps, the phone's own BLE/Wi-Fi/cell/GPS, and an ESP32's 2.4 GHz
  Wi-Fi/BLE all feed the **same identification and threat engine** — a finding is a finding, whichever radio saw it.
- **Red *and* blue.** The ESP workspace attacks (deauth, evil twin, karma, beacon swarm, handshake harvest) **and**
  defends (a live monitor that catches deauth floods, rogue/Pineapple APs, SSID spam, evil twins, Pwnagotchi, trackers).
- **A real phishing research lab.** Modern tactics — AiTM, Browser-in-the-Browser, OAuth consent, MFA/OTP relay,
  ClickFix — with the phone as attacker, a victim VM, capture + analysis, metrics and export, plus reproducible
  scenario walkthroughs for a write-up.
- **Evidence-grade & offline.** Everything runs on the phone; walks and sessions export as CSVs + reports. The only
  network use is optional map tiles.
- **Teaches as you go.** Attacks and threats carry a *what it does / what you'd see / how to defend* card, and guided
  playbooks walk whole engagements step by step.

## Cross-device compatibility

| Device | Connection | What it adds |
|---|---|---|
| **Any Android 8.0+ phone** (GPS; compass optional) | — | The brain: engine, map, UI, and the phone's own BLE / Wi-Fi / cell radios |
| **HackRF One** | USB-OTG | Wideband 1 MHz–6 GHz sweeps, live 1090 MHz ADS-B aircraft radar, narrow-band track, Listen (NFM/AM), spectrum + waterfall, HackRF BLE |
| **PortaPack H2 / H4M** (HackRF mode) | USB-OTG | Same as HackRF; Hunt also keeps a PortaPack in Mayhem and feeds it GPS + clock |
| **ESP32 Marauder board** (CH340) | USB-OTG | Full Wi-Fi/Bluetooth lab: scan, attack, defend, evil portal — built-in CH340 driver, no PC |
| **PortaPack handheld companions** | standalone | Sister on-device apps (Hunt Air / BT / Drive / Home / 433 / Scope) sharing the fingerprint DB |
| **Hunt Desktop (`:desktop`)** | USB (HackRF / ADB) | Cross-platform **macOS / Linux / Windows** overnight HackRF watch (RF + 1090 MHz ADS-B + HackRF BLE + DEW), Morning Briefing & Sleep Timeline, Android `map.db`/walk review, Walk Diff & exports ([desktop/README.md](desktop/README.md)) |

The pure-Kotlin `:core` engine is shared across every surface, so detection, identification and parsing behave
identically whether a signal came from the phone, a HackRF or an ESP32.

## RF hunting (HackRF / PortaPack)

<img src="docs/screenshots/alerts.png" align="right" width="27%" alt="Alerts"/>

- **Hunt** — one continuous sweep of the drone, government-radio and cell bands, with threat cards that say what a
  finding most likely is, how sure Hunt is, and every factor for and against it.
- **Drones** — DJI/FPV video + control links, 2.4 GHz / 900 MHz RC, and full **Remote ID** decoding (ASTM F3411-22a
  Message Packs 0x0–0x5/0xF, French DGAC Drone ID, DJI DroneID v1/v2 Wi-Fi IEs, and passive Wi-Fi NAN OpenDroneID —
  exact drone & pilot GPS, altitude, speed, heading, and emergency alerts).
- **Live Aircraft (1090 MHz ADS-B)** — direct off-the-air Mode S Extended Squitter decoding (2 Msps IQ, CRC-24, Global +
  Local CPR) running automatically during `All` capture (2.5 s every 12 s) or continuously in the Aircraft Scope — plots
  heading-rotated jets/helicopters, flight trails, altitude/speed tags, and flags police, military, emergency squawks,
  and low-altitude orbiting aircraft with zero internet leakage.
- **Cameras — Room sweep**, **Cell** (tower roster vs learned baseline, post-shutdown 2G/3G downgrade + ACMA LTE EARFCN
  band validation + neighbor-cell starvation + LTE Timing Advance physics + stationary TAC thrashing + PCI collision),
  **Emergency services** (400 MHz + public-safety Bluetooth & AU/global police/fire/ambulance/military/surveillance-hub
  detection), **Directed energy & radar** (L/S/C-band pulsed HPM bursts, periodic acquisition/tracking radar sweeps,
  transient/multi-band RF overload shocks, plus DEW/C-UAS kill-chain correlation), **Trackers & followers**
  (AirTag/SmartTag/Tile/Google FMDN/Chipolo away from owner, with active tracker ringing & cadence analysis).
- **Tactical Radar HUD & Unified Devices** — high-contrast phosphor Radar scope with 8-sector updated-DB layout
  (dedicated `WI-FI / NETS` wedge separate from `PHONES / PC`, plus 8 Threat sectors), collapsible category-grouped
  target list underneath, live 30° compass scan-coverage ring, pulsing threat diamonds, 48-category Tactical Grid
  Picker, BLE 5 / Advert / GATT / Drone Telemetry inspector, and one-at-a-time HackRF/ESP32 USB arbitration (`UsbRadioPolicy`).
- **Long-Range Bluetooth (HackRF DSP)** — 15-tap linear-phase FIR (+1.0 MHz IF), soft-tolerant AA + Chase 1-bit CRC-24
  recovery, BLE 5 `ADV_EXT_IND` + parallel **BLE 5 LE Coded PHY (`S=8` 125 kbps & `S=2` 500 kbps)** Viterbi demodulator,
  Auto-AGC, and live zero-drop advertising channel lock (`Hop 37-39` / `Lock Ch 39` / `Ch 37` / `Ch 38`).

<br clear="right"/>

## ESP32 Marauder workspace — a full Wi-Fi/Bluetooth lab

<div align="center">
<img src="docs/screenshots/esp-overview.png" width="23%" alt="Overview"/>
<img src="docs/screenshots/esp-attack.png" width="23%" alt="Attack campaigns"/>
<img src="docs/screenshots/esp-defend.png" width="23%" alt="Defend"/>
<img src="docs/screenshots/esp-plays.png" width="23%" alt="Playbooks"/>
</div>

A complete GUI for an ESP32 Marauder board over USB-OTG (built-in CH340 driver, board-recovery watchdog), organised as
a pentest workflow:

- **Overview** — board status, live counts, a channel-activity chart and quick actions.
- **Scan / Targets** — APs, stations, probes and Bluetooth feeding the identification engine; tap any AP for a detail
  sheet with one-tap actions.
- **Attack + Campaigns** — deauth, beacon/probe/rickroll/SAE, evil portal, spoof; plus orchestrated **Evil Twin +
  Portal**, **Auto-Karma** (PineAP-style), **SSID Pool Swarm**, **Handshake harvest** and **Deauth sweep** — all
  behind **Arm TX**.
- **Defend** — a blue-team monitor raising a live threat table (deauth floods, rogue/Pineapple APs, SSID spam,
  **evil-twin** duplicate-SSID detection, Pwnagotchi, Flippers, trackers).
- **Plays** — guided red/blue engagement playbooks, step by step.
- **Learn** — every command and threat carries a *what it does · what you'd see · how to defend* card.

## Phishing research lab

<div align="center">
<img src="docs/screenshots/esp-server.png" width="30%" alt="In-app attack server"/>
<img src="docs/screenshots/phish-library.png" width="30%" alt="Lure library by lever"/>
<img src="docs/screenshots/phish-study.png" width="30%" alt="Study reference"/>
</div>

A closed-loop lab for studying modern phishing on your own kit — the phone is the attacker, a VM you control is the
victim, everything stays on your network.

- **In-app attack server** — the phone serves the technique pages (credential, social, webmail, **Browser-in-the-
  Browser**, **OAuth consent**, **MFA/OTP relay**, **ClickFix**, **HTML smuggling**) to a victim VM on your LAN/hotspot
  and captures what's submitted, with per-technique conversion counters.
- **Captures** — each login analysed for strength and reuse; **Library** — a lure catalogue grouped by the
  psychological lever it pulls; **Study** — how each attack works and how to detect it.
- **`tools/phish-lab/`** — a stdlib desktop harness (attacker dashboard + victim pages + metrics + CSV/JSON export, and
  an AiTM closed-loop) plus **six reproducible scenario walkthroughs** (AiTM/evilginx, OAuth consent, BITB, ClickFix,
  evil-twin portal, rogue 802.1X) with screenshot cues, detection and defence.
- **ESP32 evil-twin captive portal** — a 42-page generic lab-portal library, served over Wi-Fi.

> Generic archetypes only (never brand clones); for live real-site study the scenarios use the real published tools
> (evilginx, hostapd-wpe) in a Kali VM against **your own fresh tenant** — real tactics, no real victims.

## Blue-team, mapping & evidence

- **Map & 2D RF Trilateration** — full-bleed tactical map with Earth-locked Supercluster clustering (zero pan jitter,
  zoom hysteresis, threats always on top, `ClusterPickerCard`), clean 2-row HUD (`Threats | Live | All | Track`), live
  ADS-B aircraft overlay with flight trails, 6-seed Cauchy-IRLS 2D trilateration with adaptive path-loss (`n`), Cramér-Rao
  uncertainty & compass walk-guidance tips (including off-road cell masts), Floating Inspector Card with bearing rays &
  quick hide toggle, folding category tabs & per-device eye toggles in Live & Captures, and walk diffing.
- **Identification & Fingerprint DB** — **3,297** SIG/IEEE-validated fingerprints, **1,454** consumer/commercial/defence
  brands, **775** SIG Company IDs, **507** SIG 16-bit member/GATT UUIDs, **134** curated 128-bit BLE service UUIDs,
  **22** public iBeacon UUIDs, **2,918** Google Fast Pair models, and live vendor/sensor telemetry decoders (Apple
  Continuity/HomeKit/Find My battery/tethering/AirPods, Samsung SmartThings/TV, Fast Pair battery, GATT `0x180F`,
  SwitchBot, Victron, Xiaomi MiBeacon, Govee, BLE TPMS, AltBeacon, RuuviTag RAWv2, BTHome v2, ATC1441, Eddystone-URL,
  Wi-Fi WPS + vendor IEs), covering everyday devices, retail/infrastructure, smart safes/vaults, covert cameras,
  enterprise/ag/FPV drones, police/fire/ambulance/military/surveillance hubs, and DEW/C-UAS subsystems.
- **Cross-domain intelligence** — BLE pairing-flood & burst cadence analyzer, modern 4G/5G CSS + 2G/3G downgrade watch,
  and multi-domain surveillance-kit / police-convergence / DEW kill-chain correlation.
- **Interoperability & export** — RSI-1 rule import/export, WiGLE CSV, GeoJSON, and KML map exports, plus Full (with ESP)
  and Lite (ESP hidden) side-by-side build flavors. Nothing is uploaded.

See the full gallery in [`docs/SCREENS.md`](docs/SCREENS.md), research notes in
[`docs/surveillance-tech-research.md`](docs/surveillance-tech-research.md), and full update history in
[`CHANGELOG.md`](CHANGELOG.md).

## Download Android APK

Download the **Hunt Full v0.1.2** APK from the [public GitHub release](https://github.com/plusmalias/hunt/releases/download/v0.1.2/Hunt-0.1.2-full.apk).
It supports Android 8.0 and newer. The APK is debug-signed for testing and can be installed directly on a phone.

## Build

Requires **JDK 17** and the **Android SDK** (API 34; set `ANDROID_HOME` or add `sdk.dir=/path/to/android-sdk` to `local.properties`).

```sh
# 1. Run pure-JVM :core & :desktop unit tests (no Android SDK needed)
./gradlew :core:test :desktop:test

# 2. Build Android APKs (Full includes ESP32 workspace; Lite hides ESP32)
./gradlew :app:assembleFullDebug :app:assembleLiteDebug

# 3. Install on an attached Android phone (preserving existing data)
adb install -r app/build/outputs/apk/full/debug/app-full-debug.apk

# 4. Build & run Hunt Desktop (macOS / Linux / Windows)
./gradlew :desktop:installDist
./desktop/build/install/hunt-desktop/bin/hunt-desktop
```

## Licence

Licensed under the [GNU General Public License v3.0](LICENSE). Use transmit and lab features only on hardware, networks, and accounts you own or are explicitly authorised to test.

## Repository layout

- `core/` — the shared Kotlin engine: detectors, identification, Marauder parser/commands/guide, phishing analysis,
  map, export (JVM-tested).
- `app/` — the Android app: Compose UI, HackRF + CH340 USB drivers, the in-app phishing server, sensors, recorder, map.
- `desktop/` — the cross-platform Hunt Desktop companion for macOS/Linux/Windows (overnight HackRF watch, Morning Briefing, capture review & forensics).
- `tools/` — the fingerprint-DB builder, the lab captive-portal library, and the phishing research harness + scenarios.
