# AmbiHue Sync

**Extend your Philips Ambilight TV to Philips Hue lights — directly from the TV over your local LAN.**
No Hue Sync Box, no PC, no cloud, no subscription.

[![Build APK](https://github.com/Paul-Alexis22/ambihue-sync/actions/workflows/build.yml/badge.svg)](https://github.com/Paul-Alexis22/ambihue-sync/actions/workflows/build.yml)
[![Latest Release](https://img.shields.io/github/v/release/Paul-Alexis22/ambihue-sync)](https://github.com/Paul-Alexis22/ambihue-sync/releases/latest)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
[![Android API 26+](https://img.shields.io/badge/Android%20TV-API%2026%2B-3DDC84)](android/app/build.gradle.kts)

<!-- [TO COMPLETE: Replace with a 6-8s loop GIF/MP4 showing the Philips TV + Hue lights reacting in real time with the Salon 2.5D mobile preview inset] -->
<p align="center">
  <img src="docs/screenshots/tv-ready.jpg" width="720" alt="AmbiHue Sync running on Philips Android TV">
  <br>
  <em>[TO COMPLETE: Live demo GIF — Philips Ambilight TV synced to Hue lights + Salon 2.5D live preview]</em>
</p>

## Why this exists

Philips / TP Vision removed the built-in **Ambilight+Hue** feature from newer Philips Android TV / Google TV models (2023+). Official alternatives either require external HDMI hardware (which cannot capture built-in TV apps like Netflix, YouTube, or Plex) or a dedicated PC/Raspberry Pi running 24/7.

AmbiHue Sync runs as a lightweight foreground service (~700 KB R8-minified APK) directly on the TV: it reads Ambilight edge colours from the local Philips JointSpace v6 API and streams them to your Hue Bridge via **Hue Entertainment API v2 (DTLS 1.2 PSK over UDP 2100)**.

| Approach | Works with built-in TV apps (Netflix/YouTube/Plex) | Extra hardware needed | 100% local LAN | Cost |
| :--- | :---: | :---: | :---: | :--- |
| **AmbiHue Sync** | Yes | None (runs on TV) | Yes | Free (MIT) |
| Philips Hue Play HDMI Sync Box | No (external HDMI only) | Sync Box | Yes | ~250 € |
| PC / Pi capture (Hyperion / Hue Sync PC) | No (external capture card) | PC / Pi + grabber | Yes | 80–200 € + power |

## Features

- **Real-time Ambilight → Hue sync (~25 fps):** reads the TV's `processed` Ambilight layer (auto-fallback to `measured`) and streams over Hue Entertainment DTLS 1.2 PSK (AEAD GCM suites only, bounded 5 s handshake timeout). Automatically hands lights back and restores your previous Hue scene when Ambilight or the TV turns off.
- **Zero-CPU standby & TV-friendly footprint:** cooperative passive sleep (`SyncWakeup`) when the screen is off or sync is paused (0 wakeups/hour), reusable hot-loop buffers (`Mapper` / `Smoother`) to avoid GC pauses during 4K/HDR playback, batched CLIP v2 startup (`Hue.Catalog`), and exponential backoff on LAN errors.
- **TV D-pad controls:** Pause/Resume, cycle presets, and 2-step QR token rotation directly from the TV remote.
- **Embedded mobile web UI (EN / FR, PWA):** scan the TV QR code to open the local 4-tab web interface (*Home*, *Colours*, *Lights*, *System*) — no companion app required.
- **Live "Salon 2.5D" visualizer:** real-time 4-view SVG preview (*2.5D Room*, *3/4 Angle*, *Front*, *Top*) driven by your Hue Entertainment Area's actual 3D `(x, y, z)` coordinates (supporting multi-bulb fixtures and continuous Gradient ribbons), with automatic layout refresh while open and tap-to-identify blinking per lamp.
- **Fine colour tuning & Gradient strips:** 6 built-in presets (*Cinema*, *Ambilight Max*, *Gaming / Sports*, *Relaxed*, *Night*, *Default*) + custom presets, interactive response curve, inline `i` help tooltips on every colour/fine-tuning control, OLED black floor with warm tint, automatic night schedule, per-light enable/gain overrides, JSON config export/import, and 5-point Gradient strip support (*Fast* 3-segment DTLS or *Precise* 5-point CLIP v2 REST).
- **Intermission mode (automatic movie-pause lighting):** detects frozen pictures and gently brings up a warm 2700K glow on rear sofa lights (or all lights) after a configurable delay, fading back to live Ambilight as soon as playback resumes — with a one-tap *Pause / Enable* button right on the *Home* screen.
- **Local automation API:** `POST /api/toggle` and `GET /api/state` with built-in copyable snippets for **Home Assistant**, **Android** shortcuts, and `curl`.
- **Hardened for home LANs:** TOFU X.509 SHA-256 TLS pinning for TV & Hue Bridge, Android Keystore AES-256-GCM at-rest encryption for credentials/tokens, `#t=` QR fragment + header-only `X-Token`, anti-DNS-Rebinding `Host`/`Origin`/Fetch Metadata guards, Slowloris deadline + per-IP connection cap + LRU rate-limiter, zero-`.innerHTML` DOM/SVG with CSP SHA-256 + `require-trusted-types-for 'script'`, and Android Auto Backup exclusions.

## Compatibility & Prerequisites

- **TV:** Philips Android TV / Google TV (Android 8.0 / API 26+) with Ambilight and local JointSpace v6 HTTPS API (`port 1926`) — confirmed tested on **Philips 65OLED950/12** (Ambilight 4-sided, Google TV).
  - Tested another Philips model? Share yours via the [TV Compatibility issue template](.github/ISSUE_TEMPLATE/tv_compatibility.yml).
- **Hue:** Philips Hue Bridge v2 (square model) with colour lights or Gradient strips and an **Entertainment Area** created in the Philips Hue app.
- **Network:** TV, Hue Bridge, and setup phone on the same local network.

## Quick Start

1. **Enable ADB debugging on the TV:**
   *Settings → System → About →* press **Build number** 7 times, then enable **USB / Network debugging** under *Developer options*.
2. **Install the latest APK** from [Releases](https://github.com/Paul-Alexis22/ambihue-sync/releases/latest) using Android Platform Tools (`adb` on Windows or Linux):
   ```bash
   adb connect <TV_IP>:5555
   adb install -r AmbiHueSync.apk
   ```
3. **Pair from your phone:**
   Open **AmbiHue Sync** on the TV, scan the displayed QR code with your phone, and follow the 5-step wizard (Hue Bridge link button → Entertainment Area → 4-digit TV PIN → TV size → test).

## Usage & Automation Examples

Once configured, Ambilight sync starts and stops automatically. To control AmbiHue Sync from scripts or **Home Assistant**, use the token shown in the mobile UI (*System → Shortcuts*).

### Toggle sync or switch preset via `curl`

```bash
# Toggle pause / resume
curl -sS -X POST "http://<TV_IP>:8099/api/toggle" \
  -H "X-Token: <YOUR_TOKEN>" \
  -H "Content-Type: application/json" \
  -d '{}'

# Switch directly to the Cinema preset and enable sync
curl -sS -X POST "http://<TV_IP>:8099/api/toggle" \
  -H "X-Token: <YOUR_TOKEN>" \
  -H "Content-Type: application/json" \
  -d '{"action":"resume","preset":"cinema"}'
```

Example JSON response:
```json
{
  "ok": true,
  "mode": "ambilight",
  "lastActiveMode": "ambilight",
  "activePreset": "cinema",
  "status": "SYNCING"
}
```

### Home Assistant `rest_command`

```yaml
rest_command:
  ambihue_toggle:
    url: "http://<TV_IP>:8099/api/toggle"
    method: POST
    headers:
      X-Token: "<YOUR_TOKEN>"
      Content-Type: "application/json"
    payload: '{"action":"toggle"}'
```

## Architecture

```mermaid
flowchart LR
    TV["Philips TV<br/>JointSpace v6 (HTTPS :1926)"] -->|"GET processed/measured<br/>(5–25 fps, TOFU TLS pin)"| Reader["SyncService<br/>ambihue-reader"]
    Reader --> Pipeline["Mapper → Smoother → LightControl → Intermission<br/>(reusable hot-loop buffers)"]
    Pipeline -->|"DTLS 1.2 PSK GCM<br/>(UDP :2100, ~25 fps)"| Bridge["Philips Hue Bridge v2"]
    Pipeline -->|"Optional 5-pt Gradient<br/>(CLIP v2 REST, 3 Hz)"| Bridge
    Phone["Phone / Home Assistant<br/>(LAN HTTP :8099, X-Token)"] <-->|"ETag/gzip UI & JSON API"| Web["WebConfig<br/>(embedded server)"]
    Web <--> Prefs["Prefs<br/>(AndroidKeyStore AES-256-GCM)"]
    Prefs <--> Reader
```

## Building from Source

Requires **JDK 17+** and **Android SDK 34**:

```bash
cd android
# Build release APK only
gradle --no-daemon assembleRelease

# Run unit/integration tests, lint, and build release APK
gradle --no-daemon testReleaseUnitTest lintRelease assembleRelease
```

- Release APK output: `android/app/build/outputs/apk/release/app-release.apk` (~700 KB, R8 minified & resource-shrunk).
- **Windows PowerShell helper script** ([`build-apk.ps1`](build-apk.ps1) — auto-detects JDK 17/21, applies Windows SSL truststore, downloads pinned Android CLI tools & Gradle 8.9 with SHA-256 verification, runs `testReleaseUnitTest` + `lintRelease` + `assembleRelease`, verifies APK signature, and copies to `AmbiHueSync.apk`):
  ```powershell
  .\build-apk.ps1
  ```
  If Windows PowerShell blocks script execution due to execution policy:
  ```powershell
  powershell -ExecutionPolicy Bypass -File .\build-apk.ps1
  ```
- **Git Bash / Linux helper script** ([`build.sh`](build.sh) — auto-detects JDK 17/21, Android SDK, and Windows SSL truststore):
  ```bash
  sh build.sh
  ```
- **Release signing:** supports CI environment variables (`SIGNING_KEYSTORE`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD`) or local `android/keystore.properties` (never committed), falling back to the debug keystore unless `REQUIRE_RELEASE_SIGNING=true`.
- Legacy reference prototype (Python): [`prototype/`](prototype/) — kept for historical reference only; the Android app is self-contained.
- Full version history: [`CHANGELOG.md`](CHANGELOG.md).

## Companion Apps (Philips Google TV Suite)

AmbiHue Sync is built alongside **QuickTouch** as part of a lightweight, 100% local open-source suite for Philips Ambilight Google TVs:

| App | Purpose | Network |
| :--- | :--- | :--- |
| **[AmbiHue Sync](https://github.com/Paul-Alexis22/ambihue-sync)** *(this repo)* | Extends Philips Ambilight TVs to Philips Hue lights in real time (~25 fps DTLS) with a 2.5D web UI | 100% local LAN |
| **[QuickTouch](https://github.com/Paul-Alexis22/philips-button-mapper)** | Remaps the Philips 9-dots remote key (`0 ms` launch + non-pausing Liquid Glass Mini-dock) | 100% offline |

## Roadmap

- [ ] Tested Philips TV compatibility matrix (community-submitted models)
- [ ] Updated screenshots & demo GIF reflecting the 4-tab UI and Salon 2.5D visualizer
- [ ] Optional release signing keystore in CI for seamless in-place APK upgrades
- [ ] *[TO COMPLETE: Any planned user-facing feature]*

## Contributing & Security

- Bug reports, TV compatibility reports, and pull requests are welcome — see [`CONTRIBUTING.md`](CONTRIBUTING.md) and [`AGENTS.md`](AGENTS.md).
- To report a security vulnerability privately, see [`SECURITY.md`](SECURITY.md).

## Credits & License

- Originally forked from [doc-clemens/ambihue-sync](https://github.com/doc-clemens/ambihue-sync).
- TV pairing protocol builds on the public [Pylips](https://github.com/eslavnov/pylips) project.
- Licensed under the **MIT License** — see [`LICENSE`](LICENSE).

---
<sub>Unofficial project, not affiliated with or endorsed by Philips, TP Vision, or Signify. Philips, Ambilight, and Hue are registered trademarks of their respective owners.</sub>
