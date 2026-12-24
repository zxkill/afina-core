<p align="center">
  <img src="source/android/app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" width="96" height="96" alt="Afina Core icon">
</p>

# Afina Core

**A voice assistant and a local HTTPS server in one Android app.**
Afina listens for the wake word “Afina”, answers with speech, runs phone
commands and talks to an LLM with no API key or setup. The server is reachable
by clients on the local network over TLS, and 12 official modules — from
weather and memory to personal projects, strategy and presence — are installed
from a catalog separately from the core. The “Now” dashboard shows large
Speak, Chat, Afina and All capabilities actions, pinned shortcuts and a search
over installed modules and actions.

[Русский](README.md) · **English**

> **Current focus.** The server, its built-in dashboard and modules are developed
> as one app. The Android client `afina-clients` is paused and is not a
> compatibility target; see `afina-clients/docs/PAUSED.md`.

[![Latest release](https://img.shields.io/github/v/release/zxkill/afina-core?style=flat-square&label=release&color=7c5cff)](https://github.com/zxkill/afina-core/releases/latest)
[![Build](https://github.com/zxkill/afina-core/actions/workflows/android.yml/badge.svg?branch=main)](https://github.com/zxkill/afina-core/actions/workflows/android.yml)
[![Android 9+](https://img.shields.io/badge/Android-9%2B-3ddc84?style=flat-square&logo=android&logoColor=white)](https://github.com/zxkill/afina-core#installation)
[![ARM64](https://img.shields.io/badge/ABI-arm64--v8a-important?style=flat-square)](https://github.com/zxkill/afina-core#installation)
[![API v1](https://img.shields.io/badge/API-v1-0ea5e9?style=flat-square)](docs/CLIENT_PROTOCOL.md)

[**Download APK**](https://github.com/zxkill/afina-core/releases/latest) ·
[Update manifest](https://github.com/zxkill/afina-core/releases/latest/download/manifest.json) ·
[Documentation](docs/) ·
[Minimal client](examples/minimal_client)

---

## What Afina can do

- **Listens and speaks on the device.** GigaAM transcribes speech, Silero
  renders replies, and VAD plus speaker verification run locally. Everyday
  commands do not need the internet.
- **Understands natural language.** “What time is it?”, “set a timer for 10
  minutes”, “turn on the flashlight”, “what is on my calendar tomorrow”,
  “find Mom’s contact” — routing, phone tools and confirmations are built in.
- **Answers through an LLM with no key.** The default is the free
  `kilo-auto/free` profile, which routes each request to an available model.
  The `pollinations-free` fallback takes over automatically when the first
  gateway is unavailable.
- **Accepts your own provider.** Any OpenAI-compatible API: base URL, model,
  key, budget limits and per-task profiles.
- **Acts as a home server.** HTTPS on port `8443`, a self-signed certificate,
  one-time pairing codes, REST and WebSocket APIs for clients.
- **Extends with modules.** 12 official modules — Weather, Memory, Mail,
  Shopping, Tasks, Curiosity, Personal projects, Routines, Growth, Strategic
  partner, Life and Perception — are downloaded as signed packages and update
  independently from Afina Core.
- **Gives quick access.** The Now screen immediately shows time, state, reply
  and the Speak, Chat, Afina and All capabilities actions. Useful modules and
  sections can be pinned on the first screen, while search over installed
  modules and actions opens a module panel or a module description with ready
  topics for a dialogue.
- **Builds its dashboard from widgets.** Installed modules never take over the
  screen automatically: add, remove, resize and reorder widgets in edit mode.
- **Updates itself.** It checks GitHub Releases at startup and hourly,
  downloads the APK, verifies size, SHA-256 and signature, then opens the
  Android installer.
- **Speaks two languages.** The interface switches between Russian and English
  in **Features → Interface language** without a restart. Voice models remain
  Russian for now.
- **Keeps data on your phone.** History, memory, settings and keys stay local;
  only the request text and the context you allow are sent to the cloud.

## Screenshots

The updated 0.10.0 quick-access screenshots use the Russian interface; older
screenshots below show the English interface. The Russian README also uses
Russian screenshots.

| Now screen | Talking to Afina |
|---|---|
| ![Now screen: time, state, reply, quick actions and pinned items](docs/screenshots/01-dashboard.png) | ![Chat: a question and an LLM answer](docs/screenshots/en/02-chat.png) |
| Large Speak, Chat, Afina and All capabilities actions, plus pinned modules and sections. | A normal question, a streamed answer and on-device speech. |

| All capabilities | Module without a panel |
|---|---|
| ![All capabilities: search over installed modules and actions, quick destinations](docs/screenshots/09-all-capabilities.png) | ![Weather module: description, action, examples and editable topic field](docs/screenshots/10-module-weather.png) |
| Search over modules and actions; the star pins an item on the Now screen. | A module without a panel shows actions, examples and an editable topic for chat. |

| Personal projects panel | Routines panel |
|---|---|
| ![Personal projects module panel with status and team overview](docs/screenshots/11-projects-panel.png) | ![Routines module panel with environment, sources and rules](docs/screenshots/12-routines-panel.png) |
| A module with a panel opens directly on the selected panel. | Panels and their actions come from signed modules. |

| Features | Module catalog |
|---|---|
| ![Features: voice, models, modules and security](docs/screenshots/en/03-capabilities.png) | ![Module catalog: signed Afina extensions](docs/screenshots/en/05-modules.png) |
| Voice, models, module catalog, phone functions and access. | 12 official modules install separately and update from the catalog. |

| Voice activation | Speech and voice |
|---|---|
| ![Voice activation: wake word, threshold and known voices](docs/screenshots/en/06-voice.png) | ![Speech and voice: local Silero, speed and synthesis check](docs/screenshots/en/07-speech.png) |
| The “Afina” wake word, mic sensitivity and voice verification. | Local Silero, voice selection, speed and a synthesis check. |

**Keyless language models**

![Language models: the free Kilo Auto Free and Pollinations Free profiles](docs/screenshots/en/04-llm.png)

Two built-in profiles: Kilo Auto Free as the default and Pollinations Free as
the fallback. Both work without an account or key; your own provider is added
next to them.

**On a larger screen**

![Afina dashboard in landscape orientation](docs/screenshots/en/08-landscape.png)

The same UI on the Fold 5 inner screen in landscape.

## How it works

```mermaid
flowchart LR
    U["Phone microphone"] --> W["“Afina” wake word<br/>VAD + speaker check"]
    W --> A["GigaAM ASR<br/>on device"]
    A --> R["Router<br/>command / dialogue"]
    R --> T["Phone tools<br/>time, calendar, contacts"]
    R --> L["LLM gateway<br/>Kilo → Pollinations"]
    L --> P["Your provider<br/>OpenAI-compatible API"]
    T --> S["Silero TTS<br/>on device"]
    L --> S
    S --> U
    R --> DB["SQLite: history,<br/>memory, settings"]
    C["LAN clients"] <-->|"HTTPS 8443 + TLS"| API["REST / WebSocket API"]
    API --> R
```

The core is an Android app written in Kotlin and Jetpack Compose. It runs a
foreground service with a local HTTPS server, keeps state in SQLite and exposes
a control panel on the phone itself. LAN clients pair by comparing the TLS
fingerprint and entering a one-time code.

## Installation

1. Download `AfinaCore-<version>.apk` from
   [GitHub Releases](https://github.com/zxkill/afina-core/releases/latest).
2. Open it on a phone running **Android 9+** with an **ARM64** CPU. Allow
   installs from the browser or file manager when Android asks.
3. Launch **Afina** and create the owner: a login name and a password of at
   least 8 characters.
4. Allow the microphone and notifications. For voice features, keep the app
   open on Wi-Fi during the first launch: speech models download automatically
   (about **0.5 GB**; reserve 1 GB of free space).
5. Say “**Afina, what time is it**”, tap **Speak** or **Chat** on the Now
   screen — or open **All capabilities → Chat** and type a question.

> **Note:** this is an early public release. You can export a backup in
> **Features → Security**, but moving from a debug build signed with a
> different key requires a clean install.

## First launch

- **The owner** is created once and can add family members with roles.
- **Speech models** download automatically; progress is shown in the overview
  and settings.
- **The language model** is already selected: Kilo Auto Free. No key is
  needed. If the gateway returns an error, Afina retries through Pollinations
  Free.
- **Voice activation** is enabled by default. After a reboot, open Afina once:
  Android only lets a visible app start the microphone service.
- **Your provider** is added in **Features → Language models**: pick a
  template or enter a base URL, model and key, then make it the default.

## Voice

- “Afina” wake word with adjustable sensitivity and threshold.
- On-device GigaAM v4 recognition (CTC and streaming RNN-T).
- Silero synthesis with selectable voice, speed and word pronunciation.
- Voice enrollment for the owner and family members.
- “Known voices only” mode rejects commands from other speakers.
- VAD and the playback queue work without the cloud.

## Language models

| Profile | Model | Key | Purpose |
|---|---|---|---|
| `kilo-free` | `kilo-auto/free` | none | default, automatic free-model routing |
| `pollinations-free` | `openai-fast` | none | fallback for geo or rate errors |
| your profile | any | yours | OpenAI-compatible API |

Free gateways have limits and may change their model pool. For reliable daily
use, add your own provider and key: select it in the panel and keep the
built-in profiles as fallbacks. Keys are stored encrypted and are never
returned by the API.

## Modules and phone functions

**Built into the core:** time and date, battery, volume, flashlight, alarms and
timers, calendar, contacts and Android settings. Calendar, contacts and
flashlight permissions are granted in **All capabilities → Phone functions**.

**From the catalog (12 official modules):**

| Module | What it does | Repository |
|---|---|---|
| **Weather** | Current conditions, hourly rain outlook and 16-day forecast via Open-Meteo | [afina-module-weather](https://github.com/zxkill/afina-module-weather) |
| **Memory** | Personal facts, timeline, decisions, experience, two diaries and search | [afina-module-memory](https://github.com/zxkill/afina-module-memory) |
| **Mail** | Gmail over OAuth: summary, search, cleanup and a read-only feed for other modules | [afina-module-email](https://github.com/zxkill/afina-module-email) |
| **Shopping** | Personal shopping list, voice capture and a dashboard widget | [afina-module-shopping](https://github.com/zxkill/afina-module-shopping) |
| **Tasks** | Reminders, commitments, initiative, summaries and a flexible day plan | [afina-module-tasks](https://github.com/zxkill/afina-module-tasks) |
| **Curiosity** | Own topics, public sources, isolated lab and research journal | [afina-module-curiosity](https://github.com/zxkill/afina-module-curiosity) |
| **Personal projects** | Goals, bounded authority, offers, team and result verification | [afina-module-projects](https://github.com/zxkill/afina-module-projects) |
| **Routines** | Environment, sources, rules, comfort and a management panel | [afina-module-routines](https://github.com/zxkill/afina-module-routines) |
| **Growth** | Persona and habits, learning, biography, mentoring and meeting the past | [afina-module-growth](https://github.com/zxkill/afina-module-growth) |
| **Strategic partner** | Goals and hypotheses, scenarios, expert council, decisions and a digital twin | [afina-module-strategy](https://github.com/zxkill/afina-module-strategy) |
| **Afina in life** | Presence, attention, responsibility, nodes, avatar and room | [afina-module-life](https://github.com/zxkill/afina-module-life) |
| **Afina, look** | Perception, spatial memory, skills, AR and a virtual body | [afina-module-perception](https://github.com/zxkill/afina-module-perception) |

Install from **All capabilities → Module catalog** (or the Module catalog button
at the bottom of All capabilities). The laboratory `experiments` module is
local and is not part of the public catalog. Module packages are signed with the
catalog key. Afina verifies the archive SHA-256, the Ed25519 signature and the
`classes.dex` SHA-256 at install time and on every launch. Module code runs
inside the core process, so only the official catalog key is accepted. See
[docs/INTEGRATIONS.md](docs/INTEGRATIONS.md).

## Clients and API

A third-party client connects to `https://<phone-ip>:8443`:

1. Compare the TLS certificate fingerprint with the **Devices** screen.
2. Create a one-time code in the panel and call `POST /v1/devices/register`.
3. Log in with the account PIN: `POST /v1/auth/login`.
4. Read `GET /v1/capabilities` and send commands to `POST /v1/query`.

Main endpoints: `/health`, `/v1/status`, `/v1/capabilities`, `/v1/query`,
`/v1/voice`, `/v1/confirm`, `/v1/ws/device`, `/v1/ws/stream`. The full contract
is in [docs/CLIENT_PROTOCOL.md](docs/CLIENT_PROTOCOL.md) and
[docs/openapi.yaml](docs/openapi.yaml). A dependency-free working example is in
[examples/minimal_client](examples/minimal_client).

## Updates

A release build checks
`https://github.com/zxkill/afina-core/releases/latest/download/manifest.json`
at server startup and then hourly. **Overview → Updates** offers a manual
check. Before installing, Afina verifies the package, version, size, SHA-256
and APK signature. The first update asks Android for permission to install
from Afina.

Manifests and APKs are published to GitHub Releases automatically on a `v*`
tag. To ship your own build, see [docs/RELEASING.md](docs/RELEASING.md); the
version history is in [CHANGELOG.md](CHANGELOG.md).

## Security and privacy

- Speech, history, memory and settings live on the phone.
- The TLS certificate and fingerprint are created on first launch; clients
  must compare the fingerprint before pairing.
- One-time pairing codes, device tokens, PINs and action confirmations.
- Replay protection on mutating requests.
- Roles, personal and family spaces, audit log and command journal.
- LLM keys are encrypted; the API returns only a mask.
- Only the request text and the allowed context reach a cloud model.

## Building from source

You need **JDK 17**, **Android SDK Platform 35** and **Build Tools 35.0.0**.
Point to the SDK with `ANDROID_HOME` or `source/android/local.properties`.

```bash
cd source/android
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

On Windows use `gradlew.bat`. The APK lands in
`source/android/app/build/outputs/apk/debug/`. Release builds are signed with
a key from environment variables; see [docs/RELEASING.md](docs/RELEASING.md).

## Repository layout

```text
source/android/      Android app and local server
docs/                API, client protocol, module catalog
modules/             Catalog manifest and module public key
examples/            Minimal Python client
scripts/             Release tooling and checks
third_party/         Native dependencies and their sources
licenses/            Third-party license texts
```

## Documentation

- [Client protocol](docs/CLIENT_PROTOCOL.md)
- [HTTP API and OpenAPI](docs/API_SPEC.md)
- [Module catalog](docs/INTEGRATIONS.md)
- [Server panel](docs/SERVER_PANEL.md)
- [Releasing and updates](docs/RELEASING.md)
- [Version history](CHANGELOG.md)
- [Contributing](CONTRIBUTING.md)
- [Security](SECURITY.md)
- [Third-party components](THIRD_PARTY_NOTICES.md)

## Limitations

- Android 9+ and ARM64 only; emulators and x86 are not supported.
- The first launch needs internet access to download speech models.
- Free LLM gateways have limits and may be unavailable on some networks.
- The Gmail module needs OAuth and access to a Google account.
- The interface is Russian and English; voice models and most detailed docs are
  currently Russian. The Russian README is [README.md](README.md).

## Contributing

Issues and pull requests are welcome. For a bug report, include the version
from **Features → Diagnostics**, the phone model and reproduction steps.
Never post PINs, tokens, keys or personal data. Run
`:app:testDebugUnitTest` before opening a PR. Read
[CONTRIBUTING.md](CONTRIBUTING.md); security reports go through
[SECURITY.md](SECURITY.md).

## License

No separate license has been chosen for the core code yet. Third-party
libraries and models keep their own licenses; see
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) and the `licenses/` directory.
If you want to use Afina in a commercial product, open an issue to discuss
terms.
