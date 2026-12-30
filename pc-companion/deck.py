#!/usr/bin/env python3
"""
DotStandby Deck - PC companion.

Turns the DotStandby app on your phone into a stream deck for this PC over USB:
  * keeps an `adb reverse` tunnel open so the phone reaches this PC at 127.0.0.1:8765
  * pairs the phone with a secret token (sent through adb, which only the shell user can do)
  * serves the tiles + logos and launches websites, apps, media keys and commands

Usage:
  python deck.py                         start the server in this window (same as `serve`)
  python deck.py tray                    run in the background with a tray icon (what deck.bat does)
  python deck.py autostart on|off        start the tray version when you sign in to Windows
  python deck.py add YouTube youtube.com add a website (logo fetched automatically)
  python deck.py add Spotify             add an installed app by name
  python deck.py add "Play/Pause" media_play_pause
  python deck.py add "Task Manager" ctrl+shift+esc
  python deck.py add Notes "notepad.exe" --type cmd
  python deck.py routine Study notion.so wait:2 media_play_pause phone:dnd=on phone:timer=25
  python deck.py list | remove <tile> | move <tile> <pos> | launch <tile> | apps [query]
  python deck.py mcp                     MCP server so an AI assistant can manage the deck

Only the Python standard library is used. Windows only (launching uses Windows APIs).
"""
# The tray version runs all day, so only light modules are imported here. Heavier ones
# (argparse, hashlib, html.parser, urllib.request, ...) are imported where they are used.
import base64
import contextlib
import ctypes
import json
import os
import re
import socket
import socketserver
import subprocess
import sys
import threading
import time
import urllib.parse
import zlib
from pathlib import Path

HERE = Path(__file__).resolve().parent
CONFIG = HERE / "deck.json"
ICONS = HERE / "icons"
PORT = 8765
PKG = "com.dotstandby.deck"
RECEIVER = PKG + "/com.dotstandby.app.PairReceiver"
PAIR_ACTION = "com.dotstandby.deck.PAIR"
UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130 Safari/537.36"
NO_WINDOW = 0x08000000 if os.name == "nt" else 0

for _s in (sys.stdout, sys.stderr):
    try:
        _s.reconfigure(encoding="utf-8", errors="replace")
    except Exception:
        pass

LOCK = threading.RLock()
LOCKFILE = HERE / "deck.lock"
LOGFILE = HERE / "deck.log"
PHONES = {}                  # serial -> model, for the tray status
REPAIR = threading.Event()  # set when the phone shows up with a missing/old token


def log(*a):
    if sys.stderr is not None:
        print(time.strftime("%H:%M:%S"), *a, file=sys.stderr, flush=True)
        return
    try:  # no console (pythonw): keep a small log file instead
        if LOGFILE.exists() and LOGFILE.stat().st_size > 200_000:
            os.replace(LOGFILE, LOGFILE.with_suffix(".old.log"))
        with open(LOGFILE, "a", encoding="utf-8") as f:
            print(time.strftime("%Y-%m-%d %H:%M:%S"), *a, file=f)
    except OSError:
        pass


# --------------------------------------------------------------------------- config

PALETTE = ["#C2410C", "#B91C1C", "#7C3AED", "#2563EB", "#0F766E", "#15803D", "#A16207", "#BE185D", "#4338CA", "#0369A1"]

KEYS = {
    "media_play_pause": (0xB3, "▶❚", "Play / Pause"), "media_next": (0xB0, "▶▶", "Next"),
    "media_prev": (0xB1, "◀◀", "Previous"), "media_stop": (0xB2, "■", "Stop"),
    "volume_up": (0xAF, "+", "Volume +"), "volume_down": (0xAE, "−", "Volume −"),
    "volume_mute": (0xAD, "×", "Mute"),
}
VK = {"ctrl": 0x11, "control": 0x11, "shift": 0x10, "alt": 0x12, "win": 0x5B, "windows": 0x5B,
      "esc": 0x1B, "escape": 0x1B, "tab": 0x09, "enter": 0x0D, "return": 0x0D, "space": 0x20,
      "backspace": 0x08, "delete": 0x2E, "del": 0x2E, "insert": 0x2D, "home": 0x24, "end": 0x23,
      "pageup": 0x21, "pagedown": 0x22, "left": 0x25, "up": 0x26, "right": 0x27, "down": 0x28,
      "printscreen": 0x2C, "prtsc": 0x2C}
VK.update({k: v[0] for k, v in KEYS.items()})
for _i in range(1, 25):
    VK["f%d" % _i] = 0x6F + _i


def _retry(fn):
    """Windows refuses to open a file for the instant another process is replacing it."""
    for i in range(20):
        try:
            return fn()
        except PermissionError:
            if i == 19:
                raise
            time.sleep(0.05)


def load():
    with LOCK:
        cfg = {}
        if CONFIG.exists():
            raw = _retry(lambda: CONFIG.read_text(encoding="utf-8"))
            try:
                cfg = json.loads(raw)
            except ValueError as e:
                bad = CONFIG.with_name("deck.broken.json")
                log("deck.json is not valid JSON (%s). Saved it as %s and starting fresh." % (e, bad.name))
                bad.write_text(raw, encoding="utf-8")
                cfg = {}
        changed = False
        if not cfg.get("token"):
            cfg["token"] = base64.urlsafe_b64encode(os.urandom(24)).decode()
            changed = True
        cfg.setdefault("columns", 0)
        if "tiles" not in cfg:
            cfg["tiles"] = []
            changed = True
            seed(cfg)
        if changed:
            save(cfg)
        return cfg


def save(cfg):
    with LOCK:
        tmp = CONFIG.with_suffix(".tmp")
        tmp.write_text(json.dumps(cfg, indent=2, ensure_ascii=False), encoding="utf-8")
        _retry(lambda: os.replace(tmp, CONFIG))


@contextlib.contextmanager
def editing():
    """Read-modify-write of deck.json, one writer at a time across threads and processes
    (the server, the CLI and the MCP server can all edit it). Nothing is saved on an error."""
    import msvcrt
    with LOCK, open(LOCKFILE, "a+b") as f:
        f.seek(0)
        msvcrt.locking(f.fileno(), msvcrt.LK_LOCK, 1)
        try:
            cfg = load()
            yield cfg
            save(cfg)
        finally:
            f.seek(0)
            msvcrt.locking(f.fileno(), msvcrt.LK_UNLCK, 1)


def new_id(cfg):
    used = {t["id"] for t in cfg["tiles"]}
    while True:
        i = os.urandom(3).hex()
        if i not in used:
            return i


def find_tile(cfg, ref):
    ref = str(ref).strip()
    for t in cfg["tiles"]:
        if t["id"] == ref:
            return t
    low = ref.lower()
    for t in cfg["tiles"]:
        if t["label"].lower() == low:
            return t
    if ref.isdigit() and 1 <= int(ref) <= len(cfg["tiles"]):
        return cfg["tiles"][int(ref) - 1]
    return None


def fingerprint(data):
    """Tells the phone when something changed. Not for security (hashlib would load OpenSSL)."""
    return "%08x%x" % (zlib.crc32(data), len(data))


def pick_color(label):
    return PALETTE[zlib.crc32(label.lower().encode()) % len(PALETTE)]


def icon_key(tile_id):
    p = ICONS / (tile_id + ".png")
    if not p.exists():
        return ""
    return fingerprint(p.read_bytes())


def public_deck(cfg):
    tiles = []
    for t in cfg["tiles"]:
        tiles.append({"id": t["id"], "label": t["label"], "type": t["type"], "color": t.get("color", ""),
                      "symbol": t.get("symbol", ""), "icon": icon_key(t["id"])})
    blob = json.dumps([tiles, cfg.get("columns", 0)], sort_keys=True).encode()
    return {"version": fingerprint(blob), "pc": socket.gethostname(),
            "columns": cfg.get("columns", 0), "tiles": tiles, "edit": 1}


# --------------------------------------------------------------------------- apps / targets

def start_menu_dirs():
    out = []
    for base in (os.environ.get("ProgramData"), os.environ.get("APPDATA")):
        if base:
            p = Path(base) / "Microsoft" / "Windows" / "Start Menu" / "Programs"
            if p.exists():
                out.append(p)
    return out


_apps_cache = None
_apps_at = 0.0
_apps_lock = threading.Lock()


def installed_apps(max_age=None):
    """[(name, target)] from Start Menu shortcuts plus Store/UWP apps (Get-StartApps)."""
    global _apps_cache, _apps_at
    with _apps_lock:
        if _apps_cache is None or (max_age is not None and time.time() - _apps_at > max_age):
            _apps_cache = _scan_apps()
            _apps_at = time.time()
        return _apps_cache


def _scan_apps():
    apps = {}
    skip = re.compile(r"uninstall|readme|help|documentation|license|website|release notes", re.I)
    lnks = [l for d in start_menu_dirs() for l in d.rglob("*.lnk") if not skip.search(l.stem)]
    broken = set()
    try:  # resolve all shortcuts in one go and drop the ones whose target is gone
        listing = HERE / ("lnk_list.%d.tmp" % os.getpid())
        listing.write_text("\n".join(str(l) for l in lnks), encoding="utf-8")
        out = ps(r"""$sh = New-Object -ComObject WScript.Shell
foreach ($p in (Get-Content -LiteralPath $env:DECK_SRC -Encoding UTF8)) {
  if (-not $p) { continue }
  $t = $sh.CreateShortcut($p).TargetPath
  if ($t -and -not (Test-Path -LiteralPath $t)) { $p }
}""", {"DECK_SRC": str(listing)}, timeout=60)
        listing.unlink(missing_ok=True)
        broken = {l.strip().lower() for l in out.splitlines() if l.strip()}
    except Exception as e:
        log("shortcut check failed:", e)
    for lnk in lnks:
        if str(lnk).lower() not in broken:
            apps.setdefault(lnk.stem.lower(), (lnk.stem, str(lnk)))
    try:
        out = ps("Get-StartApps | Select-Object Name, AppID | ConvertTo-Json -Compress", timeout=25)
        data = json.loads(out) if out.strip() else []
        if isinstance(data, dict):
            data = [data]
        for a in data:
            name, aid = a.get("Name") or "", a.get("AppID") or ""
            if not name or not aid or name.lower() in apps or skip.search(name):
                continue
            if re.match(r"^[a-z]:\\", aid, re.I):  # desktop app registered by its exe path
                if Path(aid).exists():
                    apps[name.lower()] = (name, aid)
                continue
            apps[name.lower()] = (name, "shell:AppsFolder\\" + aid)
    except Exception as e:
        log("Get-StartApps failed:", e)
    return sorted(apps.values(), key=lambda x: x[0].lower())


def find_app(query):
    q = query.lower().strip()
    apps = installed_apps()
    for pred in (lambda n: n == q, lambda n: n.startswith(q), lambda n: q in n,
                 lambda n: all(w in n for w in q.split())):
        hits = [a for a in apps if pred(a[0].lower())]
        if hits:
            hits.sort(key=lambda a: (not a[1].lower().endswith(".lnk"), len(a[0])))
            return hits[0]
    return None


def classify(label, target=None, kind=None):
    """Returns (type, normalized_target, symbol). Raises ValueError if it can't be resolved."""
    t = (target or label).strip().strip('"')
    if kind:
        kind = kind.lower()
        if kind == "url" and not re.match(r"^[a-z][a-z0-9+.-]*:", t, re.I):
            t = "https://" + t
        if kind == "app" and not (t.lower().startswith("shell:") or Path(os.path.expandvars(t)).exists()):
            hit = find_app(t)
            if not hit:
                raise ValueError("No installed app matches '%s'. Try: python deck.py apps %s" % (t, t))
            t = hit[1]
        sym = KEYS.get(t.lower(), (0, "", ""))[1] if kind == "key" else ""
        return kind, t, sym
    low = t.lower()
    if low in KEYS:
        return "key", low, KEYS[low][1]
    parts = low.replace(" ", "").split("+")
    if len(parts) > 1 and all(p in VK or (len(p) == 1 and p.isalnum()) for p in parts):
        return "key", "+".join(parts), ""
    if re.match(r"^https?://", t, re.I) or re.match(r"^[a-z][a-z0-9+.-]*:(?!\\)", t, re.I) and not low.startswith("shell:"):
        return "url", t, ""
    if low.startswith("shell:"):
        return "app", t, ""
    if Path(os.path.expandvars(t)).exists():
        return "app", str(Path(os.path.expandvars(t)).resolve()), ""
    if re.match(r"^[\w-]+(\.[\w-]+)+(:\d+)?(/.*)?$", t):
        return "url", "https://" + t, ""
    hit = find_app(t)
    if hit:
        return "app", hit[1], ""
    raise ValueError("Couldn't tell what '%s' is. Use a URL (youtube.com), an installed app name, a path, "
                     "a key like media_play_pause / ctrl+shift+esc, or pass --type cmd." % t)


# --------------------------------------------------------------------------- routines (several steps in one tile)

MAX_STEPS = 20
PHONE_STEP = re.compile(r"^(timer=[1-9]\d{0,2}|stopwatch|clock|dnd=on|dnd=off)$")


def parse_step(step):
    """Turns "notion.so", "Spotify", "ctrl+s", "wait:2", "cmd:...", "phone:timer=25" or a
    {"type", "target"} dict into a stored step. Raises ValueError if it can't be resolved."""
    if isinstance(step, dict):
        kind, tgt = (step.get("type") or "").lower() or None, str(step.get("target") or "").strip()
    else:
        kind, tgt = None, str(step).strip()
        m = re.match(r"^(wait|phone|cmd|key|app|url):(?!//)(.+)$", tgt, re.I | re.S)
        if m:
            kind, tgt = m.group(1).lower(), m.group(2).strip()
    if not tgt:
        raise ValueError("Empty step")
    if kind == "multi":
        raise ValueError("A routine can't contain another routine")
    if kind == "wait":
        try:
            sec = float(tgt)
        except ValueError:
            raise ValueError("wait needs a number of seconds, like wait:2")
        if not 0 < sec <= 30:
            raise ValueError("wait must be between 0 and 30 seconds")
        return {"type": "wait", "target": "%g" % sec}
    if kind == "phone":
        tgt = tgt.lower().replace(" ", "")
        if not PHONE_STEP.match(tgt):
            raise ValueError("Unknown phone step '%s'. Use timer=25, stopwatch, clock, dnd=on or dnd=off" % tgt)
        return {"type": "phone", "target": tgt}
    kind, target, _ = classify(tgt, tgt, kind)
    if kind == "key":
        parse_keys(target)
    label = step.get("label") if isinstance(step, dict) else None
    return {"type": kind, "target": target, "label": label or ("command" if kind == "cmd" else tgt)}


def parse_steps(steps):
    out = [parse_step(x) for x in steps]
    if not out:
        raise ValueError("A routine needs at least one step")
    if len(out) > MAX_STEPS:
        raise ValueError("A routine can have at most %d steps" % MAX_STEPS)
    return out


def describe(tile):
    if tile["type"] != "multi":
        return tile["target"]
    return " > ".join(x["target"] if x["type"] not in ("wait", "phone") else "%s:%s" % (x["type"], x["target"])
                      for x in tile.get("steps", []))


# --------------------------------------------------------------------------- icons

def ps(script, env=None, timeout=40):
    e = dict(os.environ)
    if env:
        e.update(env)
    enc = base64.b64encode(("$ProgressPreference='SilentlyContinue'\n" + script).encode("utf-16-le")).decode()
    r = subprocess.run(["powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-EncodedCommand", enc],
                       capture_output=True, text=True, encoding="utf-8", errors="replace",
                       env=e, timeout=timeout, creationflags=NO_WINDOW)
    return r.stdout


PS_EXE_ICON = r"""
Add-Type -AssemblyName System.Drawing
Add-Type -TypeDefinition @"
using System; using System.Runtime.InteropServices;
public static class DeckIcon {
  [DllImport("user32.dll", CharSet=CharSet.Unicode)] public static extern uint PrivateExtractIcons(string f, int i, int cx, int cy, IntPtr[] h, uint[] ids, uint n, uint fl);
  [DllImport("user32.dll")] public static extern bool DestroyIcon(IntPtr h);
}
"@
$src = $env:DECK_SRC; $idx = 0; $out = $env:DECK_OUT
if ($src.ToLower().EndsWith('.lnk')) {
  $sc = (New-Object -ComObject WScript.Shell).CreateShortcut($src)
  $loc = $sc.IconLocation
  $p = ''
  if ($loc -and $loc -notmatch '^,') { $parts = $loc.Split(','); $p = [Environment]::ExpandEnvironmentVariables($parts[0]); if ($parts.Count -gt 1) { $idx = [int]$parts[1] } }
  if (-not $p -or -not (Test-Path $p)) { $p = [Environment]::ExpandEnvironmentVariables($sc.TargetPath); $idx = 0 }
  if ($p -and (Test-Path $p)) { $src = $p }
}
$h = New-Object IntPtr[] 1; $ids = New-Object uint[] 1
$n = 0
try { $n = [DeckIcon]::PrivateExtractIcons($src, $idx, 256, 256, $h, $ids, 1, 0) } catch {}
if ($n -ge 1 -and $h[0] -ne [IntPtr]::Zero) {
  $bmp = ([System.Drawing.Icon]::FromHandle($h[0])).ToBitmap()
  [DeckIcon]::DestroyIcon($h[0]) | Out-Null
} else {
  $bmp = ([System.Drawing.Icon]::ExtractAssociatedIcon($src)).ToBitmap()
}
$bmp.Save($out, [System.Drawing.Imaging.ImageFormat]::Png)
'ok'
"""

PS_UWP_ICON = r"""
$aid = $env:DECK_SRC; $out = $env:DECK_OUT
$fam = $aid.Split('!')[0]
$pkg = Get-AppxPackage | Where-Object { $_.PackageFamilyName -eq $fam } | Select-Object -First 1
if (-not $pkg) { exit }
[xml]$m = Get-Content (Join-Path $pkg.InstallLocation 'AppxManifest.xml')
$logo = $null
foreach ($app in $m.Package.Applications.Application) {
  $ve = $app.VisualElements
  if ($ve.Square44x44Logo) { $logo = $ve.Square44x44Logo; break }  # the taskbar icon: fills its frame, up to 256px
  if ($ve.Square150x150Logo) { $logo = $ve.Square150x150Logo }
}
if (-not $logo) { $logo = $m.Package.Properties.Logo }
if (-not $logo) { exit }
$base = Join-Path $pkg.InstallLocation $logo
$dir = Split-Path $base; $stem = [IO.Path]::GetFileNameWithoutExtension($base)
$cand = Get-ChildItem $dir -Filter "$stem*.png" -ErrorAction SilentlyContinue | Where-Object { $_.Name -notmatch 'contrast|altform-light' } | Sort-Object Length -Descending | Select-Object -First 1
if (-not $cand -and (Test-Path $base)) { $cand = Get-Item $base }
if ($cand) { Copy-Item $cand.FullName $out -Force; 'ok' }
"""

PS_NORMALIZE = r"""
Add-Type -AssemblyName System.Drawing
$src = $env:DECK_SRC; $out = $env:DECK_OUT
$img = $null
try { $ico = New-Object System.Drawing.Icon($src, 256, 256); $img = $ico.ToBitmap() } catch { }
if (-not $img) { $img = [System.Drawing.Image]::FromFile($src) }
$s = 192
$bmp = New-Object System.Drawing.Bitmap($s, $s)
$g = [System.Drawing.Graphics]::FromImage($bmp)
$g.InterpolationMode = 'HighQualityBicubic'; $g.SmoothingMode = 'HighQuality'; $g.PixelOffsetMode = 'HighQuality'
$g.Clear([System.Drawing.Color]::Transparent)
$g.DrawImage($img, 0, 0, $s, $s)
$bmp.Save($out, [System.Drawing.Imaging.ImageFormat]::Png)
"$($img.Width)"
"""


PS_COLLAGE = r"""
Add-Type -AssemblyName System.Drawing
$files = $env:DECK_SRC.Split('|'); $s = 192; $gap = 12; $c = ($s - $gap) / 2
$bmp = New-Object System.Drawing.Bitmap($s, $s)
$g = [System.Drawing.Graphics]::FromImage($bmp)
$g.InterpolationMode = 'HighQualityBicubic'; $g.PixelOffsetMode = 'HighQuality'
$g.Clear([System.Drawing.Color]::Transparent)
for ($i = 0; $i -lt $files.Count; $i++) {
  $img = [System.Drawing.Image]::FromFile($files[$i])
  $x = ($i % 2) * ($c + $gap); $y = [Math]::Floor($i / 2) * ($c + $gap)
  if ($files.Count -le 2) { $y = ($s - $c) / 2 }
  if ($files.Count -eq 1) { $x = 0; $y = 0; $w = $s } else { $w = $c }
  $g.DrawImage($img, [single]$x, [single]$y, [single]$w, [single]$w)
  $img.Dispose()
}
$bmp.Save($env:DECK_OUT, [System.Drawing.Imaging.ImageFormat]::Png)
"""


def icon_links(page):
    """[(size, href, type)] of the <link rel=icon> tags in a page."""
    import html.parser
    links = []

    class Links(html.parser.HTMLParser):
        def handle_starttag(self, tag, attrs):
            if tag != "link":
                return
            a = dict((k.lower(), v or "") for k, v in attrs)
            rel = a.get("rel", "").lower()
            if "icon" in rel and a.get("href"):
                size = 0
                m = re.findall(r"(\d+)x\d+", a.get("sizes", ""))
                if m:
                    size = max(int(x) for x in m)
                elif "apple-touch" in rel:
                    size = 180
                links.append((size, a["href"], a.get("type", "")))

    Links().feed(page)
    return links


def http_get(url, limit=2_000_000):
    import urllib.request
    req = urllib.request.Request(url, headers={"User-Agent": UA, "Accept": "*/*"})
    with urllib.request.urlopen(req, timeout=8) as r:
        return r.geturl(), r.headers.get("Content-Type", ""), r.read(limit)


def looks_like_image(b):
    return b[:8] == b"\x89PNG\r\n\x1a\n" or b[:3] == b"\xff\xd8\xff" or b[:4] == b"\x00\x00\x01\x00" \
        or b[:4] == b"GIF8" or b[:4] == b"RIFF" or b[:2] == b"BM"


def favicon(url, out):
    """Find the best (largest raster) icon for a website and save it as a PNG."""
    p = urllib.parse.urlparse(url)
    if p.scheme not in ("http", "https"):
        return False
    origin = "%s://%s" % (p.scheme, p.netloc)
    cands = []
    try:
        final, ctype, body = http_get(url, 600_000)
        for size, href, typ in icon_links(body.decode("utf-8", "replace")):
            if "svg" in typ or href.lower().split("?")[0].endswith(".svg") or href.startswith("data:"):
                continue
            cands.append((size, urllib.parse.urljoin(final, href)))
    except Exception:
        pass
    cands.sort(key=lambda c: -c[0])
    cands += [(180, origin + "/apple-touch-icon.png"), (32, origin + "/favicon.ico")]
    seen = set()
    for size, href in cands:
        if href in seen:
            continue
        seen.add(href)
        try:
            _, ctype, data = http_get(href)
        except Exception:
            continue
        if not looks_like_image(data):
            continue
        raw = out.with_suffix(".raw")
        raw.write_bytes(data)
        try:
            ps(PS_NORMALIZE, {"DECK_SRC": str(raw), "DECK_OUT": str(out)})
        finally:
            raw.unlink(missing_ok=True)
        if out.exists() and out.stat().st_size > 0:
            return True
    return False


def _fetch_icon(tile, out):
    try:
        if tile["type"] == "url":
            favicon(tile["target"], out)
        elif tile["type"] == "app":
            tgt = tile["target"]
            if tgt.lower().startswith("shell:appsfolder\\"):
                aid = tgt.split("\\", 1)[1]
                if "!" in aid:
                    ps(PS_UWP_ICON, {"DECK_SRC": aid, "DECK_OUT": str(out)})
                else:  # desktop app registered by AUMID, try its exe through the Start Menu
                    hit = next((a for a in installed_apps() if a[1].lower().endswith(".lnk") and a[0].lower() == tile["label"].lower()), None)
                    if hit:
                        ps(PS_EXE_ICON, {"DECK_SRC": hit[1], "DECK_OUT": str(out)})
            else:
                ps(PS_EXE_ICON, {"DECK_SRC": os.path.expandvars(tgt), "DECK_OUT": str(out)})
        elif tile["type"] == "multi":
            _collage(tile, out)
    except Exception as e:
        log("icon for", tile["label"], "failed:", e)
    return out.exists() and out.stat().st_size > 0


def _collage(tile, out):
    """A routine's logo: up to four of its steps' logos in a 2x2 grid."""
    known = {t["target"]: ICONS / (t["id"] + ".png") for t in load()["tiles"] if t["type"] in ("url", "app")}
    parts, temps, seen = [], [], set()
    try:
        for n, step in enumerate(tile.get("steps", [])):
            if step["type"] not in ("url", "app") or step["target"] in seen or len(parts) == 4:
                continue
            seen.add(step["target"])
            have = known.get(step["target"])
            if have and have.exists():
                parts.append(have)
                continue
            tmp = ICONS / ("%s_%d.part.png" % (tile["id"], n))
            temps.append(tmp)
            if _fetch_icon(dict(step, label=step.get("label") or ""), tmp):
                parts.append(tmp)
        if parts:
            ps(PS_COLLAGE, {"DECK_SRC": "|".join(map(str, parts)), "DECK_OUT": str(out)})
    finally:
        for t in temps:
            t.unlink(missing_ok=True)


def make_icon(tile):
    ICONS.mkdir(exist_ok=True)
    final = ICONS / (tile["id"] + ".png")
    tmp = ICONS / (tile["id"] + ".new.png")  # swapped in whole, so the phone never gets half a file
    tmp.unlink(missing_ok=True)
    if _fetch_icon(tile, tmp):
        _retry(lambda: os.replace(tmp, final))
        return True
    tmp.unlink(missing_ok=True)
    return False


def icon_job(tile_id):
    """Fetches a logo in a short-lived process, so the libraries it needs don't stay in memory."""
    subprocess.run([sys.executable, str(HERE / "deck.py"), "icon", tile_id], stdin=subprocess.DEVNULL,
                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=180, creationflags=NO_WINDOW)


# --------------------------------------------------------------------------- deck editing

def add_tile(label, target=None, kind=None, position=None, symbol=None, color=None, fetch_icon=True,
             steps=None, icon_later=False):
    """With icon_later the tile is saved right away and its logo follows from a background thread."""
    label = label.strip()[:40]
    if not label:
        raise ValueError("The tile needs a name")
    if steps is not None:
        kind, tgt, sym, steps = "multi", "", "≡", parse_steps(steps)
    else:
        kind, tgt, sym = classify(label, target, kind)
    tile = {"id": new_id(load()), "label": label, "type": kind, "target": tgt,
            "color": color or pick_color(label),
            "symbol": symbol if symbol is not None else sym}
    if steps is not None:
        tile["steps"] = steps
    if fetch_icon and not icon_later:
        make_icon(tile)
    with editing() as cfg:
        pos = len(cfg["tiles"]) if position is None else max(0, min(len(cfg["tiles"]), int(position) - 1))
        cfg["tiles"].insert(pos, tile)
    if fetch_icon and icon_later:
        def later():
            icon_job(tile["id"])
            if not any(t["id"] == tile["id"] for t in load()["tiles"]):  # removed meanwhile
                (ICONS / (tile["id"] + ".png")).unlink(missing_ok=True)
        threading.Thread(target=later, daemon=True).start()
    return tile


def _need(cfg, ref):
    t = find_tile(cfg, ref)
    if not t:
        raise ValueError("No tile '%s'" % ref)
    return t


def remove_tile(ref):
    with editing() as cfg:
        t = _need(cfg, ref)
        cfg["tiles"].remove(t)
    (ICONS / (t["id"] + ".png")).unlink(missing_ok=True)
    return t


def move_tile(ref, position):
    with editing() as cfg:
        t = _need(cfg, ref)
        cfg["tiles"].remove(t)
        cfg["tiles"].insert(max(0, min(len(cfg["tiles"]), int(position) - 1)), t)
    return t


def rename_tile(ref, label):
    label = label.strip()[:40]
    if not label:
        raise ValueError("The tile needs a name")
    with editing() as cfg:
        t = _need(cfg, ref)
        t["label"] = label
    return t


def phone_edit(b):
    """Edits sent by the phone. It may reorder, rename, remove, and add tiles that open a website,
    an app from the installed list, a known media key, or a routine built from existing tiles.
    It can never supply a command, a path or a key combo: those are only accepted on the PC."""
    op = b.get("op")
    if op in ("move", "remove", "rename"):
        tid = str(b.get("id", ""))
        if not any(t["id"] == tid for t in load()["tiles"]):
            raise ValueError("Tile not found")
        if op == "move":
            t = move_tile(tid, int(b.get("index", 0)) + 1)
            return "Moved " + t["label"]
        if op == "remove":
            return "Removed " + remove_tile(tid)["label"]
        return "Renamed to " + rename_tile(tid, str(b.get("label", "")))["label"]
    if op != "add":
        raise ValueError("Unknown edit")
    kind, label = b.get("kind"), str(b.get("label") or "").strip()
    if kind == "app":
        name = str(b.get("name", ""))
        hit = next((a for a in installed_apps() if a[0] == name), None)
        if not hit:
            raise ValueError("App not found")
        t = add_tile(label or name, hit[1], "app", icon_later=True)
    elif kind == "url":
        url = str(b.get("url", "")).strip()
        if not re.match(r"^[a-z][a-z0-9+.-]*://", url, re.I):
            url = "https://" + url
        p = urllib.parse.urlparse(url)
        if p.scheme.lower() not in ("http", "https") or not p.hostname or re.search(r"\s", url) \
                or ("." not in p.hostname and p.hostname != "localhost"):
            raise ValueError("Not a web address")
        host = re.sub(r"^www\.", "", p.hostname)
        t = add_tile(label or host.split(".")[0].capitalize(), url, "url", icon_later=True)
    elif kind == "key":
        key = str(b.get("key", ""))
        if key not in KEYS:
            raise ValueError("Unknown key")
        t = add_tile(label or KEYS[key][2], key, "key", fetch_icon=False)
    elif kind == "multi":
        by_id = {x["id"]: x for x in load()["tiles"]}
        steps = []
        for tid in b.get("tiles") or []:
            src = by_id.get(tid)
            if not src:
                raise ValueError("Tile not found")
            steps += src["steps"] if src["type"] == "multi" else \
                [{"type": src["type"], "target": src["target"], "label": src["label"]}]
        steps += [{"type": "phone", "target": str(x)} for x in b.get("phone") or []]
        t = add_tile(label, steps=steps, icon_later=True)
    else:
        raise ValueError("Unknown tile type")
    return "Added " + t["label"]


def seed(cfg):
    """First run: a sensible starter deck from what is installed on this PC."""
    starters = [("YouTube", "https://www.youtube.com"), ("Gmail", "https://mail.google.com"),
                ("GitHub", "https://github.com"), ("Claude", "https://claude.ai")]
    for name in ("Google Chrome", "Brave", "Visual Studio Code", "Spotify", "Discord", "Steam", "OBS Studio", "WhatsApp"):
        hit = find_app(name)
        if hit and hit[0].lower().startswith(name.lower().split()[0]):
            starters.append((hit[0], hit[1]))
    starters.append(("File Explorer", os.path.join(os.environ.get("WINDIR", r"C:\Windows"), "explorer.exe")))
    for k in ("media_prev", "media_play_pause", "media_next", "volume_down", "volume_mute", "volume_up"):
        starters.append((KEYS[k][2], k))
    log("Creating a starter deck (%d tiles, fetching logos)..." % len(starters))
    for label, tgt in starters:
        try:
            kind, t, sym = classify(label, tgt)
            tile = {"id": new_id(cfg), "label": label, "type": kind, "target": t, "symbol": sym,
                    "color": pick_color(label)}
            make_icon(tile)
            cfg["tiles"].append(tile)
        except Exception as e:
            log("skip", label, e)


# --------------------------------------------------------------------------- launching

def _unlock_foreground():
    """We are a background process; a synthetic key event lets the app we start take focus."""
    if os.name != "nt":
        return
    try:
        u = ctypes.windll.user32
        u.keybd_event(0x87, 0, 0, 0)       # F24 down/up: harmless, counts as "last input"
        u.keybd_event(0x87, 0, 2, 0)
        u.AllowSetForegroundWindow(-1)
    except Exception:
        pass


def parse_keys(combo):
    codes = []
    for p in combo.lower().replace(" ", "").split("+"):
        if p in VK:
            codes.append(VK[p])
        elif len(p) == 1 and p.isalnum():
            codes.append(ord(p.upper()))
        else:
            raise ValueError("unknown key '%s'" % p)
    return codes


def send_keys(combo):
    u = ctypes.windll.user32
    codes = parse_keys(combo)
    ext = {0xB0, 0xB1, 0xB2, 0xB3, 0xAD, 0xAE, 0xAF, 0x25, 0x26, 0x27, 0x28, 0x2E, 0x2D, 0x24, 0x23, 0x21, 0x22, 0x5B}
    for c in codes:
        u.keybd_event(c, 0, 1 if c in ext else 0, 0)
        time.sleep(0.01)
    for c in reversed(codes):
        u.keybd_event(c, 0, (1 if c in ext else 0) | 2, 0)
        time.sleep(0.01)


def open_target(kind, target):
    if kind == "key":
        send_keys(target)
        return
    _unlock_foreground()
    if kind == "url":
        os.startfile(target)
    elif kind == "app":
        if target.lower().startswith("shell:"):
            subprocess.Popen(["explorer.exe", target], creationflags=NO_WINDOW)
        else:
            os.startfile(os.path.expandvars(target))
    elif kind == "cmd":
        subprocess.Popen(target, shell=True, cwd=str(Path.home()), creationflags=NO_WINDOW)
    else:
        raise ValueError("unknown tile type " + kind)


def run_steps(tile, errors):
    """Runs a routine's PC steps in order. A step that fails doesn't stop the rest."""
    prev = None
    for step in tile.get("steps", []):
        try:
            if step["type"] == "wait":
                time.sleep(min(30.0, float(step["target"])))
            elif step["type"] != "phone":
                if prev in ("url", "app", "cmd"):
                    time.sleep(0.35)  # let the last window appear so they open in order
                open_target(step["type"], step["target"])
        except Exception as e:
            log("step failed in", tile["label"] + ":", e)
            errors.append(step.get("label") or step["type"])
        prev = step["type"]


def launch_tile(tile, wait=None):
    """Returns (ok, message, phone steps). For a routine, wait limits how long we block on it."""
    if tile["type"] != "multi":
        open_target(tile["type"], tile["target"])
        verb = {"key": "SENT", "url": "OPENED", "app": "OPENED", "cmd": "RAN"}.get(tile["type"], "OK")
        return True, "%s %s" % (verb, tile["label"].upper()), []
    phone = [x["target"] for x in tile.get("steps", []) if x["type"] == "phone"]
    errors = []
    th = threading.Thread(target=run_steps, args=(tile, errors), daemon=True)
    th.start()
    th.join(wait)
    if errors:
        return False, "FAILED: " + ", ".join(errors).upper()[:60], phone
    return True, "%s %s" % ("RUNNING" if th.is_alive() else "RAN", tile["label"].upper()), phone


# --------------------------------------------------------------------------- HTTP server (phone side)

def same_secret(a, b):
    try:
        from _operator import _compare_digest as same  # what hmac uses, without loading OpenSSL
    except ImportError:
        from hmac import compare_digest as same
    return same(a, b)


class Handler(socketserver.StreamRequestHandler):
    """Just enough HTTP for the phone app: one small request per connection.
    (http.server would work too, but it costs several MB for the whole email package.)"""
    timeout = 10
    REASON = {200: "OK", 400: "Bad Request", 401: "Unauthorized", 404: "Not Found"}

    def handle(self):
        try:
            parts = self.rfile.readline(2000).decode("latin-1").split()
            self.headers = {}
            for _ in range(60):
                line = self.rfile.readline(8000).decode("latin-1").strip()
                if not line:
                    break
                k, _, v = line.partition(":")
                self.headers[k.strip().lower()] = v.strip()
            else:
                return self._json(400, {"ok": False})
            if len(parts) != 3 or parts[0] not in ("GET", "POST"):
                return self._json(400, {"ok": False})
            self.path = parts[1]
            (self.do_GET if parts[0] == "GET" else self.do_POST)()
        except OSError:
            pass  # the phone went away

    def _send(self, code, ctype, b):
        head = "HTTP/1.0 %d %s\r\nContent-Type: %s\r\nContent-Length: %d\r\nConnection: close\r\n\r\n"
        self.wfile.write((head % (code, self.REASON[code], ctype, len(b))).encode() + b)

    def _json(self, code, obj):
        self._send(code, "application/json", json.dumps(obj).encode())

    def _authed(self, cfg):
        if same_secret(self.headers.get("x-deck-token", "").encode(), cfg["token"].encode()):
            return True
        REPAIR.set()
        self._json(401, {"ok": False, "message": "not paired"})
        return False

    def do_GET(self):
        if self.path == "/api/ping":
            return self._json(200, {"ok": True})
        cfg = load()
        if not self._authed(cfg):
            return
        if self.path == "/api/deck":
            return self._json(200, public_deck(cfg))
        if self.path == "/api/apps":  # names only; scanning takes a few seconds, so the phone asks again
            threading.Thread(target=installed_apps, args=(300,), daemon=True).start()
            apps = _apps_cache
            return self._json(200, {"ready": apps is not None, "apps": [a[0] for a in apps or []],
                                    "keys": [{"key": k, "label": v[2]} for k, v in KEYS.items()]})
        m = re.match(r"^/api/icon/([0-9a-f]{6})$", self.path)
        if m and (ICONS / (m.group(1) + ".png")).exists():
            return self._send(200, "image/png", (ICONS / (m.group(1) + ".png")).read_bytes())
        self._json(404, {"ok": False})

    def do_POST(self):
        cfg = load()
        if not self._authed(cfg):
            return
        if self.path not in ("/api/launch", "/api/edit"):
            return self._json(404, {"ok": False})
        try:
            n = max(0, min(int(self.headers.get("content-length", "0")), 10000))
            body = json.loads(self.rfile.read(n) or b"{}")
            if self.path == "/api/edit":
                msg = phone_edit(body)
                log("phone:", msg)
                return self._json(200, {"ok": True, "message": msg.upper()})
            tile = find_tile(cfg, body.get("id", ""))
            if not tile or tile["id"] != body.get("id"):
                return self._json(200, {"ok": False, "message": "TILE NOT FOUND"})
            ok, msg, phone = launch_tile(tile, wait=4)
            log("▶", tile["label"])
            self._json(200, {"ok": ok, "message": msg, "phone": phone})
        except ValueError as e:
            self._json(200, {"ok": False, "message": str(e)[:80].upper()})
        except Exception as e:
            log("request failed:", e)
            why = getattr(e, "strerror", None) or type(e).__name__  # str(e) could contain a path
            self._json(200, {"ok": False, "message": "FAILED: %s" % why[:60]})


# --------------------------------------------------------------------------- adb tunnel + pairing

def find_adb():
    cands = []
    for env in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        if os.environ.get(env):
            cands.append(Path(os.environ[env]) / "platform-tools" / "adb.exe")
    if os.environ.get("LOCALAPPDATA"):
        cands.append(Path(os.environ["LOCALAPPDATA"]) / "Android" / "Sdk" / "platform-tools" / "adb.exe")
    cands.append(HERE / "platform-tools" / "adb.exe")
    cands = [Path(d) / "adb.exe" for d in os.environ.get("PATH", "").split(os.pathsep) if d] + cands
    for c in cands:
        if c.exists():
            return str(c)
    return None


def adb(adb_path, *args, timeout=15):
    r = subprocess.run([adb_path, *args], capture_output=True, text=True, timeout=timeout, creationflags=NO_WINDOW)
    return r.returncode, (r.stdout or "") + (r.stderr or "")


def _adb_read(s, n):
    b = b""
    while len(b) < n:
        chunk = s.recv(n - len(b))
        if not chunk:
            raise ConnectionError("adb server closed the connection")
        b += chunk
    return b


def _adb_block(s):
    return _adb_read(s, int(_adb_read(s, 4), 16)).decode("utf-8", "replace")


def adb_open(*requests):
    """Talks to the running adb server directly instead of starting adb.exe for every question."""
    s = socket.create_connection(("127.0.0.1", 5037), timeout=5)
    try:
        for q in requests:
            s.sendall(b"%04x" % len(q) + q.encode())
            if _adb_read(s, 4) != b"OKAY":
                raise ConnectionError("adb: " + _adb_block(s))
        return s
    except BaseException:
        s.close()
        raise


def tunnel_loop(adb_path, token):
    while True:
        try:
            # no pipes: adb's background server would inherit them
            subprocess.run([adb_path, "start-server"], stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                           stderr=subprocess.DEVNULL, timeout=30, creationflags=NO_WINDOW)
            with adb_open("host:track-devices") as s:
                _follow_devices(s, adb_path, token)
        except Exception as e:
            log("adb:", e)
        time.sleep(3)


def _follow_devices(s, adb_path, token):
    """adb pushes the device list whenever it changes, so nothing has to be polled."""
    import select
    known, devs, last_check = PHONES, [], time.time()
    while True:
        if select.select([s], [], [], 2)[0]:
            devs = [l.split("\t")[0] for l in _adb_block(s).splitlines() if l.endswith("\tdevice")]
        for d in list(known):
            if d not in devs:
                log("Phone disconnected:", known.pop(d))
        check = time.time() - last_check > 15
        if check:
            last_check = time.time()
        repair = REPAIR.is_set()
        REPAIR.clear()
        for d in devs:
            fresh = repair or d not in known
            if not fresh and check:
                try:
                    with adb_open("host:transport:" + d, "reverse:list-forward") as q:
                        fresh = ("tcp:%d" % PORT) not in _adb_block(q)
                except OSError:
                    continue  # just unplugged; the next device list says so
            if fresh:
                try:
                    _pair(adb_path, d, token)
                except Exception as e:
                    log("adb:", e)


def _pair(adb_path, d, token):
    code, out = adb(adb_path, "-s", d, "reverse", "tcp:%d" % PORT, "tcp:%d" % PORT)
    if code:
        raise RuntimeError(out.strip())
    adb(adb_path, "-s", d, "shell", "am", "broadcast", "-f", "32", "-a", PAIR_ACTION, "-n", RECEIVER,
        "--es", "token", token, "--es", "host", "127.0.0.1:%d" % PORT)
    if d not in PHONES:
        _, model = adb(adb_path, "-s", d, "shell", "getprop", "ro.product.model")
        PHONES[d] = model.strip() or d
        log("Phone connected:", PHONES[d], "- tunnel up, paired")


class Server(socketserver.ThreadingTCPServer):
    daemon_threads = True
    allow_reuse_address = False  # on Windows "reuse" would let two copies share the port

    def server_bind(self):
        if hasattr(socket, "SO_EXCLUSIVEADDRUSE"):
            self.socket.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
        super().server_bind()
        self.server_port = self.server_address[1]


class StartError(Exception):
    pass


def start_server(wait=0):
    """Binds the port and starts the adb tunnel thread. Raises StartError with a readable reason."""
    adb_path = find_adb()
    if not adb_path:
        raise StartError("adb.exe not found. Install Android platform-tools or set ANDROID_HOME.")
    end = time.time() + wait
    while True:
        try:
            httpd = Server(("127.0.0.1", PORT), Handler)
            break
        except OSError:
            if time.time() >= end:
                raise StartError("Port %d is busy. The deck is probably already running (look for its tray icon)." % PORT)
            time.sleep(0.3)
    cfg = load()
    threading.Thread(target=tunnel_loop, args=(adb_path, cfg["token"]), daemon=True).start()
    log("DotStandby Deck running on 127.0.0.1:%d with %d tiles." % (PORT, len(cfg["tiles"])))
    return httpd


def serve(args):
    try:
        httpd = start_server()
    except StartError as e:
        log(e)
        sys.exit(1)
    log("Open DotStandby on the phone and swipe to DECK (or tap DECK in the controls).")
    log("Edit tiles on the phone, or with: python deck.py add/remove/move ...")
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        pass


# --------------------------------------------------------------------------- tray + start with Windows

RUN_KEY = r"Software\Microsoft\Windows\CurrentVersion\Run"
RUN_NAME = "DotStandbyDeck"


def tray_command(*extra):
    exe = Path(sys.executable)
    w = exe.with_name("pythonw.exe")
    # -S -E -s: skip site-packages; deck_tray.pyw lets Python reuse the compiled deck.py
    return [str(w if w.exists() else exe), "-S", "-E", "-s", str(HERE / "deck_tray.pyw"), *extra]


def autostart_get():
    import winreg
    try:
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, RUN_KEY) as k:
            return winreg.QueryValueEx(k, RUN_NAME)[0]
    except FileNotFoundError:
        return None


def autostart_set(on):
    import winreg
    with winreg.OpenKey(winreg.HKEY_CURRENT_USER, RUN_KEY, 0, winreg.KEY_SET_VALUE) as k:
        if on:
            winreg.SetValueEx(k, RUN_NAME, 0, winreg.REG_SZ, subprocess.list2cmdline(tray_command("--quiet")))
        else:
            try:
                winreg.DeleteValue(k, RUN_NAME)
            except FileNotFoundError:
                pass


def trim_memory():
    """Hands memory that was only needed while starting back to Windows."""
    import gc
    gc.collect()
    k = ctypes.WinDLL("kernel32")
    k.GetCurrentProcess.restype = ctypes.c_void_p
    k.SetProcessWorkingSetSize(ctypes.c_void_p(k.GetCurrentProcess()), ctypes.c_size_t(-1), ctypes.c_size_t(-1))


def tray(quiet=False, wait=False):
    import tray as ui
    try:
        httpd = start_server(wait=10 if wait else 0)
    except StartError as e:
        log(e)
        if not quiet:
            ui.message("Dot Standby Deck", str(e))
        sys.exit(1)
    threading.Thread(target=httpd.serve_forever, daemon=True).start()

    def status():
        return "Connected: " + ", ".join(PHONES.values()) if PHONES else "Waiting for a phone (USB)"

    def restart():
        httpd.shutdown()
        httpd.server_close()
        subprocess.Popen(tray_command("--quiet", "--wait"), cwd=str(HERE), creationflags=NO_WINDOW)
        return True  # close this one

    def open_log():
        if not LOGFILE.exists():
            LOGFILE.touch()
        os.startfile(LOGFILE)

    late = threading.Timer(15, trim_memory)
    late.daemon = True
    late.start()
    ui.run("Dot Standby Deck", HERE / "deck.ico", status, [
        ("Start with Windows", lambda: autostart_set(not autostart_get()), lambda: bool(autostart_get())),
        ("Open log", open_log, None),
        ("Restart", restart, None),
        ("Quit", lambda: True, None),
    ], None if quiet else "The deck is running. Right-click this icon for options.")


# --------------------------------------------------------------------------- MCP server (for AI assistants)

MCP_TOOLS = [
    {"name": "deck_list", "description": "List the tiles on the user's phone stream deck (DotStandby). Each tile opens a website, app, key combo or command on this PC when tapped.",
     "inputSchema": {"type": "object", "properties": {}}},
    {"name": "deck_add", "description": "Add a tile to the phone stream deck. The logo is fetched automatically. target can be a website (youtube.com), an installed app name (Spotify), a path to an .exe/.lnk, a media key (media_play_pause, media_next, media_prev, volume_up, volume_down, volume_mute) or a key combo (ctrl+shift+esc). Use type='cmd' only for a shell command.",
     "inputSchema": {"type": "object", "properties": {
         "label": {"type": "string", "description": "Text shown under the logo"},
         "target": {"type": "string", "description": "What the tile opens; defaults to the label"},
         "type": {"type": "string", "enum": ["url", "app", "key", "cmd"], "description": "Optional; auto-detected"},
         "position": {"type": "integer", "description": "1-based position; default is the end"}},
         "required": ["label"]}},
    {"name": "deck_add_routine", "description": "Add a tile that runs several steps in order with one tap, for example a 'Study' tile that opens Notion, starts music, turns on Do Not Disturb and starts a 25 minute timer. Each step is a string: a website (notion.so), an installed app name (Spotify), a media key or key combo (media_play_pause, ctrl+shift+esc), 'wait:2' (seconds, max 30; use it before keys that must reach an app that is still opening), 'cmd:<shell command>', or an action on the phone itself: 'phone:timer=25' (minutes), 'phone:stopwatch', 'phone:clock', 'phone:dnd=on', 'phone:dnd=off'.",
     "inputSchema": {"type": "object", "properties": {
         "label": {"type": "string", "description": "Text shown under the logo"},
         "steps": {"type": "array", "items": {"type": "string"}, "minItems": 1, "maxItems": MAX_STEPS},
         "position": {"type": "integer", "description": "1-based position; default is the end"}},
         "required": ["label", "steps"]}},
    {"name": "deck_rename", "description": "Rename a tile.",
     "inputSchema": {"type": "object", "properties": {"tile": {"type": "string"}, "label": {"type": "string"}}, "required": ["tile", "label"]}},
    {"name": "deck_remove", "description": "Remove a tile from the phone stream deck by label, id or 1-based position.",
     "inputSchema": {"type": "object", "properties": {"tile": {"type": "string"}}, "required": ["tile"]}},
    {"name": "deck_move", "description": "Move a tile to a new 1-based position.",
     "inputSchema": {"type": "object", "properties": {"tile": {"type": "string"}, "position": {"type": "integer"}}, "required": ["tile", "position"]}},
    {"name": "deck_launch", "description": "Trigger an existing deck tile now, as if it was tapped on the phone. A routine's phone: steps are skipped, they only run from a tap.",
     "inputSchema": {"type": "object", "properties": {"tile": {"type": "string"}}, "required": ["tile"]}},
    {"name": "open_on_pc", "description": "Open a website or installed app on this PC right now (no tile needed), or send a media key / key combo.",
     "inputSchema": {"type": "object", "properties": {"target": {"type": "string"}}, "required": ["target"]}},
    {"name": "find_apps", "description": "Search the apps installed on this PC (Start menu + Store apps) to get exact names for deck_add.",
     "inputSchema": {"type": "object", "properties": {"query": {"type": "string"}}}},
]


def mcp_call(name, a):
    if name == "deck_list":
        cfg = load()
        if not cfg["tiles"]:
            return "The deck is empty."
        return "\n".join("%d. %s  [%s] -> %s" % (i + 1, t["label"], t["type"], describe(t)) for i, t in enumerate(cfg["tiles"]))
    if name == "deck_add":
        t = add_tile(a["label"], a.get("target"), a.get("type"), a.get("position"))
        return "Added '%s' (%s -> %s). It shows on the phone within a few seconds." % (t["label"], t["type"], t["target"])
    if name == "deck_add_routine":
        t = add_tile(a["label"], steps=a["steps"], position=a.get("position"))
        return "Added routine '%s': %s" % (t["label"], describe(t))
    if name == "deck_rename":
        return "Renamed to '%s'." % rename_tile(a["tile"], a["label"])["label"]
    if name == "deck_remove":
        t = remove_tile(a["tile"])
        return "Removed '%s'." % t["label"]
    if name == "deck_move":
        t = move_tile(a["tile"], a["position"])
        return "Moved '%s' to position %s." % (t["label"], a["position"])
    if name == "deck_launch":
        t = find_tile(load(), a["tile"])
        if not t:
            raise ValueError("No tile '%s'" % a["tile"])
        ok, msg, _ = launch_tile(t)
        if not ok:
            raise ValueError(msg)
        return msg
    if name == "open_on_pc":
        kind, tgt, _ = classify(a["target"])
        open_target(kind, tgt)
        return "Opened %s (%s)." % (tgt, kind)
    if name == "find_apps":
        q = (a.get("query") or "").lower()
        hits = [n for n, _ in installed_apps() if q in n.lower()][:60]
        return "\n".join(hits) if hits else "No matching apps."
    raise ValueError("unknown tool " + name)


def mcp(args):
    def reply(i, result=None, error=None):
        msg = {"jsonrpc": "2.0", "id": i}
        if error:
            msg["error"] = error
        else:
            msg["result"] = result
        sys.stdout.write(json.dumps(msg) + "\n")
        sys.stdout.flush()

    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            req = json.loads(line)
        except Exception:
            continue
        mid, method, params = req.get("id"), req.get("method", ""), req.get("params") or {}
        if mid is None:
            continue  # notification
        if method == "initialize":
            reply(mid, {"protocolVersion": params.get("protocolVersion", "2024-11-05"),
                        "capabilities": {"tools": {}},
                        "serverInfo": {"name": "dotstandby-deck", "version": "1.1"},
                        "instructions": "Manage the user's DotStandby phone stream deck and open things on their PC."})
        elif method == "tools/list":
            reply(mid, {"tools": MCP_TOOLS})
        elif method == "tools/call":
            try:
                text = mcp_call(params.get("name", ""), params.get("arguments") or {})
                reply(mid, {"content": [{"type": "text", "text": text}]})
            except Exception as e:
                reply(mid, {"content": [{"type": "text", "text": "Error: %s" % e}], "isError": True})
        elif method == "ping":
            reply(mid, {})
        else:
            reply(mid, error={"code": -32601, "message": "Method not found"})


# --------------------------------------------------------------------------- CLI

def main():
    import argparse
    ap = argparse.ArgumentParser(description="DotStandby Deck - phone stream deck companion")
    sub = ap.add_subparsers(dest="cmd")
    sub.add_parser("serve", help="run the deck server (default)")
    tr = sub.add_parser("tray", help="run in the background with a tray icon")
    tr.add_argument("--quiet", action="store_true", help="no pop-ups (used at sign-in)")
    tr.add_argument("--wait", action="store_true", help=argparse.SUPPRESS)
    au = sub.add_parser("autostart", help="start the tray version when you sign in")
    au.add_argument("state", nargs="?", choices=["on", "off"])
    a = sub.add_parser("add", help="add a tile")
    a.add_argument("label")
    a.add_argument("target", nargs="?")
    a.add_argument("--type", choices=["url", "app", "key", "cmd"])
    a.add_argument("--pos", type=int)
    a.add_argument("--symbol", help="text/emoji shown instead of a logo")
    a.add_argument("--color", help="#RRGGBB for the letter tile")
    a.add_argument("--no-icon", action="store_true")
    ro = sub.add_parser("routine", help="add a tile that runs several steps")
    ro.add_argument("label")
    ro.add_argument("steps", nargs="+", help="website, app, key, wait:SECONDS, cmd:COMMAND, phone:timer=25, phone:dnd=on ...")
    ro.add_argument("--pos", type=int)
    rn = sub.add_parser("rename", help="rename a tile")
    rn.add_argument("tile")
    rn.add_argument("label")
    r = sub.add_parser("remove", help="remove a tile (label, id or position)")
    r.add_argument("tile")
    m = sub.add_parser("move", help="move a tile to a position")
    m.add_argument("tile")
    m.add_argument("pos", type=int)
    sub.add_parser("list", help="list tiles")
    l = sub.add_parser("launch", help="trigger a tile now")
    l.add_argument("tile")
    i = sub.add_parser("icon", help="re-fetch a tile's logo")
    i.add_argument("tile")
    c = sub.add_parser("columns", help="phone grid columns (0 = auto)")
    c.add_argument("n", type=int)
    s = sub.add_parser("apps", help="search installed apps")
    s.add_argument("query", nargs="?", default="")
    sub.add_parser("mcp", help="run as an MCP server over stdio")
    args = ap.parse_args()
    try:
        if args.cmd in (None, "serve"):
            serve(args)
        elif args.cmd == "tray":
            tray(args.quiet, args.wait)
        elif args.cmd == "autostart":
            if args.state:
                autostart_set(args.state == "on")
            print("Start with Windows:", "on" if autostart_get() else "off")
        elif args.cmd == "routine":
            t = add_tile(args.label, steps=args.steps, position=args.pos)
            print("Added routine %s: %s" % (t["label"], describe(t)))
        elif args.cmd == "rename":
            print("Renamed to", rename_tile(args.tile, args.label)["label"])
        elif args.cmd == "mcp":
            mcp(args)
        elif args.cmd == "add":
            t = add_tile(args.label, args.target, args.type, args.pos, args.symbol, args.color, not args.no_icon)
            has = (ICONS / (t["id"] + ".png")).exists()
            print("Added %s  [%s] -> %s%s" % (t["label"], t["type"], t["target"], "" if has or t["symbol"] else "  (no logo found, using a letter tile)"))
        elif args.cmd == "remove":
            print("Removed", remove_tile(args.tile)["label"])
        elif args.cmd == "move":
            print("Moved", move_tile(args.tile, args.pos)["label"], "to", args.pos)
        elif args.cmd == "list":
            cfg = load()
            for n, t in enumerate(cfg["tiles"], 1):
                print("%2d. %-20s %-5s %s" % (n, t["label"], t["type"], describe(t)))
            if not cfg["tiles"]:
                print("(empty)")
        elif args.cmd == "launch":
            t = find_tile(load(), args.tile)
            if not t:
                raise ValueError("No tile '%s'" % args.tile)
            ok, msg, phone = launch_tile(t)
            print(msg + ("  (phone steps only run from the phone)" if phone else ""))
            if not ok:
                sys.exit(1)
        elif args.cmd == "icon":
            cfg = load()
            t = find_tile(cfg, args.tile)
            if not t:
                raise ValueError("No tile '%s'" % args.tile)
            print("Logo found" if make_icon(t) else "No logo found")
        elif args.cmd == "columns":
            with editing() as cfg:
                cfg["columns"] = max(0, min(8, args.n))
            print("Columns:", cfg["columns"] or "auto")
        elif args.cmd == "apps":
            for n, tgt in installed_apps():
                if args.query.lower() in n.lower():
                    print("%-40s %s" % (n, tgt))
    except ValueError as e:
        print("Error:", e, file=sys.stderr)
        sys.exit(2)


if __name__ == "__main__":
    main()
