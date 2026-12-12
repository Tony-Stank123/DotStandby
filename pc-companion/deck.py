#!/usr/bin/env python3
"""
DotStandby Deck - PC companion.

Turns the DotStandby app on your phone into a stream deck for this PC over USB:
  * keeps an `adb reverse` tunnel open so the phone reaches this PC at 127.0.0.1:8765
  * pairs the phone with a secret token (sent through adb, which only the shell user can do)
  * serves the tiles + logos and launches websites, apps, media keys and commands

Usage:
  python deck.py                         start the server (same as `serve`)
  python deck.py add YouTube youtube.com add a website (logo fetched automatically)
  python deck.py add Spotify             add an installed app by name
  python deck.py add "Play/Pause" media_play_pause
  python deck.py add "Task Manager" ctrl+shift+esc
  python deck.py add Notes "notepad.exe" --type cmd
  python deck.py list | remove <tile> | move <tile> <pos> | launch <tile> | apps [query]
  python deck.py mcp                     MCP server so an AI assistant can manage the deck

Only the Python standard library is used. Windows only (launching uses Windows APIs).
"""
import argparse
import base64
import ctypes
import hashlib
import hmac
import html.parser
import http.server
import json
import os
import re
import secrets
import shutil
import socket
import subprocess
import sys
import threading
import time
import urllib.parse
import urllib.request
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
REPAIR = threading.Event()  # set when the phone shows up with a missing/old token


def log(*a):
    print(time.strftime("%H:%M:%S"), *a, file=sys.stderr, flush=True)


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


def load():
    with LOCK:
        cfg = {}
        if CONFIG.exists():
            try:
                cfg = json.loads(CONFIG.read_text(encoding="utf-8"))
            except Exception as e:
                log("deck.json is not valid JSON:", e)
                cfg = {}
        changed = False
        if not cfg.get("token"):
            cfg["token"] = secrets.token_urlsafe(24)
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
        os.replace(tmp, CONFIG)


def new_id(cfg):
    used = {t["id"] for t in cfg["tiles"]}
    while True:
        i = secrets.token_hex(3)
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


def icon_key(tile_id):
    p = ICONS / (tile_id + ".png")
    if not p.exists():
        return ""
    return hashlib.sha1(p.read_bytes()).hexdigest()[:10]


def public_deck(cfg):
    tiles = []
    for t in cfg["tiles"]:
        tiles.append({"id": t["id"], "label": t["label"], "type": t["type"], "color": t.get("color", ""),
                      "symbol": t.get("symbol", ""), "icon": icon_key(t["id"])})
    blob = json.dumps([tiles, cfg.get("columns", 0)], sort_keys=True).encode()
    return {"version": hashlib.sha1(blob).hexdigest()[:12], "pc": socket.gethostname(),
            "columns": cfg.get("columns", 0), "tiles": tiles}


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


def installed_apps():
    """[(name, target)] from Start Menu shortcuts plus Store/UWP apps (Get-StartApps)."""
    global _apps_cache
    if _apps_cache is not None:
        return _apps_cache
    apps = {}
    skip = re.compile(r"uninstall|readme|help|documentation|license|website|release notes", re.I)
    lnks = [l for d in start_menu_dirs() for l in d.rglob("*.lnk") if not skip.search(l.stem)]
    broken = set()
    try:  # resolve all shortcuts in one go and drop the ones whose target is gone
        listing = HERE / "lnk_list.tmp"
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
    _apps_cache = sorted(apps.values(), key=lambda x: x[0].lower())
    return _apps_cache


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
  if ($ve.Square150x150Logo) { $logo = $ve.Square150x150Logo; break }
  if ($ve.Square44x44Logo) { $logo = $ve.Square44x44Logo }
}
if (-not $logo) { $logo = $m.Package.Properties.Logo }
if (-not $logo) { exit }
$base = Join-Path $pkg.InstallLocation $logo
$dir = Split-Path $base; $stem = [IO.Path]::GetFileNameWithoutExtension($base)
$cand = Get-ChildItem $dir -Filter "$stem*.png" -ErrorAction SilentlyContinue | Where-Object { $_.Name -notmatch 'contrast' } | Sort-Object Length -Descending | Select-Object -First 1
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


class _IconLinks(html.parser.HTMLParser):
    def __init__(self):
        super().__init__()
        self.links = []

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
            self.links.append((size, a["href"], a.get("type", "")))


def http_get(url, limit=2_000_000):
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
        parser = _IconLinks()
        parser.feed(body.decode("utf-8", "replace"))
        for size, href, typ in parser.links:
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


def make_icon(tile):
    ICONS.mkdir(exist_ok=True)
    out = ICONS / (tile["id"] + ".png")
    out.unlink(missing_ok=True)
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
    except Exception as e:
        log("icon for", tile["label"], "failed:", e)
    return out.exists() and out.stat().st_size > 0


# --------------------------------------------------------------------------- deck editing

def add_tile(label, target=None, kind=None, position=None, symbol=None, color=None, fetch_icon=True):
    kind, tgt, sym = classify(label, target, kind)
    with LOCK:
        cfg = load()
        tile = {"id": new_id(cfg), "label": label.strip(), "type": kind, "target": tgt,
                "color": color or PALETTE[int(hashlib.md5(label.lower().encode()).hexdigest(), 16) % len(PALETTE)],
                "symbol": symbol if symbol is not None else sym}
        if fetch_icon:
            make_icon(tile)
        cfg = load()  # re-read: icon fetch can be slow
        pos = len(cfg["tiles"]) if position is None else max(0, min(len(cfg["tiles"]), int(position) - 1))
        cfg["tiles"].insert(pos, tile)
        save(cfg)
    return tile


def remove_tile(ref):
    with LOCK:
        cfg = load()
        t = find_tile(cfg, ref)
        if not t:
            raise ValueError("No tile '%s'" % ref)
        cfg["tiles"].remove(t)
        save(cfg)
        (ICONS / (t["id"] + ".png")).unlink(missing_ok=True)
        return t


def move_tile(ref, position):
    with LOCK:
        cfg = load()
        t = find_tile(cfg, ref)
        if not t:
            raise ValueError("No tile '%s'" % ref)
        cfg["tiles"].remove(t)
        cfg["tiles"].insert(max(0, min(len(cfg["tiles"]), int(position) - 1)), t)
        save(cfg)
        return t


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
                    "color": PALETTE[int(hashlib.md5(label.lower().encode()).hexdigest(), 16) % len(PALETTE)]}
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


def send_keys(combo):
    u = ctypes.windll.user32
    codes = []
    for p in combo.lower().replace(" ", "").split("+"):
        if p in VK:
            codes.append(VK[p])
        elif len(p) == 1 and p.isalnum():
            codes.append(ord(p.upper()))
        else:
            raise ValueError("unknown key '%s'" % p)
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


def launch_tile(tile):
    open_target(tile["type"], tile["target"])
    verb = {"key": "SENT", "url": "OPENED", "app": "OPENED", "cmd": "RAN"}.get(tile["type"], "OK")
    return "%s %s" % (verb, tile["label"].upper())


# --------------------------------------------------------------------------- HTTP server (phone side)

class Handler(http.server.BaseHTTPRequestHandler):
    server_version = "DotDeck/1.0"

    def log_message(self, fmt, *args):
        pass

    def _json(self, code, obj):
        b = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def _authed(self, cfg):
        got = self.headers.get("X-Deck-Token", "")
        if hmac.compare_digest(got.encode(), cfg["token"].encode()):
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
        m = re.match(r"^/api/icon/([0-9a-f]{6})$", self.path)
        if m and (ICONS / (m.group(1) + ".png")).exists():
            b = (ICONS / (m.group(1) + ".png")).read_bytes()
            self.send_response(200)
            self.send_header("Content-Type", "image/png")
            self.send_header("Content-Length", str(len(b)))
            self.end_headers()
            self.wfile.write(b)
            return
        self._json(404, {"ok": False})

    def do_POST(self):
        cfg = load()
        if not self._authed(cfg):
            return
        if self.path != "/api/launch":
            return self._json(404, {"ok": False})
        try:
            n = min(int(self.headers.get("Content-Length", "0")), 10000)
            body = json.loads(self.rfile.read(n) or b"{}")
            tile = find_tile(cfg, body.get("id", ""))
            if not tile or tile["id"] != body.get("id"):
                return self._json(200, {"ok": False, "message": "TILE NOT FOUND"})
            msg = launch_tile(tile)
            log("▶", tile["label"])
            self._json(200, {"ok": True, "message": msg})
        except Exception as e:
            log("launch failed:", e)
            self._json(200, {"ok": False, "message": "FAILED: %s" % str(e)[:60]})


# --------------------------------------------------------------------------- adb tunnel + pairing

def find_adb():
    cands = []
    for env in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        if os.environ.get(env):
            cands.append(Path(os.environ[env]) / "platform-tools" / "adb.exe")
    if os.environ.get("LOCALAPPDATA"):
        cands.append(Path(os.environ["LOCALAPPDATA"]) / "Android" / "Sdk" / "platform-tools" / "adb.exe")
    cands.append(HERE / "platform-tools" / "adb.exe")
    w = shutil.which("adb")
    if w:
        cands.insert(0, Path(w))
    for c in cands:
        if c.exists():
            return str(c)
    return None


def adb(adb_path, *args, timeout=15):
    r = subprocess.run([adb_path, *args], capture_output=True, text=True, timeout=timeout, creationflags=NO_WINDOW)
    return r.returncode, (r.stdout or "") + (r.stderr or "")


def tunnel_loop(adb_path, token):
    known = {}
    last_check = 0
    while True:
        try:
            _, out = adb(adb_path, "devices")
            devs = [l.split()[0] for l in out.splitlines()[1:] if l.strip().endswith("\tdevice") or l.strip().endswith(" device")]
            now = time.time()
            for s in devs:
                fresh = s not in known
                if not fresh and now - last_check > 10:
                    _, rl = adb(adb_path, "-s", s, "reverse", "--list")
                    fresh = ("tcp:%d" % PORT) not in rl
                if REPAIR.is_set():
                    fresh = True
                if fresh:
                    adb(adb_path, "-s", s, "reverse", "tcp:%d" % PORT, "tcp:%d" % PORT)
                    adb(adb_path, "-s", s, "shell", "am", "broadcast", "-f", "32", "-a", PAIR_ACTION, "-n", RECEIVER,
                        "--es", "token", token, "--es", "host", "127.0.0.1:%d" % PORT)
                    if s not in known:
                        _, model = adb(adb_path, "-s", s, "shell", "getprop", "ro.product.model")
                        known[s] = model.strip() or s
                        log("Phone connected:", known[s], "- tunnel up, paired")
            REPAIR.clear()
            if now - last_check > 10:
                last_check = now
            for s in list(known):
                if s not in devs:
                    log("Phone disconnected:", known.pop(s))
        except Exception as e:
            log("adb:", e)
        time.sleep(2)


def serve(args):
    cfg = load()
    adb_path = find_adb()
    if not adb_path:
        log("adb.exe not found. Install Android platform-tools or set ANDROID_HOME.")
        sys.exit(1)
    try:
        httpd = http.server.ThreadingHTTPServer(("127.0.0.1", PORT), Handler)
    except OSError:
        log("Port %d is busy - is deck.py already running?" % PORT)
        sys.exit(1)
    threading.Thread(target=tunnel_loop, args=(adb_path, cfg["token"]), daemon=True).start()
    log("DotStandby Deck running on 127.0.0.1:%d with %d tiles." % (PORT, len(cfg["tiles"])))
    log("Open DotStandby on the phone and swipe to DECK (or tap DECK in the controls).")
    log("Edit tiles with: python deck.py add/remove/move ...  (changes appear on the phone in ~2s)")
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        pass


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
    {"name": "deck_remove", "description": "Remove a tile from the phone stream deck by label, id or 1-based position.",
     "inputSchema": {"type": "object", "properties": {"tile": {"type": "string"}}, "required": ["tile"]}},
    {"name": "deck_move", "description": "Move a tile to a new 1-based position.",
     "inputSchema": {"type": "object", "properties": {"tile": {"type": "string"}, "position": {"type": "integer"}}, "required": ["tile", "position"]}},
    {"name": "deck_launch", "description": "Trigger an existing deck tile now, as if it was tapped on the phone.",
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
        return "\n".join("%d. %s  [%s] -> %s" % (i + 1, t["label"], t["type"], t["target"]) for i, t in enumerate(cfg["tiles"]))
    if name == "deck_add":
        t = add_tile(a["label"], a.get("target"), a.get("type"), a.get("position"))
        return "Added '%s' (%s -> %s). It shows on the phone within a few seconds." % (t["label"], t["type"], t["target"])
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
        return launch_tile(t)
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
                        "serverInfo": {"name": "dotstandby-deck", "version": "1.0"},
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
    ap = argparse.ArgumentParser(description="DotStandby Deck - phone stream deck companion")
    sub = ap.add_subparsers(dest="cmd")
    sub.add_parser("serve", help="run the deck server (default)")
    a = sub.add_parser("add", help="add a tile")
    a.add_argument("label")
    a.add_argument("target", nargs="?")
    a.add_argument("--type", choices=["url", "app", "key", "cmd"])
    a.add_argument("--pos", type=int)
    a.add_argument("--symbol", help="text/emoji shown instead of a logo")
    a.add_argument("--color", help="#RRGGBB for the letter tile")
    a.add_argument("--no-icon", action="store_true")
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
                print("%2d. %-20s %-4s %s" % (n, t["label"], t["type"], t["target"]))
            if not cfg["tiles"]:
                print("(empty)")
        elif args.cmd == "launch":
            t = find_tile(load(), args.tile)
            if not t:
                raise ValueError("No tile '%s'" % args.tile)
            print(launch_tile(t))
        elif args.cmd == "icon":
            cfg = load()
            t = find_tile(cfg, args.tile)
            if not t:
                raise ValueError("No tile '%s'" % args.tile)
            print("Logo found" if make_icon(t) else "No logo found")
            save(load())  # bump mtime
        elif args.cmd == "columns":
            cfg = load()
            cfg["columns"] = max(0, min(8, args.n))
            save(cfg)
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
