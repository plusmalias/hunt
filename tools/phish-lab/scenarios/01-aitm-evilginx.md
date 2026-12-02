# Scenario 1 — AiTM session hijack (evilginx)

**Family:** Adversary-in-the-Middle / MFA bypass · **Difficulty:** Expert · **Attacker:** Kali VM · **Tool:** evilginx (real, published)

## Overview
An Adversary-in-the-Middle proxy relays the victim to the **real** login site, so the genuine login and MFA happen in
front of the victim — and the proxy lifts the resulting **authenticated session cookie/token**. Replaying that cookie
gives a logged-in session with no password and no OTP needed. This is the technique behind most 2023–2026 business
account takeovers, and it is why "we have MFA" is no longer sufficient.

## Real-world context
AiTM phishing kits (EvilProxy, Greatness, NakedPages) and the open-source **evilginx** are used in widespread
campaigns against Microsoft 365 and Google Workspace. Microsoft documented large AiTM campaigns stealing session
cookies to bypass MFA. The research contribution for your paper is less "it works" and more **what it leaves behind and
how to catch it**.

## Lab setup (all yours)
- **Fresh cloud tenant you own:** a free **Microsoft 365 Developer** tenant (or a Google Workspace trial). Create a
  **fresh victim user** in it. Nothing real is involved.
- **Attacker:** your Kali VM. Install evilginx (`apt`-available, or build from the official repo release).
- **A domain you control** for the phishlet, with DNS A records → your Kali VM, plus a wildcard. (For a closed lab you
  can run a local resolver that points the phishing domain at the VM and install evilginx's cert on the victim — note
  which you used.)
- **Victim:** a clean browser VM, logged into nothing, using the fresh account.
- Isolated host-only/NAT lab network.

## Reproduction
1. Stand up evilginx on Kali and point it at your domain; load the Microsoft/Google **phishlet** and set the lure.
   📸 *evilginx `config`/`phishlets` showing your domain and the enabled phishlet.*
2. Generate the lure URL (`lures create`, `lures get-url`).
   📸 *the generated lure URL.*
3. On the **victim VM**, open the lure. Confirm the proxied page is pixel-identical to the real login (because it **is**
   the real site, proxied). 📸 *victim browser on the login page — note the lookalike domain in the address bar.*
4. Log in with the **fresh victim account**, complete MFA for real. 📸 *the MFA prompt being satisfied.*
5. Back on Kali, evilginx shows captured **credentials and the session token**. 📸 *evilginx `sessions` with the token.*
6. Import the captured cookie into a clean attacker browser (Cookie-Editor) and load the service — you are logged in
   as the victim **without** a password or OTP. 📸 *attacker browser inside the victim's mailbox/account.*

## Data to collect (for the report)
- The captured session JSON (evilginx export) — appendix evidence.
- Time from lure-open to token-capture.
- Confirmation MFA was satisfied yet bypassed (the key finding).
- The exact lookalike domain used (the one remaining visual tell).

## Detection (blue team)
- **Sign-in logs:** token issued from the proxy's IP/geo; then session replay from a different IP/device → impossible
  travel and new-device signals. In Entra ID, look at the sign-in and the **token/session** details.
- AiTM-specific detections in Microsoft Defender for Cloud Apps / Entra ID Protection (anomalous token, session anomaly).
- The lure domain is a lookalike, not the real one — URL/domain monitoring and brand/typosquat feeds.

## Defence
- **Phishing-resistant MFA: FIDO2 / passkeys / WebAuthn** — origin-bound, so the proxy's origin can't satisfy them.
  This is the one control that actually breaks AiTM. 📸 *(optional) show a passkey login refusing on the proxy origin.*
- **Conditional Access**: require compliant/managed device, token protection / token binding, re-auth on sensitive apps.
- Short session lifetimes; continuous access evaluation.

## References
- evilginx (official project) and its documentation.
- Microsoft Security blog: large-scale AiTM phishing / session-cookie theft bypassing MFA.
- FIDO Alliance / WebAuthn on origin-bound credentials.
