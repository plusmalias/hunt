# Government & LE surveillance technology — a counter-surveillance field guide for Hunt

*Research notes for the surveillance-detection/defence paper, and a source of concrete
detection signatures for Hunt's detectors. Scope: understanding what the modern
surveillance stack **emits over RF**, how those emissions **cluster**, and how often they
**repeat**, so Hunt can recognise them. Everything here is passive-observation /
blue-team: receive, classify, alert, defend. Nothing here is about defeating, jamming or
impersonating these systems.*

Last updated: 2026-11-22.

---

## 1. Why cadence + clustering is the whole game

A single radio hit is almost never a threat. What separates a surveillance device from the
ambient RF soup is **two things Hunt can measure**:

1. **Cadence** — how regularly it transmits. Surveillance gear is engineered for
   reliability, so it beacons on a fixed, often *mandated*, schedule (Remote ID is legally
   1 Hz; Wi-Fi beacons are 102.4 ms; a covert tracker phones home on a timer). Ambient
   consumer traffic is bursty and irregular. A **periodic, low-jitter** emitter is a flag.
2. **Co-location** — surveillance is rarely one device. A stakeout vehicle, a Flock pole,
   an IMSI-catcher deployment, each is a *cluster* of radios that appear together, move
   together, and persist together. Hunt already has the primitives for this
   (`MapStore` co-location, `FollowerTracker` co-travel); the value is wiring them into
   explicit "this looks like a surveillance **kit**, not a device" correlators.

The rest of this doc is organised so each device class gives you: what it emits, the
cadence, the cluster it travels in, how Hunt sees it today, and what to add.

---

## 2. The device classes

### 2.1 Cell-site simulators (IMSI catchers / Stingray / Hailstorm / dirtbox)

**What it is.** A fake base station that impersonates a carrier cell so nearby phones
camp on it, exposing IMSI/IMEI and enabling location or (older protocols)
content interception. "Dirtbox" = the airborne variant flown on a plane/drone.

**What it emits / how it behaves.**
- It *is* a cell tower from the air, so you don't see a special "stingray signal" — you see
  **cellular anomalies**: a carrier that is new to this spot, abnormally **strong**,
  on an **isolated narrow carrier** (e.g. a lone ~200 kHz 2G/GSM-style carrier — notable
  because 2G is switched off in Australia), or a tower pushing phones to **downgrade** to
  2G/3G.
- Protocol-level tells (what the EFF/academic tools watch, not visible to a HackRF sweep
  but worth knowing for the paper): a **statistical spike in identity-exposing messages** —
  Identity Request, and **Attach/NAS Reject** messages with specific causes used to block
  or downgrade a phone before its IMSI is encrypted. The NDSS 2025 "Marlin" work
  characterises **53** such message types; a real ICE-protest capture showed 574
  IMSI-exposing messages, 2 of them attach-rejects.
- **Known weakness of rate-based detection** (Devilray): the detector keys on the
  *aggregate rate* of those messages, so an operator who throttles the catcher stays in the
  benign band. So cadence detection must be paired with the RF-strength/isolation tells.

**Cadence.** Not a fixed beacon — it behaves like a tower (continuous downlink). The
anomaly is *persistence + strength + isolation*, not periodicity.

**Cluster.** Often mobile: a vehicle carrying the simulator + its own uplink modem + GPS.
Airborne dirtbox = a slow orbit, so the "tower" moves in a way a real tower never does.

**Hunt today.** `CellDetector` already flags isolated narrow 2G-style carriers, carriers
new to a spot, and carriers far stronger than any normal tower; `Scope.CELLS` scopes the
sweep; `MapStore` flags 2G / foreign-MCC. This is Hunt's strongest existing surveillance
detector.

**Add.**
- **Downgrade watch:** alert when the phone's own serving-cell RAT drops (5G/LTE → 3G/2G)
  with no corresponding signal-strength reason — a classic catcher tell, readable from
  Android `TelephonyManager`/`CellInfo` without a HackRF.
- **Walk-away test built in:** a real tower's level changes slowly as you move; a nearby
  portable changes fast. Hunt's Track meter already does this — add a one-tap "is this a
  real tower?" flow that records level vs. your movement and scores it.
- **Persistence score:** a carrier that is strong + isolated + *stays* across many sweeps
  at one spot is worse than a transient; fold presence-% into the tier.

### 2.2 Automatic licence-plate readers (ALPR) — Flock, Vigilant/Motorola

**What it is.** Fixed or vehicle-mounted cameras that OCR every passing plate (plus make /
model / colour) into a searchable network. Flock Falcon is the ubiquitous fixed type.

**What it emits.**
- **Solar-powered + an embedded LTE modem** ("an LTE card inside each camera, like a
  phone's data connection") — so a Flock pole is, to Hunt, a **persistent cellular uplink
  device** sitting at a fixed roadside spot with a battery/solar profile, uploading image
  data in bursts when it gets a hit.
- Infra-red illuminator for night capture (not RF, but a visual tell).
- Fixed install = a **stationary** emitter you'll see at the same GPS spot every pass.

**Cadence.** Uplink is event-driven (bursts on a plate read) plus periodic health
check-ins; not a tight beacon. The signature is **location persistence** + an LTE uplink
that isn't a phone (it never moves, never makes calls).

**Cluster.** Pole-mounted Flock sites are often **paired/clustered at an intersection** to
cover multiple directions; a cluster of identical fixed LTE emitters at one junction is the
tell. Mobile ALPR = a patrol car with roof cameras → see 2.6.

**Hunt today.** `CameraDetector` + `Scope.CAMERAS` + the room-sweep logic target
*streaming* cameras; ALPR's own radio is the LTE uplink, which Hunt sees as a cell device.

**Add.** A **"fixed roadside uplink" classifier**: a cellular/Wi-Fi emitter that recurs at
the *same* GPS point across days, never moves, and isn't a known tower → candidate fixed
camera/ALPR. This is a `MapStore` correlation (same id/behaviour, same spot, many days).

### 2.3 Covert trackers — cellular GPS trackers + BLE tags

**What it is.** Two families: (a) **cellular GPS trackers** slapped on a vehicle (magnetic,
battery), reporting position over the mobile network; (b) **BLE tags** (AirTag, Tile,
Samsung SmartTag) that piggy-back on the crowd-sourced Find My / Tile networks.

**What it emits.**
- **Cellular tracker:** periodic data uplink on LTE-M / NB-IoT / 2G-fallback. Reporting
  interval is configurable — anywhere from a few seconds (live tail) to once every several
  minutes/hours (battery-saving). The RF tell is a **small, periodic cellular uplink that
  travels with you** (co-travel), not tied to a phone's call/data pattern.
- **BLE tag:** a periodic BLE advertisement carrying a rotating public key. Crucially the
  **tag does not broadcast its own coordinates** — a passing phone uploads an *encrypted*
  fix to the vendor cloud, which only the owner can read. So you can detect the *tag's
  presence and co-travel*, never read a location out of its advert. Tile advertises a
  **stable** identifier for long periods (weaker privacy, easier to track across time);
  AirTag rotates its key, and its exact advertising interval is **not publicly
  documented** — treat any specific figure with caution.

**Cadence.**
- BLE in general: discovery bursts ~20 ms; steady-state beacons typically **100 ms–1000 ms**.
- A tag separated from its owner enters an **anti-stalking** mode (Apple/Google unwanted-
  tracker spec) and changes behaviour / plays a sound after a period away from its owner —
  the industry signal Hunt can lean on.

**Cluster.** A tracker's whole point is to be **the one device that stays with you across
otherwise-unrelated locations** — this is the co-travel signature, not a spatial cluster.

**Hunt today.** `FollowerTracker` already does co-travel ("seen in N locations" / CO-TRAVEL
factor); BLE ident + the `tracker` kind + the 📡-vs-estimated position work from today's
GUI change all feed this. `Scope.TRACKERS` scopes HackRF long-range BLE.

**Add.**
- **"Follows me" as a first-class alert**, not just a detail factor: a non-mine BLE/cellular
  emitter present in ≥N of my distinct stops over ≥T time → elevate. (Tighten
  `FollowerTracker` thresholds and surface it on Alerts.)
- **Separated-tag heuristic:** a Find-My/Tile-class tag that is *not* near any of its
  owner's devices and persists with you = classic planted-tracker pattern.

### 2.4 Drones + Remote ID

**What it is.** Surveillance UAS. Since 2021 (14 CFR 89), US standard drones and add-on
broadcast modules must transmit **Remote ID**.

**What it emits.** A **one-way broadcast over Bluetooth or Wi-Fi** (BLE legacy/long-range,
or Wi-Fi beacon / NAN / extended advertisement), carrying the drone's ID, **its live
lat/lon/altitude**, and often the **operator's** lat/lon. This is the one surveillance
class that *does* hand you exact coordinates — Hunt parses them (`RemoteIdParser`, int32 ×
1e-7). Range is RF line-of-sight, up to ~1 km.

**Cadence.** **≥ 1 message per second — a legal floor** (89.310 / 89.320), and a standard
drone "must not be able to take off unless it is broadcasting." So a compliant surveillance
drone is a **reliable 1 Hz beacon carrying its own GPS** — one of the easiest, highest-
confidence detections available.

**Cluster.** Drone + operator (two coordinates in one message) + the controller's RC/video
links (ELRS/Crossfire control hopping 915–928 MHz; 2.4/5.8 GHz video downlink). A drone
Remote ID hit **correlated with** simultaneous control-band hopping is a much stronger
signal than either alone.

**Hunt today.** `RemoteIdParser` + `DroneDetector` (narrow 915–928 MHz control-link
detection; correlated RC+video factor) + `Scope.DRONES` + the pilot-pin in `MapStore`.
Strong already.

**Add.** Nothing structural — but surface the **operator location** more prominently (you
know where the pilot is standing), and raise tier when **Remote ID ∧ control-link** fire
together within a short window (the correlation already exists for the links; extend it to
include the RID hit).

### 2.5 Hidden / covert cameras

**What it is.** Concealed cameras in an OP, rental, vehicle, or fixed pole.

**What it emits.** Only if it transmits: **Wi-Fi (2.4 / 5.8 GHz)**, sometimes Bluetooth, or
**analog video on 1.2 / 2.4 / 5.8 GHz**. A **wired or local-record-only** camera emits
nothing over RF and is invisible to Hunt (and to any RF detector) — this is a hard limit
worth stating in the paper. A Wi-Fi camera on someone's home network has no BLE and won't
appear in a BLE scan; you catch it as a **Wi-Fi streaming source** or by its uplink.

**Cadence.** A streaming camera holds an almost **continuous** uplink while recording
(unlike a doorbell that bursts on motion) — sustained, steady throughput at a fixed spot is
the tell. Analog video = a constant carrier on the FPV bands.

**Cluster.** In a vehicle OP: camera(s) + a cellular/Wi-Fi uplink + possibly a DVR's BT.
Fixed pole: see ALPR (2.2).

**Hunt today.** `CameraDetector`, the room-sweep (`Scope.CAMERAS` / SweepScreen) which
counts real candidates by uplink-per-band + carrier width + same-room gating, and Wi-Fi
camera identification.

**Add.** An **analog-FPV sweep** (constant carrier on 1.2/2.4/5.8 GHz video channels) as a
Scope mode — the one camera type the Wi-Fi-centric logic misses; the HackRF can see the
raw carrier even when there's no packet structure to parse.

### 2.6 The patrol/stakeout vehicle (the cluster that matters most)

This is the "what's clustered together" answer in one place. A law-enforcement or
surveillance vehicle is a **rolling RF kit**:

- **Body-worn cameras** (e.g. Axon) + **in-car video** — their exact wireless signatures
  aren't publicly documented, but they dock/offload over Wi-Fi and often maintain a BT/Wi-Fi
  presence; treat as *unidentified BT/Wi-Fi that co-travels with the other kit*.
- **Mobile data terminal / vehicle router** — a persistent Wi-Fi AP + LTE uplink in the car.
- **Mobile ALPR** — roof cameras + their uplink.
- **P25 land-mobile radio** — 380–440 MHz government band (Hunt's `GovRadioDetector` /
  `Scope.POLICE`); plus VHF 148–174 for rural/fire/SES.
- Sometimes a **covert tracker** deployed from the vehicle onto a target.

**The signature is the *set moving together*.** Any one (a Wi-Fi AP, a radio) is innocuous;
a vehicle that presents **a government-band radio + a persistent vehicle AP + body-cam-class
BT, all co-travelling with you**, is the real pattern. No single detector catches this —
a **correlator** does.

### 2.6.1 Known BLE fingerprints — Axon & Flock (from the OSINT ecosystem)

There is a mature set of open-source "cop/camera detectors" (WhereDaFlock, Flock-You,
SurveillanceHound, SquachWatch, lookout.py, Flock-Noir, PoliceDetector, shadowcheck,
SignalSweep, ElectronicCats Minino…) whose rule sets converge on these identifiers. Hunt
can adopt the **high-confidence** ones directly; treat the rest as hints that need a
positive/negative capture before they alert.

**Axon (body cams, Tasers, holster = Signal Sidearm, Signal Vehicle):**

| Clue | Value | Confidence |
|---|---|---|
| **MAC OUI** | **`00:25:DF`** = Axon Enterprise | **High** — IEEE OUI; the basis of `lookout.py` |
| **BLE SIG company ID** | **`0xFC81`** = Axon Enterprise | **High** — Bluetooth SIG member UUID registry |
| **BLE SIG company ID** | **`0x034D`** = TASER International | **High** — SIG company-identifier registry |
| MFR-data prefix | `28:24:FF` ("Axon Signal sensor / Body 3") | Medium — multiple repos, one lineage |
| Mfr ID / service UUIDs | MFR `0x0283`; svc `0xFE01`/`0xFE02` | **Low** — one repo; `0xFE0x` are shared SIG UUIDs, verify |
| BLE name regex | `^axon`, `^taser`, `^signal`, "Axon Signal Sync" | Medium — name is spoofable, corroborate with OUI/SIG ID |
| **Behaviour (activation)** | **advertising-rate spike to ~20+ packets/s** when a camera is triggered (gun drawn / lights on) | Medium — reported behavioural tell; matches a cadence detector |
| Range | ~30 ft (Signal Sidearm spec); ~100–300 ft BLE in practice | — |

**Critical nuance (Axon Body 4):** nearby-activation beacons are **conditional and
time-limited**, *not* a continuous advert — so **absence of a beacon ≠ no camera present**,
and a received trigger **does not prove any camera actually recorded**. State this plainly;
several of the detector projects get it wrong.

**Flock (ALPR / Raven):**

| Clue | Value | Confidence |
|---|---|---|
| Network name | SSID/name starting `Flock-`, or **"FS Ext Battery"** | High — Flock's own naming |
| MFR-data prefix | `02:F1:0B` ("FS Ext Battery"), `02:09:C8` ("Flock / XUNTONG") | Medium |
| Transport | **BLE + Wi-Fi**, solar + LTE uplink (see 2.2) | — |
| Raven (gunshot) | documented service UUIDs (per Flock-You rules) | Low — verify against capture |

**Bonus — Wi-Fi Remote ID** (extends Hunt's BLE-only RID): vendor IE `FA:0B:BC`, message
type `0x0D`, ASTM F3411 / OpenDroneID pack framing — cross-check against
[opendroneid-core-c `wifi.c`](https://github.com/opendroneid/opendroneid-core-c/blob/master/libopendroneid/wifi.c).

**Emerging — AI recording wearables** (worth a passive-detection rule set as they spread):
Plaud NotePin, Limitless Pendant, Bee, Omi/Friend. Advertised names/services differ by
pairing/idle/recording state; presence does not establish recording, and a service that's
only discoverable after connecting is outside passive detection.

**Honesty rules carried from these projects (for the paper and Hunt's UI):** a vendor OUI /
SIG company ID identifies the *maker*, **not the model** and not "a camera is recording";
prefix-only clues are weak and belong at a low tier; a BLE *name* is trivially spoofable, so
it should corroborate a hardware ID rather than stand alone. Cross-check all of the above
against Hunt's existing `core/ident` tables (Vendors/Makers) and the `police_ble` /
`camera_glasses` / `alpr` kinds before adding duplicates.

---

## 3. Broadcast-cadence quick reference

Use this to set Hunt's dwell/scan timing and to score "too regular to be ambient." Values
are typical/representative; where a figure isn't publicly pinned down it's marked.

| Signal | Typical interval / behaviour | Notes for detection |
|---|---|---|
| **Drone Remote ID** | **≥ 1 Hz (legal minimum)**, BLE/Wi-Fi | High-confidence; carries exact GPS; present whenever airborne |
| **Wi-Fi beacon** | **102.4 ms** (100 TU) default | Fixed APs incl. Flock/vehicle routers; very regular |
| **BLE discovery** | ~20 ms bursts for ~30 s | Pairing/first-seen, not steady state |
| **BLE steady beacon** | **100 ms – 1000 ms** | Tags, beacons; shorter = findable, longer = battery |
| **BLE tag (Tile)** | periodic; **stable ID for long periods** | Trackable across time; AirTag interval *not public* |
| **Cellular GPS tracker** | **seconds → minutes/hours**, configurable | Periodic uplink that **co-travels**; LTE-M/NB-IoT/2G |
| **ALPR (Flock) uplink** | event bursts (on plate) + periodic health | Fixed-location persistence is the tell, not the interval |
| **Cell-site simulator** | continuous (behaves as a tower) | Anomaly = strength + isolation + downgrade, not cadence |
| **P25 / land-mobile** | push-to-talk, bursty | Band presence (380–440 MHz) is the signal |

---

## 4. Counter-surveillance features to add to Hunt (ranked)

Mapped to existing code so these are increments, not rewrites.

1. **Surveillance-kit correlator (highest value).** A new `core` detector that fires when a
   *set* of co-travelling / co-located emitters matches a kit profile (vehicle OP, Flock
   site, dirtbox orbit). Inputs already exist: `FollowerTracker` co-travel, `MapStore`
   per-spot persistence, `GovRadioDetector`, `CellDetector`. Output: one "Surveillance kit
   likely" finding citing its members, instead of N weak separate hits. *This is the direct
   answer to "what devices are clustered together."*
2. **"Follows me" promoted to an Alert tier** with tunable N-stops/T-time thresholds
   (`FollowerTracker` → Alerts), covering both BLE tags and cellular trackers.
3. **Cellular downgrade watch** from the phone's own `CellInfo` (no HackRF needed): RAT drop
   without a signal reason → IMSI-catcher candidate. Complements `CellDetector`.
4. **Fixed-roadside-uplink classifier** (`MapStore`): same emitter, same GPS, many days,
   never moves → candidate fixed camera/ALPR.
5. **Analog-FPV camera sweep** as a `Scope` mode (constant carrier on 1.2/2.4/5.8 GHz) —
   catches the local-video cameras the Wi-Fi logic can't.
6. **Periodicity/jitter score** as a shared signal feature: measure inter-arrival regularity
   of a BLE/Wi-Fi/cell emitter; low jitter + fixed period → "engineered beacon" weight that
   several detectors can consume.
7. **Separated-tag heuristic** (Apple/Google unwanted-tracker model): a Find-My/Tile tag far
   from its owner's devices and persisting with you.
8. **Adopt the Axon/Flock hardware fingerprints** (2.6.1) into `core/ident`: OUI `00:25:DF`,
   SIG IDs `0xFC81`/`0x034D`, Flock `Flock-`/"FS Ext Battery" names — high-confidence, cheap,
   and they turn a vague "unknown BT" into "police body-cam-class device." Gate model/record
   claims behind documented payloads, not prefixes.
9. **Axon activation-spike detector:** the ~20+ pps advertising burst is a *behavioural*
   signature of a camera being triggered nearby — a natural consumer of the periodicity/jitter
   feature (#6), and a genuinely new capability (catching the *event*, not just the device).

**Hard limits to state honestly (for the paper and the UI):** wired / local-record-only
cameras, and any passive receive-only device, emit nothing and cannot be detected by RF;
BLE tags never broadcast their own coordinates; rate-based IMSI-catcher detection is evadable
by a throttled operator, so it must be paired with RF-strength/isolation tells; and on phones
without a magnetometer/compass, direction-finding falls back to distance + 8-sector scope only.

---

## 5. Sources

- IMSI catchers / detection: [The Intercept — Stingrays & Dirtboxes](https://theintercept.com/2020/07/31/protests-surveillance-stingrays-dirtboxes-phone-tracking/) · [Marlin, NDSS 2025 (PDF)](https://www.ndss-symposium.org/wp-content/uploads/2025-1115-paper.pdf) · [Marlin mirror (UF)](https://www.cise.ufl.edu/~butler/pubs/ndss25-tucker-marlin.pdf) · [Devilray — blind spots in FBS detection](https://arxiv.org/pdf/2605.19232) · [EFF rayhunter indicators](https://github.com/EFForg/rayhunter/issues/398) · [OneSDR — cell phone detection](https://www.onesdr.com/cell-phone-detection-explained-from-rf-scanners-to-imsi-catchers/)
- ALPR / Flock: [Flock LPR product page](https://www.flocksafety.com/products/license-plate-readers) · [Officer.com — wireless solar ALPR](https://www.officer.com/command-hq/technology/traffic/lpr-license-plate-recognition/product/21117710/flock-safety-wireless-alpr-cameras) · [Proton — Flock cameras explained](https://proton.me/blog/flock-cameras-explained) · [Built In — Flock cameras](https://builtin.com/articles/flock-cameras)
- Remote ID: [14 CFR 89.310 (Cornell)](https://www.law.cornell.edu/cfr/text/14/89.320) · [FAA Remote ID Final Rule (PDF)](https://www.faa.gov/sites/faa.gov/files/2021-08/RemoteID_Final_Rule.pdf) · [ASTM F3411-22](https://store.astm.org/f3411-22.html) · [RFC 9575 / DRIP](https://www.rfc-editor.org/rfc/rfc9575.html)
- BLE / tags / trackers: [IETF unwanted-tracker draft (2025)](https://www.ietf.org/archive/id/draft-ledvina-apple-google-unwanted-trackers-01.html) · [Apple BLE advertising params (QA1931)](https://developer.apple.com/library/content/qa/qa1931/_index.html) · [BLE beacons survey (arXiv)](https://arxiv.org/pdf/2102.08751) · [AirCatch — tracing tag trackers (arXiv)](https://arxiv.org/pdf/2602.07656)
- Hidden cameras: [OneSDR — can RF detectors find hidden cameras](https://www.onesdr.com/can-rf-detectors-find-hidden-cameras) · [Make: — how to detect spy tech](https://makezine.com/article/technology/how-to-detect-spy-tech/)
- GPS tracking (legal context): [CRS R41663 — LE use of GPS (PDF)](https://sgp.fas.org/crs/misc/R41663.pdf)
- **Axon Signal (official):** [Signal Sidearm user guide (FCC ID X4GS01105, PDF)](https://fccid.io/X4GS01105/User-Manual/Users-Manual-Revised-3531863.pdf) · [Axon Body 4 nearby activation (conditional, time-limited BT beacons)](https://www.axon.com/help/axon-body-4/cameras-and-sensors/body/body-nearby-activation.htm)
- **OSINT detector projects (fingerprint sources):** [judcrandall/lookout.py](https://github.com/judcrandall/lookout.py) (Axon OUI `00:25:df`) · [MaxwellDPS/Flock-You-Android](https://github.com/MaxwellDPS/Flock-You-Android) (Axon 20+ pps activation tell) · [DX-PE/SurveillanceHound](https://github.com/DX-PE/SurveillanceHound) (Wi-Fi Remote ID, roadmap) · [valleytechsolutions/Flock-Noir](https://github.com/valleytechsolutions/Flock-Noir) (SIG IDs `0xFC81` Axon / `0x034D` TASER; the "trigger ≠ recording" caveat) · [xanstomper/WhereDaFlock](https://github.com/xanstomper/WhereDaFlock) · SquachWatch-CYD, PoliceDetector, shadowcheck-web, SignalSweep, [ElectronicCats/Minino](https://github.com/ElectronicCats/Minino). *These are third-party, partly unverified — treat as leads to verify against captures, per the honesty rules above.*
