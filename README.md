# PhoneBox, Hannune fork

> This is a fork of [ersinkoc/phonebox](https://github.com/ersinkoc/phonebox) (MIT).
> The original README is kept in full below. This section explains what I am adding and why.

## Why I forked it

I run a one-person AI company. Most of my day-to-day work now runs through Claude Code: it writes code, runs long jobs in the background, checks mail and keeps records while I focus on clients.

The problem is that all of this is tied to my desk. When I walk away, work stops in small, annoying ways:

- Claude Code asks for permission, and the job just waits until I'm back at the keyboard.
- Something important happens (a client mail, a failed job) and I only find out hours later.
- The file Claude needs is on my phone: a voice memo from a meeting, a photo of a document, a note. Getting it to the server means a detour through upload pages and chat apps.
- I want to talk to my assistant, not type at it. Ask a question while walking, get an answer read back.

PhoneBox already solves the first part well: it puts Claude Code's permission prompts on your phone. So instead of building yet another app, I'm extending it.

## What's working, and what's planned

| Feature | Status | What it does |
|---|---|---|
| Approve / deny | Done (upstream PhoneBox) | Answer Claude Code permission prompts from the phone |
| No timeout on approval prompts | Done | A permission prompt waits for a phone answer indefinitely instead of giving up after a fixed delay and handing the prompt back to whatever terminal happened to still be open. The hook side still has its own 7-day cap |
| Approval history | Done | A screen listing past approval requests (allowed, denied, and still pending), so a request you missed while the phone was asleep isn't just gone |
| Approval notification when the app is closed | Done | A new approval prompt still reaches the phone as a system notification when the PhoneBox app itself isn't open |
| Phone file fetch | Done (debug test build) | Claude Code lists and fetches files from folders you pick on the phone, during a conversation, through three MCP tools: `phone_list_files`, `phone_get_file`, `phone_recent_files`. A file outside the folders you picked still needs a tap to allow on the phone, even with Android's all-files permission turned on |
| Notifications | Planned | Send mail alerts and job events from my server to the phone |
| Voice conversation | Done (text path, debug test build) | A typed request goes through the PhoneBox agent and voice-relay to Claude Code; a follow-up resumes the same session. Picking which chat folder a request should run in, and attaching a photo or file to a chat message, have been confirmed end to end with a stand-in for the Claude CLI, not the real one yet. Microphone and speaker weren't tested for this build |
| Task buttons | Done | One tap on the phone runs a saved sentence through Claude Code in a folder you picked, same as typed chat. A fresh install starts with no buttons at all — tap **+** to add your first one. The folder field reuses the same picker typed chat's folder field uses, limited to the workspaces you configured (see [Task buttons](#task-buttons-run-a-saved-prompt-with-one-tap) below). Confirmed with the same Claude CLI stand-in as the chat path above, not the real CLI yet |

<p align="center"><img src="docs/hannune/overview.svg" width="860" alt="Phone and local server connected over a private network: approve or deny, notifications, phone file fetch, voice conversation"></p>

The long-term goal is something closer to a real assistant: you talk, it works, and it shows you what it found.

## Installing the phone file fetch test build

This is a debug test build, not a store release.

Download: https://github.com/Hannune/phonebox/releases/download/v0.13.30/PhoneBox-hannune-0.13.30-debug.apk

sha256: 722e72d8d67cb7384cf52f17f38db8548400386a8c1cfd6ebe25bc5527225a20

<img src="docs/hannune/release-qr-v0.13.30.png" width="200" alt="QR code for the 0.13.30 debug APK download link">

1. Download the APK from the link above, or scan the QR code with the phone.
2. If PhoneBox is already installed on the phone, installing this APK over it should keep your pairing and the
   folders you already picked, as long as the installed app was signed with the same key as this build, the
   same way any Android app update does. Confirmed: installing this build over this fork's immediately
   preceding build (not separately published) kept the existing pairing, and the phone reconnected on its own
   with no re-scan needed. Going from the published 0.13.5 release straight to this 0.13.30 build has not been
   separately confirmed the same way — only that Android installs it as an update rather than a fresh install
   (`adb`'s own install-time logs show this).
3. Android's Play Protect can warn that the app isn't recognized, since it isn't distributed through the Play
   Store. Choose to install anyway (or "install without scanning" if that option is offered) to continue.
4. Start the desktop agent on your computer first; the phone connects to it, not the other way around.
5. On the phone, open PhoneBox and scan the pairing QR code shown in the desktop agent's settings, then confirm
   the matching check code.
6. In the phone files widget, tap **Add folder** and pick a folder for Claude Code to read from.

<img src="docs/hannune/phone-files-widget.png" width="420" alt="PhoneBox phone files screen on the phone: a switch that lets the computer request files, a second switch for files outside the selected folders that asks each time, and the selected folder listed below">

7. On the computer, register the agent with Claude Code as an MCP server:

   ```sh
   claude mcp add --transport stdio phonebox -- /path/to/PhoneBoxAgent --mcp
   ```

   Replace `/path/to/PhoneBoxAgent` with the path to the built agent executable.

<img src="docs/hannune/claude-code-file-read.png" width="320" alt="Claude Code terminal session using the PhoneBox MCP tools to list and read a file from the phone">

A file outside the folders you picked in step 6 isn't fetched automatically: turning on the phone files widget's
"Also allow files outside the selected folders" switch only lets the app ask, and the phone still asks you to
allow it, one request at a time.

## Voice chat: talk to Claude Code, hear the answer

Speak to the phone and a [voice-relay](voice-relay/README.md) service on your computer hands your request to
Claude Code, which does the work and sends back a short spoken summary the phone reads aloud. Speech-to-text
and text-to-speech both run on the phone itself. Talking directly to a local language model instead of Claude
Code's relay is an optional mode of the same widget (set a `BaseUrl` and `Model` in the agent's voice chat
settings), not required for the relay to work.

There's no field for this in the agent's settings screen — `voiceChat.relayUrl` has to be set by editing the
agent's `config.json` directly:

1. Open the agent's `config.json` in a text editor and add (or edit) a `voiceChat` object with a `relayUrl`
   key set to the voice-relay service's address, for example:

   ```json
   "voiceChat": { "relayUrl": "http://127.0.0.1:8787", "relayTimeoutSeconds": 36 }
   ```

   The agent appends the rest of the path itself. `relayTimeoutSeconds` has to be raised from its default of
   15 to 36, since the voice-relay can hold its response open for up to 25 seconds waiting for a real answer
   before falling back to a placeholder — the agent's own wait needs headroom past that. Don't set
   `voiceChat.enabled` — that switch is for talking directly to a local language model instead, and turning it
   on adds an extra "Talk to {model} directly" button to the widget that isn't needed for the Claude relay. The
   agent picks up the change automatically within a second or so; no restart is required.

   `config.json`'s location depends on the OS the agent runs on:
   - Windows: `%APPDATA%\PhoneBox\config.json`
   - Linux: `~/.config/PhoneBox/config.json` (or `$XDG_CONFIG_HOME/PhoneBox/config.json`)
   - macOS: `~/Library/Application Support/PhoneBox/config.json`

2. Start the voice-relay service with Docker, following [voice-relay/README.md](voice-relay/README.md) — it
   covers the config and `.env` files, the workspaces it's allowed to touch, and bringing it up with
   `docker compose up -d --build`.
3. The **Voice chat** widget isn't on any page by default, so add it to one: in the agent's settings screen,
   open the page you want it on, find the **Add a widget** card, type "Voice chat" into its
   "Search {n} widgets…" box, and click the 🎙️ **Voice chat** result. (Editing `config.json` works too — add
   an entry like `{ "id": "<unique id>", "type": "voice-chat", "x": 0, "y": 0, "w": 10, "h": 6 }` to that
   page's `widgets` array.) If the page is full, it shows "No free space on this page — make room first"
   instead of adding the widget — either create a new page (**New page → Blank page**) and add it there, or
   remove an existing widget to make room. Click **Save** afterward; it shows "Saved — the phone updates
   within a few seconds".
4. On the phone, open the **Voice chat** widget and start talking.

This is what a round trip through **Have Claude handle it** mode looks like, tested with a request typed into
the widget's text field (the phone's microphone and speaker weren't part of this test): the voice-relay holds
the request open while Claude Code works, for up to 25 seconds, and the reply bubble marked **DONE** that comes
back carries the real answer directly — nothing else is spoken or shown before that. If the task takes longer
than 25 seconds, the phone instead hears one fixed "still working on it" sentence right away, and the real
answer follows afterward as a single separate reply once it's ready — never both, and never neither.

<img src="docs/hannune/voice-chat-followup.png" width="420" alt="Voice chat widget showing a Claude is working status line while a background task runs, replaced by a single AI reply bubble marked DONE describing the line that was added to the notes file, with the Settings, Have Claude handle it, Hold to talk and Clear chat buttons across the top">

Speech-to-text options, including an offline Whisper tiny model you can download on the phone:

<img src="docs/hannune/voice-chat-settings.png" width="420" alt="Voice chat settings screen listing speech-to-text engines: the phone's built-in speech recognition, selected, and Whisper tiny, 74.1 MB, not downloaded">

## Task buttons: run a saved prompt with one tap

A task button saves a short prompt ("run the test suite and report any failures") and
a workspace folder, so a one-tap run from the phone works the same way as typing it
into chat, without retyping it each time. It goes through the same
[voice-relay](voice-relay/README.md) setup as voice chat above, over the same
`/api/tasks/run` → `/relay/task` path.

**This runs commands on your own computer, chosen from your phone** — the same
Claude-Code-with-file-tools call typed chat makes, just triggered by a tap instead of
typed text. Only set it up with workspace folders you're comfortable letting the phone
trigger unattended work in; see voice-relay's
[Task buttons and the chat folder picker](voice-relay/README.md#task-buttons-and-the-chat-folder-picker)
for exactly how the allowed-folder check works and how to turn the feature off
(leave `workspaces` empty in voice-relay's `config.json` and every run is refused).

A fresh install starts with no task buttons at all:

<img src="docs/hannune/task-buttons-empty.png" width="420" alt="Task buttons widget with no buttons yet and a + button above a message that says tap + to add one">

Tap **+** to add one. The folder field opens the same folder picker typed chat uses,
limited to whichever workspaces you configured for voice-relay — there's no free-text
field to mistype a path into:

<img src="docs/hannune/task-buttons-add.png" width="420" alt="Add a task button form with a name field, a sentence to run field, and a Choose a folder button that opens the shared folder picker">

A tap runs it (the button greys out while it's running); holding a button opens
**Edit** and **Delete**:

<img src="docs/hannune/task-buttons-running.png" width="420" alt="Task buttons widget with one button, Run tests, greyed out while it runs">

## Reaching your server from anywhere

My Claude Code runs on my own local server, not in the cloud. When I'm out, my phone connects to it through my own VPN.

Not everyone wants to run a VPN, so I also plan to make it work over [Tailscale](https://tailscale.com/). Install it on the phone and the server, and the app should just find the server, with nothing opened to the public internet.

## How this fork is maintained

- Upstream changes from ersinkoc/phonebox will be merged in regularly. My changes live in separate files where possible, so merges stay small.
- Each feature lands here once it works on a real phone, not before.
- I'm building this in public. Progress, mistakes and decisions will show up in the commit history.

## About me

I'm Taeho Kim, an AI/ML engineer with 8 years of experience, mostly Graph RAG and AI agent systems. I run [Hannune](https://hannune.ai/) in Seoul, where I build document automation for clients and my own small SaaS tools.

If this is useful to you, or you want something like it for your own team, open an issue or reach me through [hannune.ai](https://hannune.ai/).

---

*Original PhoneBox README follows.*

<p align="center"><img src="agent/PhoneBox.Agent/phonebox.ico" width="72" alt="PhoneBox icon"></p>

<h1 align="center">PhoneBox</h1>

<p align="center">
  <b>English</b> ·
  <a href="docs/README.tr.md">Türkçe</a> ·
  <a href="docs/README.de.md">Deutsch</a> ·
  <a href="docs/README.fr.md">Français</a> ·
  <a href="docs/README.es.md">Español</a> ·
  <a href="docs/README.it.md">Italiano</a> ·
  <a href="docs/README.pt.md">Português</a> ·
  <a href="docs/README.pt-BR.md">Português (Brasil)</a> ·
  <a href="docs/README.ro.md">Română</a> ·
  <a href="docs/README.nl.md">Nederlands</a> ·
  <a href="docs/README.pl.md">Polski</a> ·
  <a href="docs/README.ru.md">Русский</a> ·
  <a href="docs/README.el.md">Ελληνικά</a> ·
  <a href="docs/README.vi.md">Tiếng Việt</a> ·
  <a href="docs/README.zh.md">中文 (简体)</a> ·
  <a href="docs/README.ja.md">日本語</a> ·
  <a href="docs/README.ko.md">한국어</a> ·
  <a href="docs/README.id.md">Bahasa Indonesia</a> ·
  <a href="docs/README.th.md">ไทย</a> ·
  <a href="docs/README.uk.md">Українська</a> ·
  <a href="docs/README.hi.md">हिन्दी</a> ·
  <a href="docs/README.cs.md">Čeština</a> ·
  <a href="docs/README.ar.md">العربية</a> ·
  <a href="docs/README.zh-Hant.md">中文（繁體）</a>
</p>

<p align="center"><b>Turn an old Android phone into a desk panel for your computer.</b><br>
PC stats, AI coding sessions, music and touch controls over USB or Wi-Fi.<br>
Windows, Linux and macOS. No root, PhoneBox account or cloud service required.</p>

<p align="center">
  <a href="https://ersinkoc.github.io/phonebox/"><b>Try the live demo</b></a> ·
  <a href="https://github.com/ersinkoc/phonebox/releases/latest"><b>Download</b></a> ·
  <a href="#quick-start"><b>Quick start</b></a>
</p>

<p align="center">
  <a href="https://github.com/ersinkoc/phonebox/actions/workflows/build.yml"><img src="https://github.com/ersinkoc/phonebox/actions/workflows/build.yml/badge.svg" alt="Build status"></a>
  <a href="https://github.com/ersinkoc/phonebox/releases/latest"><img src="https://img.shields.io/github/v/release/ersinkoc/phonebox?label=release" alt="Latest release"></a>
  <img src="https://img.shields.io/badge/Windows%20%C2%B7%20Linux%20%C2%B7%20macOS-.NET%2010-512bd4" alt="Windows, Linux, macOS; .NET 10">
  <img src="https://img.shields.io/badge/Android-5%2B-3ddc84" alt="Android 5+">
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-blue" alt="MIT license"></a>
</p>

<p align="center"><img src="docs/hero-0.6.png" width="900" alt="PhoneBox on three phones showing automation, home and planner pages"><br>
<sub>Example layouts with demo data.</sub></p>

PhoneBox pairs a full-screen **Android app** with a small **desktop agent**. Build your panel in a browser-based
visual editor: **160 widgets**, **32 templates**, multiple pages and a live preview. Connect several phones with
their own layouts, or switch one phone between paired computers.

## What you can do

| Use it for | What appears on the phone |
|---|---|
| **PC monitoring** | CPU, GPU, RAM, disks, network and ping; charts, GPU details and process controls |
| **AI coding** | Claude, Codex, Grok, Antigravity and Mistral Vibe quotas, reset times and burn-rate forecasts; local Claude Code, Codex, OpenCode and Cursor sessions (native and inside WSL), plus Grok, Antigravity, Pi, Gentle Shell, WorkBuddy and Vibe sessions; GitHub reviews and CI status; a local LLM router (llama-swap) |
| **Touch controls** | App and URL shortcuts, key combinations and macros; application audio, microphone, media, OBS and system controls through [Control Deck](docs/CONTROL-DECK.md) |
| **Everyday use** | Now Playing, internet radio, clocks, weather, calendars, Slack mentions, prayer times, notes, checklists, pomodoro and timers |
| **Automation** | Webhook values and notifications, MQTT, Home Assistant controls and dashboards, and rules that react to activity on the computer |

Tap an AI session for its model, timing and token details. Opt in to Codex, Claude Code, OpenCode, Cursor, Pi, Gentle
Shell or WorkBuddy permission prompts to answer **Allow**, **Deny** (and **Always allow** for OpenCode) from the phone,
answer Claude Code's and OpenCode's questions, or reply to Claude Code when a turn ends. Optional
[CodexBar integration](docs/GUIDE.md#widgets) adds quota providers and a cost overview.

<p align="center"><a href="docs/tour-0.6.mp4"><img src="docs/tour-0.6.gif" width="780" alt="PhoneBox tour showing notifications, a Claude Code permission prompt and automatic page switching"></a><br>
<sub>A tour with demo data: notifications, permission prompts and automatic page switching. <a href="docs/tour-0.6.mp4">Watch the MP4</a></sub></p>

## Quick start

You need an **Android 5+ phone** (Android 6 or later recommended) and a supported computer. USB uses a data cable and USB debugging; Wi-Fi pairing
works without either. Release agents include .NET, so you do not need to install the runtime.

### 1. Install the desktop agent

**Windows 10/11 x64 or Windows 11 ARM64** — paste into a normal PowerShell window:

```powershell
irm https://raw.githubusercontent.com/ersinkoc/phonebox/main/setup.ps1 | iex
```

**Linux or macOS** — run as your own user:

```sh
curl -fsSL https://raw.githubusercontent.com/ersinkoc/phonebox/main/setup.sh | bash
```

Setup downloads the latest release, checks its SHA-256 checksum, offers missing dependencies and start-at-login,
and opens the settings at <http://127.0.0.1:8765>. It can also install the Android app over USB.
Run setup again to update or repair the installation while keeping settings and pairings.

> **Windows signing:** release agents are still unsigned: SignPath Foundation accepted PhoneBox and test signing works, and releases are signed once its release certificate is issued.
> SmartScreen or antivirus software may warn or block them. See the [code signing policy](#code-signing-policy)
> and [installation warnings](docs/SETUP.md#quick-start). USB debugging should be authorized only on computers you trust.

Read the scripts before running them: [Windows](setup.ps1) · [Linux/macOS](setup.sh).
The [installation guide](docs/SETUP.md) covers options, dependencies, install paths, troubleshooting and uninstalling.

### 2. Connect the phone

| USB | Wi-Fi only |
|---|---|
| Enable **Developer options → USB debugging**, connect a data cable and accept the phone's authorization prompt. Let setup install the app, or use **Install the phone app** under **Settings → General → Phone connection** (shown when the phone doesn't have it). | Install the APK from the [latest release](https://github.com/ersinkoc/phonebox/releases/latest). Wi-Fi is off by default: open the settings page (tray icon, or `http://127.0.0.1:8765`), turn on **General → Wi-Fi & Tailscale → Let the phone connect without the USB cable**, click **Save**, then **Restart to apply** at the top. Choose **Pair a phone over Wi-Fi**, scan the pairing QR code and confirm the matching check code. |
| Wakes and opens the panel on connection; supports app updates over adb. | No adb or developer options needed; tap the update notice on the panel to update the app over Wi-Fi. |

The phone app is not in any app store; it comes only from this repository's releases. It runs on Android 5.0 and
newer. An experimental iOS companion (SwiftUI, built from source with Xcode) is documented in
[ios/PhoneBox](ios/PhoneBox/README.md); it has no releases and does not implement the Android-only panel features.

For automatic USB/Wi-Fi fallback, enable Wi-Fi and connect the phone over USB once.
[Connection details and Tailscale setup →](docs/SETUP.md#wi-fi--tailscale)

### 3. Make it yours

Open <http://127.0.0.1:8765> (or double-click the Windows tray icon). Under **Pages**, choose a template, drag and
resize widgets, then **Save**. Use **Live preview** to see unsaved edits with live data.
Swipe, tap the page dots or use the phone's volume keys to move between pages.

<details>
<summary><b>Other installation methods</b></summary>

- **Manual download:** unzip the agent for your system from the [release page](https://github.com/ersinkoc/phonebox/releases/latest)
  and run it. Install the APK on the phone. Checksums and build provenance accompany the release assets.
- **Scoop (Windows):**

  ```powershell
  scoop bucket add phonebox https://github.com/ersinkoc/phonebox
  scoop install main/adb phonebox/phonebox
  ```

- **From source:** see the [installation guide](docs/SETUP.md#other-ways-to-install) and [development guide](docs/DEVELOPMENT.md).
- **winget:** manifests are prepared in [packaging/winget](packaging/winget); see the installation guide for details.

</details>

## Pages & templates

Start with Home, System, AI quotas, Sessions, Music, Planner, Automation or a Control Deck template, then adapt the
12 × 6 grid to your phone. Portrait and landscape layouts are supported. Smart Stack puts up to 12 widgets in one slot.

| Home | AI sessions |
|---|---|
| ![Clock, weather, media and PC metrics](docs/screenshots/home.png) | ![Coding sessions and GitHub activity](docs/screenshots/work.png) |
| **System** | **Layout editor** |
| ![CPU, GPU, memory and network charts](docs/screenshots/system.png) | ![Pages and widget settings in the visual editor](docs/screenshots/settings-editor.png) |

Screenshots use demo data. [Browse the template gallery and widgets](docs/GUIDE.md#pages--templates).
Change fonts, size, spacing, corners and surfaces globally or for one page or widget with the [appearance guide](docs/APPEARANCE.md).

## Platform support

| | Windows | Linux | macOS |
|---|---|---|---|
| Release builds | x64 / ARM64 (Windows 11) | x64 / ARM64, glibc | Apple silicon / Intel |
| CPU, RAM, disks, network, processes | ✓ | ✓ | ✓ |
| GPU data | Windows counters; NVIDIA via `nvidia-smi`; extra sensors via [LibreHardwareMonitor](docs/SETUP.md#librehardwaremonitor-on-windows) | NVIDIA / AMD; Intel clock | Apple silicon, when exposed by macOS; discrete AMD GPUs and eGPUs in Intel Macs |
| Media | System media sessions | `playerctl` | `nowplaying-cli`; Spotify / Music fallback |
| Volume | Native | `wpctl` / `pactl` | System output; availability varies by device |
| Agent interface | Tray icon + browser settings | Browser settings | Menu bar icon (PhoneBox.app) + browser settings |

Widgets depend on the host's hardware, installed tools and permissions. Advanced Control Deck features have
[their own platform requirements](docs/CONTROL-DECK.md). Windows on ARM requires Windows 11.
Musl Linux (such as Alpine) has no release build. See the [full compatibility table](docs/SETUP.md#what-works-where).

## Documentation

| Guide | Contents |
|---|---|
| [Installation and connections](docs/SETUP.md) | Setup options, warnings, manual and source installs, USB, Wi-Fi, Tailscale, updates, uninstall and troubleshooting |
| [User guide](docs/GUIDE.md) | Template gallery, widgets, AI integrations, editor, Claude Code prompts, webhooks and automation rules |
| [Appearance](docs/APPEARANCE.md) | Fonts, surfaces, presets, inheritance and live preview |
| [Control Deck](docs/CONTROL-DECK.md) | Audio, media, OBS, shortcuts, tasks, protocols, dependencies and platform limits |
| [Discord widget](docs/DISCORD.md) | Creating the Discord application, connecting it, controls and troubleshooting |
| [Slack widget](docs/SLACK.md) | Connecting Slack, what the widget shows and what stays private |
| [Home Assistant dashboard](docs/HOME-ASSISTANT.md) | Showing a Home Assistant dashboard on the panel, sign-in and addresses |
| [MQTT](docs/MQTT.md) | The broker connection, subscriptions, actions and the MQTT widget |
| [Klipper printers](docs/KLIPPER.md) | Snapmaker U1 and other Klipper printers with Moonraker, and the Klipper printer widget |
| [Bambu Lab printers](docs/BAMBU.md) | Connecting Bambu Lab printers on your network and the Bambu Lab printer widget |
| [OctoPrint printers](docs/OCTOPRINT.md) | OctoPi and other OctoPrint servers, and the OctoPrint printer widget |
| [Website status](docs/WEBSITES.md) | Checking your websites from the computer, the Website status widget and the "a website is down" rule |
| [Jellyfin](docs/JELLYFIN.md) | Connecting a Jellyfin server and the Jellyfin widget: now playing, continue watching and latest additions |
| [Steam widgets](docs/STEAM.md) | Steam friends and friend activity, and the Steam Web API key |
| [GitHub Copilot CLI](docs/COPILOT-CLI.md) | A Copilot CLI session's state on the panel, through its hooks and the webhook API |
| [QNAP NAS](docs/QNAP.md) | Running the agent in Container Station |
| [Development](docs/DEVELOPMENT.md) | Architecture, local demo, builds, tests, widget sources and isolated agent runs |
| [Contributing](CONTRIBUTING.md) | Contribution scope, review expectations, privacy and required checks |
| [Changelog](CHANGELOG.md) | Release history and unreleased changes |
| [Release checklist](docs/RELEASING.md) | Maintainer build, signing and publication workflow |

The [UMIDIGI BISON extras](extras/umidigi-bison) contain the reversible, no-root tune-up used on the original development phone.

The [Claude Code approval hooks extras](extras/claude-approve) are an optional pair of hook scripts
for faster phone card withdrawal and a no-timeout wait on top of the app's own built-in hook.

## Community add-ons

Add-ons are written and maintained by their authors. PhoneBox doesn't review or ship them. They run with your own
rights on the computer and can change PhoneBox settings through `PUT /api/settings`, so read what an add-on does
before you install it. `GET /api/settings` leaves out keys and tokens for them, but that is not a login: a program on
your computer can imitate the settings page.

| Add-on | What it does | What it sends outside the PC |
|---|---|---|
| [PhoneBox Games Tab](https://github.com/lucasaz/phonebox-games-tab) (Windows) | A Games page with live FPS, cover art and play time, through the push API and a Custom HTML widget | Store / Xbox apps' package names, with the Windows display language and region, to the Microsoft Store catalog (`displaycatalog.mp.microsoft.com`); Steam games' app IDs to the Steam store (`store.steampowered.com`), for the cover address; the phone loads cover images from Microsoft's image servers and from Steam's, whose URL contains the game's Steam app ID |
| [PhoneBox for GNOME](https://github.com/Gabrielmororo180/phonebox-gnome) (Linux, GNOME) | CPU and the Claude session quota in the GNOME top bar; a click opens the panel, with page tabs, right below it. Also works as a desktop widget | Nothing of its own; the panel it opens makes the same requests as on the phone, such as the weather from `api.open-meteo.com` (see [PRIVACY.md](PRIVACY.md)) |
| [Phonebox Keyboard Addon](https://github.com/Ultraalmir/Keyboard-Addon-for-PhoneBox) (Windows) | Global keyboard shortcuts for direct page navigation, plus Next / Previous controls and a tray settings panel | Nothing; it only calls the local agent on `127.0.0.1`|
| [PhoneBox Spellbox](https://github.com/OtosanX/phonebox-spellbox) (Windows) | A companion app and a WoW Forever add-on: spells, action bars, macros, items and pet controls on the panel, through the push API and a Custom HTML widget | Character and action-bar data, launcher labels and pictures you add, to your paired PhoneBox panels only; no other server |
| [DeskPane](https://github.com/tomarai85/deskpane) (iPhone, iOS 15+) | An unofficial iPhone app built from the iOS companion in [ios/PhoneBox](ios/PhoneBox/README.md), with an iOS look, built and signed by its author, not by PhoneBox; a [TestFlight beta](https://testflight.apple.com/join/9BQYYgP9) for people who don't build with Xcode (TestFlight itself needs iOS 16 or later) | Nothing of its own; the panel makes the same requests as in the Android app, such as the weather from `api.open-meteo.com` (see [PRIVACY.md](PRIVACY.md)). TestFlight sends crash reports, usage data such as session and install counts, and feedback you choose to send, to Apple and the developer |
| [PhoneBox Reminders](https://github.com/Varucard/phonebox-reminders) (Windows) | Reminders and alarms written in a note on the panel and shown as PhoneBox notifications, through the push API, Note, Pushed value and Custom HTML widgets. Adds one page and two shortcuts to the PhoneBox settings, a desktop shortcut that opens a window to manage reminders from the computer, a Startup shortcut with a background PowerShell process, one Task Scheduler task per reminder, and a copy of `config.json` (which can hold your PhoneBox keys) in its folder; its uninstaller removes all of them | Nothing; it only calls the local agent on `127.0.0.1` |
| [PhoneBox Homelab](https://github.com/Rontaro/phonebox-homelab) (Linux server, e.g. Raspberry Pi) | A Homelab page for a server on your network: machine stats, Docker containers, Sonarr / Radarr downloads, imports with posters and the coming week, Jellyfin, Pi-hole, Uptime Kuma, backup age, and alerts when a monitor goes down; optional Epic free games and Steam wishlist deals. A Python script (standard library) on the server pushes over the Wi-Fi webhook port with the certificate pinned by SHA-256, read by a Custom HTML widget; read-only towards the server and its services, it only writes its own cache and state in `~/.cache/phonebox-homelab` | The server's state to your PhoneBox PC over the Wi-Fi port; read-only requests to the services you configure on your network; the phone loads posters from the HTTPS URL Sonarr / Radarr give (usually `image.tmdb.org` / `artworks.thetvdb.com`), or through an image proxy if you set one in the widget; the URL says which title it is (`POSTERS=0` turns them off). Opt-in only: your country to the Epic Games Store (`store-site-backend-static.ak.epicgames.com`), your SteamID64 and wishlist app IDs to Steam (`api.steampowered.com`, `store.steampowered.com`) |
| [PhoneBox NOX9GO panels](https://github.com/Pacoaldev/phonebox-widget) (Bun) | Live NOX9GO gateway state on the panel: routing topology, requests in flight, combo flow, connection health, a provider HUD, a latency and incident radar, the context and completion ratio, a bottleneck watcher and a connection inspector, through the push API and Custom HTML widgets | The bridge connects to `NOX9GO_URL` and `PHONEBOX_URL`, both loopback by default. It reads the dashboard with a read-only device token (or the CLI token if supplied) and sends data to PhoneBox through `/api/push/<key>` and `/api/notify`. Changing either URL can send data or credentials to a different host. Paired panels display provider and model names, request and token counts, latencies, statuses, and dashboard alert text when notifications are enabled. |
| [PhoneBox FGO](https://github.com/Rontaro/phonebox-fgo) | A Fate/Grand Order (NA or JP) page and Home tile: the running events and campaigns, summon banners with a gallery of the featured servants, the daily reset and the weekly master missions. Two Custom HTML widgets that read the public Atlas Academy API from the phone; the optional installer adds one page, one tile and one shortcut | Nothing from the PC; the phone asks `api.atlasacademy.io` for game data and `static.atlasacademy.io` for pictures, the same requests for everyone, with no account or key. Small banners and pictures go through the public image resizer `wsrv.nl`, whose URL holds the Atlas Academy picture address (`--no-proxy` turns it off) |
| [PhoneBox CYD](https://github.com/mattabott/phonebox-cyd) (ESP32 "Cheap Yellow Display", Linux tested) | The panel on a 2.8" ESP32-2432S028R touchscreen connected by USB: seven fixed pages (Home, AI quotas, sessions and GitHub, system, processes, shortcuts, music) in English or Italian. Firmware for the board plus a Python bridge that reads the agent's local API on `127.0.0.1` and sends it over the serial port; touches control media, volume, mute and the shortcuts in your settings. The bridge reads PhoneBox's `config.json` directly and uses only the shortcuts, weather location and language from it (that file also holds your integration keys), and opens a local control port on `127.0.0.1:8781` for taps, toasts, backlight and screenshots on the display. It uses internal agent endpoints and was tested with 0.11.0 | The weather for the coordinates in PhoneBox's weather settings, from `api.open-meteo.com` every 10 minutes, a minute later after a failed request, or sooner when PhoneBox's settings change; nothing else. The display has no network access |
| [Polvo](https://github.com/FabioCastilho/phonebox-pet-polvo) (any system) | A character for the Pet widget: a pixel-art octopus who reads, types, runs tests and celebrates along with your AI coding sessions. Only PNG frames and a `pet.json` to copy into the `pets` folder (see [docs/PET-CHARACTERS.md](docs/PET-CHARACTERS.md)); no code runs | Nothing; the agent serves the frames to your paired panels only |
| [PhoneBox plane radar](https://github.com/christophe034/phonebox-plane-radar) (Windows, Linux, macOS; Python) | Plane radar page: live aircraft around your place on a map, with routes, filters and notifications for low passes, helicopters, rare or military aircraft; plus an animated rain radar page | Your place's coordinates to adsb.lol (or adsb.fi) every 15 s, nearby callsigns to adsbdb.com, rain tiles from RainViewer (optional); the place name and map area to OpenStreetMap once, at install |

## Security & privacy

The desktop settings server listens on `127.0.0.1:8765`, or on the port saved under **System → Local port**. USB
reaches the agent through `adb reverse` on a loopback port of its own, over TLS pinned like Wi-Fi, with a key the
phone app makes and the agent reads over adb.
Optional Wi-Fi uses HTTPS on port 8766 with a pinned certificate and a paired key. Settings and pairing endpoints
stay local. The phone requests configured actions by ID; commands and integration credentials stay on the computer.

PhoneBox has no telemetry, analytics or accounts of its own. Optional widgets and integrations contact external
services for weather, quotas, GitHub and other data, and the agent checks GitHub for updates.
Supported public feeds can fall back through the agent over USB when the phone has no internet.
The [privacy policy](PRIVACY.md) lists outbound connections and how to disable them.
Read the [security details](docs/GUIDE.md#security--privacy). To report a vulnerability, follow [SECURITY.md](SECURITY.md).

## Development

The agent uses **.NET 10**; the Android app uses **Kotlin and a WebView** with plain JavaScript widgets. The
optional iOS app is SwiftUI + `WKWebView` and reuses the Android panel assets; see
[ios/PhoneBox/README.md](ios/PhoneBox/README.md).
For Android builds, install **JDK 17** and **Android SDK Platform 35** (the SDK the app is built with; the app itself
runs on Android 5.0, API 21, and later).
Preview the panel and editor from source with Python 3, using simulated data:

```sh
python tools/demo-server.py
```

Open <http://127.0.0.1:8790/panel/> or <http://127.0.0.1:8790/settings/>.
See [development commands](docs/DEVELOPMENT.md#development) for running the agent, building the APK and testing changes.
Contributions are welcome; start with [CONTRIBUTING.md](CONTRIBUTING.md).

## Code signing policy

Free code signing provided by [SignPath.io](https://about.signpath.io/), certificate by
[SignPath Foundation](https://signpath.org/).

- **Windows agent:** SignPath Foundation accepted the project and a test-signed build passed; releases stay unsigned
  until the Foundation's release certificate is issued.
  The intended signing target is `PhoneBoxAgent.exe` in the `win-x64` and `win-arm64` release zips, built by the
  [release workflow](.github/workflows/release.yml). Every signing request requires manual approval.
  Bundled runtime and library notices are in [THIRD-PARTY-NOTICES.txt](agent/PhoneBox.Agent/THIRD-PARTY-NOTICES.txt).
- **Android app:** release APKs use the project's own signing key, independently of SignPath.
- **Team roles:** committer, reviewer and signing approver: [ersinkoc](https://github.com/ersinkoc).
  Pull requests from other contributors are reviewed before merging.
- **Privacy:** see the [privacy policy](PRIVACY.md).

## Thanks

People who tested PhoneBox on their own hardware:

- [anandyakshit](https://github.com/anandyakshit): Android 7 support, on an Android 7.1.1 phone ([#73](https://github.com/ersinkoc/phonebox/issues/73)).

## Sponsor

<!-- sponsor: WrongStack -->
<p align="center">
  <a href="https://wrongstack.com">
    <img src="docs/sponsors/wrongstack.svg" width="900" alt="Sponsored by WrongStack — open-source AI coding with durable memory and multi-agent workflows. Explore wrongstack.com.">
  </a>
</p>
<p align="center">
  <strong>Supported by <a href="https://wrongstack.com">WrongStack</a></strong> ·
  An open-source AI coding agent that remembers your codebase.<br>
  <a href="https://wrongstack.com"><strong>Explore WrongStack →</strong></a> ·
  <a href="https://github.com/wrongstack/wrongstack"><strong>View on GitHub &amp; give it a star ★</strong></a>
</p>
<!-- /sponsor: WrongStack -->

## Star History

<a href="https://www.star-history.com/#ersinkoc/phonebox&Date">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/svg?repos=ersinkoc/phonebox&type=Date&theme=dark">
    <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/svg?repos=ersinkoc/phonebox&type=Date">
    <img alt="Star history of ersinkoc/phonebox" src="https://api.star-history.com/svg?repos=ersinkoc/phonebox&type=Date">
  </picture>
</a>

## License

[MIT](LICENSE)
