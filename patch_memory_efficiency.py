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

# Explicitly remove the now-invalid decodedMap lookup inside the preparation loop.
# This uses a contextual guard because the replacement line also exists elsewhere.
engine_text = engine.read_text(encoding="utf-8")
old_loop_lookup = """        for (i in nonEmpty.indices) {
            val seg = nonEmpty[i]
            val decoded = decodedMap[seg.index]!!
"""
new_loop_lookup = """        for (i in nonEmpty.indices) {
            val seg = nonEmpty[i]
"""
if old_loop_lookup in engine_text:
    engine_text = engine_text.replace(old_loop_lookup, new_loop_lookup, 1)
    engine.write_text(engine_text, encoding="utf-8")
    print("Applied: remove cleared-map lookup from clip preparation loop")
elif new_loop_lookup in engine_text and "for (i in nonEmpty.indices) {\n            val seg = nonEmpty[i]\n            val decoded = decodedMap[seg.index]!!" not in engine_text:
    print("Already applied: remove cleared-map lookup from clip preparation loop")
else:
    raise SystemExit("Patch precondition failed: clip preparation loop context changed")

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

# Preserve tiny encoder-delay metadata separately so the PCM arrays can be released.
engine_text = engine.read_text(encoding="utf-8")
old_map = """        val decodedMap = HashMap<Int, CodecDelayReader.DecodedAudio>(nonEmpty.size)
"""
new_map = """        val decodedMap = HashMap<Int, CodecDelayReader.DecodedAudio>(nonEmpty.size)
        val decodedDelaySourceByIndex = HashMap<Int, String>(nonEmpty.size)
"""
if old_map in engine_text and new_map not in engine_text:
    engine_text = engine_text.replace(old_map, new_map, 1)
old_store = """            decodedMap[seg.index] = decoded
"""
new_store = """            decodedMap[seg.index] = decoded
            decodedDelaySourceByIndex[seg.index] = decoded.delayInfo.source
"""
if old_store in engine_text and new_store not in engine_text:
    engine_text = engine_text.replace(old_store, new_store, 1)
old_meta = "decoded.delayInfo.source"
new_meta = 'decodedDelaySourceByIndex[seg.index] ?: "unavailable"'
engine_text = engine_text.replace(old_meta, new_meta)
# The decode loop still needs its local decoded value; restore its metadata assignment.
engine_text = engine_text.replace(
    'decodedDelaySourceByIndex[seg.index] = decodedDelaySourceByIndex[seg.index] ?: "unavailable"',
    'decodedDelaySourceByIndex[seg.index] = decoded.delayInfo.source'
)
engine.write_text(engine_text, encoding="utf-8")
if "decoded.delayInfo.source" in engine_text and "decodedMap[seg.index] = decoded" not in engine_text:
    raise SystemExit("Unexpected metadata cleanup state")
print("Preserved encoder-delay source metadata without retaining decoded PCM arrays.")

print("Recap Flow MM long-form PCM memory patch completed.")
