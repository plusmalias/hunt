# Scenario 2 — OAuth illicit consent grant

**Family:** Token abuse / consent phishing · **Difficulty:** Advanced · **Attacker:** any browser · **Needs:** a fresh Azure AD (Entra) tenant you own

## Overview
Instead of stealing a password, the attacker registers an app and asks the victim to **"Allow"** it access to their
account. The consent returns an **OAuth token** to the attacker's app. No password is phished, MFA is irrelevant (the
user authenticated for real), and the grant **survives a password change** until it is explicitly revoked.

## Real-world context
"Illicit consent grant" attacks have hit Microsoft 365 and Google repeatedly (e.g. app-consent campaigns abusing
`offline_access` + mail scopes). It's attractive because it bypasses MFA and persists. For the paper this is a great
contrast to credential phishing: **nothing is cracked, yet the account is owned.**

## Lab setup (all yours)
- A **fresh Entra ID tenant** (free M365 dev tenant) and a **fresh victim user** in it.
- The attacker "app": an **App Registration** in a tenant you control (can be the same dev tenant for a closed lab, or
  a second fresh tenant to mimic cross-tenant). Give it delegated scopes like `User.Read`, `Mail.Read`,
  `offline_access`.
- A victim browser VM signed into the fresh victim account.

## Reproduction
1. Create the App Registration; add a redirect URI you control; note the client ID. 📸 *the app's API permissions
   showing `Mail.Read` + `offline_access`.*
2. Build the `/authorize` consent URL (client_id, scope, redirect_uri, response_type=code). 📸 *the crafted consent URL.*
3. On the **victim VM**, open the URL. The genuine Microsoft consent screen appears listing the scopes. 📸 *the real
   consent prompt — note it asks for permission, not a password.*
4. Click **Allow**. The code returns to your redirect; exchange it for an access + refresh token. 📸 *the token response.*
5. Call Microsoft Graph with the token (`GET /me/messages`) and read the fresh victim's mailbox. 📸 *Graph returning
   the victim's mail.*
6. Change the victim's password and show the **refresh token still works** — the hallmark of consent abuse. 📸 *Graph
   still succeeding after the password change.*

## Data to collect
- The granted scopes and the token lifetime; the refresh-token persistence result.
- The consent event as it appears in the tenant audit log.

## Detection
- **Entra audit / sign-in logs:** "Consent to application" events; the app in **Enterprise Applications → user consent**.
- Entra ID Protection "risky OAuth apps"; Defender for Cloud Apps app-governance anomalies (new app, broad scopes).
- Unverified publisher + sensitive scopes (`offline_access`, `Mail.*`, `full_access_as_user`).

## Defence
- **Restrict user consent** to verified publishers / low-risk scopes; require **admin consent** for anything sensitive.
- Publisher verification; periodic review and revocation of enterprise app grants.
- Conditional Access on app permissions.

## References
- Microsoft docs: illicit consent grant attack; configure user consent settings; app governance.
- OAuth 2.0 authorization-code flow.
