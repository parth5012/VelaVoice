# Technical Debt

> Track tech debt separately to distinguish deliberate choices from bugs.

> When a decision is made for pragmatic reasons (deadline, scope), log it here.

> When a bug is actually a choice (not a mistake), log it here.

## Active Debt

| ID | Date | Description | Rationale | Impact | Effort to Fix |
|----|------|-------------|-----------|--------|---------------|
| TD1 | 2026-12-21 | VelaBoard native libraries are not 16 KB page-size aligned (`libsherpa-onnx-jni.so`, `libonnxruntime.so`, `libwhisper.so`, `libjni_latinime.so` and others). Android 16 shows the "app isn't 16 KB compatible" dialog and runs it in compatibility mode. | Pre-existing packaging/toolchain state (AGP 8.4 + NDK r27), not introduced by the TTS work. | Wasted memory / eventual install refusal on 16 KB-only devices. | Upgrade to an NDK/AGP that produces 16 KB-aligned libs (or align the vendored sherpa/ORT libs), then re-verify with `zipalign -c -P 16` + `llvm-readelf -l`. |

## Resolved Debt

_None yet._

| ID | Date Resolved | Description | Resolution |
|----|---------------|-------------|------------|
| —  | —             | —           | —          |
