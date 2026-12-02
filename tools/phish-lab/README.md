# Hunt phish-lab

A **closed-loop phishing-technique research harness**. Run the attacker side and the victim side on your own machines
(or consenting subjects on your LAN), serve a technique, open it as the victim, and study the effects with accurate,
exportable data. Built for **authorised research** — e.g. a paper on phishing-technique effectiveness and detection —
not for use against anyone else.

This is the **VM-vs-VM / Kali-VM study companion** to Hunt's on-phone attacks. For the *Android-as-attacker* path
(phone serves the attacks, a victim VM browses in), use the app's **PHISH → Server** tab instead.

## Run

```
python3 lab.py                      # serves on http://0.0.0.0:8088 (stdlib only, no deps)
# attacker:  http://<this-host>:8088/        dashboard — metrics, events, export, study notes
# victim:    http://<this-host>:8088/t/<id>  a technique (open from the other machine/VM)
# LabBank:   http://<this-host>:8088/bank/login
```

Set `PHISHLAB_PORT` to change the port. Data is appended to `captures.jsonl` (git-ignored); delete it to reset.

## Techniques (generic archetypes, the newer/cleverer end)

| id | technique | notes |
|---|---|---|
| `cred` / `social` / `webmail` | credential baselines | control conditions to compare against |
| `bitb` | Browser-in-the-Browser | fake window + spoofed address bar inside the page |
| `oauth` | OAuth consent phishing | "Allow" hands over a token — MFA doesn't help |
| `mfa` | MFA / OTP real-time relay | two-step page, the shape a live relay uses |
| `clickfix` | ClickFix / paste-jacking | fake CAPTCHA → "paste this" (copies a **harmless lab marker**) |
| `smuggle` | HTML smuggling | assembles a **benign** file client-side to evade network scanning |
| `quish` | quishing | QR moves the lure to mobile, past URL filters |
| `homograph` | IDN/typosquat lookalikes | analysis module (no capture) |
| `aitm` | AiTM reverse-proxy (closed loop) | proxies the bundled **LabBank** only, lifts the session cookie after a real MFA login |

## Data for a paper

Every page **view** and every **submit** is logged with: technique, a victim fingerprint (IP, device, OS from the
user-agent), a session id, and **dwell time** (view→submit). The dashboard shows per-technique **conversion rate**,
**median time-to-submit**, and **device breakdown**. Export at `/export/csv` or `/export/json`.

The export is **anonymised**: it includes the username field, password **length** and **strength** bucket, and OTP
presence — not the raw secret (raw values remain only in the local `captures.jsonl` if you need them). This keeps a
study dataset you can share and cite without leaking subjects' secrets.

## Scope / ethics (by design)

- Binds to your LAN only; nothing leaves your machines.
- Pages are **generic archetypes**, never clones of a real brand.
- The AiTM proxy reaches **only** the bundled LabBank — it cannot target a real site.
- ClickFix copies a harmless marker; HTML-smuggling produces a benign file. No working card/seed-phrase capture.
- Use only on yourself or subjects who gave **informed consent** (for a paper, follow your institution's ethics process).
