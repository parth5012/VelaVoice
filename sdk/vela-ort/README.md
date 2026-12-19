# vela-ort

Vendored ONNX Runtime native runtime for Android (jniLibs only).

## Why

The vendored sherpa-onnx JNI libraries in `:vela-sherpa` are built against
**ONNX Runtime 1.28.2** (symbol version `VERS_1.28.2`). The `onnxruntime-android`
artifacts on Maven Central do not provide that exact version node
(1.28.0 exports `VERS_1.28.0`), so loading fails on device with:

```
UnsatisfiedLinkError: cannot locate symbol "OrtGetApiBase" referenced by libsherpa-onnx-jni.so
```

The same mismatch also breaks sherpa transcription, not only TTS.

This module ships the matching `libonnxruntime.so` for all four Android ABIs,
extracted from the official `sherpa-onnx-2.0.4.aar` release
(https://github.com/k2-fsa/sherpa-onnx/releases/tag/v2.0.4, Apache-2.0).

## Consumers

- `:vela-sherpa` - the sherpa JNI needs the exact symbol version.
- `:vela-cleaner` - `libonnxruntime-genai.so` dlopens `libonnxruntime.so` at
  runtime for the on-device LLM cleaner.

## Do not add onnxruntime-android

`onnxruntime-android` ships a second `libonnxruntime.so` (and an unused
`libonnxruntime4j_jni.so`). Two copies of the same native library break APK
packaging or load the wrong one. Both consumer modules exclude it explicitly.
