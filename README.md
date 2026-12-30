<div align="center">

# Dot Standby

**A dot-matrix standby clock for Android that also turns your phone into a Stream Deck for your PC.**

Tap a logo on your phone and the app, website, or shortcut opens on your computer over USB.
Let an AI assistant manage the tiles for you through MCP.

![Android](https://img.shields.io/badge/Android-6.0%2B-3DDC84?logo=android&logoColor=white)
![Windows](https://img.shields.io/badge/PC-Windows-0078D6?logo=windows&logoColor=white)
![Python](https://img.shields.io/badge/Python-3.8%2B-3776AB?logo=python&logoColor=white)
![No dependencies](https://img.shields.io/badge/dependencies-none-lightgrey)
![Version](https://img.shields.io/badge/version-4.1-D71921)

</div>

---

## Contents

- [Features](#features)
- [How it works](#how-it-works)
- [Quick start](#quick-start)
- [Using the Stream Deck](#using-the-stream-deck)
- [Managing tiles](#managing-tiles)
- [AI control (MCP)](#ai-control-mcp)
- [Security](#security)
- [Building from source](#building-from-source)
- [Project structure](#project-structure)
- [Troubleshooting](#troubleshooting)

## Features

### Standby clock
- **10 clock faces:** dot matrix, date, mono, cards (split-flap), classic, orbit, bars, words, binary and more.
- **Stopwatch and timer** with a smoothly pulsing alarm.
- **Study stats** with daily goal tracking and animated charts.
- **Night mode, Do Not Disturb integration, and accent colours** to match your setup.

### Smooth, physics-based animation
- Dot-matrix digits change in a staggered diagonal wave; mono digits roll; cards flip like a real split-flap display.
- The seconds dot glides between positions, and analog hands tick with a slight overshoot.
- Spring-driven controls, sliding tab indicators, and up to 120 Hz rendering on supported displays.

### Phone Stream Deck
- A grid of **app and website logos** on your phone. Tap one to launch it on your PC.
- Supports **websites, installed apps, keyboard shortcuts, media keys, and shell commands**.
- Logos are fetched automatically: real app icons from Windows and favicons for websites.
- **Edit on the phone:** add, rename, remove and drag tiles to reorder them.
- **Routines:** one tap runs several steps, on the PC and on the phone (timer, stopwatch, Do Not Disturb).
- Multiple pages with swipe navigation, press feedback, launch confirmation, and an idle dim.
- **Changes sync to the phone live**, within about 2 seconds.
- **Runs in the system tray** and can start with Windows.

### AI-ready
- A built-in **MCP server** lets assistants such as Claude add, remove, reorder and trigger tiles, or open any app or site on your PC.

## How it works

```
┌──────────────┐   USB (adb reverse tcp:8765)   ┌───────────────────────┐
│  Phone app   │ ─────────────────────────────▶ │ deck.py on 127.0.0.1  │
│  Deck page   │ ◀───── tiles + icons ───────── │  launches apps/sites  │
└──────────────┘                                └───────────▲───────────┘
                                                            │ MCP (stdio)
                                                    ┌───────┴───────┐
                                                    │ AI assistant  │
                                                    └───────────────┘
```

The PC companion runs a small HTTP server bound to `127.0.0.1` only. It uses `adb reverse` to make that
server reachable from the phone over the USB cable, so no Wi-Fi or network exposure is involved. It also
pairs the phone automatically by sending a random token through adb.

## Quick start

### Requirements

| | |
|---|---|
| **Phone** | Android 6.0 or later, with **USB debugging** enabled |
| **PC** | Windows 10/11, **Python 3.8+**, and Android **platform-tools** (`adb`) |

### 1. Install the app

Download `DotStandby-v4.1.apk` from this repository, plug in your phone and run:

```powershell
adb install -r DotStandby-v4.1.apk
```

Or copy the APK to your phone and open it to install.

### 2. Start the PC companion

Double-click **`pc-companion\deck.bat`**. It runs in the background with an icon in the system tray, and
creates a starter deck from your installed apps the first time.

Right-click the tray icon and tick **Start with Windows** so the deck works whenever you plug in the phone.
The same menu shows the connection status, opens the log, and restarts or quits the companion.

### 3. Open the deck

On the phone, open **Dot Standby** and swipe left past **TIMER**, or tap **DECK** in the controls bar.
The header shows `<YOUR PC NAME> · USB` once the phone is connected.

## Using the Stream Deck

| Gesture | Action |
|---|---|
| **Tap** a tile | Launch it on the PC |
| **Hold** a tile | Show what the tile does |
| **Swipe left / right** | Change pages |
| **Swipe right** on the first page | Go back to the timer |
| **Tap empty space** | Show the controls |

### Editing on the phone

Tap empty space, then **EDIT**:

| Gesture | Action |
|---|---|
| **Hold and drag** a tile | Move it; hold it at the screen edge to change page |
| **Tap** a tile | Rename it |
| **Tap ✕** twice | Remove it |
| **Tap +** | Add an installed app, website, media key or routine |
| **DONE** | Finish |

Deck options such as column count and idle return-to-clock are under **Settings → Stream Deck**.

## Managing tiles

Everything can also be done from the command line, including key combos and commands, which can't be added
from the phone. Tiles live in `pc-companion/deck.json`; the type is detected automatically.

```powershell
cd pc-companion

python deck.py list                              # show all tiles
python deck.py add YouTube youtube.com           # website
python deck.py add Spotify                       # installed app, found by name
python deck.py add "Task Manager" ctrl+shift+esc # keyboard shortcut
python deck.py add "Play/Pause" media_play_pause # media key
python deck.py add Notes notepad.exe --type cmd  # command
python deck.py rename Notes Notepad              # rename
python deck.py move Spotify 1                    # reorder
python deck.py remove "Task Manager"             # delete
python deck.py apps code                         # search installed apps
python deck.py columns 4                         # grid columns (0 = auto)
```

| Tile type | Example target | What happens |
|---|---|---|
| `url` | `github.com` | Opens in your default browser |
| `app` | `Visual Studio Code` | Launches the installed application |
| `key` | `ctrl+shift+esc`, `media_next` | Sends the key combination |
| `cmd` | `notepad.exe` | Runs the command |
| `multi` | see below | Runs several steps in order |

### Routines

```powershell
python deck.py routine Study notion.so Spotify wait:3 media_play_pause phone:dnd=on phone:timer=25
```

| Step | Example |
|---|---|
| Website, app or key | `notion.so`, `Spotify`, `ctrl+shift+esc` |
| Pause, up to 30 seconds | `wait:3` |
| Shell command | `cmd:notepad.exe` |
| Timer or stopwatch on the phone | `phone:timer=25`, `phone:stopwatch` |
| Clock or Do Not Disturb on the phone | `phone:clock`, `phone:dnd=on`, `phone:dnd=off` |

A step that fails doesn't stop the ones after it. Put a `wait` before keys meant for an app that is still
opening. `phone:` steps only run when the tile is tapped on the phone.

## AI control (MCP)

`deck.py mcp` runs a [Model Context Protocol](https://modelcontextprotocol.io) server over stdio.
To add it to Claude Code:

```powershell
claude mcp add dotdeck -- python "<path-to-repo>\pc-companion\deck.py" mcp
```

Then ask things like *"add Notion and Figma to my deck"* or *"open YouTube on my PC"*.

| Tool | Description |
|---|---|
| `deck_list` | List the current tiles |
| `deck_add` | Add a website, app, key or command tile |
| `deck_add_routine` | Add a tile that runs several steps |
| `deck_rename` | Rename a tile |
| `deck_remove` | Remove a tile |
| `deck_move` | Reorder a tile |
| `deck_launch` | Trigger a tile |
| `open_on_pc` | Open any website or app directly |
| `find_apps` | Search installed applications |

## Security

- **Local only.** The server binds to `127.0.0.1`; the phone reaches it through the USB tunnel. Nothing is exposed to your network.
- **Token authentication.** Every request requires a random token. The token is delivered to the phone with `adb shell am broadcast`, to a receiver protected by `android.permission.DUMP`. Only the adb shell holds that permission, so other apps on the phone can't pair or trigger tiles.
- **Least exposure.** The phone only receives tile labels and logos, never the commands or paths behind them.
- **Limited phone edits.** The phone can add websites (`http`/`https`), apps from the PC's installed list, media keys, and routines made from existing tiles. It can't send commands, file paths or key combos.
- **Not committed.** `deck.json` (which holds the token) and the signing keystore are listed in `.gitignore`.

## Building from source

The build uses only the Android SDK: `aapt2`, `javac`, `d8`, `zipalign` and `apksigner`. No Gradle is needed.

```bash
bash android/build.sh
```

The output is `DotStandby-v4.1.apk`. If `android/dotstandby.keystore` doesn't exist, the script creates
one. Keep it safe: Android only installs updates signed with the same key.

To run the companion's tests:

```powershell
cd pc-companion
python -m unittest test_deck
```

## Project structure

```
DotStandby/
├── DotStandby-v4.1.apk              Prebuilt, signed APK
├── android/
│   ├── AndroidManifest.xml
│   ├── build.sh                   Gradle-free build script
│   ├── res/  assets/              Icons, theme, font
│   └── src/com/dotstandby/app/
│       ├── MainActivity.java      Controls, settings, mode switching
│       ├── StandbyView.java       Clock faces and animations
│       ├── DeckView.java          Stream Deck grid UI
│       ├── DeckClient.java        Networking, polling, icon cache
│       ├── PairReceiver.java      adb pairing receiver
│       └── Chrono.java            Stopwatch and timer logic
└── pc-companion/
    ├── deck.py                    Server, CLI and MCP server (Python stdlib only)
    ├── tray.py                    System tray icon
    ├── deck_tray.pyw              Background entry point
    ├── deck.bat                   One-click launcher
    └── test_deck.py               Tests
```

## Troubleshooting

| Problem | Fix |
|---|---|
| Deck shows **PC OFFLINE** | Make sure the companion is running (tray icon) and the phone is plugged in with USB debugging allowed. |
| Deck shows **PAIRING…** for a long time | Unplug and replug the phone, or choose Restart in the tray menu. It re-pairs automatically. |
| `adb` not found | Install Android platform-tools and add it to your `PATH`. |
| An app tile does nothing | Run `python deck.py apps <name>` to check the app is detected, then re-add the tile. |
| Wrong or missing logo | Run `python deck.py icon <tile>` to fetch it again. |

---

<div align="center">
<sub>Built for the desk. Made with care.</sub>
</div>
