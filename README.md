<div align="center">

# Dot Standby

**A dot-matrix standby clock for Android that also turns your phone into a Stream Deck for your PC.**

Tap a logo on your phone and the app, website, or shortcut opens on your computer over USB.
Let an AI assistant manage the tiles for you through MCP.

![Android](https://img.shields.io/badge/Android-6.0%2B-3DDC84?logo=android&logoColor=white)
![Windows](https://img.shields.io/badge/PC-Windows-0078D6?logo=windows&logoColor=white)
![Python](https://img.shields.io/badge/Python-3.8%2B-3776AB?logo=python&logoColor=white)
![No dependencies](https://img.shields.io/badge/dependencies-none-lightgrey)
![Version](https://img.shields.io/badge/version-4.0-D71921)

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
- Multiple pages with swipe navigation, press feedback, launch confirmation, and an idle dim.
- **Changes sync to the phone live**, within about 2 seconds.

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

Download `DotStandby-v4.apk` from this repository, plug in your phone and run:

```powershell
adb install -r DotStandby-v4.apk
```

Or copy the APK to your phone and open it to install.

### 2. Start the PC companion

Double-click **`pc-companion\deck.bat`**, or run:

```powershell
python pc-companion\deck.py serve
```

Leave it running. On first launch it creates a starter deck from the apps installed on your PC.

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

Deck options such as column count and idle return-to-clock are under **Settings → Stream Deck**.

## Managing tiles

Tiles live in `pc-companion/deck.json`. Manage them from the command line; the type is detected automatically.

```powershell
cd pc-companion

python deck.py list                              # show all tiles
python deck.py add YouTube youtube.com           # website
python deck.py add Spotify                       # installed app, found by name
python deck.py add "Task Manager" ctrl+shift+esc # keyboard shortcut
python deck.py add "Play/Pause" media_play_pause # media key
python deck.py add Notes notepad.exe --type cmd  # command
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
| `deck_remove` | Remove a tile |
| `deck_move` | Reorder a tile |
| `deck_launch` | Trigger a tile |
| `open_on_pc` | Open any website or app directly |
| `find_apps` | Search installed applications |

## Security

- **Local only.** The server binds to `127.0.0.1`; the phone reaches it through the USB tunnel. Nothing is exposed to your network.
- **Token authentication.** Every request requires a random token. The token is delivered to the phone with `adb shell am broadcast`, to a receiver protected by `android.permission.DUMP`. Only the adb shell holds that permission, so other apps on the phone can't pair or trigger tiles.
- **Least exposure.** The phone only receives tile labels and logos, never the commands or paths behind them.
- **Not committed.** `deck.json` (which holds the token) and the signing keystore are listed in `.gitignore`.

## Building from source

The build uses only the Android SDK: `aapt2`, `javac`, `d8`, `zipalign` and `apksigner`. No Gradle is needed.

```bash
bash android/build.sh
```

The output is `DotStandby-v4.apk`. If `android/dotstandby.keystore` doesn't exist, the script creates
one. Keep it safe: Android only installs updates signed with the same key.

## Project structure

```
DotStandby/
├── DotStandby-v4.apk              Prebuilt, signed APK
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
    └── deck.bat                   One-click launcher
```

## Troubleshooting

| Problem | Fix |
|---|---|
| Deck shows **PC OFFLINE** | Make sure `deck.bat` is running and the phone is plugged in with USB debugging allowed. |
| Deck shows **PAIRING…** for a long time | Unplug and replug the phone, or restart `deck.bat`. It re-pairs automatically. |
| `adb` not found | Install Android platform-tools and add it to your `PATH`. |
| An app tile does nothing | Run `python deck.py apps <name>` to check the app is detected, then re-add the tile. |
| Wrong or missing logo | Run `python deck.py icon <tile>` to fetch it again. |

---

<div align="center">
<sub>Built for the desk. Made with care.</sub>
</div>
