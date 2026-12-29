## Summary

- What changed and why?

## Verification

- [ ] `bash -n build.sh`
- [ ] `cd android && gradle --no-daemon testReleaseUnitTest lintRelease assembleRelease`
- [ ] Security & web UI invariants preserved (if `index.html` or `WebConfig.kt` changed)
- [ ] Updated `CHANGELOG.md` / `AGENTS.md` if applicable
