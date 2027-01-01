# Changelog

All notable changes to **AmbiHue Sync** are documented in this file.

## [v0.9.0]

### Added
- **Intermission mode ("Mode Entracte", `Tuning.kt`, `SyncService.kt`, `Prefs.kt`):** automatically detects frozen TV frames (e.g. a paused movie) against the last motion anchor (tolerating minor compression/dithering jitter without false positives on slow fades or stale reads) and smoothly ramps selected lights to a warm 2700K glow over 1.5 s, returning to live Ambilight sync within 0.5 s as soon as playback resumes or the feature is paused.
- **Rear-sofa zone targeting & zero-allocation hot path:** targets rear sofa lights (`y < 0.25`) by default (gracefully falling back to all lights if an area has no rear lights), or all enabled lights, while respecting disabled-light overrides, verbatim Hue names, and reusable buffers in the 25 Hz loop.
- **Quick pause/enable UI & settings (`index.html`, `WebConfig.kt`, `LiveVisualizer.kt`):** added a one-tap **Intermission mode** (*Pause / Enable*) quick control on the *Home* status card, warm live status indicators (including *Salon 2.5D*), collapsible settings in *Colours* (frozen delay `3–60 s`, warm brightness `10–80%`, zone *Rear sofa* / *All lights* with inline `i` tooltips), API fields on `/api/state`, `/api/settings`, `/api/live`, and `/api/diagnostics`, and JSON export/import persistence.
- **Built-in `Ambilight Max` preset (`Tuning.kt`):** high-punch preset (`145%` colour brightness, `85%` white brightness, `135%` saturation, `1.1` gamma, `150 ms` smoothing, `30%` scene cut) matching the brightness and responsiveness of the TV's built-in Ambilight.
- **Inline `i` tooltips in the *Colours* tab (`index.html`):** accessible tap-to-toggle explanations on every colour, OLED black-floor, night-mode, intermission, and fine-tuning control (bilingual FR/EN, zero `.innerHTML`, Trusted Types safe).
- **Cross-platform `build.sh`:** auto-detects JDK 17/21, Android SDK, and Windows SSL truststore (`Windows-ROOT`) under Git Bash and Linux, matching `philips-button-mapper`.

### Fixed
- **Graceful local TV JointSpace restarts (`JointSpace.kt`, `SyncService.kt`):** distinguishes loopback `127.0.0.1:1926` `ConnectException` (when Philips `org.droidtv.xtv` restarts in the background) from real network errors, staying calmly in `WAITING` for up to 60 s with fast fixed `2 s` retries and checking `tv.topology()` before querying the Hue Bridge.
- **Salon 2.5D visualizer (`index.html`):** displays all 8 idle grey placeholder bulbs across all 4 views when sync is inactive, applies perceptual sRGB display lift + additive `mix-blend-mode: screen` glow so gamma-compressed/white-capped Hue bulbs glow in their true vivid colours instead of looking black, and aligns TV & rear 4-spot fixtures with real-room left/right orientation.
- **Build & suite alignment:** unified `build-apk.ps1`, `build.sh`, `build.yml`, and OSS docs across the Philips Google TV suite (`ambihue-sync` & `philips-button-mapper`), and hardened `WebConfigIntegrationTest` raw socket reads against Windows Winsock RST-on-429-close.

### Tests
- Expanded suite to **100/100** passing unit and integration tests covering `IntermissionController` frozen-frame detection, slow-fade rejection, smooth ramp-in/ramp-out, rear/all zone targeting, gradient strip blending, JSON backup round-trips, `/api/*` endpoints, and local TV restart recovery.

## [v0.8.1]

### Fixed
- **Cooperative wakeup (`SyncService.kt`):** replaced `worker.interrupt()` on preference changes, area switches, and screen wakeups with `SyncWakeup`, keeping zero-CPU passive standby (`awaitWhile`) while eliminating `"thread interrupted"` startup crashes during active HTTP/DTLS calls.
- **Bounded DTLS handshake (`Hue.kt`):** configured an explicit 5 s handshake timeout (`getHandshakeTimeoutMillis = 5000`, 500 ms retransmit) on the BouncyCastle DTLS client (previously infinite by default), keeping AEAD `GCM`-only suites and interrupt-safe bridge cleanup/restore.
- **8-bulb Salon 2.5D support (`index.html`):** anchored all 8 wall-fixture spots (4 on the TV wall, 4 on the sofa wall) across all 4 views (*2.5D Room*, *3/4 Angle*, *Front*, *Top*), auto-hiding decorative inner bulbs whenever a real Hue bulb occupies the socket.

### Tests
- Expanded suite to **94/94** passing unit and integration tests covering 8-bulb `Hue.Catalog`, finite DTLS `GCM` timeout, `SyncWakeup`, and interrupt classification.

## [v0.8.0]

### Performance & Stability
- **Zero-CPU standby:** passive `wait()`/`notifyAll()` sleep when the TV screen is off or sync is paused (0 wakeups/hour instead of 43,200/day), with instant resume on wakeup or settings change.
- **3× faster session startup:** batched CLIP v2 resource loading (`Hue.Catalog`, reducing startup HTTPS calls from 17 to 6), `JointSpace` TLS/Digest session reuse in `WAITING` mode (-50% requests), and reusable `MD5`/`HA2` cache.
- **Low-latency Keystore cache:** in-memory cache for decrypted secrets and cached `AndroidKeyStore` `SecretKey` with lazy initialization on `BOOT_COMPLETED`.
- **Lean 25 Hz hot loop:** reusable buffers in `Mapper` (zero-copy virtual bottom edge on 3-sided TVs) and `Smoother`, 3 Hz throttling for 5-point Gradient strips, and quantized pre-check before JSON serialization in `GradientDriver`.
- **Network & UI resilience:** bounded exponential backoff (2 s → 30 s) on network errors, automatic session abort and Hue restore after 10 consecutive TV read errors, off-main-thread IP detection and QR rendering in `MainActivity`, `allowCoreThreadTimeOut(true)` + `reuseAddress` on `WebConfig`, and `ETag`/`304` + `gzip` compression (-75% payload) for `index.html`.

## [v0.7.2]

### Security
- **TOFU TLS pinning & AEAD-only DTLS:** SHA-256 Trust-On-First-Use X.509 certificate pinning (constant-time `MessageDigest.isEqual`) for Philips TV and Hue Bridge HTTPS; removed `CBC` fallback from `HueStream` (`GCM` only).
- **At-rest secret encryption:** `AndroidKeyStore` AES-256-GCM encryption (`AesGcmSecretCipher`) for `tv_user`, `tv_pass`, `app_key`, `client_key`, and `web_token` with transparent legacy plaintext migration.
- **Local HTTP server hardening:** public IP peer rejection, anti-DNS-Rebinding `Host` validation (`421`), `Origin` + strict `Sec-Fetch-Site` (`same-origin`/`none` only), `#t=` QR fragment + header-only `X-Token` on `/api/*`, global Slowloris deadline (`408`), per-IP concurrent socket cap (`8`), and bounded LRU sliding-window rate limiter (`429`).
- **Least privilege & supply chain:** removed unused `ACCESS_NETWORK_STATE`/`ACCESS_WIFI_STATE` permissions, read-only `["read"]` TV pairing scope requested first (with automatic fallback), `isLocalLanIpLiteral` SSRF guard excluding loopback and `169.254.169.254`, bounded preset ID / light-patch validation, shell/YAML escaping in automation snippets, R8 release minification with `Log.v`/`d`/`i` stripping, dependency updates (BouncyCastle 1.87, ZXing 3.6.0, `org.json` 20261213), SHA-pinned GitHub Actions with `contents: read`, and SHA-256 verification in `build-apk.ps1`.

## [v0.7.1]

### Security
- **Zero-`.innerHTML` embedded web UI:** rebuilt all dynamic HTML and SVG nodes via native DOM/SVG APIs (`createElement`, `createElementNS`, `textContent`, `replaceChildren`).
- **CSP Trusted Types:** enforced `require-trusted-types-for 'script'` alongside the SHA-256 script hash and added static anti-XSS tests in `WebConfigIntegrationTest`.

## [v0.7.0]

### Added
- **4-view Salon 2.5D visualizer:** added *3/4 Angle* view alongside *2.5D Room*, *Front*, and *Top*, with 2-layer static/dynamic SVG caching, hybrid wall-fixture anchoring with automatic 3D detachment on move, and delegated click/keyboard identify handlers.

## [v0.6.0]

### Added
- **4-tab bottom navigation bar:** *Home*, *Colours*, *Lights*, and *System* tabs with roving `tabindex` keyboard navigation and watched-only tab polling.
- **Ambilight Cinema theme:** dark/light palette, spectrum hairline, Ambilight gradient response curve, and live dual-tone `.ambi-aura` backdrop.

## [v0.5.2]

### Added
- **Salon 2.5D live visualizer** with 3D Hue `(x, y, z)` projection, `channel_id`-ordered continuous Gradient ribbons, clickable identify pills, disabled-lamp indicators, and watched-only automatic Hue layout refresh every 3 s.

## [v0.5.1]

### Added
- Full 3D Hue `(x, y, z)` coordinate extraction in `LiveVisualizer` and top-down room view.

## [v0.5.0]

### Added
- TV D-pad controls (Pause/Resume, cycle preset, 2-step QR token rotation).
- `GET /api/live`, `POST /api/lights/identify`, and `POST /api/toggle` with copyable automation snippets for Android, Home Assistant, and `curl`.

## [v0.4.0]

### Added
- Initial security hardening (local-IP SSRF guard, CSP SHA-256, Fetch Metadata, strict HTTP methods & payload caps, bounded executor pool, Android Auto Backup exclusions, CSPRNG token rotation) and hot-loop stability improvements.

## [v0.3.0]

### Added
- Live diagnostics console, interactive response curve, *Preserve hue* (> 100%), Pause/Resume button, PWA manifest/icon, and QR token rotation.

## [v0.2.0]

### Added
- Built-in & custom presets, JSON config export/import, per-light enable/gain controls, OLED black floor with warm tint, automatic night schedule, and unit/integration test suite.

## [v0.1.0]

### Added
- French/English localization, prototype tuning port, clean Hue HTTPS teardown, and GitHub Actions CI.
