#!/usr/bin/env python3
"""
Emit the phish-lab technique pages as Android app assets, so Hunt's in-app phishing server (phone = attacker) serves
the exact same pages the desktop lab does. One source of truth. Run: python3 gen_app_attacks.py
"""
import os, importlib.util

HERE = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("lab", os.path.join(HERE, "lab.py"))
lab = importlib.util.module_from_spec(spec); spec.loader.exec_module(lab)

OUT = os.path.normpath(os.path.join(HERE, "..", "..", "app", "src", "main", "assets", "attacks"))
os.makedirs(OUT, exist_ok=True)

# The attack types the in-app server offers to a victim VM (generic archetypes).
IDS = ["cred", "social", "webmail", "bitb", "oauth", "mfa", "clickfix", "smuggle"]

index = []
for i in IDS:
    html = lab.victim_page(i)
    with open(os.path.join(OUT, i + ".html"), "w") as f:
        f.write(html)
    title, summary, _ = lab.STUDY[i]
    index.append(f"{i}\t{title}\t{summary}")

with open(os.path.join(OUT, "index.tsv"), "w") as f:
    f.write("\n".join(index) + "\n")
print("wrote", len(IDS), "attack pages + index.tsv to", OUT)
