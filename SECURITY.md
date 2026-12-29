# Security Policy

## Supported Versions

Only the latest `v0.x` release is actively maintained with security fixes.

## Security & Privacy Guarantees

AmbiHue Sync is designed to run 100% locally on your home LAN:

- **Zero cloud / telemetry:** communicates strictly with the local Philips TV JointSpace API (`127.0.0.1:1926`) and local Philips Hue Bridge.
- **TOFU TLS pinning & AEAD DTLS:** enforces SHA-256 certificate pinning for TV & Hue HTTPS (`MessageDigest.isEqual`) and AEAD `GCM`-only DTLS 1.2 PSK suites.
- **Encrypted secrets at rest:** credentials and tokens are encrypted via `AndroidKeyStore` AES-256-GCM and excluded from Android Auto Backup (`backup_rules.xml` / `data_extraction_rules.xml`).
- **Hardened local web UI:** public-IP peer rejection, anti-DNS-Rebinding `Host`/`Origin`/Fetch Metadata guards, `#t=` QR fragment + header-only `X-Token`, Slowloris deadline + per-IP cap + LRU rate-limiter, and zero-`.innerHTML` DOM/SVG with CSP SHA-256 + Trusted Types.

## Reporting a Vulnerability

Please **do not** open a public GitHub issue for security vulnerabilities.
Use GitHub's **Private Vulnerability Reporting** (Security tab → *Report a vulnerability*) or contact the maintainer privately.

When reporting an issue, please include:
- Affected AmbiHue Sync version and Philips TV / Android TV firmware version
- Concrete reproduction steps on a local LAN
- Impact assessment

You can expect an initial response within 7 days.
