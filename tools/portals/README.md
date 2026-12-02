# Hunt — Lab Captive-Portal Library

A library of **generic captive-portal archetypes** for authorised, home-lab phishing study (red-team practice
and blue-team detection training). For your own networks and devices only.

## Why archetypes, not brand clones

Tools like zphisher ship pixel-perfect clones of real login pages (Facebook, Google, Microsoft, …). Hunt's evil
portal **transmits to real nearby devices**, so a brand-exact credential page is a deployable harvesting kit
against real people — not something to ship. For *defender training* what matters isn't the pixels, it's the
**lure taxonomy**: the context (hotel, airport, hospital, SSO…) and the psychological lever (urgency, scarcity,
authority, reward, loss-aversion). This library covers that breadth with 30 original, generic pages, each
annotated with the technique it demonstrates and how to defend against it.

If you want to study a specific brand's real page, inspect it directly in a browser's dev tools on the genuine
site — don't rebuild it into a broadcasting portal.

## What's here

- `templates/*.html` — 30 standalone captive pages. Each opens with an HTML comment giving the scenario, the
  lure, what it harvests, and a defence note.
- `index.html` — a browsable study index of the whole set with the notes.
- `gen_portals.py` — the generator. Edit the `S` table and re-run to add or tweak scenarios:
  `python3 -I gen_portals.py`

Every page POSTs to `/get` with fields named `email` and `password` (whatever they're labelled on screen), which
Marauder's evil portal captures and logs as `u: … p: …` — surfaced live on Hunt's **PHISH** tab.

## Two ways to use them

1. **On the SD card (full pages).** Copy `templates/` to the PortalPack SD (e.g. `/portals/`), then from Hunt's
   ESP tab run a scan, and serve one with the console or an attack row:
   `evilportal -c start -w /portals/hotel_guest.html`
2. **No SD (compact pages).** Hunt also bundles ~12 compact versions of these archetypes in
   `core/.../marauder/PortalTemplates.kt`, pushed over serial with `sethtmlstr` — no card needed. Those drive the
   in-app portal picker. The SD files here can be richer/larger because they aren't squeezed onto one serial line.

## Using them to learn

- **Red side:** stand up an Evil Twin + Portal in your lab, connect a spare phone, watch the capture land on PHISH.
- **Blue side:** run Hunt's **DEFEND** tab while the portal is live — the same radio that serves the lure is the
  one a defender would catch as an SSID-spam / rogue-AP / Karma signal. Read each page's defence note and check it
  against what you observe.
