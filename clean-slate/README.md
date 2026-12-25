# Recap Flow MM — Clean Rebuild v2

This branch is a clean Android project. It does not import the legacy app source tree. The old backup and original `Recap-Flow-MM` repository remain untouched.

## Product scope
- Movie Recap
- Recap Translate
- Video Dubbing
- Video Translate
- Myanmar Subtitle

## New architecture
- Native Kotlin + Jetpack Compose application.
- Encrypted on-device key vault: one AssemblyAI key and one Gemini key. No Groq or FAL key.
- Project-scoped persistent job records; each project has its own transcript, script, voice clips and export path.
- WorkManager foreground workers for media preparation, ASR/script generation, TTS and MP4 export.
- AssemblyAI audio upload, asynchronous transcript polling, diarization and timestamped utterance/word recovery.
- Gemini mode-aware Burmese script generation, Unicode checks, CJK rejection, editable script review and transcript-backed regeneration.
- Explicit TTS provider selection: Edge TTS (Thiha/Nilar through the configured Edge endpoint) or Gemini TTS. No silent provider fallback.
- Fingerprinted TTS clip cache so completed clips can be reused after a worker restart.
- Streamed PCM timeline mix, optional original audio at reduced volume, AAC encoding and source-video stream-copy MP4 muxing.
- Completed MP4 is published to Movies/Recap Flow MM on Android 10+.
- Myanmar Subtitle mode exports a timestamped UTF-8 SRT sidecar to Downloads/Recap Flow MM on Android 10+; subtitle cues retain transcript-derived timing.

## Removed
- FAL key / FAL rendering.
- Groq API key and Groq Whisper.
- VoxCPM2, ONNX and voice-clone backend.
- Any mandatory paid cloud-render service.

## Important limitations before release
- AssemblyAI language coverage and timestamp quality must be validated with the user's actual source-language videos and key.
- A two-hour stereo 48 kHz PCM timeline is about 1.38 GB; original-audio preservation temporarily requires additional storage. The app checks free space before creating the main mix, but a real-device storage stress test is still required.
- Myanmar Subtitle mode currently exports a separate SRT file; hard-burned subtitles, font/position styling and a full subtitle-layout editor are not implemented yet.
- The dubbing export pipeline replaces source dialogue with generated speech while retaining low-volume source ambience.
- Speaker A/B currently map to the configured male/female voice profiles; diarization accuracy must be tested.
- No APK from this branch is considered release-ready until CI compiles the latest commit and the user tests it on-device with short, long and two-hour videos.
