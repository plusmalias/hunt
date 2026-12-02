# Scenario 5 — Evil-twin captive-portal credential harvest

**Family:** Wi-Fi / credential · **Difficulty:** Intermediate · **Attacker:** Hunt phone + ESP32 Marauder · **Needs:** victim VM/device + Wi-Fi

## Overview
Clone a real network's name, knock a client off the genuine AP, and stand up a same-name **open twin** that serves a
**captive portal**. The victim's device reconnects to the twin and is shown a "sign in to continue" page; whatever they
type is captured. This is the Wi-Fi-layer analogue of the web scenarios — the lure arrives *because the network made it
appear*, not via a link.

## Real-world context
Evil-twin + captive portal is a classic conference/airport/café attack and the staple of Wi-Fi pentests. Hunt drives it
end-to-end from the phone; the paper value is pairing it with the **DEFEND** detection side.

## Lab setup (all yours)
- **Attacker:** Hunt phone + ESP32 Marauder over USB-OTG. **Arm TX** gates every transmit.
- **Your own test AP** (a spare router / phone hotspot) as the "real" network to clone — **never a network you don't
  own.**
- **Victim:** a VM/spare device with a **fresh account**, joined to your test AP.

## Reproduction
1. Hunt → ESP → **Scan all**; on **Targets**, select your own test AP. 📸 *the AP selected in Targets.*
2. ESP → **Attack** → Arm TX → **Evil Twin + Portal**; pick a portal template (e.g. a generic Wi-Fi sign-in). 📸 *the
   portal template chooser.*
3. Hunt deauths the real AP, then broadcasts the open twin + portal. The **victim device** drops and the captive
   "sign in" page auto-launches (CNA — see the mechanism in the app's Vectors/Study). 📸 *the victim's captive page.*
4. Enter the **fresh account** creds on the portal; submit. 📸 *the portal form.*
5. Hunt → PHISH → **Captures** shows the login, analysed; **Overview**/**Defend** show the attack from the blue side. 📸
   *the capture + the DEFEND threat (duplicate SSID / deauth).*
6. PHISH → **Export** the session zip (CSVs + report) for the appendix. 📸 *the export toast.*

## Data to collect
- Time from twin-up to capture; which template; the captured creds (your fresh account).
- The **DEFEND** detections that fired (evil-twin duplicate SSID, deauth burst) — the detection evidence.
- The exported session zip.

## Detection
- Hunt **DEFEND**: one SSID from two BSSIDs (evil twin), a deauth burst, SSID-spam / Pineapple fingerprints.
- WIDS/WIPS: rogue-AP and deauth-flood alarms; 802.11w makes the deauth step fail.

## Defence
- WPA3 or **802.1X with server-certificate validation** so a nameless open twin can't be trusted.
- 802.11w / PMF against the deauth; disable open-network **auto-join**; never enter credentials in a captive pop-up.

## References
- Hunt DEFEND tab (this app) for the detection side; standard evil-twin / captive-portal literature.
