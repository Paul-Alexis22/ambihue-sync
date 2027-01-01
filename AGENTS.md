# AGENTS.md — AmbiHue Sync

Concise onboarding guide for AI coding assistants starting from a blank conversation.

## 1. Project Overview & Owner Context

- **What it is:** AmbiHue Sync is a lightweight Android TV / Google TV app (Kotlin, `minSdk 26`, `targetSdk 34`, JDK 17) for Philips Ambilight TVs. It reads Ambilight edge colours directly from the TV over the local Philips JointSpace API and streams them to Philips Hue lights using Hue Entertainment API v2 (DTLS 1.2 PSK over UDP 2100) plus optional CLIP v2 REST updates for 5-point Gradient strips. **100% local LAN — no PC, no hub, no cloud.**
- **Repository:** `Paul-Alexis22/ambihue-sync` (fork of `doc-clemens/ambihue-sync`). Default & release branch: `main` (all `v*` release tags must point to commits on `main`). Package: `io.github.doc_clemens.ambihue`.
- **Companion suite:** Built by the same owner (`Paul-Alexis22`) alongside **[QuickTouch](https://github.com/Paul-Alexis22/philips-button-mapper)**, sharing the same Gradle 8.9 / JDK 17 / R8 / 3-tier signing / `build-apk.ps1` / `build.sh` / SHA-pinned `build.yml` CI / English OSS docs conventions.
- **Release history:** `v0.1.0` (FR localization, prototype tuning, HTTPS safety), `v0.2.0` (presets, JSON export/import, per-light controls, OLED black floor, night mode, test suite), `v0.3.0` (diagnostics console, interactive response curve, preserve hue, Pause/Resume, PWA, QR token rotation), `v0.4.0` (security hardening, stability & hot-loop performance), `v0.5.0` (TV D-pad controls, `POST /api/toggle` + shortcut generator, `GET /api/live`, `POST /api/lights/identify`), `v0.5.1` (3D Hue `(x, y, z)` coords + top-down view), `v0.5.2` (**Salon 2.5D** visualizer, watched-only automatic live Hue layout refresh, `channel_id`-ordered multi-segment strips, French changelog & `AGENTS.md`), `v0.6.0` (4-tab bottom navigation bar, Ambilight Cinema theme with live dual-tone `.ambi-aura` backdrop, watched-only tab polling), `v0.7.0` (faithful 4-view Salon 2.5D with 2-layer static/dynamic SVG caching, hybrid fixture anchoring, and delegated identify handlers), `v0.7.1` (zero-`.innerHTML` DOM/SVG security hardening across the entire embedded web UI, CSP `require-trusted-types-for 'script'`, and static anti-XSS tests), `v0.7.2` (full security audit remediation: TOFU TLS SHA-256 cert pinning, Android Keystore AES-256-GCM secret encryption, anti-DNS-Rebinding `Host`/`Origin`/source-IP guards, header-only `X-Token` & `#t=` QR fragment, Slowloris deadline + per-IP cap + LRU rate-limiter, stricter SSRF/preset/light bounds, R8 minification & log stripping, BouncyCastle 1.87/ZXing 3.6.0/org.json 20261213 updates, and SHA-pinned least-privilege CI), `v0.8.0` (Android TV performance, memory & stability hardening: lazy Keystore + in-memory secret cache, passive `wait()`/`notifyAll()` sleep in idle/standby, `Hue.Catalog` startup batching 17→6 HTTPS calls, `JointSpace` session reuse + MD5/HA2 cache, reusable `Mapper`/`Smoother` hot-loop buffers, 3 Hz Gradient throttling + quantized pre-check, exponential error backoff, `WebConfig` `allowCoreThreadTimeOut`/`reuseAddress`/`ETag`+`304`/`gzip`, and off-main-thread IP/QR rendering in `MainActivity`), `v0.8.1` (cooperative `SyncWakeup` fixing `"thread interrupted"` startup crashes while keeping zero-CPU passive standby, finite 5 s BouncyCastle DTLS handshake timeout + interrupt-safe bridge cleanup, and 8-bulb Salon 2.5D fixture anchoring), and `v0.9.0` (**Intermission mode / Mode Entracte** with anchor-based frozen-frame detection, 1.5 s warm 2700K fade-in / 0.5 s fade-out, rear-sofa `y < 0.25` targeting, zero-allocation hot path, one-tap Pause/Enable button on *Home*, fine settings in *Colours*, live API/JSON support; plus graceful 60 s `WAITING` + fast 2 s retry on local TV `org.droidtv.xtv` JointSpace restarts, 8 idle bulbs + perceptual sRGB lifted live bulb colours with additive `screen` glow in Salon 2.5D, photo-aligned TV & rear 4-spot fixtures, built-in `Ambilight Max` preset, inline `i` tooltips on every *Colours* control, cross-platform `build.sh`, and suite alignment with QuickTouch).
- **Owner preferences & rules:**
  - Respond in clear, concise **French** (limit technical jargon when explaining user-facing features). UI is bilingual FR/EN (auto-detected). `README.md`, `CHANGELOG.md`, `CONTRIBUTING.md`, and `SECURITY.md` are in **English** for the GitHub audience.
  - **No Apple ecosystem:** the owner does not use Apple products. Do not propose or mention iOS, Siri, HomeKit, macOS, or `brew`. Automation/shortcuts target **Android**, **Home Assistant**, and `curl`; install docs cover Windows/Linux ADB.
  - **Never commit, push, or create tags** unless explicitly asked by the user.
  - **In-place TV updates (preserve QR code & pairings):** when building/installing for the TV, always build locally with `REQUIRE_RELEASE_SIGNING=true` using `android/keystore.properties` (`CN=AmbiHue Local Build`), verify zero debug signing/flag (`apksigner` + `aapt2`), and install strictly with `adb install -r` (never install a debug-signed GitHub Release APK or run `adb uninstall` without explicit approval; check `topResumedActivity` before launching `MainActivity` so active TV playback is not interrupted).

## 2. Repository Map

```text
.github/workflows/build.yml                 # CI: SHA-pinned actions, contents: read, release job, test/lint/assemble
.github/ISSUE_TEMPLATE/                     # Structured bug report & Philips TV compatibility templates
.github/PULL_REQUEST_TEMPLATE.md            # PR verification checklist
README.md                                   # English project landing page, Quick Start, automation examples & Mermaid diagram
CHANGELOG.md                                # Release-by-release history (v0.1.0 .. latest)
CONTRIBUTING.md                             # Local build commands & critical invariants for contributors
SECURITY.md                                 # Private vulnerability reporting policy
AGENTS.md                                   # This file
build-apk.ps1                               # Windows PowerShell build helper (JDK 17/21, Windows-ROOT, SHA-256 check, apksigner verify)
build.sh                                    # Cross-platform Bash / Git Bash build helper (JDK 17/21, ANDROID_HOME, Windows-ROOT)
prototype/                                  # Legacy Python reference (ambihue.py, hue.py, philips_tv.py)
docs/screenshots/                           # TV & phone UI screenshots used by README.md
android/
  settings.gradle.kts                       # DO NOT MODIFY in repo
  app/build.gradle.kts                      # R8 release minification; zxing 3.6.0, bctls/bcprov 1.87, junit 4.13.2, org.json 20261213
  app/proguard-rules.pro                    # R8 keep rules (BouncyCastle DTLS PSK) + release Log.v/d/i stripping
  app/src/main/AndroidManifest.xml          # Least-privilege perms (INTERNET, FOREGROUND_SERVICE, RECEIVE_BOOT_COMPLETED), TV launcher
  app/src/main/res/xml/backup_rules.xml     # Excludes sensitive prefs from Android Auto Backup
  app/src/main/res/xml/data_extraction_rules.xml
  app/src/main/assets/web/index.html        # Single-file embedded phone UI (wizard, 4-tab Ambilight settings, curve, Salon 2.5D, Entracte)
  app/src/main/java/io/github/doc_clemens/ambihue/
    MainActivity.kt                         # TV screen: QR code (#t= fragment) + 3 D-pad buttons (Pause/Resume, Preset, 2-step QR rotate)
    SyncService.kt                          # Foreground service, SyncWakeup (timed + passive standby), reader, layout watcher, DTLS/REST loop
    JointSpace.kt                           # Philips TV HTTPS API (TOFU TLS pin, read-first pairing, processed/measured layers)
    Hue.kt                                  # Hue bridge REST (CLIP v2, TOFU TLS pin, Hue.Catalog), Hue.area(id), HueStream (DTLS 1.2 PSK GCM-only, 5 s handshake timeout)
    Mapper.kt                               # Spatial mapping from Ambilight zones to Hue channel positions & strip extents
    Gradient.kt                             # GradientDriver (5-point REST updates in "precise" mode)
    Tuning.kt                               # PrefClassifier, NightSchedule, IntermissionController, LightControl (bounded), Presets (validated IDs), ConfigCodec
    LiveVisualizer.kt                       # Thread-safe live snapshot store, 3D coords, detectLayoutChange, identify overlay
    Diagnostics.kt                          # Live metrics (read/change/send FPS, latency, recent errors)
    WebConfig.kt                            # Embedded LAN HTTP server (Host/Origin/IP guards, Slowloris/rate-limit, CSP SHA-256, REST)
    Prefs.kt                                # SharedPreferences + AndroidKeyStore AES-256-GCM SecretCipher, cert pins, tuning, presets
    Net.kt                                  # TOFU TLS cert pinning, local/LAN SSRF guards (isLocalIpLiteral, isLocalLanIpLiteral), Net.t
    TvInfo.kt                               # TV model detection & screen-width estimation
  app/src/test/java/io/github/doc_clemens/ambihue/
    DiagnosticsTest.kt
    HueIntegrationTest.kt                   # Hue REST/DTLS, 8-bulb Catalog, finite DTLS timeout, SyncWakeup, interrupt classification, TLS TOFU
    InMemorySharedPreferences.kt
    JointSpaceIntegrationTest.kt            # JointSpace pairing (read-first + fallback), topology, layers
    LiveVisualizerTest.kt                   # Live snapshots, 3D extraction, identify, layout change, Hue.area loopback test
    PipelineIntegrationTest.kt
    SmootherTest.kt
    TuningUnitTest.kt                       # Tuning, IntermissionController, AesGcmSecretCipher + plaintext migration, preset ID & light-patch bounds
    WebConfigIntegrationTest.kt             # Auth, CSP/Trusted Types, DNS Rebinding, Origin, Slowloris, rate-limit, API routes
```

## 3. Architecture & Data Flow

1. **Sync pipeline (`SyncService.kt`):**
   - Cooperative `SyncWakeup` handles both timed waits (`await`) and zero-CPU passive standby (`awaitWhile`) on preference/screen/`poke()` events without ever setting `Thread.isInterrupted()` on in-flight OkHttp/DTLS calls (`onDestroy` is the only place that interrupts the worker).
   - `JointSpace` reader thread (`ambihue-reader`) polls the TV `processed` layer (auto-falls back to `measured` if all-zero, rechecking `processed` every 3 s) at `targetFps` (5–25 fps).
   - `Mapper` weights Ambilight screen zones (`left`, `top`, `right`, `bottom` or virtual `vbottom`) onto Hue channels using `(x, z)` and optional physical strip geometry.
   - `Smoother` applies EMA smoothing, scene-cut detection, gamma, saturation, white balance, OLED black floor (`minBrightness` + warm tint), optional `preserveHue` (> 100%), and `NightSchedule` multipliers.
   - `LightControl` applies per-light enable/gain overrides.
   - `IntermissionController` detects frozen TV frames against the last motion anchor (zero false positives on slow fades or stale reads) and smoothly blends eligible channels (rear sofa `y < 0.25` by default, or all enabled lights) to warm 2700K light over 1.5 s (0.5 s fade-out on resume/pause; zero-allocation fast-path when idle).
   - `LiveVisualizer.applyIdentifyOverlay` / `applyIdentifyToGradient` pulses white/black during visual identification (fast-path returns the exact input reference when idle).
   - Output sends to `HueStream` (DTLS-PSK GCM-only ~25 fps, explicit `5000 ms` BouncyCastle handshake timeout, default `fast` mode) and optionally `GradientDriver` (5-point REST in `precise` mode).
2. **Automatic live layout refresh (`SyncService.kt`, `Hue.kt`, `LiveVisualizer.kt`):**
   - Daemon thread `ambihue-layout` polls `Hue.area(area.id, close = true)` every **3 s** only while `/api/live` is watched (zero background polling when the preview is closed; positions are also loaded on every session start).
   - `LiveVisualizer.detectLayoutChange(prev, curr, epsilon = 0.005f)`:
     - `MOVED` → atomically swaps `channelPositionsRef`, queues `pendingChannelsRef`, sets `mapperDirty = true` (updates both the Salon 2.5D view and Ambilight colour mapping with zero stream interruption).
     - `TOPOLOGY_CHANGED` (channels added, removed, or IDs swapped) → sets `sessionDirty = true` + `wakeup.signal()` to restart the session cleanly.
     - `NONE` → no-op.
3. **Embedded phone UI (`WebConfig.kt` + `index.html`):**
   - Served over HTTP on the LAN; requires the secret QR token (`#t=...` fragment scrubbed to `/` and saved to `localStorage`, sent via header-only `X-Token` on `/api/*`).
   - Organized as a **4-tab fixed bottom bar** (`#tabbar` outside `<main>`, `role="tablist"` with roving `tabindex` & `ArrowLeft`/`ArrowRight`/`Home`/`End` support): **Accueil** (`home`), **Couleurs** (`colors`), **Lampes** (`lights`), and **Système** (`system`); hidden on wizard screens.
   - **Ambilight Cinema styling:** deep obsidian dark (`#0b0d14` / `#141824`) + crisp light (`#f4f6fa` / `#ffffff`), luminous cyan-azure accent (`#2bb8ff` / `#0074cc`), 2 px `--ambi-grad` spectrum hairline on the bottom bar, Ambilight gradient response curve (`#curve-ambi`), and subtle `.ambi-aura` dual-tone top wall-wash synced live to TV left/right edges while on `home`.
   - **Watched-only tab polling:** `liveTimer` (`/api/live` every 450 ms) runs **only** while on `home` and `!document.hidden` (stopping immediately on tab switch / backgrounding and discarding stale in-flight responses so `ambihue-layout` stays idle); `diagTimer` runs only on `system` when `#diag-det` is open and visible; `lights` auto-loads `/api/lights` on first visit.
   - Includes the **Salon 2.5D** live visualizer (4 views: default `iso`, `threeq` 3/4 angle, `front`, `room`), dark matte stage `#131722`, faithful lounge layout (2-cushion corduroy chaise sofa, kidney oak coffee table, 45° diagonal tiles, asymmetric left windows, open right side, symmetric 4-spot TV & rear fixtures), **2-layer caching** (`buildLiveStaticView` builds `#lv-room`/`#lv-furn` once per view switch; `renderLiveVisualizer` mutates gradients/fills in place and updates only `#lv-wash`, `#lv-lamps`, `#lv-defs-strips`, and in-place `#live-pills`), hybrid 8-spot wall-fixture anchoring (auto-hiding inner decorative grey bulbs when occupied and detaching to live 3D coords on move), delegated click/keyboard identify listeners, continuous multi-segment strip ribbons, and dimmed/slashed disabled lamps.

## 4. Embedded Web API (`WebConfig.kt`)

- **Public routes (no token):** `GET /`, `GET /manifest.webmanifest`, `GET /icon.svg`.
- **Authenticated `GET` routes (`X-Token`):** `/api/state`, `/api/areas`, `/api/lights`, `/api/strips`, `/api/config/export`, `/api/diagnostics`, `/api/live`.
- **Authenticated `POST` routes (`X-Token`):** `/api/hue/discover`, `/api/hue/pair`, `/api/area`, `/api/tv/request`, `/api/tv/grant`, `/api/settings`, `/api/preset/apply`, `/api/preset/save`, `/api/preset/delete`, `/api/config/import`, `/api/diagnostics/reset`, `/api/token/rotate`, `/api/toggle`, `/api/lights/identify`, `/api/reset`.

## 5. Critical Invariants & Pitfalls

- **CSP SHA-256 & Trusted Types on `index.html`:** `WebConfig.computeHtmlCsp()` hashes the single inline `<script>...</script>` block and enforces `require-trusted-types-for 'script'` (`style-src 'unsafe-inline'` is permitted). Always keep **strictly 1 `<script>` and 1 `</script>`**, **0 inline HTML `on*=` attributes**, and **0 DOM XSS sinks** (never use `.innerHTML`, `.outerHTML`, `insertAdjacentHTML`, `DOMParser`, `createContextualFragment`, `document.write(`, `eval(`, `new Function(`, or string `setTimeout`/`setInterval` — build all HTML/SVG via `el()`/`svgEl()`, `textContent`, and `replaceChildren()`).
- **Verbatim Hue light names:** Never call `.trim()` on Hue light names when storing, comparing, mapping, or sending to `/api/lights/identify` — real bridge names can contain trailing spaces (e.g. `"Mur TV amp droite "`). In `index.html`, reference names via integer indices (`lightNames[idx]`, `liveChannelNames[idx]`); `liveMatchFixtureAnchor` only uses `.trim()` as a fallback for visual socket lookup without mutating stored names.
- **Sync worker wakeups & DTLS timeout:** Never call `worker.interrupt()` from preference listeners, screen broadcasts, or `SyncService.poke()` (Android's OkHttp immediately throws `InterruptedIOException("thread interrupted")` on any interrupted thread); always use `SyncWakeup.signal()`. Always override `getHandshakeTimeoutMillis()` (> 0) on BouncyCastle `PSKTlsClient`, since its default `0` waits forever.
- **Hue 3D coordinates & Salon 2.5D geometry:**
  - Hue convention: `x ∈ [-1, 1]` (left → right), `y ∈ [-1, 1]` (`+1` TV wall → `-1` behind sofa; defaults to `1f` when missing/non-finite), `z ∈ [-1, 1]` (floor → ceiling, `0` = TV midline).
  - `LIVE_FIXTURE_ANCHORS` snaps up to 8 known wall-fixture bulbs (4 TV wall + 4 rear wall, plus legacy rear names) onto their physical sockets only while in their expected zone, automatically hiding inner decorative grey bulbs when occupied and detaching to live 3D Hue `(x, y, z)` coordinates (with vertical height stem & floor anchor) whenever moved or on any other setup.
  - Multi-segment strips sort by numeric `channel_id` first (falling back to `x`) so vertical (Signe), side-wall, and U-shaped strips never zig-zag.
- **Security invariants (do not weaken):**
  - **TOFU TLS pinning & DTLS:** Never restore blanket `trustAll` TLS sockets; Philips TV and Hue bridge HTTPS use `Net.sslFactoryPinned` (SHA-256 TOFU pin persisted in `Prefs`, constant-time check via `MessageDigest.isEqual`); `HueStream` allows AEAD `GCM` cipher suites only (no `CBC`).
  - **At-rest secret encryption:** `tv_user`, `tv_pass`, `app_key`, `client_key`, and `web_token` are encrypted via `AesGcmSecretCipher` (`AndroidKeyStore` alias `"ambihue_prefs_v1"`, `"enc:v1:"` prefix, transparent migration of legacy plaintext); Android Auto Backup excludes prefs.
  - **SSRF & validation:** Local-LAN checks via `Net.isLocalLanIpLiteral` (excluding loopback `127.0.0.1`/`::1` and cloud metadata `169.254.169.254`) for Hue discovery/pairing, `Net.isLocalIpLiteral` for incoming web peers, path-safety checks in `Hue.area(id)`, `CUSTOM_ID_REGEX` on imported presets, and `MAX_LIGHTS`/`MAX_LIGHT_NAME_LEN` bounds in `LightControl.mergeLightPatch`.
  - **HTTP server hardening (`WebConfig.kt`):** Public IP peer rejection, `Host` anti-DNS-Rebinding validation (`421`), `Origin` validation + strict `Sec-Fetch-Site` (`same-origin`/`none` only, blocking `same-site`/`cross-site`), header-only `X-Token` on `/api/*` (`#t=` QR fragment), global Slowloris request deadline (`408`), per-IP concurrent socket cap (`8`) + bounded pool (`16`), bounded LRU `SlidingWindowLimiter` (`429` on auth failures and expensive routes), strict HTTP methods (`405` + `Allow`), and header/body size limits (`413`).
  - **DOM & command safety:** All dynamic UI text in `index.html` must pass through `textContent` / `createTextNode` / `setAttribute` (never HTML-string parsing), and `updateAutomationSnippet()` must escape `curl` (`escSh`) and Home Assistant YAML (`escYamlSingle`, `escDq`) outputs.
- **Performance & formatting:**
  - Keep `LiveVisualizer` zero-allocation when unwatched or not identifying, and preserve the 2-layer static/dynamic SVG cache in `index.html`.
  - Use `Locale.US` for numeric formatting and serialization.
  - Never modify `android/settings.gradle.kts` in the repository.

## 6. Build, Test & Verification

Run from `android/` (requires JDK 17 and Android SDK 34):

```bash
gradle --no-daemon testReleaseUnitTest lintRelease assembleRelease
```

- **Current baseline:** `100/100` unit & integration tests passing (on both Windows and Linux), `0` lint errors, R8 minified & resource-shrunk release APK (~705 KB) written to `android/app/build/outputs/apk/release/app-release.apk`.
- **Helper scripts:** `$env:REQUIRE_RELEASE_SIGNING='true'; powershell -ExecutionPolicy Bypass -File .\build-apk.ps1` (Windows, strict personal release signing for TV updates) and `sh build.sh` (Git Bash / Linux) both run tests, `lintRelease`, and `assembleRelease`, outputting `AmbiHueSync.apk`.
- **Release signing & CI:** `.github/workflows/build.yml` pins all actions by full commit SHA with top-level `permissions: contents: read`, builds on pushes/PRs to `main` / `feature/adaptation` and tags `v*`, isolates GitHub Release publishing (`AmbiHueSync.apk` on `v*` tags) in a dedicated `release` job (`permissions: contents: write`), and reads optional `SIGNING_KEYSTORE`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD` env vars (emitting a loud `::warning::` on debug fallback, or failing fast when repo variable `REQUIRE_RELEASE_SIGNING == 'true'`).
- **When editing `index.html`:** verify strictly `1 <script>` / `1 </script>`, `0` inline `on*=` attributes, `0` DOM XSS sinks (`.innerHTML`/`.outerHTML`/`insertAdjacentHTML`/`DOMParser`/`document.write`/`eval`/`new Function`), `0` Apple references, JS syntax via `node` / `vm.Script`, zero Trusted Types violations under `WebConfig` CSP, verbatim trailing-space names, 4-tab bottom bar + keyboard navigation + watched-only `liveTimer`/`diagTimer` polling, `.ambi-aura` live updates/reset, 2-layer static DOM identity across ticks, and Salon 2.5D behaviour (`iso`, `threeq`, `front`, `room`, 4-bulb & 8-bulb fixture anchoring, dynamic moves, multi-segment strips, disabled lamps, idle/waiting states).
