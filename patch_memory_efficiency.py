from pathlib import Path

root = Path("project")
engine = root / "app/src/main/java/com/recapflow/mm/SyncTimelineEngine.kt"

def replace_once(path, old, new, label):
    s = path.read_text(encoding="utf-8")
    if new in s:
        print("Already applied:", label)
        return
    if old not in s:
        raise SystemExit("Patch precondition failed: " + label)
    path.write_text(s.replace(old, new, 1), encoding="utf-8")
    print("Applied:", label)

replace_once(
    engine,
    """        val timelinePlan = TimelinePlannerV2.plan(mode, plannerInputs, videoDurationUs / 1000L, clampedBaseSpeed.toDouble())
""",
    """        // The trimmed PCM arrays now own the samples needed by planning/rendering.
        // Drop the original decode map before preparing clips to avoid retaining duplicate
        // ShortArray references for long-form projects with many TTS segments.
        decodedMap.clear()

        val timelinePlan = TimelinePlannerV2.plan(mode, plannerInputs, videoDurationUs / 1000L, clampedBaseSpeed.toDouble())
""",
    "release original decoded audio map after trimmed PCM planning inputs are prepared"
)

replace_once(
    engine,
    """            val decoded = decodedMap[seg.index]!!
            val rawTargetStartUs = seg.startMs.coerceAtLeast(0L) * 1000L
""",
    """            val rawTargetStartUs = seg.startMs.coerceAtLeast(0L) * 1000L
""",
    "stop retaining decoded map lookups during clip preparation"
)

replace_once(
    engine,
    """            val pcm = trimmedPcmByIndex[seg.index] ?: decoded.samples
""",
    """            val pcm = trimmedPcmByIndex[seg.index]
                ?: throw SyncBuildException("Trimmed PCM missing for segment " + seg.index, listOf(seg.index))
""",
    "use only the planned trimmed PCM array during clip preparation"
)

# Remove stale references to disabled voice engines from explanatory comments.
for rel, old, new in [
    ("app/src/main/java/com/recapflow/mm/CodecDelayReader.kt",
     "Uncompressed WAV PCM (Gemini TTS, Offline MMS, VoxCPM2)",
     "Uncompressed WAV PCM (Gemini TTS)"),
    ("app/src/main/java/com/recapflow/mm/SyncTimelineEngine.kt",
     "Gemini TTS, and inactive VoxCPM2; exact rational 3:2 upsample for Offline MMS 16 kHz",
     "Gemini TTS; exact rational resampling for supported PCM input rates"),
    ("app/src/main/java/com/recapflow/mm/AudioResampler.kt",
     "Exact rational 3:2 upsampling for Offline MMS (16 kHz -> 24 kHz).",
     "Exact rational resampling for supported input sample rates.")
]:
    path = root / rel
    if path.exists():
        s = path.read_text(encoding="utf-8")
        if old in s:
            path.write_text(s.replace(old, new, 1), encoding="utf-8")
            print("Cleaned stale engine comment:", rel)

print("Recap Flow MM long-form PCM memory patch completed.")
