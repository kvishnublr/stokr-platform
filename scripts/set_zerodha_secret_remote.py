#!/usr/bin/env python3
"""Runs on the server: reads the new Zerodha API secret from stdin and puts it where systemd gives it to the app.
Prints nothing about the value. Refuses during market hours (the restart would interrupt the recorders)."""
import datetime, os, re, shutil, subprocess, sys, time

new = sys.stdin.read().strip()
now = datetime.datetime.utcnow() + datetime.timedelta(hours=5, minutes=30)
if now.weekday() < 5 and datetime.time(9, 0) <= now.time() <= datetime.time(15, 45):
    print("refused: market hours; run after 15:45 IST"); sys.exit(1)
unit = subprocess.run(["systemctl", "cat", "stokr-lite"], capture_output=True, text=True).stdout
files = re.findall(r"^EnvironmentFile=-?(\S+)", unit, re.M) + re.findall(r"^# (/\S+)", unit, re.M)
pat = re.compile(r"""ZERODHA_API_SECRET=(['"]?)([^'"\s]*)\1""")
target = next((f for f in files if os.path.isfile(f) and pat.search(open(f).read())), None)
if not target:
    print("could not find where ZERODHA_API_SECRET is set; nothing changed"); sys.exit(1)
text = open(target).read()
if pat.search(text).group(2) == new:
    print("the new secret equals the current one; nothing changed"); sys.exit(1)
bak = target + ".bak-" + time.strftime("%Y%m%d%H%M%S")
shutil.copy2(target, bak); os.chmod(bak, 0o600)
open(target, "w").write(pat.sub(lambda m: "ZERODHA_API_SECRET=" + new, text, count=1))
os.chmod(target, 0o600)
print("updated the secret in the", "unit drop-in" if target.endswith(".conf") else "environment file", "(backup kept, root only)")
subprocess.run(["systemctl", "daemon-reload"])
subprocess.run(["systemctl", "restart", "stokr-lite"])
for _ in range(60):
    time.sleep(3)
    code = subprocess.run(["curl", "-s", "-o", "/dev/null", "-w", "%{http_code}", "http://127.0.0.1:8080/api/zerodha/status"],
                          capture_output=True, text=True).stdout
    if code in ("200", "401", "403"):
        print("app is back up (HTTP " + code + ")"); break
else:
    print("app did not answer within 3 minutes - check it")
print("next: log in to Zerodha once from the app's Zerodha page so a session is issued with the new secret")
