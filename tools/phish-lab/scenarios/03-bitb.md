# Scenario 3 — Browser-in-the-Browser (BITB)

**Family:** UI spoof · **Difficulty:** Advanced · **Attacker:** Hunt phone (in-app server) or `phish-lab` · **Needs:** victim VM

## Overview
A BITB page draws a **fake browser pop-up window inside the page** — title bar, traffic-light buttons, and an address
bar with a padlock showing a trusted domain. Because users verify a site by *reading the URL*, a convincingly drawn URL
defeats that check. There is no real second window; it's all HTML/CSS in the page.

## Real-world context
Published by **mr.d0x (2022)** and widely adopted in SSO-style phishing ("Sign in with …" pop-ups). It's effective
against exactly the careful users who check the address bar, which makes it a strong paper subject.

## Lab setup (all yours)
- **Attacker = Hunt phone**: PHISH → the in-app server, serving `/a/bitb`. Victim VM browses to
  `http://<phone-lan-ip>:8088/a/bitb`. (Or run `phish-lab` on a VM and use `/t/bitb`.)
- **Victim**: a clean browser VM using a **fresh account** you created.

## Reproduction
1. Start the Hunt in-app server (PHISH → Serve). Note the URL it shows. 📸 *the server URL + attack list.*
2. On the **victim VM**, open `/a/bitb`. A pop-up "Sign in" window appears with `https://accounts.secure-login.example`
   and a padlock in its bar. 📸 *the victim view — the spoofed address bar.*
3. Prove the spoof: try to **drag the window past the page edge** — it clips. And the **real** browser's address bar
   still shows the phone's IP, not the drawn URL. 📸 *the window clipping; the real URL bar.*
4. Enter the **fresh account** credentials; submit. 📸 *the form being filled.*
5. In Hunt → PHISH → **Captures**, the credential appears with strength + timing. 📸 *the capture in Hunt.*

## Data to collect
- Side-by-side: the drawn (fake) URL vs the real browser URL bar — the core evidence.
- Whether a test subject noticed; time-on-page before submit (Hunt/lab dwell metric).
- Export the capture (PHISH → Export) as appendix evidence.

## Detection
- The fake window **cannot leave the page** (clip test); the real chrome is unchanged.
- No TLS padlock on the *actual* connection (the drawn one is an image/CSS).
- A **password manager will not autofill** a drawn URL — its silence is the tell.

## Defence
- Judge the real browser chrome, not drawn pixels; use a password manager (origin-bound autofill).
- Open sites from bookmarks; be wary of SSO pop-ups that appear *inside* a page.

## References
- mr.d0x, "Browser in the Browser (BITB) Attack" (2022).
