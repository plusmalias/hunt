#!/usr/bin/env python3
"""
Generate the Bluetooth household tables for the PortaPack HUNT HOME app (hunt_home_tables.hpp).

Every company ID and 16-bit member UUID is resolved FROM the Bluetooth SIG lists in ref/ (never typed by
hand), so a wrong ID can't get in. Output uses fixed char arrays only (string-literal pointer tables would
leak into the Mayhem main firmware).

  python3 gen_home_tables.py <out.hpp>
"""
import re
import sys
from pathlib import Path

REF = Path(__file__).parent / "ref"

# Device types (index = T_* in the generated header). Short labels: they share a 30-char row with the brand.
TYPES = ["Device", "Phone/tablet", "Computer", "Watch/band", "Earbuds/headph", "Speaker", "TV/streamer",
         "Smart speaker", "Light/plug", "Tracker tag", "Sensor/thermo", "Keyboard/mouse", "Game/console",
         "Fitness/health", "Toothbrush", "Beacon", "Dev board", "Car", "Printer", "Find My item", "Camera"]
# Types the PortaPack apps treat as high priority (listed first, red, beep on first sighting).
HIGH = ["Camera"]
T = {n: i for i, n in enumerate(TYPES)}

# (short brand, exact-ish SIG company-name regex, default type when nothing else says what it is)
BRANDS = [
    ("Apple", r"^Apple, Inc\.$", "Device"),
    ("Microsoft", r"^Microsoft$", "Computer"),
    ("Samsung", r"^Samsung Electronics Co\.,? Ltd\.$", "Device"),
    ("Google", r"^Google( LLC)?$", "Device"),
    ("Amazon", r"^Amazon\.com Services", "Smart speaker"),
    ("LG", r"^LG Electronics", "TV/streamer"),
    ("Sony", r"^Sony Corporation$", "Earbuds/headph"),
    ("Bose", r"^Bose Corporation$", "Earbuds/headph"),
    ("Sonos", r"^Sonos,? Inc", "Speaker"),
    ("Harman/JBL", r"^Harman International", "Speaker"),
    ("Garmin", r"^Garmin International", "Watch/band"),
    ("Fitbit", r"^Fitbit", "Watch/band"),
    ("Xiaomi", r"^Xiaomi Inc\.?$", "Device"),
    ("Amazfit", r"^Anhui Huami", "Watch/band"),
    ("Huawei", r"^HUAWEI Technologies", "Device"),
    ("Tile", r"^Tile, Inc\.$", "Tracker tag"),
    ("Philips Hue", r"^Signify Netherlands", "Light/plug"),
    ("Logitech", r"^Logitech International", "Keyboard/mouse"),
    ("Nintendo", r"^Nintendo", "Game/console"),
    ("Oral-B/P&G", r"^Procter & Gamble", "Toothbrush"),
    ("Tesla", r"^Tesla", "Car"),
    ("Sennheiser", r"^Sennheiser electronic", "Earbuds/headph"),
    ("Jabra/GN", r"^GN (Audio|Netcom|Hearing)", "Earbuds/headph"),
    ("B&O", r"^Bang & Olufsen", "Speaker"),
    ("Polar", r"^Polar Electro (Oy|Europe)", "Watch/band"),
    ("Withings", r"^Withings", "Fitness/health"),
    ("Oura", r"^Oura", "Fitness/health"),
    ("Whoop", r"^WHOOP", "Fitness/health"),
    ("Skullcandy", r"^Skullcandy", "Earbuds/headph"),
    ("Anker", r"^Anker Innovations", "Device"),
    ("OnePlus", r"^OnePlus", "Phone/tablet"),
    ("Oppo", r"^Guangdong Oppo", "Phone/tablet"),
    ("Motorola", r"^Motorola$", "Device"),   # legacy ID (phones or radios); NOT Motorola Solutions (police radios)
    ("Nothing", r"^Nothing Technology Limited$", "Earbuds/headph"),
    ("Roku", r"^Roku", "TV/streamer"),
    ("Meta", r"^Meta Platforms", "Device"),
    ("Chipolo", r"^Chipolo d\.o\.o", "Tracker tag"),
    ("Pebblebee", r"^Pebblebee", "Tracker tag"),
    ("Espressif", r"^Espressif", "Dev board"),
    ("Nordic", r"^Nordic Semiconductor", "Device"),
    ("Govee", r"Intellirocks|^Govee", "Light/plug"),
    ("Tuya", r"^Tuya|Hangzhou Tuya", "Light/plug"),
    ("Dyson", r"^Dyson", "Device"),
    ("iRobot", r"^iRobot", "Device"),
    ("Peloton", r"^Peloton", "Fitness/health"),
    ("Ring", r"^Ring LLC", "Device"),
    ("Flipper", r"^Flipper Devices", "Dev board"),
    # Camera makers (SIG-registered). Camera-only companies default to Camera; makers of other gear stay Device
    # (their name / service must say "camera").
    ("Hikvision", r"^Hangzhou Hikvision", "Camera"),
    ("Axis", r"^Axis Communications AB$", "Camera"),
    ("Arlo", r"^Arlo Technologies", "Camera"),
    ("Wyze", r"^Wyze Labs", "Camera"),
    ("Google Nest", r"^Nest Labs", "Device"),        # cams, but also thermostats / smoke alarms
    ("SimpliSafe", r"^SimpliSafe", "Device"),        # alarm systems incl. cameras
    ("Vivint", r"^Vivint", "Device"),
    ("Netatmo", r"^NETATMO$", "Device"),             # weather stations + cameras
    ("Owlet", r"^Owlet Baby Care", "Device"),        # baby monitors (sock + cam)
    ("GoPro", r"^GoPro, Inc\.$", "Camera"),          # action cameras
    ("Insta360", r"^Arashi Vision", "Camera"),       # Insta360 action / 360 cameras
    ("70mai", r"^70mai", "Camera"),                  # dash cams, doorbells
    ("DJI", r"^SZ DJI TECHNOLOGY", "Device"),        # drones, Osmo cameras, mics: name decides
    ("D-Link", r"^D-Link Corp", "Device"),           # routers + DCS cameras
    ("Yale", r"^Yale$", "Device"),                   # locks + smart cameras
]

# Member UUIDs whose purpose (not just owner) says what the device is. Verified against member_uuids.yaml owner.
UUID_TYPES = {
    0xFE2C: ("Google", "Earbuds/headph"),     # Google Fast Pair (audio accessories)
    0xFE07: ("Sonos", "Speaker"),
    0xFE03: ("Amazon", "Smart speaker"),
    0xFE95: ("Xiaomi", "Sensor/thermo"),      # MiBeacon (thermometers, sensors, bands)
    0xFEED: ("Tile", "Tracker tag"),
    0xFEAA: ("Google", "Beacon"),             # Eddystone
    0xFD5A: ("Samsung", "Tracker tag"),       # SmartTag
    0xFD7B: ("Wyze", "Camera"),               # Wyze (cameras are its main product line)
    0xFEA6: ("GoPro", "Camera"),              # GoPro camera control service
    0xFEA5: ("GoPro", "Camera"),
}

# GATT services (Bluetooth assigned numbers, not member UUIDs)
GATT = {0x180D: "Fitness/health", 0x1812: "Keyboard/mouse", 0x181A: "Sensor/thermo", 0x1809: "Sensor/thermo",
        0x181D: "Fitness/health", 0x1826: "Fitness/health", 0x1816: "Fitness/health", 0x1818: "Fitness/health",
        0x1814: "Fitness/health", 0x1810: "Fitness/health", 0x1808: "Fitness/health", 0x1822: "Fitness/health"}

# Appearance category (value >> 6) -> type (Bluetooth Assigned Numbers, appearance categories)
APPEAR = {1: "Phone/tablet", 2: "Computer", 3: "Watch/band", 5: "TV/streamer", 8: "Tracker tag", 9: "Tracker tag",
          10: "TV/streamer", 12: "Sensor/thermo", 13: "Fitness/health", 14: "Fitness/health", 15: "Keyboard/mouse",
          16: "Fitness/health", 17: "Fitness/health", 18: "Fitness/health", 33: "Speaker", 37: "Earbuds/headph",
          39: "TV/streamer", 40: "TV/streamer", 42: "Game/console", 49: "Fitness/health", 50: "Fitness/health"}

# Local-name keywords (lower case, matched anywhere in the name; a leading ^ = only at the start of the name).
# Checked first: names are the strongest hint. Cameras come first so e.g. "Nest Cam" isn't a Nest speaker.
# Wi-Fi-only budget brands (Vstarcam, Sricam, Escam, Jennov, SV3C, Ctronics, Heimvision, Galayou, Xiaovv, Botslab,
# 360, ieGeek, Merkury/Geeni, Wansview, Victure, Blurams, Zmodo) and cheap-cam Wi-Fi network names (V380, CamHi, Yoosee,
# LookCam, iCSee, XMEye, HDWiFiCam, iCam365 -- the phone app matches those as SSIDs) are left out: they don't advertise Bluetooth names, so on the PortaPack they never match.
# No rule that a broader one already covers ("ring doorbell" -> "doorbell", "mi camera" -> "camera"): every byte
# counts in the 32 KB PortaPack apps.
# Sources: makers' setup / pairing names and the camera-app network names already in curated.tsv.
CAMERA_NAMES = [
    "camera", "webcam", "ipcam", "^ipc", "spycam", "spy cam", "wificam", "wifi cam", "minicam", "dashcam", "dash cam",
    "doorbell", "babycam", "baby monitor", "nest cam", "^tapo_c", "^tapo c", "^wyze", "eufycam", "eufy cam",
    "^arlo", "^ring-", "^ring_", "^ring setup", "^blink", "^reolink", "^imou", "^ezviz", "^hikvision", "^hik-",
    "^dahua", "^dh_", "^lorex", "^swann", "^annke", "^amcrest", 
    "^yi home", "^yi_", "^mjsxj", "^chuangmi",
    "^imilab", "^nanit", "^owlet cam", "^vtech", "^kami", 
    "^canary", "^simplicam", "^kasa cam", 
    # Australian brands (Bunnings / Kmart / Big W / JB Hi-Fi / Officeworks / Kogan). Makers that also sell plugs,
    # lights or radios only count with "cam" in the name (an Arlec plug or a Uniden UHF radio must not show as a camera).
    "^swann", "^uniden app cam", "^uniden guardian", "^oricom secure", "^yale cam", "^yale smart cam", "^night owl",
    "^arlec cam", "^grid connect cam", "^mirabella cam", "^genio cam", "^brilliant cam", "^deta cam", "^kogan cam",
    "^kogan smarterhome cam", "^laser cam", "^anko cam",
    # Globally popular: action cams, dash cams, prosumer / budget IP cams, baby monitors.
    "^gopro", "^insta360", "^osmo", "^dji action", "^akaso", "^eken", "^70mai", "^viofo", "^nextbase", "^blackvue",
    "^thinkware", "^garmin dash", "^unifi g", "^uvc-g", "^foscam", "^dcs-", "^vigi", "^logi circle", "^bosch eyes",
    
    "^hellobaby", "^babysense", "^miku", "^cubo ai",
    "^lollipop cam", "^motorola nursery", "^eufy baby", "^ring stick",
    "^ring spotlight", "^ring indoor", 
]
NAMES = [(n, "Camera") for n in CAMERA_NAMES] + [
    ("[tv]", "TV/streamer"), ("tv", "TV/streamer"), ("webos", "TV/streamer"), ("bravia", "TV/streamer"),
    ("chromecast", "TV/streamer"), ("fire tv", "TV/streamer"), ("roku", "TV/streamer"), ("echo", "Smart speaker"),
    ("nest", "Smart speaker"), ("homepod", "Smart speaker"), ("airpods", "Earbuds/headph"), ("buds", "Earbuds/headph"),
    ("beats", "Earbuds/headph"), ("wh-", "Earbuds/headph"), ("wf-", "Earbuds/headph"), ("jabra", "Earbuds/headph"),
    ("headphone", "Earbuds/headph"), ("jbl", "Speaker"), ("bose", "Speaker"), ("sonos", "Speaker"),
    ("boom", "Speaker"), ("soundcore", "Speaker"), ("speaker", "Speaker"), ("watch", "Watch/band"),
    ("band", "Watch/band"), ("fitbit", "Watch/band"), ("garmin", "Watch/band"), ("amazfit", "Watch/band"),
    ("iphone", "Phone/tablet"), ("ipad", "Phone/tablet"), ("galaxy", "Phone/tablet"), ("pixel", "Phone/tablet"),
    ("macbook", "Computer"), ("laptop", "Computer"), ("desktop", "Computer"), ("keyboard", "Keyboard/mouse"),
    ("mouse", "Keyboard/mouse"), ("mx ", "Keyboard/mouse"), ("controller", "Game/console"),
    ("dualsense", "Game/console"), ("xbox", "Game/console"), ("joy-con", "Game/console"), ("ps5", "Game/console"),
    ("govee", "Light/plug"), ("ihoment", "Light/plug"), ("hue", "Light/plug"), ("lamp", "Light/plug"),
    ("light", "Light/plug"), ("bulb", "Light/plug"), ("plug", "Light/plug"), ("lywsd", "Sensor/thermo"),
    ("atc_", "Sensor/thermo"), ("mj_ht", "Sensor/thermo"), ("thermo", "Sensor/thermo"), ("sensor", "Sensor/thermo"),
    ("tile", "Tracker tag"), ("smarttag", "Tracker tag"), ("chipolo", "Tracker tag"), ("oral-b", "Toothbrush"),
    ("sonicare", "Toothbrush"), ("scale", "Fitness/health"), ("flipper", "Dev board"), ("esp32", "Dev board"),
    ("printer", "Printer"), ("tesla", "Car"),
]


def load_companies():
    out = {}
    cur = None
    for line in (REF / "company_identifiers.yaml").read_text().splitlines():
        m = re.match(r"\s*- value: (0x[0-9A-Fa-f]+)", line)
        if m:
            cur = int(m.group(1), 16)
            continue
        m = re.match(r"\s*name: (.*)$", line)
        if m and cur is not None:
            out[cur] = unquote(m.group(1))
            cur = None
    return out


def unquote(v):
    v = v.strip()
    if len(v) >= 2 and v[0] == v[-1] and v[0] in "'\"":
        v = v[1:-1]
    return v.replace("''", "'")


def load_uuids():
    out = {}
    cur = None
    for line in (REF / "member_uuids.yaml").read_text().splitlines():
        m = re.match(r"\s*- uuid: (0x[0-9A-Fa-f]+)", line)
        if m:
            cur = int(m.group(1), 16)
            continue
        m = re.match(r"\s*name: (.*)$", line)
        if m and cur is not None:
            out[cur] = unquote(m.group(1))
            cur = None
    return out


def main():
    comp = load_companies()
    uu = load_uuids()
    brands = []      # (short, default type)
    cids = []        # (company id, brand index)
    for short, rx, dflt in BRANDS:
        hits = sorted(cid for cid, name in comp.items() if re.search(rx, name, re.I))
        if not hits:
            print(f"  (no SIG company for {short!r} /{rx}/ - skipped)")
            continue
        bi = len(brands)
        brands.append((short, dflt))
        for cid in hits:
            cids.append((cid, bi))
            print(f"  company 0x{cid:04X} {comp[cid]!r} -> {short}")
    bidx = {b[0]: i for i, b in enumerate(brands)}
    # Member UUIDs owned by those companies -> brand (type from UUID_TYPES when the purpose is known)
    uuids = []
    for u, owner in sorted(uu.items()):
        for short, rx, _ in BRANDS:
            if short in bidx and re.search(rx, owner, re.I):
                t = brands[bidx[short]][1]
                if u in UUID_TYPES:
                    want, t = UUID_TYPES[u]
                    assert want == short, f"0x{u:04X} owner {owner!r} is not {want}"
                uuids.append((u, bidx[short], T[t]))
                break
    for u in UUID_TYPES:
        assert any(x[0] == u for x in uuids), f"0x{u:04X} not found among member UUIDs"
    cids.sort()
    uuids.sort()
    L = []
    L.append("// GENERATED by Hunt tools/fingerprints/gen_home_tables.py from the Bluetooth SIG lists. Do not edit.")
    L.append("#ifndef __HUNT_HOME_TABLES_H__\n#define __HUNT_HOME_TABLES_H__\n#include <cstdint>")
    # Each app must compile its own copy inside its own namespace (Mayhem links ui::external_app::<app>::* into that
    # app's slot; anything outside would land in the main firmware). Hunt Drive: #define HUNT_HOME_NS hunt_drive.
    L.append("#ifndef HUNT_HOME_NS\n#define HUNT_HOME_NS hunt_home\n#endif")
    L.append("namespace ui::external_app::HUNT_HOME_NS::tab {")
    L.append(f"constexpr uint8_t T_HIGH[] = {{{', '.join(str(T[t]) for t in HIGH)}}};   // high-priority types")
    L.append(f"constexpr int N_TYPES = {len(TYPES)};")
    for i, n in enumerate(TYPES):
        L.append(f"constexpr uint8_t T_{re.sub(r'[^A-Z0-9]', '_', n.upper())} = {i};")
    # Type / brand names and the device-name patterns live on the SD card (/HUNT/HOMEDB.TXT, argv[2]), loaded at
    # start: ~3 KB the 32 KB PortaPack apps (code + bundled BLE baseband) no longer carry.
    L.append(f"constexpr int N_BRANDS = {len(brands)};")
    L.append(f"constexpr uint8_t kBrandType[N_BRANDS] = {{{', '.join(str(T[b[1]]) for b in brands)}}};")
    L.append(f"constexpr int N_CID = {len(cids)};")
    L.append(f"constexpr uint16_t kCid[N_CID] = {{{', '.join(f'0x{c:04X}' for c, _ in cids)}}};")
    L.append(f"constexpr uint8_t kCidBrand[N_CID] = {{{', '.join(str(b) for _, b in cids)}}};")
    L.append(f"constexpr int N_UUID = {len(uuids)};")
    L.append(f"constexpr uint16_t kUuid[N_UUID] = {{{', '.join(f'0x{u:04X}' for u, _, _ in uuids)}}};")
    L.append(f"constexpr uint8_t kUuidBrand[N_UUID] = {{{', '.join(str(b) for _, b, _ in uuids)}}};")
    L.append(f"constexpr uint8_t kUuidType[N_UUID] = {{{', '.join(str(t) for _, _, t in uuids)}}};")
    L.append(f"constexpr int N_GATT = {len(GATT)};")
    gs = sorted(GATT.items())   # binary-searched on the device
    L.append(f"constexpr uint16_t kGatt[N_GATT] = {{{', '.join(f'0x{u:04X}' for u, _ in gs)}}};")
    L.append(f"constexpr uint8_t kGattType[N_GATT] = {{{', '.join(str(T[t]) for _, t in gs)}}};")
    L.append(f"constexpr int N_APPEAR = {len(APPEAR)};")
    L.append(f"constexpr uint8_t kAppearCat[N_APPEAR] = {{{', '.join(str(c) for c in APPEAR)}}};")
    L.append(f"constexpr uint8_t kAppearType[N_APPEAR] = {{{', '.join(str(T[t]) for t in APPEAR.values())}}};")
    L.append(f"constexpr int DB_MAX_NAMES = {len(NAMES) + 64};   // room for names added to HOMEDB.TXT by hand")
    L.append("}  // namespace ui::external_app::HUNT_HOME_NS::tab\n#endif")
    Path(sys.argv[1]).write_text("\n".join(L) + "\n")
    # SD-card database: "T <type>" x N_TYPES and "B <brand>" x N_BRANDS in index order, then "N <type#> <pattern>"
    # (lower-case; a leading ^ = start of the name only). Plain text so it can be checked / extended on the card.
    D = ["# HUNT HOMEDB 1 - Bluetooth type / brand names and device-name patterns for Hunt Home and Hunt Drive.",
         "# GENERATED by Hunt tools/fingerprints/gen_home_tables.py; numbers must match the app build."]
    for n in TYPES:
        assert len(n) <= 14, n
        D.append(f"T {n}")
    for b in brands:
        assert len(b[0]) <= 11, b[0]
        D.append(f"B {b[0]}")
    for n, t in NAMES:
        assert "\n" not in n and n == n.lower(), n
        D.append(f"N {T[t]} {n}")
    if len(sys.argv) > 2:
        Path(sys.argv[2]).write_text("\n".join(D) + "\n")
    print(f"{len(brands)} brands, {len(cids)} company IDs, {len(uuids)} member UUIDs, {len(NAMES)} names -> {sys.argv[1]}"
          + (f" + {sys.argv[2]}" if len(sys.argv) > 2 else ""))


if __name__ == "__main__":
    main()
