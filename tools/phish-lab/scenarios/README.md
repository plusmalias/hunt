# Phishing-technique scenarios — reproducible lab walkthroughs

A set of **genuine real-world attack scenarios**, each documented so you can **recreate it in detail, capture
screenshots as you go, and write it up** for a report. These are the modern tactics that still work on careful users —
AiTM session theft, OAuth consent abuse, Browser-in-the-Browser, ClickFix, evil-twin captive portals, rogue 802.1X —
not link-click spear phishing.

## Methodology (how to keep it real *and* clean)

- **Fresh, throwaway accounts you create** for each scenario — a new victim identity and, where a cloud tenant is
  involved, a **free developer/trial tenant you own**. Nothing of yours and nobody else is ever involved.
- **Attacker and victim are both yours**: attacker = this phone (Hunt) or your Kali VM; victim = a VM or a spare
  device you control. Keep everything on an isolated lab network.
- **Capture as you go.** Each scenario marks 📸 points — screenshot there. Also save the raw artifacts (evilginx
  session JSON, Hunt's exported zip, hashcat output) as appendix evidence.
- **Measure, don't just show.** Record the real numbers — did MFA get bypassed, time-to-capture, what the victim saw
  vs the real browser chrome. Hunt's PHISH export and the phish-lab CSV give you per-technique data.
- **Write both sides.** For a paper that stands up, every scenario here ends in **Detection** and **Defence** — the
  blue-team half is the contribution, not the attack.

> Scope: your own accounts/tenants and consenting subjects only, on an isolated network. Several scenarios use real
> published tools (evilginx, hostapd-wpe) — run them against the test tenant/SSID **you** created, never a real
> service or a network you don't own. Follow your institution's ethics process if human subjects are involved.

## The scenarios

| # | Scenario | Family | Attacker | Needs |
|---|---|---|---|---|
| 1 | [AiTM session hijack (evilginx)](01-aitm-evilginx.md) | AiTM / MFA bypass | Kali VM | fresh cloud tenant + domain |
| 2 | [OAuth illicit consent grant](02-oauth-consent.md) | Token abuse | any browser | fresh Azure AD tenant |
| 3 | [Browser-in-the-Browser (BITB)](03-bitb.md) | UI spoof | Hunt phone / phish-lab | victim VM |
| 4 | [ClickFix / paste-jacking](04-clickfix.md) | Delivery / exec | Hunt phone / phish-lab | victim VM |
| 5 | [Evil-twin captive-portal harvest](05-evil-twin-portal.md) | Wi-Fi / credential | Hunt phone + ESP32 | victim VM + Wi-Fi |
| 6 | [Rogue 802.1X (hostapd-wpe)](06-rogue-8021x.md) | WPA-Enterprise | Kali VM | fresh enterprise SSID + test client |

Each file is self-contained: overview, real-world context, lab setup, step-by-step reproduction with 📸 cues, data to
collect, detection, defence, and references.

## Tooling in this repo

- **Hunt app → PHISH tab**: the in-app server (phone serves BITB/OAuth/MFA/ClickFix/credential pages to your victim
  VM) and the ESP32 evil-twin captive portal, with capture + analysis + export.
- **`../lab.py`**: the desktop/VM study harness (attacker dashboard + victim pages + metrics + CSV/JSON export).
- Real third-party tools (evilginx, hostapd-wpe, hashcat) are installed in your Kali VM per the scenarios.
