# Changelog

## v0.1.2 — 2026-12-18

- **Gemma 4 E4B cleanup model:** Added the opt-in 4B-parameter on-device cleanup
  model (~3.7 GB, selectable under **Models**) with model-aware Smart Clean
  prompts for stronger prose rewriting and self-corrections, powered by
  **LiteRT-LM 0.20.0**.
- **Transcribe File live progress:** Replaced the single audio-feed bar with two
  parallel segment progress bars (**Speech recognition** and **Cleanup**) with
  `seg/s` rates, a standalone Silero VAD pre-pass for the shared segment total,
  and live approximate `tok/s` feedback in per-utterance cleanup mode.
- **Deterministic dictionary replacement & sharper cleanup prompt:** Custom
  dictionary entries are now applied deterministically before the LLM pass,
  paired with a condensed Smart Clean prompt tuned for 2B/4B models.
- **ASR capture & language conditioning:** Added language conditioning controls
  in **Profiles** and the floating pill quick-settings popover, started mic
  capture before the card-open animation, added a 180 ms manual-stop post-roll
  to avoid clipping trailing consonants, and lifted the 30 s streaming VAD cut.
- **Developer Mic & Audio Input Lab:** Added a diagnostics screen in Settings to
  test `AudioSource` / `AudioEffect` presets, playback, dBFS levels, and raw ASR
  output.
- Fixed Transcribe File losing its lease on screen-off so long file
  transcriptions continue cleanly when the screen locks.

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
