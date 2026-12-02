#!/usr/bin/env python3
"""
Build Hunt's fingerprint database from curated.tsv + official registers (ref/).

  python3 tools/fingerprints/build_db.py [--portapack <path to hunt_bt_fingerprints.hpp>]

Validates every Bluetooth company ID / 16-bit service UUID against the Bluetooth SIG registers,
expands mac_vendor rules into every IEEE MA-L block registered to that vendor (anchored regex, must
match at least one), checks every regex compiles, and writes:
  core/src/main/resources/hunt/fingerprints.tsv   (loaded by FingerprintDb on the phone)
  [optional] a C++ header with the BLE subset for the PortaPack HUNT BT app.
Fails loudly on any mismatch so a wrong ID can never ship.
"""
import os, re, sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(os.path.dirname(HERE))
REF = os.path.join(HERE, "ref")
OUT = os.path.join(ROOT, "core", "src", "main", "resources", "hunt", "fingerprints.tsv")

GRADES = {"ALERT", "NOTICE", "SUPPORT", "INFO"}
TYPES = {"ble_cid", "ble_svc16", "ble_svc128", "ble_svc_combo", "ble_name", "wifi_ssid", "mac_oui", "mac_vendor"}
UNREGISTERED_SVC_OK = {0xFFFA, 0xFA25, 0x3080, 0x3081, 0x3082, 0x3083}   # ASTM Remote ID (SDO), Pebblebee (AirGuard), Flipper Zero custom services
CUSTOM_SVC_OK = set(range(0x3100, 0x3501, 0x100))  # Raven's custom 16-bit services (combo only)
UUID128_RE = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")


def load_sig(path, key):
    txt = open(path, encoding="utf-8").read()
    return {int(v, 16): n.strip().strip("'\"") for v, n in re.findall(rf"{key}:\s*0x([0-9A-Fa-f]{{4}})\s*\n\s*name:\s*([^\n]+)", txt)}


def main():
    companies = load_sig(os.path.join(REF, "company_identifiers.yaml"), "value")
    members = load_sig(os.path.join(REF, "member_uuids.yaml"), "uuid")
    sdo_path = os.path.join(REF, "sdo_uuids.yaml")
    sdos = load_sig(sdo_path, "uuid") if os.path.exists(sdo_path) else {}
    ieee = []
    for line in open(os.path.join(REF, "ieee_oui.txt"), encoding="utf-8", errors="replace"):
        line = line.rstrip("\n")
        if len(line) > 6:
            ieee.append((line[:6].upper(), line[6:].strip()))

    errors, rows = [], []
    for n, raw in enumerate(open(os.path.join(HERE, "curated.tsv"), encoding="utf-8"), 1):
        if not raw.strip() or raw.startswith("#"):
            continue
        f = raw.rstrip("\n").split("\t")
        f += [""] * (7 - len(f))
        typ, val, cat, label, grade, src, note = f[:7]
        where = f"curated.tsv:{n}"
        if typ not in TYPES:
            errors.append(f"{where}: unknown type {typ}"); continue
        if grade not in GRADES:
            errors.append(f"{where}: unknown grade {grade}"); continue
        if typ == "ble_cid":
            cid = int(val, 16)
            if cid not in companies:
                errors.append(f"{where}: company ID {val} is not in the SIG register"); continue
            rows.append((typ, f"0x{cid:04X}", cat, label, grade, src, f"SIG: {companies[cid]}" + (f"; {note}" if note else "")))
        elif typ == "ble_svc16":
            u = int(val, 16)
            if u not in members and u not in UNREGISTERED_SVC_OK:
                errors.append(f"{where}: service UUID {val} is not in the SIG member register"); continue
            owner = members.get(u, "not SIG-member-registered")
            rows.append((typ, f"0x{u:04X}", cat, label, grade, src, f"SIG: {owner}" + (f"; {note}" if note else "")))
        elif typ == "ble_svc128":
            u128 = val.strip().lower()
            if not UUID128_RE.fullmatch(u128):
                errors.append(f"{where}: bad 128-bit UUID {val}"); continue
            rows.append((typ, u128, cat, label, grade, src, note))
        elif typ == "ble_svc_combo":
            uu, need = val.split(";")
            for x in uu.split("|"):
                v = int(x, 16)
                if v not in members and v not in CUSTOM_SVC_OK:
                    errors.append(f"{where}: combo UUID {x} unknown")
            rows.append((typ, val.upper().replace("0X", "0x"), cat, label, grade, src, note))
        elif typ in ("ble_name", "wifi_ssid"):
            try:
                re.compile(val, re.I)
            except re.error as e:
                errors.append(f"{where}: bad regex {val}: {e}"); continue
            rows.append((typ, val, cat, label, grade, src, note))
        elif typ == "mac_oui":
            if not re.fullmatch(r"[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){2}", val):
                errors.append(f"{where}: bad OUI {val}"); continue
            rows.append((typ, val.upper(), cat, label, grade, src, note))
        elif typ == "mac_vendor":
            rx = re.compile(val, re.I)
            hits = [(o, v) for o, v in ieee if rx.search(v)]
            if not hits:
                errors.append(f"{where}: vendor regex {val} matched no IEEE entry"); continue
            for o, v in hits:
                rows.append(("mac_oui", f"{o[0:2]}:{o[2:4]}:{o[4:6]}", cat, label, grade, src, f"IEEE: {v}" + (f"; {note}" if note else "")))

    # Duplicate OUIs with conflicting grades: keep the strongest, report.
    best = {}
    # Identity labels: every SIG member and SDO service UUID not already curated (INFO = names a device, never alerts).
    curated_svc = {int(r[1], 16) for r in rows if r[0] == "ble_svc16"}
    for u, owner in sorted(members.items()):
        if u not in curated_svc:
            rows.append(("ble_svc16", f"0x{u:04X}", "identity", f"{owner} device", "INFO", "SIG", "member service UUID"))
    for u, owner in sorted(sdos.items()):
        if u not in curated_svc and u not in members:
            rows.append(("ble_svc16", f"0x{u:04X}", "identity", f"{owner}", "INFO", "SIG", "SDO service UUID"))
    order = {"ALERT": 0, "NOTICE": 1, "SUPPORT": 2, "INFO": 3}
    for r in rows:
        k = (r[0], r[1].lower()) if r[0] in ("mac_oui", "ble_cid", "ble_svc16", "ble_svc128") else (r[0], r[1], r[2])
        if k not in best or order[r[4]] < order[best[k][4]]:
            best[k] = r
    rows = list(best.values())

    if errors:
        print("FINGERPRINT DB ERRORS:", *errors, sep="\n  ")
        sys.exit(1)

    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    rows.sort(key=lambda r: (r[2], order[r[4]], r[0], r[1]))
    with open(OUT, "w", encoding="utf-8") as o:
        o.write("# GENERATED by tools/fingerprints/build_db.py from curated.tsv + official SIG/IEEE registers. Do not edit.\n")
        o.write("# type\tvalue\tcategory\tlabel\tgrade\tsource\tnote\n")
        for r in rows:
            o.write("\t".join(x.replace("\t", " ") for x in r) + "\n")

    from collections import Counter
    c = Counter((r[2], r[4]) for r in rows)
    print(f"wrote {len(rows)} fingerprints -> {os.path.relpath(OUT, ROOT)}")
    for cat in sorted({k[0] for k in c}):
        print(f"  {cat:18s} " + "  ".join(f"{g}:{c[(cat, g)]}" for g in ("ALERT", "NOTICE", "SUPPORT", "INFO") if c[(cat, g)]))

    if "--portapack" in sys.argv:
        write_portapack(sys.argv[sys.argv.index("--portapack") + 1], rows)


SEP_NONE, SEP_END_OR_PUNCT, SEP_DIGIT = 0, 1, 2


def expand_exact(rx, limit=24):
    """
    Exactly expand a simple anchored regex into (literal prefix, follow-rule) pairs for the PortaPack, which has
    no regex engine. Supported: literals, (a|b) groups, [abc] classes, '?' on a group/class, and a final
    '([ _-]|$)' (follow-rule: end or separator) or final '[0-9]' (follow-rule: digit). Anything else -> None
    (the rule is left out of the PortaPack table rather than loosened).
    """
    if not rx.startswith("^"):
        return None
    s = rx[1:]
    follow = SEP_NONE
    for tail, rule in (("([ _-]|$)", SEP_END_OR_PUNCT), ("[0-9]", SEP_DIGIT)):
        if s.endswith(tail):
            s, follow = s[: -len(tail)], rule
            break
    opts = [""]
    i = 0
    while i < len(s):
        c = s[i]
        if c == "(":
            j = s.index(")", i)
            inner = s[i + 1:j]
            if any(ch in inner for ch in "()[]?*+{}\\^$."):
                return None
            alts = inner.split("|")
            i = j + 1
        elif c == "[":
            j = s.index("]", i)
            inner = s[i + 1:j]
            if any(ch in inner for ch in "()[]?*+{}\\^$.") or "0-9" in inner:
                return None
            alts = list(inner)
            i = j + 1
        elif c in "*+{}\\$.|)":
            return None
        else:
            alts = [c]
            i += 1
        if i < len(s) and s[i] == "?":
            alts = alts + [""]
            i += 1
        opts = [o + a for o in opts for a in alts]
        if len(opts) > limit:
            return None
    opts = sorted({o for o in opts if o})
    return [(o, follow) for o in opts] or None


CAT_ID = {"police": 1, "public_safety": 2, "emergency_vehicle": 3, "camera_glasses": 4, "camera": 5, "drone": 6,
          "tracker": 7, "alpr_camera": 8, "gunshot_sensor": 9, "hacking_tool": 10, "two_way_radio": 11, "forensics": 12,
          "fire_rescue": 13, "ambulance": 14, "military": 15, "surveillance_hub": 16}


def write_portapack(path, rows):
    keep = [r for r in rows if r[4] in ("ALERT", "NOTICE") and r[2] in CAT_ID]
    cids = [(r[1], CAT_ID[r[2]], r[4] == "ALERT", r[3]) for r in keep if r[0] == "ble_cid"]
    svcs = [(r[1], CAT_ID[r[2]], r[4] == "ALERT", r[3]) for r in keep if r[0] == "ble_svc16"]
    names, skipped = [], []
    for r in keep:
        if r[0] == "ble_name":
            ex = expand_exact(r[1])
            if ex is None or any(len(p) > 15 for p, _ in ex):
                skipped.append(r[1])
                continue
            for p, follow in ex:
                names.append((p, follow, CAT_ID[r[2]], r[4] == "ALERT", r[3]))
    if skipped:
        print("portapack: name rules too complex to expand exactly (left out, phone app still uses them):", *skipped, sep="\n   ")
    ouis = [(r[1], CAT_ID[r[2]], r[4] == "ALERT") for r in keep if r[0] == "mac_oui" and r[2] in ("police", "public_safety", "camera_glasses")]

    def lab(s):
        return s[:24].replace('"', "'")
    with open(path, "w", encoding="utf-8") as o:
        o.write("// GENERATED by Hunt tools/fingerprints/build_db.py — do not edit. Plain data, no default member\n")
        o.write("// initialisers or library calls (keeps the PortaPack firmware byte-identical).\n#pragma once\n#include <cstdint>\n\n")
        o.write("// Compiled into each app under its own namespace (the linker assigns code/data to an app image by name).\n")
        o.write("#ifndef HUNT_APP_NS\n#define HUNT_APP_NS hunt_bt\n#endif\n")
        o.write("namespace ui::external_app::HUNT_APP_NS::fp {\n\n")
        o.write("enum Cat : uint8_t { C_NONE = 0, " + ", ".join(f"C_{k.upper()} = {v}" for k, v in CAT_ID.items()) + " };\n\n")
        # Fixed-size char arrays, not const char*: string literals in a global initialiser would go to an
        # anonymous .rodata.str section that the linker places in the main firmware.
        o.write("struct Id16 { uint16_t id; uint8_t cat; uint8_t alert; char label[25]; };\n")
        o.write("// follow: 0 = any, 1 = name ends or next char is ' ', '_' or '-', 2 = next char is a digit\n")
        o.write("struct Name { char prefix[16]; uint8_t follow; uint8_t cat; uint8_t alert; char label[25]; };\n")
        o.write("struct Oui { uint8_t b[3]; uint8_t cat; uint8_t alert; };\n\n")
        o.write(f"constexpr Id16 kCompany[] = {{\n" + "".join(f'    {{{v}, {c}, {int(a)}, "{lab(l)}"}},\n' for v, c, a, l in cids) + "};\n")
        o.write(f"constexpr Id16 kService[] = {{\n" + "".join(f'    {{{v}, {c}, {int(a)}, "{lab(l)}"}},\n' for v, c, a, l in svcs) + "};\n")
        o.write(f"constexpr Name kName[] = {{\n" + "".join(f'    {{"{p}", {fo}, {c}, {int(a)}, "{lab(l)}"}},\n' for p, fo, c, a, l in names) + "};\n")
        o.write(f"constexpr Oui kOui[] = {{\n" + "".join(
            f"    {{{{0x{v[0:2]}, 0x{v[3:5]}, 0x{v[6:8]}}}, {c}, {int(a)}}},\n" for v, c, a in ouis) + "};\n\n")
        o.write("constexpr int kCompanyN = sizeof(kCompany) / sizeof(kCompany[0]);\n")
        o.write("constexpr int kServiceN = sizeof(kService) / sizeof(kService[0]);\n")
        o.write("constexpr int kNameN = sizeof(kName) / sizeof(kName[0]);\n")
        o.write("constexpr int kOuiN = sizeof(kOui) / sizeof(kOui[0]);\n\n}  // namespace\n")
    print(f"portapack header: {len(cids)} company IDs, {len(svcs)} services, {len(names)} name prefixes, {len(ouis)} OUIs -> {path}")


if __name__ == "__main__":
    main()
