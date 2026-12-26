# AGENTS.md — AmbiHue Sync

Concise onboarding guide for AI coding assistants starting from a blank conversation.

## 1. Project Overview & Owner Context

- **What it is:** AmbiHue Sync is a lightweight Android TV / Google TV app (Kotlin, `minSdk 26`, `targetSdk 34`, JDK 17) for Philips Ambilight TVs. It reads Ambilight edge colours directly from the TV over the local Philips JointSpace API and streams them to Philips Hue lights using Hue Entertainment API v2 (DTLS 1.2 PSK over UDP 2100) plus optional CLIP v2 REST updates for 5-point Gradient strips. **100% local LAN — no PC, no hub, no cloud.**
- **Repository:** `Paul-Alexis22/ambihue-sync` (fork of `doc-clemens/ambihue-sync`). Active branch: `feature/adaptation`. Package: `io.github.doc_clemens.ambihue`.
- **Release history:** `v0.1.0` (FR localization, prototype tuning, HTTPS safety), `v0.2.0` (presets, JSON export/import, per-light controls, OLED black floor, night mode, test suite), `v0.3.0` (diagnostics console, interactive response curve, preserve hue, Pause/Resume, PWA, QR token rotation), `v0.4.0` (security hardening, stability & hot-loop performance), `v0.5.0` (TV D-pad controls, `POST /api/toggle` + shortcut generator, `GET /api/live`, `POST /api/lights/identify`), `v0.5.1` (3D Hue `(x, y, z)` coords + top-down view), `v0.5.2` (**Salon 2.5D** visualizer, watched-only automatic live Hue layout refresh, `channel_id`-ordered multi-segment strips, French changelog & `AGENTS.md`), `v0.6.0` (4-tab bottom navigation bar, Ambilight Cinema theme with live dual-tone `.ambi-aura` backdrop, watched-only tab polling), `v0.7.0` (faithful 4-view Salon 2.5D with 2-layer static/dynamic SVG caching, hybrid fixture anchoring, and delegated identify handlers), and `v0.7.1` (zero-`.innerHTML` DOM/SVG security hardening across the entire embedded web UI, CSP `require-trusted-types-for 'script'`, and static anti-XSS tests).
- **Owner preferences & rules:**
  - Respond in clear, concise **French** (limit technical jargon when explaining user-facing features). UI is bilingual FR/EN (auto-detected). `README.md` is in French.
  - **No Apple ecosystem:** the owner does not use Apple products. Do not propose or mention iOS, Siri, HomeKit, macOS, or `brew`. Automation/shortcuts target **Android**, **Home Assistant**, and `curl`; install docs cover Windows/Linux ADB.
  - **Never commit, push, or create tags** unless explicitly asked by the user.

## 2. Repository Map

```text
.github/workflows/build.yml                 # CI: testReleaseUnitTest, lintRelease, assembleRelease, tag v* release
README.md                                   # French docs & release-by-release changelog
AGENTS.md                                   # This file
build-apk.ps1                               # Optional Windows local build script
prototype/                                  # Legacy Python reference (ambihue.py, hue.py, philips_tv.py)
docs/screenshots/                           # TV & phone UI screenshots used by README.md
android/
  settings.gradle.kts                       # DO NOT MODIFY in repo
  app/build.gradle.kts                      # Dependencies: zxing, bctls/bcprov 1.78.1, junit 4.13.2, org.json
  app/src/main/AndroidManifest.xml          # Foreground service (specialUse), TV launcher
  app/src/main/res/xml/backup_rules.xml     # Excludes sensitive prefs from Android Auto Backup
  app/src/main/res/xml/data_extraction_rules.xml
  app/src/main/assets/web/index.html        # Single-file embedded phone UI (wizard, 4-tab Ambilight settings, curve, Salon 2.5D)
  app/src/main/java/io/github/doc_clemens/ambihue/
    MainActivity.kt                         # TV screen: QR code + 3 D-pad buttons (Pause/Resume, Preset, 2-step QR rotate)
    SyncService.kt                          # Foreground service, reader thread, ambihue-layout watcher, DTLS/REST loop
    JointSpace.kt                           # Philips TV HTTPS API (pairing, topology, processed/measured colour layers)
    Hue.kt                                  # Hue bridge REST (CLIP v2), Hue.area(id), HueStream (DTLS 1.2 PSK)
    Mapper.kt                               # Spatial mapping from Ambilight zones to Hue channel positions & strip extents
    Gradient.kt                             # GradientDriver (5-point REST updates in "precise" mode)
    Tuning.kt                               # PrefClassifier, NightSchedule, LightControl, Presets, ConfigCodec
    LiveVisualizer.kt                       # Thread-safe live snapshot store, 3D coords, detectLayoutChange, identify overlay
    Diagnostics.kt                          # Live metrics (read/change/send FPS, latency, recent errors)
    WebConfig.kt                            # Embedded LAN HTTP server, CSP SHA-256, auth, REST API routes
    Prefs.kt                                # SharedPreferences wrapper (CSPRNG token, pairing, tuning, presets, night mode)
    Net.kt                                  # TLS helper, local-IP SSRF guard (isLocalIpLiteral), Net.t(fr, en)
    TvInfo.kt                               # TV model detection & screen-width estimation
  app/src/test/java/io/github/doc_clemens/ambihue/
    DiagnosticsTest.kt
    HueIntegrationTest.kt
    InMemorySharedPreferences.kt
    JointSpaceIntegrationTest.kt
    LiveVisualizerTest.kt                   # Live snapshots, 3D extraction, identify, layout change, Hue.area loopback test
    PipelineIntegrationTest.kt
    SmootherTest.kt
    TuningUnitTest.kt
    WebConfigIntegrationTest.kt             # Auth, CSP, SSRF/Fetch Metadata, /api/live, /api/toggle, /api/lights/identify
```

## 3. Architecture & Data Flow

1. **Sync pipeline (`SyncService.kt`):**
   - `JointSpace` reader thread (`ambihue-reader`) polls the TV `processed` layer (auto-falls back to `measured` if all-zero, rechecking `processed` every 3 s) at `targetFps` (5–25 fps).
   - `Mapper` weights Ambilight screen zones (`left`, `top`, `right`, `bottom` or virtual `vbottom`) onto Hue channels using `(x, z)` and optional physical strip geometry.
   - `Smoother` applies EMA smoothing, scene-cut detection, gamma, saturation, white balance, OLED black floor (`minBrightness` + warm tint), optional `preserveHue` (> 100%), and `NightSchedule` multipliers.
   - `LightControl` applies per-light enable/gain overrides.
   - `LiveVisualizer.applyIdentifyOverlay` / `applyIdentifyToGradient` pulses white/black during visual identification (fast-path returns the exact input reference when idle).
   - Output sends to `HueStream` (DTLS-PSK ~25 fps, default `fast` mode) and optionally `GradientDriver` (5-point REST in `precise` mode).
2. **Automatic live layout refresh (`SyncService.kt`, `Hue.kt`, `LiveVisualizer.kt`):**
   - Daemon thread `ambihue-layout` polls `Hue.area(area.id, close = true)` every **3 s** only while `/api/live` is watched (zero background polling when the preview is closed; positions are also loaded on every session start).
   - `LiveVisualizer.detectLayoutChange(prev, curr, epsilon = 0.005f)`:
     - `MOVED` → atomically swaps `channelPositionsRef`, queues `pendingChannelsRef`, sets `mapperDirty = true` (updates both the Salon 2.5D view and Ambilight colour mapping with zero stream interruption).
     - `TOPOLOGY_CHANGED` (channels added, removed, or IDs swapped) → sets `sessionDirty = true` to restart the session cleanly.
     - `NONE` → no-op.
3. **Embedded phone UI (`WebConfig.kt` + `index.html`):**
   - Served over HTTP on the LAN; requires the secret QR token (`?t=...` saved to `localStorage`, sent via `X-Token`).
   - Organized as a **4-tab fixed bottom bar** (`#tabbar` outside `<main>`, `role="tablist"` with roving `tabindex` & `ArrowLeft`/`ArrowRight`/`Home`/`End` support): **Accueil** (`home`), **Couleurs** (`colors`), **Lampes** (`lights`), and **Système** (`system`); hidden on wizard screens.
   - **Ambilight Cinema styling:** deep obsidian dark (`#0b0d14` / `#141824`) + crisp light (`#f4f6fa` / `#ffffff`), luminous cyan-azure accent (`#2bb8ff` / `#0074cc`), 2 px `--ambi-grad` spectrum hairline on the bottom bar, Ambilight gradient response curve (`#curve-ambi`), and subtle `.ambi-aura` dual-tone top wall-wash synced live to TV left/right edges while on `home`.
   - **Watched-only tab polling:** `liveTimer` (`/api/live` every 450 ms) runs **only** while on `home` and `!document.hidden` (stopping immediately on tab switch / backgrounding and discarding stale in-flight responses so `ambihue-layout` stays idle); `diagTimer` runs only on `system` when `#diag-det` is open and visible; `lights` auto-loads `/api/lights` on first visit.
   - Includes the **Salon 2.5D** live visualizer (4 views: default `iso`, `threeq` 3/4 angle, `front`, `room`), dark matte stage `#131722`, faithful lounge layout (2-cushion corduroy chaise sofa, kidney oak coffee table, 45° diagonal tiles, asymmetric left windows, open right side, symmetric 4-spot TV & rear fixtures), **2-layer caching** (`buildLiveStaticView` builds `#lv-room`/`#lv-furn` once per view switch; `renderLiveVisualizer` mutates gradients/fills in place and updates only `#lv-wash`, `#lv-lamps`, `#lv-defs-strips`, and in-place `#live-pills`), hybrid wall-fixture anchoring with automatic 3D detachment on move, delegated click/keyboard identify listeners, continuous multi-segment strip ribbons, and dimmed/slashed disabled lamps.

## 4. Embedded Web API (`WebConfig.kt`)

- **Public routes (no token):** `GET /`, `GET /manifest.webmanifest`, `GET /icon.svg`.
- **Authenticated `GET` routes (`X-Token`):** `/api/state`, `/api/areas`, `/api/lights`, `/api/strips`, `/api/config/export`, `/api/diagnostics`, `/api/live`.
- **Authenticated `POST` routes (`X-Token`):** `/api/hue/discover`, `/api/hue/pair`, `/api/area`, `/api/tv/request`, `/api/tv/grant`, `/api/settings`, `/api/preset/apply`, `/api/preset/save`, `/api/preset/delete`, `/api/config/import`, `/api/diagnostics/reset`, `/api/token/rotate`, `/api/toggle`, `/api/lights/identify`, `/api/reset`.

## 5. Critical Invariants & Pitfalls

- **CSP SHA-256 & Trusted Types on `index.html`:** `WebConfig.computeHtmlCsp()` hashes the single inline `<script>...</script>` block and enforces `require-trusted-types-for 'script'` (`style-src 'unsafe-inline'` is permitted). Always keep **strictly 1 `<script>` and 1 `</script>`**, **0 inline HTML `on*=` attributes**, and **0 DOM XSS sinks** (never use `.innerHTML`, `.outerHTML`, `insertAdjacentHTML`, `DOMParser`, `createContextualFragment`, `document.write(`, `eval(`, `new Function(`, or string `setTimeout`/`setInterval` — build all HTML/SVG via `el()`/`svgEl()`, `textContent`, and `replaceChildren()`).
- **Verbatim Hue light names:** Never call `.trim()` on Hue light names when storing, comparing, mapping, or sending to `/api/lights/identify` — real bridge names can contain trailing spaces (e.g. `"Mur TV amp droite "`). In `index.html`, reference names via integer indices (`lightNames[idx]`, `liveChannelNames[idx]`).
- **Hue 3D coordinates & Salon 2.5D geometry:**
  - Hue convention: `x ∈ [-1, 1]` (left → right), `y ∈ [-1, 1]` (`+1` TV wall → `-1` behind sofa; defaults to `1f` when missing/non-finite), `z ∈ [-1, 1]` (floor → ceiling, `0` = TV midline).
  - `LIVE_FIXTURE_ANCHORS` snaps the 4 known wall-fixture bulbs onto their physical sockets only while in their expected zone, automatically detaching to live 3D Hue `(x, y, z)` coordinates (with vertical height stem & floor anchor) whenever moved or on any other setup.
  - Multi-segment strips sort by numeric `channel_id` first (falling back to `x`) so vertical (Signe), side-wall, and U-shaped strips never zig-zag.
- **Security invariants (do not weaken):**
  - SSRF local-IP checks via `Net.isLocalIpLiteral` and path-safety checks in `Hue.area(id)`.
  - Synchronized CSPRNG token rotation, `Sec-Fetch-Site` cross-site blocking, strict HTTP methods (`405` + `Allow`), header/body size limits (`413`), bounded executor pool, and Android backup exclusions.
  - All dynamic UI text in `index.html` must pass through `textContent` / `createTextNode` / `setAttribute` (never HTML-string parsing).
- **Performance & formatting:**
  - Keep `LiveVisualizer` zero-allocation when unwatched or not identifying, and preserve the 2-layer static/dynamic SVG cache in `index.html`.
  - Use `Locale.US` for numeric formatting and serialization.
  - Never modify `android/settings.gradle.kts` in the repository.

## 6. Build, Test & Verification

Run from `android/` (requires JDK 17 and Android SDK 34):

```bash
gradle --no-daemon testReleaseUnitTest lintRelease assembleRelease
```

- **Current baseline:** `80/80` unit & integration tests passing, `0` lint errors (`16` pre-existing warnings), release APK written to `android/app/build/outputs/apk/release/app-release.apk`.
- **Release signing & CI:** `.github/workflows/build.yml` builds on pushes to `main` / `feature/adaptation` and tags `v*`, attaches `AmbiHueSync.apk` to GitHub Releases on `v*` tags, and reads optional `SIGNING_KEYSTORE`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD` env vars (falls back to a debug key locally / on forks).
- **When editing `index.html`:** verify strictly `1 <script>` / `1 </script>`, `0` inline `on*=` attributes, `0` DOM XSS sinks (`.innerHTML`/`.outerHTML`/`insertAdjacentHTML`/`DOMParser`/`document.write`/`eval`/`new Function`), `0` Apple references, JS syntax via `node` / `vm.Script`, zero Trusted Types violations under `WebConfig` CSP, verbatim trailing-space names, 4-tab bottom bar + keyboard navigation + watched-only `liveTimer`/`diagTimer` polling, `.ambi-aura` live updates/reset, 2-layer static DOM identity across ticks, and Salon 2.5D behaviour (`iso`, `threeq`, `front`, `room`, dynamic moves, multi-segment strips, disabled lamps, idle/waiting states).
