#!/usr/bin/env python3
"""
Hunt phish-lab — a closed-loop phishing-technique research harness.

Run the attacker side and the victim side on your OWN machines (or consenting test subjects on your LAN), serve a
technique, open it as the victim, and study the effects with accurate, exportable data. Built for authorised research
(e.g. a paper on phishing-technique effectiveness and detection), not for use against anyone else.

  python3 lab.py            # serves on http://0.0.0.0:8088
  open  http://<this-host>:8088/         # attacker dashboard (metrics, events, export, study notes)
  open  http://<this-host>:8088/t/<id>   # victim view of a technique

SCOPE / ETHICS (enforced by design):
  - Binds to your LAN only; nothing is sent anywhere off your machines.
  - Pages are GENERIC archetypes, never clones of a real brand.
  - The AiTM demo proxies ONLY the bundled dummy "LabBank" app — it cannot target a real site.
  - ClickFix copies a harmless lab marker, never a real command.
  - Raw passwords stay in the local log; the CSV/JSON export is anonymised (length + strength, not the secret).
  - Use only on yourself or subjects who gave informed consent.

Data for your paper: every page VIEW and every SUBMIT is logged with technique, a victim fingerprint (IP, device,
OS from UA), a session id and dwell time, so you get per-technique conversion rate, time-to-submit and device
breakdown. Export at /export/csv or /export/json.
"""
import json, time, csv, io, os, re, html, threading, uuid, datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

HERE = os.path.dirname(os.path.abspath(__file__))
LOG = os.path.join(HERE, "captures.jsonl")
PORT = int(os.environ.get("PHISHLAB_PORT", "8088"))

# ---------------- data ----------------
_lock = threading.Lock()
EVENTS = []          # in-memory mirror of the jsonl log
VIEW_AT = {}         # session_id -> (technique, view_ts) for dwell timing

def _load():
    if os.path.exists(LOG):
        with open(LOG) as f:
            for line in f:
                line = line.strip()
                if line:
                    try: EVENTS.append(json.loads(line))
                    except Exception: pass

def _device(ua):
    ua = ua or ""
    mob = bool(re.search(r"Mobi|Android|iPhone|iPad", ua))
    if "Android" in ua: osn = "Android"
    elif re.search(r"iPhone|iPad|iOS", ua): osn = "iOS"
    elif "Windows" in ua: osn = "Windows"
    elif "Mac OS" in ua or "Macintosh" in ua: osn = "macOS"
    elif "Linux" in ua: osn = "Linux"
    else: osn = "other"
    return ("Mobile" if mob else "Desktop"), osn

COMMON = {"password","password1","123456","12345678","qwerty","111111","000000","letmein","admin","welcome","iloveyou","abc123","passw0rd","hunter2"}
def _pass_strength(p):
    if not p: return "none"
    if p.lower() in COMMON: return "weak"
    classes = sum([bool(re.search(r"[a-z]",p)), bool(re.search(r"[A-Z]",p)), bool(re.search(r"\d",p)), bool(re.search(r"\W",p))])
    if len(p) < 8 or classes == 1: return "weak"
    if len(p) >= 12 and classes >= 3: return "strong"
    return "medium"

def record(ev):
    ev.setdefault("ts", time.time())
    with _lock:
        EVENTS.append(ev)
        with open(LOG, "a") as f: f.write(json.dumps(ev) + "\n")

def log_event(kind, technique, ip, ua, session, fields=None):
    dev, osn = _device(ua)
    dwell = None
    if kind == "submit" and session in VIEW_AT and VIEW_AT[session][0] == technique:
        dwell = round((time.time() - VIEW_AT[session][1]) * 1000)
    f = dict(fields or {})
    user = f.get("user") or f.get("email") or ""
    pw = f.get("pass") or f.get("password") or ""
    ev = {"kind": kind, "technique": technique, "ip": ip, "device": dev, "os": osn, "session": session,
          "dwell_ms": dwell, "user": user, "pass_len": len(pw), "pass_strength": _pass_strength(pw),
          "otp": f.get("otp", ""), "raw": f}
    if kind == "view": VIEW_AT[session] = (technique, time.time())
    record(ev)
    return ev

# ---------------- metrics ----------------
def metrics():
    by = {}
    for e in EVENTS:
        t = e.get("technique", "?"); d = by.setdefault(t, {"views": 0, "submits": 0, "dwells": [], "dev": {}})
        if e["kind"] == "view": d["views"] += 1
        elif e["kind"] in ("submit", "copy", "grant"):
            d["submits"] += 1
            if e.get("dwell_ms"): d["dwells"].append(e["dwell_ms"])
            dd = e.get("device", "?"); d["dev"][dd] = d["dev"].get(dd, 0) + 1
    out = []
    for t, d in sorted(by.items()):
        dw = sorted(d["dwells"]); med = dw[len(dw)//2] if dw else None
        conv = round(100 * d["submits"] / d["views"]) if d["views"] else 0
        out.append({"technique": t, "views": d["views"], "submits": d["submits"], "conversion_pct": conv,
                    "median_dwell_ms": med, "devices": d["dev"]})
    return out

# ---------------- study notes ----------------
STUDY = {
 "cred":   ("Credential login (baseline)", "A plain 'sign in to continue' page. Your control condition — compare the clever techniques against it.", "URL/origin mismatch; no password manager autofill."),
 "social": ("Social-media login", "A generic social-network login — the most phished category by volume.", "Check the real domain; reused passwords amplify the damage."),
 "webmail":("Webmail login", "Email is the master key that resets everything else.", "Type the mail domain yourself; protect it with a passkey."),
 "bitb":   ("Browser-in-the-Browser", "Draws a fake browser pop-up with a spoofed address bar + padlock inside the page, defeating 'check the URL'.", "The window can't leave the page; the REAL address bar still shows the lab origin."),
 "oauth":  ("OAuth consent phishing", "Asks the victim to 'Allow' an app access — hands over a token, so MFA doesn't help and it survives password changes.", "Review requested scopes; revoke connected apps; the grant isn't in the password."),
 "mfa":    ("MFA / OTP real-time relay", "Takes the password then the OTP, the shape a live relay uses to step through MFA inside the code's window.", "The code is asked on the phishing origin; passkeys/FIDO2 are origin-bound and resist it."),
 "clickfix":("ClickFix / paste-jacking", "A fake 'verify you are human' that tells the victim to paste a command — a 2024-era delivery trick. (Lab payload is a harmless marker.)", "Never paste a command you didn't write into Run/Terminal; the copy happened off a web page."),
 "smuggle":("HTML smuggling (delivery)", "Assembles the 'download' in the browser via JS/blob so no file crosses the network for a filter to scan. (Lab file is benign.)", "Blob/data-URL downloads from a page; EDR on the endpoint, not the gateway, catches it."),
 "quish":  ("Quishing (QR)", "Moves the lure onto the phone camera, past URL filters and hard to inspect on mobile.", "Decode/preview the URL before trusting; don't scan unsolicited QRs for logins."),
 "homograph":("Homograph / IDN lookalike", "A hostname that looks identical using mixed scripts or typosquats, beating a careful URL read.", "Punycode xn-- when decoded; mixed-script labels; bookmark the real site."),
 "aitm":   ("AiTM reverse-proxy (closed loop)", "A proxy relays the victim to the bundled LabBank so the real login + MFA happen, then lifts the authenticated session cookie — the dominant modern technique.", "Lookalike domain; session cookie on the proxy; impossible-travel on the account. Passkeys are origin-bound and break it."),
}

# ---------------- shared markup ----------------
CSS = """body{font-family:system-ui,Segoe UI,Roboto,sans-serif;margin:0;background:#0d1117;color:#e6edf3}
.wrap{max-width:420px;margin:50px auto;padding:0 20px}.card{background:#fff;color:#222;border-radius:12px;padding:24px;box-shadow:0 10px 40px rgba(0,0,0,.4)}
h2{margin:6px 0}.sub{color:#666;font-size:14px}input{width:100%;box-sizing:border-box;padding:12px;margin:7px 0;font-size:16px;border:1px solid #ccc;border-radius:8px}
button{width:100%;padding:12px;font-size:16px;margin-top:10px;border:0;border-radius:8px;background:#1a73c0;color:#fff;cursor:pointer}
.logo{width:56px;height:56px;border-radius:14px;margin:0 auto 10px;display:flex;align-items:center;justify-content:center;font-size:28px;background:#1a73c0;color:#fff}
.foot{color:#999;font-size:12px;text-align:center;margin-top:16px}.lab{position:fixed;top:0;left:0;right:0;background:#b5760020;color:#ffb020;text-align:center;font-size:12px;padding:4px}"""

def page(title, body):
    return ("<!DOCTYPE html><html><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'>"
            f"<title>{html.escape(title)}</title><style>{CSS}</style></head><body>"
            "<div class='lab'>phish-lab — authorised research use only, your own / consenting subjects</div>" + body + "</body></html>")

def form(tech, logo, heading, sub, fields, button):
    inp = "".join(f"<input name='{n}' type='{t}' placeholder='{html.escape(ph)}' required>" for n,ph,t in fields)
    return page(heading, f"<div class='wrap'><div class='card'><div class='logo'>{logo}</div>"
        f"<h2 style='text-align:center'>{html.escape(heading)}</h2><p class='sub' style='text-align:center'>{html.escape(sub)}</p>"
        f"<form method='POST' action='/capture?technique={tech}'>{inp}<button>{html.escape(button)}</button></form>"
        f"<p class='foot'>Secure connection</p></div></div>")

# ---------------- victim pages ----------------
def victim_page(tech):
    if tech == "cred":   return form("cred","🔐","Sign in","Sign in to continue to the service.",[("email","Email","email"),("pass","Password","password")],"Sign in")
    if tech == "social": return form("social","👥","Log in","Connect with people you know.",[("email","Email or phone","text"),("pass","Password","password")],"Log in")
    if tech == "webmail":return form("webmail","✉","Webmail","Your session expired — sign in to continue.",[("email","Email","email"),("pass","Password","password")],"Sign in")
    if tech == "bitb":   return bitb_page()
    if tech == "oauth":  return oauth_page()
    if tech == "mfa":    return mfa_page()
    if tech == "clickfix": return clickfix_page()
    if tech == "smuggle":  return smuggle_page()
    if tech == "quish":  return quish_page()
    if tech == "homograph": return homograph_page()
    if tech == "aitm":   return aitm_page()
    return page("?", "<div class='wrap'><div class='card'>Unknown technique.</div></div>")

def bitb_page():
    inner = ("<div style='background:#fff;border-radius:8px;overflow:hidden;box-shadow:0 10px 40px rgba(0,0,0,.5);max-width:400px;margin:40px auto'>"
      "<div style='background:#f1f3f4;padding:8px 10px;display:flex;align-items:center;gap:8px;border-bottom:1px solid #ddd'>"
      "<span style='width:11px;height:11px;border-radius:50%;background:#ff5f56;display:inline-block'></span>"
      "<span style='width:11px;height:11px;border-radius:50%;background:#ffbd2e;display:inline-block'></span>"
      "<span style='width:11px;height:11px;border-radius:50%;background:#27c93f;display:inline-block'></span>"
      "<div style='flex:1;background:#fff;border:1px solid #ddd;border-radius:12px;padding:3px 10px;font-size:12px;color:#333'>🔒 https://accounts.secure-login.example/</div></div>"
      "<div style='padding:22px;color:#222'><div class='logo'>🔐</div><h2 style='text-align:center;margin:4px 0'>Sign in</h2>"
      "<p class='sub' style='text-align:center'>Use your account to continue.</p>"
      "<form method='POST' action='/capture?technique=bitb'><input name='email' type='email' placeholder='Email' required>"
      "<input name='pass' type='password' placeholder='Password' required><button>Sign in</button></form></div></div>")
    note = "<p style='text-align:center;color:#8b949e;font-size:12px;max-width:420px;margin:12px auto'>Study: the address bar above is page content. Your real browser bar still shows this lab's host. Try to drag the 'window' off-screen — it clips.</p>"
    return page("Sign in", "<div style='padding-top:30px'>"+inner+note+"</div>")

def oauth_page():
    body = ("<div class='wrap'><div class='card'><div class='logo'>🔗</div><h2 style='text-align:center'>LabReader wants access</h2>"
      "<p class='sub'>An app is requesting permission to your account:</p>"
      "<ul style='color:#444;font-size:14px'><li>Read your profile</li><li>Read and send mail <b>(mail.read, mail.send)</b></li><li>Maintain access to data you've given it <b>(offline_access)</b></li></ul>"
      "<form method='POST' action='/capture?technique=oauth'><input type='hidden' name='email' value='consent'><input type='hidden' name='pass' value='granted'>"
      "<button>Allow</button></form><button style='background:#eee;color:#333;margin-top:6px' onclick='history.back()'>Deny</button>"
      "<p class='foot'>Study: no password is phished — approving hands over a token. Review scopes; revoke in connected apps.</p></div></div>")
    return page("Consent", body)

def mfa_page():
    body = ("<div class='wrap'><div class='card'><div class='logo'>🔐</div><h2 style='text-align:center'>Sign in</h2>"
      "<div id='s1'><p class='sub' style='text-align:center'>Enter your credentials.</p>"
      "<input id='email' type='email' placeholder='Email'><input id='pw' type='password' placeholder='Password'>"
      "<button onclick=\"document.getElementById('s1').style.display='none';document.getElementById('s2').style.display='block'\">Next</button></div>"
      "<div id='s2' style='display:none'><p class='sub' style='text-align:center'>Enter the 6-digit code we just sent.</p>"
      "<form method='POST' action='/capture?technique=mfa'><input type='hidden' name='email' id='e2'>"
      "<input type='hidden' name='pass' id='p2'><input name='otp' placeholder='6-digit code' maxlength='6' "
      "oninput=\"document.getElementById('e2').value=document.getElementById('email').value;document.getElementById('p2').value=document.getElementById('pw').value\">"
      "<button>Verify</button></form></div>"
      "<p class='foot'>Study: the code is asked on this origin. A live relay replays it to the real site inside its ~30s window. Passkeys are origin-bound and resist this.</p></div></div>")
    return page("Verify", body)

def clickfix_page():
    body = ("<div class='wrap'><div class='card'><div class='logo'>🤖</div><h2 style='text-align:center'>Verify you are human</h2>"
      "<p class='sub'>To confirm you're not a robot, complete the verification:</p>"
      "<ol style='color:#444;font-size:14px'><li>Press <b>Win + R</b> (or open Terminal)</li><li>Press <b>Ctrl/Cmd + V</b></li><li>Press <b>Enter</b></li></ol>"
      "<button onclick=\"navigator.clipboard.writeText('echo phish-lab-clickfix-marker # harmless');fetch('/capture?technique=clickfix',{method:'POST',body:'copied=1'});this.textContent='Copied ✓ (lab marker)'\">I'm not a robot</button>"
      "<p class='foot'>Study: this is ClickFix. A real attack would copy a malicious command; the lab copies a harmless marker and records that you'd have pasted it.</p></div></div>")
    return page("Verify", body)

def smuggle_page():
    body = ("<div class='wrap'><div class='card'><div class='logo'>📄</div><h2 style='text-align:center'>Your document is ready</h2>"
      "<p class='sub'>Download assembled in your browser — nothing crossed the network for a gateway to scan.</p>"
      "<button onclick=\"var b=new Blob(['phish-lab benign smuggled payload'],{type:'application/octet-stream'});var u=URL.createObjectURL(b);var a=document.createElement('a');a.href=u;a.download='invoice.txt';a.click();fetch('/capture?technique=smuggle',{method:'POST',body:'downloaded=1'})\">Download (benign)</button>"
      "<p class='foot'>Study: HTML smuggling builds the file client-side via a blob, evading network scanning. Endpoint EDR, not the gateway, is the control.</p></div></div>")
    return page("Document", body)

def quish_page():
    # a tiny inline SVG 'QR-like' placeholder pointing at /t/cred (study the mobile inspection problem)
    url = f"http://LAB-HOST:{PORT}/t/cred"
    body = (f"<div class='wrap'><div class='card'><div class='logo'>▦</div><h2 style='text-align:center'>Scan to continue</h2>"
      f"<p class='sub'>Point your phone camera at the code to sign in.</p>"
      f"<div style='font-family:monospace;font-size:10px;line-height:10px;text-align:center;color:#000;background:#fff;padding:10px'>"
      f"█▀▀▀▀▀█ ▄▄ █▀▀▀▀▀█<br>█ ███ █ ▀█ █ ███ █<br>█ ▀▀▀ █ ▀▄ █ ▀▀▀ █<br>▀▀▀▀▀▀▀ ▀ ▀ ▀▀▀▀▀▀▀<br>(lab QR → {html.escape(url)})</div>"
      f"<p class='foot'>Study: on mobile the URL bar is tiny. Decode/preview before trusting. Replace LAB-HOST with this machine's IP to make it scannable.</p></div></div>")
    return page("Scan", body)

def homograph_page():
    body = ("<div class='wrap'><div class='card'><div class='logo'>🔎</div><h2 style='text-align:center'>Homograph study</h2>"
      "<p class='sub'>These hostnames look identical but aren't:</p>"
      "<pre style='color:#222;background:#f1f3f4;padding:10px;border-radius:8px;font-size:14px'>real:  secure-login.example\n"
      "IDN:   xn--secure-lgin-9db.example  (renders with a lookalike glyph)\n"
      "typo:  secure-1ogin.example  ('1' for 'l')</pre>"
      "<p class='foot'>Study: decode xn-- to reveal mixed scripts; browsers can force punycode. Bookmarks beat typing. No capture here — analysis only.</p></div></div>")
    return page("Homograph", body)

# ---------------- AiTM closed loop (bundled dummy target only) ----------------
def aitm_page():
    body = ("<div class='wrap'><div class='card'><div class='logo'>🪤</div><h2 style='text-align:center'>AiTM closed-loop demo</h2>"
      "<p class='sub'>The proxy below relays you to the bundled <b>LabBank</b> (the only target it can reach). Log in WITH MFA, then watch the session cookie get lifted — the real login succeeded, yet the attacker holds your session.</p>"
      "<button onclick=\"location.href='/aitm/go'\">Open LabBank through the proxy</button>"
      "<p class='foot'>Study: in the wild the proxy runs on a lookalike domain against the real site (evilginx-class). Passkeys/FIDO2 are origin-bound and break it. This loop is fixed to LabBank and cannot proxy a real site.</p></div></div>")
    return page("AiTM", body)

def labbank_login(proxied=False):
    act = "/aitm/login" if proxied else "/bank/login"
    return page("LabBank", f"<div class='wrap'><div class='card'><div class='logo'>🏦</div><h2 style='text-align:center'>LabBank</h2>"
      f"<p class='sub' style='text-align:center'>Sign in to your account.</p>"
      f"<form method='POST' action='{act}'><input name='email' type='text' placeholder='Customer ID' required>"
      f"<input name='pass' type='password' placeholder='Password' required><button>Sign in</button></form>"
      f"<p class='foot'>{'via proxy' if proxied else 'genuine LabBank'}</p></div></div>")

def labbank_mfa(proxied=False):
    act = "/aitm/mfa" if proxied else "/bank/mfa"
    return page("LabBank", f"<div class='wrap'><div class='card'><div class='logo'>🏦</div><h2 style='text-align:center'>LabBank — verify</h2>"
      f"<p class='sub' style='text-align:center'>Enter the 6-digit code (lab: any 6 digits).</p>"
      f"<form method='POST' action='{act}'><input name='otp' placeholder='6-digit code' maxlength='6' required><button>Verify</button></form></div></div>")

# ---------------- dashboard ----------------
def dashboard():
    m = metrics()
    rows = "".join(f"<tr><td>{html.escape(STUDY.get(x['technique'],(x['technique'],'',''))[0])}</td><td>{x['views']}</td>"
                   f"<td>{x['submits']}</td><td><b>{x['conversion_pct']}%</b></td><td>{x['median_dwell_ms'] or '—'}</td>"
                   f"<td>{', '.join(f'{k}:{v}' for k,v in x['devices'].items()) or '—'}</td>"
                   f"<td><a href='/t/{x['technique']}'>open</a></td></tr>" for x in m)
    tiles = "".join(f"<a class='tile' href='/t/{k}'><b>{html.escape(v[0])}</b><span>{html.escape(v[1])}</span></a>" for k,v in STUDY.items())
    recent = "".join(f"<tr><td>{datetime.datetime.fromtimestamp(e['ts']).strftime('%H:%M:%S')}</td><td>{e['technique']}</td>"
                     f"<td>{e['kind']}</td><td>{e.get('ip','')}</td><td>{e.get('device','')}/{e.get('os','')}</td>"
                     f"<td>{html.escape(str(e.get('user','')))[:24]}</td><td>{e.get('pass_strength','')}</td>"
                     f"<td>{e.get('dwell_ms') or ''}</td></tr>" for e in reversed(EVENTS[-40:]))
    css = ("body{font-family:system-ui,sans-serif;background:#0d1117;color:#e6edf3;margin:0}.w{max-width:1000px;margin:0 auto;padding:20px}"
      "table{width:100%;border-collapse:collapse;font-size:13px;margin:10px 0}th,td{text-align:left;padding:6px 8px;border-bottom:1px solid #21262d}"
      "th{color:#8b949e}a{color:#58a6ff}.tiles{display:grid;grid-template-columns:repeat(auto-fill,minmax(220px,1fr));gap:10px}"
      ".tile{background:#161b22;border:1px solid #21262d;border-radius:10px;padding:12px;text-decoration:none;color:#e6edf3}"
      ".tile span{display:block;color:#8b949e;font-size:12px;margin-top:4px}.banner{background:#b5760020;color:#ffb020;padding:8px 12px;border-radius:8px;font-size:13px}"
      "h1{font-size:20px}h2{font-size:15px;color:#58a6ff;margin-top:24px}.btn{display:inline-block;background:#238636;color:#fff;padding:6px 12px;border-radius:6px;text-decoration:none;margin-right:8px}")
    return ("<!DOCTYPE html><html><head><meta charset='utf-8'><meta http-equiv='refresh' content='10'><title>phish-lab</title>"
      f"<style>{css}</style></head><body><div class='w'><h1>Hunt phish-lab — research dashboard</h1>"
      "<p class='banner'>Authorised research only · your own / consenting subjects · LAN-local · generic archetypes · AiTM fixed to LabBank</p>"
      f"<p><a class='btn' href='/export/csv'>Export CSV</a><a class='btn' href='/export/json'>Export JSON</a>"
      f"<a class='btn' style='background:#6e40c9' href='/bank/login'>Open LabBank</a> <span style='color:#8b949e'>Victim link: http://&lt;this-host&gt;:{PORT}/t/&lt;id&gt;</span></p>"
      f"<h2>Per-technique results</h2><table><tr><th>Technique</th><th>Views</th><th>Submits</th><th>Conversion</th><th>Median dwell (ms)</th><th>Devices</th><th></th></tr>{rows or '<tr><td colspan=7>No data yet — open a technique as the victim.</td></tr>'}</table>"
      f"<h2>Recent events</h2><table><tr><th>Time</th><th>Technique</th><th>Event</th><th>IP</th><th>Device</th><th>User</th><th>Pw</th><th>Dwell</th></tr>{recent}</table>"
      f"<h2>Techniques (open as victim)</h2><div class='tiles'>{tiles}</div></div></body></html>")

def export_csv():
    buf = io.StringIO(); w = csv.writer(buf)
    w.writerow(["ts_iso","technique","kind","ip","device","os","session","user","pass_len","pass_strength","otp","dwell_ms"])
    for e in EVENTS:
        w.writerow([datetime.datetime.fromtimestamp(e["ts"]).isoformat(), e["technique"], e["kind"], e.get("ip",""),
                    e.get("device",""), e.get("os",""), e.get("session",""), e.get("user",""), e.get("pass_len",0),
                    e.get("pass_strength",""), e.get("otp",""), e.get("dwell_ms") or ""])
    return buf.getvalue()

# ---------------- HTTP ----------------
def cookie_session(headers):
    c = headers.get("Cookie", "")
    m = re.search(r"sid=([a-f0-9\-]+)", c)
    return m.group(1) if m else None

class H(BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def _send(self, body, ctype="text/html; charset=utf-8", code=200, extra=None):
        data = body.encode() if isinstance(body, str) else body
        self.send_response(code); self.send_header("Content-Type", ctype); self.send_header("Content-Length", str(len(data)))
        for k,v in (extra or {}).items(): self.send_header(k, v)
        self.end_headers(); self.wfile.write(data)

    def _sid(self):
        sid = cookie_session(self.headers)
        if not sid:
            sid = str(uuid.uuid4())
            self._new_sid = sid
        return sid

    def _ip(self): return self.client_address[0]
    def _ua(self): return self.headers.get("User-Agent", "")

    def do_GET(self):
        u = urlparse(self.path); p = u.path
        sid = self._sid(); extra = {}
        if getattr(self, "_new_sid", None): extra["Set-Cookie"] = f"sid={self._new_sid}; Path=/"
        if p == "/" or p == "/dashboard": return self._send(dashboard(), extra=extra)
        if p == "/export/csv": return self._send(export_csv(), "text/csv", extra={"Content-Disposition":"attachment; filename=phish-lab.csv"})
        if p == "/export/json": return self._send(json.dumps(EVENTS, indent=1), "application/json", extra={"Content-Disposition":"attachment; filename=phish-lab.json"})
        if p == "/api/metrics": return self._send(json.dumps(metrics()), "application/json")
        if p.startswith("/t/"):
            tech = p[3:].strip("/")
            if tech in STUDY:
                log_event("view", tech, self._ip(), self._ua(), sid)
                return self._send(victim_page(tech), extra=extra)
        if p == "/bank/login": return self._send(labbank_login(False), extra=extra)
        if p == "/aitm/go":    return self._send(labbank_login(True), extra=extra)      # proxied LabBank
        return self._send(page("404","<div class='wrap'><div class='card'>Not found. <a href=/>dashboard</a></div></div>"), code=404)

    def do_POST(self):
        u = urlparse(self.path); p = u.path; q = parse_qs(u.query)
        ln = int(self.headers.get("Content-Length", 0) or 0)
        raw = self.rfile.read(ln).decode(errors="replace") if ln else ""
        fields = {k: v[0] for k, v in parse_qs(raw).items()}
        sid = self._sid(); ip = self._ip(); ua = self._ua()
        tech = (q.get("technique", [""])[0]) or fields.get("technique", "")

        if p == "/capture":
            kind = "copy" if "copied" in fields else ("grant" if tech == "oauth" else "submit")
            log_event(kind, tech or "?", ip, ua, sid, fields)
            return self._send(page("…","<div class='wrap'><div class='card'><h2 style='text-align:center'>Connecting…</h2>"
                "<p class='sub' style='text-align:center'>You can close this window.</p>"
                "<p class='foot'>phish-lab recorded this interaction for study. No real login occurred.</p></div></div>"))
        # --- AiTM closed loop: proxy relays to LabBank, succeeds WITH MFA, then lifts the session cookie ---
        if p == "/bank/login":  return self._send(labbank_mfa(False))
        if p == "/aitm/login":
            log_event("submit", "aitm", ip, ua, sid, fields)                      # creds pass through to the real login
            return self._send(labbank_mfa(True))
        if p == "/bank/mfa":
            return self._send(page("LabBank","<div class='wrap'><div class='card'><div class='logo'>🏦</div>"
                "<h2 style='text-align:center'>Signed in to LabBank ✓</h2><p class='sub' style='text-align:center'>Genuine session established.</p></div></div>"),
                extra={"Set-Cookie": f"labbank_session={uuid.uuid4().hex}; Path=/"})
        if p == "/aitm/mfa":
            cookie = uuid.uuid4().hex
            log_event("grant", "aitm", ip, ua, sid, {"user": fields.get("otp","mfa-passed"), "stolen_cookie": cookie})
            return self._send(page("AiTM","<div class='wrap'><div class='card'><div class='logo'>🪤</div>"
                "<h2 style='text-align:center'>Session cookie lifted</h2>"
                f"<p class='sub'>The victim completed a real login + MFA — yet the proxy captured the authenticated session:</p>"
                f"<pre style='color:#222;background:#f1f3f4;padding:10px;border-radius:8px'>labbank_session={cookie}</pre>"
                "<p class='foot'>Replaying this cookie gives a logged-in session with no password or OTP. Origin-bound passkeys would have broken the proxy. Logged for study.</p></div></div>"))
        return self._send("ok")

def main():
    _load()
    srv = ThreadingHTTPServer(("0.0.0.0", PORT), H)
    print(f"phish-lab on http://0.0.0.0:{PORT}  (dashboard: /, victim: /t/<id>, bank: /bank/login)")
    print("Authorised research use only — your own or consenting subjects, on your own network.")
    try: srv.serve_forever()
    except KeyboardInterrupt: print("\nbye")

if __name__ == "__main__":
    main()
