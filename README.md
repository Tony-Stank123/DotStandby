# Dot Standby v4 — standby clock + phone Stream Deck

```
DotStandby-v4.apk      ← install this on the phone
pc-companion\          ← run deck.bat on the PC for the Stream Deck
android\               ← full source (decompiled from v3 and reworked) + build.sh
```

## Install

With USB debugging on and the phone plugged in:

```powershell
& "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" install -r DotStandby-v4.apk
```

v4 installs as its own app (`com.dotstandby.deck`, still called "Dot Standby") because the
original v3 signing key isn't available, so Android won't treat it as an upgrade. Your old v3 stays
installed until you remove it. v3's settings and study stats live in v3's private storage and don't
carry over.

## What changed in the app

**Smoother animations**
- DOT MATRIX / DATE digits change with a diagonal wave: dots fade and pop in turn instead of switching all at once.
- MONO digits roll vertically; CARDS is a real split-flap (the top flap falls, the bottom flap lands with a little bounce).
- The 60-dot seconds line and the ORBIT ring have a head that glides from dot to dot.
- CLASSIC / ORBIT hands tick with a small overshoot, like a real watch movement.
- The colon fades instead of blinking hard; BARS fill smoothly; WORDS crossfade line by line.
- The timer alarm pulses smoothly instead of strobing.
- The face picker's indicator dot follows the wheel continuously.

**UI / UX**
- Controls bar: a sliding indicator under the active tab, action rows that slide sideways when you change mode, a staggered entrance, and springy buttons.
- Settings: options are visible chips instead of tap-to-cycle buttons; accent colours are swatches; switches use the accent colour; the panel slides up and stays open while you're using it.
- Study stats: the bars grow in, the goal bar fills, and today's time counts up.
- A new STREAM DECK section in settings, plus an updated "How to use".

## Stream Deck

The deck is the 4th page: swipe left past TIMER, or tap **DECK** in the controls.
Tap a tile to open that website, app, media key or command **on your PC**. Hold a tile to see what it is.
Swipe left or right to change pages; swipe right on the first page to go back. Tap empty space for the controls.

### PC side

1. Double-click `pc-companion\deck.bat` (needs Python 3, which you have). Leave it running.
2. It opens an `adb reverse` tunnel over USB and pairs the phone automatically. The deck header shows `<PC NAME> · USB` once connected.
3. Manage the tiles (changes appear on the phone in about 2 seconds; logos are fetched automatically):

```powershell
cd pc-companion
python deck.py list
python deck.py add YouTube youtube.com          # website
python deck.py add Spotify                      # installed app, found by name
python deck.py add "Task Manager" ctrl+shift+esc
python deck.py add "Play/Pause" media_play_pause
python deck.py add Notes notepad.exe --type cmd
python deck.py move Spotify 1
python deck.py remove "Task Manager"
python deck.py apps code                        # search installed apps
python deck.py columns 4                        # 0 = auto
```

A starter deck was created from apps installed on this PC (YouTube, Gmail, GitHub, Claude, Chrome,
Brave, VS Code, Discord, Steam, File Explorer, and media keys). Tiles live in `pc-companion\deck.json`.

### Let an AI manage it (MCP)

`deck.py mcp` is a Model Context Protocol server. It gives an assistant tools to list, add, remove
and move tiles, trigger a tile, search installed apps, and open any site or app on the PC directly.
To use it from Claude Code:

```powershell
claude mcp add dotdeck -- python "<path-to-repo>\pc-companion\deck.py" mcp
```

Then ask things like *"add Notion and Figma to my deck"* or *"open YouTube on my PC"*.

### Security

- The PC server listens on `127.0.0.1` only. The phone reaches it through the USB tunnel; nothing is exposed to your network.
- Every request needs a random token. The token is delivered with `adb shell am broadcast` to a receiver protected by `android.permission.DUMP`, which only the adb shell holds, so other apps on the phone can't pair or trigger your tiles.
- The phone only sees tile labels and logos, never the commands or paths behind them.

## Rebuild the APK

```powershell
bash android/build.sh
```

This uses only the Android SDK on this PC (aapt2, javac, d8, apksigner); no Gradle. The signing key is
`android/dotstandby.keystore`. Keep it, because future updates must be signed with the same key.
