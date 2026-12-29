# Contributing to AmbiHue Sync

Contributions — especially Philips TV model compatibility reports, bug fixes, and test coverage — are welcome.

## Development Setup

- **JDK 17+**
- **Android SDK 34** (`ANDROID_HOME` configured)
- **Gradle 8.x**

## Running Checks Locally

All pull requests must pass shell syntax checks, unit/integration tests, Android Lint, and a minified release build:

```bash
bash -n build.sh
cd android
gradle --no-daemon testReleaseUnitTest lintRelease assembleRelease
```

Windows PowerShell helper:
```powershell
powershell -ExecutionPolicy Bypass -File .\build-apk.ps1
```

Git Bash / Linux helper:
```bash
sh build.sh
```

## Key Invariants

- **100% local LAN:** never add telemetry, cloud dependencies, or external CDN assets.
- **Web UI security (`android/app/src/main/assets/web/index.html`):** keep strictly 1 `<script>` block, 0 inline `on*=` handlers, and 0 DOM XSS sinks (`.innerHTML`, `.outerHTML`, `insertAdjacentHTML`, `DOMParser`, `document.write`, `eval`, `new Function` — enforced by CSP SHA-256 + `require-trusted-types-for 'script'` and static tests).
- **Verbatim Hue light names:** never call `.trim()` on Hue light names (bridges allow trailing spaces).
- **TLS & secrets:** never restore blanket `trustAll` TLS sockets or store credentials/tokens in plaintext; preserve TOFU SHA-256 pinning and `AndroidKeyStore` AES-256-GCM encryption.
- **Never modify `android/settings.gradle.kts`.**

For detailed architecture notes, see [`AGENTS.md`](AGENTS.md).

## Pull Request Process

1. Branch from `main` (or `feature/adaptation`) using Conventional Commits (`feat:`, `fix:`, `perf:`, `docs:`).
2. Add or update unit/integration tests for any behaviour change.
3. Ensure CI is green before requesting review.
