# Changelog

## v0.1.1 — 2026-12-01

- Added optional **Raw seam context** setting (off by default): seam healing can
  map the cleaned overlap boundary back to raw ASR words with per-pass fallback
  when alignment is uncertain.
- Added Cleanup Lab support for comparing cleaned vs raw seam context (`Cleaned`
  / `Raw` / `Both`), recording per-pass seam source, fallback reason, and
  `overlap_revised` metrics.
- Fixed Cleanup Lab Phase B resetting `carriedTail` before recording the
  de-duplicated `cleaned_text` in `cleanup_lab_runs.csv`.

## v0.1.0 — 2026-11-11

First public release.

- Dictation into any app from a floating pill: an overlay plus an accessibility
  service that inserts the text at your cursor.
- Fully on-device: streaming speech recognition (sherpa-onnx) and an LLM cleanup
  pass (LiteRT-LM). No cloud, no accounts, no telemetry.
- The phone can act as a dictation server for a Windows desktop, over an
  encrypted local-network link.
- Cleanup profiles, a shared custom dictionary, dictation history, and JSON
  export/import.
- Models download on demand — nothing is bundled in the APK.
- arm64-v8a only.
