# Blockers

> Agent writes here when it cannot proceed. Human resolves and unblocks.

## Active Blockers

| ID | Date | Description | Attempted | Needs |
|----|------|-------------|-----------|-------|
| B1 | 2026-12-18 | Signed release APK cannot be built: `velaboard/heliboard-release.keystore` (or `../heliboard-release.keystore`) and `velaboard/.env` with `KEYSTORE_PASSWORD` are absent from this machine | `:app:compileDebugKotlin` and debug packaging run fine; `assembleRelease` fails without the signing config | Put the keystore + `.env` on this machine, or build/sign the release APK where they exist |

## Resolved Blockers

_None yet._

| ID | Date Resolved | Description | Resolution |
|----|---------------|-------------|------------|
| —  | —             | —           | —          |
