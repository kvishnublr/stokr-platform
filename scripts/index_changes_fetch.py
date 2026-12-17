#!/usr/bin/env python3
"""Fetch NSE Indices (niftyindices.com) press releases for the semi-annual index reviews and print their text
(mode idxfetch). Public documents; plain requests, one every 2 s, no cookies or anti-bot tricks. RESEARCH ONLY."""
import re, subprocess, sys, time, urllib.request, zlib, os, tempfile

BASE = "https://www.niftyindices.com"
UA = {"User-Agent": "Mozilla/5.0 (research script)"}


def fetch(url):
    try:
        return urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=40).read()
    except Exception as e:
        print(f"   fetch failed {url.rsplit('/', 1)[-1]}: {type(e).__name__} {str(e)[:60]}")
        return None


def pdf_text(b):
    with tempfile.NamedTemporaryFile(suffix=".pdf", delete=False) as f:
        f.write(b); p = f.name
    try:
        out = subprocess.run(["pdftotext", "-layout", p, "-"], capture_output=True, text=True, timeout=60)
        if out.returncode == 0 and out.stdout.strip():
            return out.stdout
    except Exception:
        pass
    finally:
        os.unlink(p)
    try:
        import pypdf, io
        return "\n".join(pg.extract_text() or "" for pg in pypdf.PdfReader(io.BytesIO(b)).pages)
    except Exception:
        pass
    # crude fallback: inflate streams and pull text operators
    txt = []
    for m in re.finditer(rb"stream\r?\n(.*?)\r?\nendstream", b, re.S):
        try:
            s = zlib.decompress(m.group(1))
        except Exception:
            continue
        txt += [t.decode("latin1") for t in re.findall(rb"\((.*?)\)\s*Tj", s)]
    return " ".join(txt)


page = fetch(BASE + "/press-release")
links = sorted(set(re.findall(rb"Press_Release/(ind_prs(\d{2})(\d{2})(\d{4})\.pdf)", page or b"")))
print(f"press-release page: {len(page or b'')} bytes, {len(links)} PDF links")
names = {l[0].decode() for l in links}
# semi-annual reviews are announced in Jan-Mar and Jul-Sep; also try the dates found by web search
for extra in ("ind_prs17082023.pdf", "ind_prs23082024.pdf", "ind_prs21022025.pdf", "ind_prs10082026.pdf", "ind_prs28022024.pdf"):
    names.add(extra)
want = []
for n in sorted(names):
    m = re.match(r"ind_prs(\d{2})(\d{2})(\d{4})\.pdf", n)
    if m and int(m.group(3)) >= 2019 and int(m.group(2)) in (1, 2, 3, 7, 8, 9):
        want.append((m.group(3) + m.group(2) + m.group(1), n))
print(f"candidate review releases: {len(want)}")
for key, n in sorted(want):
    time.sleep(2)
    b = fetch(BASE + "/Press_Release/" + n)
    if not b and n == "ind_prs23082024.pdf":
        b = fetch("https://nsearchives.nseindia.com/web/sites/default/files/2024-08/" + n)
    if not b:
        continue
    t = pdf_text(b)
    if not re.search(r"NIFTY\s*50|NIFTY\s*Next\s*50", t, re.I):
        print(f"\n##### {n}: no NIFTY 50 / Next 50 section ({len(t)} chars)")
        continue
    print(f"\n##### {n} ({len(t)} chars)")
    print(re.sub(r"[ \t]+", " ", t)[:9000])
print("\ndone")
