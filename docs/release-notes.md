# Release notes

## VelaBoard 4.5 - on-device read-aloud and screen reader

- **Voice output (TTS)** - new `vela-tts` SDK module. Speaks with the
  phone's offline TTS voices, or with fully on-device neural voices
  (sherpa-onnx VITS/Piper) downloaded at runtime. Long text is chunked
  safely.
- **Speak from the keyboard** - long-press the mic toolbar key to read the
  selection, the whole field, or the clipboard aloud; long-press again to
  stop. Password/PII fields are refused.
- **Read screen** - new accessibility service plus a "Read screen"
  quick-settings tile. It reads the current screen aloud, scrolls while
  reading, skips password fields, and stops on sensitive screens or at the
  end of the content.
- **Voice Output settings** - pick a voice, download neural voices
  (Lessac/Amy, US English) with progress, adjust speed and pitch, and test
  playback.
- **Fix** - vendored the matching ONNX Runtime 1.28.2 (`:vela-ort`) and kept
  the sherpa JNI classes from R8 stripping. This also repairs sherpa
  transcription, which was broken in 4.4 (`OrtGetApiBase`).

Neural voice models are downloaded on first use and stay on-device.
Reading never sends screen content anywhere.

## Quarantined sessions: local-only badge + egress exclusions (map #130, ticket #136)

Privacy-sensitive sessions are quarantined on-device under
`transcriptions_quarantine/` and are now visible library entries with an
explicit **"Local-only — never uploads"** badge (Voice Hub library,
TranscriptionEditor, Recent Transcriptions) instead of being hidden.

Quarantined content is hard-excluded from every egress path:

- Google Drive sync (scanner never enters the quarantine dir; pre-upload
  verdict re-check stays fail-closed),
- correction-training SQLite (`CorrectionAPI` + `ModelManager` refuse
  quarantined writes before any INSERT),
- `scripts/export_corrections.py` (quarantined rows skipped, counts-only log),
- the in-app correction POST (quarantined edits stay on-device).

### Pre-privacy-protection uploads

Uploads that predate privacy protection carry **no sensitivity verdict**.
They are left untouched: no automation re-scans, re-labels, moves, or deletes
already-synced Drive content unasked. The fail-closed verdict check applies to
new scans and uploads only — legacy Drive files are never touched by this
change.
