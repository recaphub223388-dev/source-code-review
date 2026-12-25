# Recap Flow MM — Clean Rebuild (v2)

This is a new Android application implementation, isolated from the legacy APK source and backup.

## Product goals
- Native Android app for Movie Recap, Recap Translate, Video Dubbing, Video Translate and Myanmar Subtitle.
- Designed around long videos (up to 2 hours), persisted jobs, resumable stages and background execution.
- Only two user API credentials: AssemblyAI (ASR) and Gemini (script / Gemini TTS). Edge TTS remains a no-key speech option.
- Burmese script validation and editable script review before voice generation.
- Deterministic, independently verified audio/video timeline and export.
- No FAL, no Groq key, no VoxCPM2, no ONNX, no voice-clone backend, no paid rendering server.

## Architecture
- `core/model`: explicit project, stage and media models.
- `core/data`: durable project repository and encrypted local API-key vault.
- `pipeline`: WorkManager-owned foreground job execution, checkpointing and cancellation.
- `providers/asr`: AssemblyAI adapter with upload, asynchronous polling, retry/backoff and transcript timestamp normalization.
- `providers/script`: Gemini structured script generation, Burmese Unicode validation and user-triggered regeneration.
- `providers/tts`: Edge and Gemini providers behind one contract; provider selection is never silently changed.
- `media/timeline`: sample-based audio placement, drift accounting, source-gap verification and Media3 export.
- `ui`: Compose screens for Studio, Projects, Script Editor, Voice, Export and Settings.

## Build status
This first clean-slate commit establishes the new app shell, project persistence model and encrypted two-key settings. It is not yet a feature-complete release. Provider adapters, WorkManager pipeline, script editor, TTS and timeline/export are subsequent implementation milestones and must pass compile + integration tests before an APK is called ready.
