# Scenario 4 — ClickFix / paste-jacking

**Family:** Delivery / user-executed code · **Difficulty:** Intermediate · **Attacker:** Hunt phone or `phish-lab` · **Needs:** victim VM

## Overview
A fake "verify you are human" / "fix this error" page instructs the victim to **press Win+R (or open Terminal), paste,
and hit Enter** — the page has quietly put a command on their clipboard. The *victim runs the payload themselves*, so
there's no attachment or download for a gateway to scan. In the lab the clipboard payload is a **harmless marker**; you
measure whether the subject would have pasted it.

## Real-world context
"ClickFix" exploded in **2024–2025**, pushing loaders like Lumma Stealer and others via fake CAPTCHA / "verify you're
human" and fake browser-update pages. It's notable for defeating email-attachment defences entirely — the user is the
delivery mechanism.

## Lab setup (all yours)
- **Attacker = Hunt phone** in-app server `/a/clickfix` (or `phish-lab` `/t/clickfix`).
- **Victim VM** you control; a benign marker is all that's copied.

## Reproduction
1. Serve `/a/clickfix`. On the **victim VM**, open it — a "Verify you are human" card with three steps. 📸 *the lure.*
2. Click **"I'm not a robot"**. The page copies the **lab marker** to the clipboard and records the event. 📸 *the
   button confirming "Copied (lab marker)".*
3. In a terminal, paste to **show what would have run** — in the lab it's `echo phish-lab-clickfix-marker # harmless`.
   📸 *the pasted harmless marker (do not run a real payload — this is the whole point of the lab marker).*
4. In Hunt → PHISH → Captures / the lab dashboard, the `copy` event is logged. 📸 *the recorded event.*

## Data to collect
- Did the subject reach the copy step? (conversion). Time to copy.
- A note on the payload mechanism (clipboard write on button click) — cite, don't weaponise.

## Detection
- **Clipboard-to-Run** behaviour: `explorer`/Run → `powershell`/`mshta`/`curl` spawned shortly after a browser copy.
- **PowerShell Script Block Logging** + process-creation telemetry (Sysmon EID 1) catch the executed command.
- Browser → clipboard write events; EDR behavioural rules for "paste and run".

## Defence
- User training: **never paste a command you didn't write** into Run/Terminal.
- Restrict Win+R / scripting for standard users; application control (WDAC/AppLocker); EDR.
- Mark external pages; disable clipboard write without interaction where feasible.

## References
- Vendor write-ups on ClickFix / fake-CAPTCHA delivering Lumma and similar (2024–2025).
