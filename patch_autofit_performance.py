from pathlib import Path
import sys

root = Path(sys.argv[1]) if len(sys.argv) > 1 else Path("project")
api = root / "app/src/main/java/com/recapflow/mm/ApiClient.kt"
vm = root / "app/src/main/java/com/recapflow/mm/RecapFlowViewModel.kt"

def replace_once(path: Path, old: str, new: str, label: str) -> None:
    text = path.read_text(encoding="utf-8")
    if new in text:
        print("Already applied:", label)
        return
    if old not in text:
        raise SystemExit("Patch precondition failed: " + label)
    path.write_text(text.replace(old, new, 1), encoding="utf-8")
    print("Applied:", label)

old_input = '''                        batch.forEach { seg ->
                            val durSec = ((seg.endMs - seg.startMs).coerceAtLeast(800L) / 1000.0)
                            inputArray.put(JSONObject().apply {
                                put("i", seg.index)
                                put("sec", String.format(java.util.Locale.US, "%.2f", durSec).toDouble())
                                if (!isRecapMode) {
                                    put("target_sec", String.format(java.util.Locale.US, "%.2f", durSec).toDouble())
                                }
                                // Recap modes use an initial character budget; DUBBING/VIDEO_TRANSLATE omit hard char caps
                                // so Gemini never truncates or drops Burmese syllables to squeeze short dialogue lines.
                                if (isRecapMode) {
                                    put("max_chars", maxOf(12, (durSec * 10.5).toInt()))
                                }
                                put("text", seg.originalText)
                            })
                        }
'''
new_input = '''                        batch.forEachIndexed { localIndex, seg ->
                            val durSec = ((seg.endMs - seg.startMs).coerceAtLeast(800L) / 1000.0)
                            val nextSeg = workingSegments.getOrNull(startIdx + localIndex + 1)
                            val availableMs = (minOf((nextSeg?.startMs ?: (seg.endMs + 2000L)) - 60L, seg.endMs + 80L) - seg.startMs).coerceAtLeast(200L)
                            val targetSec = availableMs / 1000.0
                            inputArray.put(JSONObject().apply {
                                put("i", seg.index)
                                put("sec", String.format(java.util.Locale.US, "%.2f", durSec).toDouble())
                                put("target_sec", String.format(java.util.Locale.US, "%.2f", targetSec).toDouble())
                                // Recap modes use the true available slot, not the raw subtitle duration.
                                if (isRecapMode) {
                                    put("max_chars", maxOf(10, (targetSec * 9.5).toInt()))
                                }
                                put("text", seg.originalText)
                            })
                        }
'''
replace_once(api, old_input, new_input, "calculate the real speech slot before first script generation")

old_prompt = '''                            append("2. Return one JSON object for every input index i.\\n")
                            append("3. Never use Thai, Chinese, Japanese, Korean, or archaic words.\\n")
'''
new_prompt = '''                            append("2. Return one JSON object for every input index i.\\n")
                            append("2A. TIME BUDGET IS MANDATORY: `target_sec` is the measured available speech slot after accounting for the next scene/line boundary. Write a complete natural Burmese line that a normal human voice can finish within this slot at near-normal pace. Aim for about 90% of the slot; do not rely on fast TTS or later auto-fitting. Preserve essential meaning; if impossible, prioritize a complete natural sentence over broken wording.\\n")
                            append("3. Never use Thai, Chinese, Japanese, Korean, or archaic words.\\n")
'''
replace_once(api, old_prompt, new_prompt, "make the first Burmese script pass obey the real speech budget")

replace_once(vm,
    """                // Targeted Pass 2 script fitting (max 2 rounds) ONLY for segments overflowing at MAX_WSOLA_SPEED = 1.18f.\\n""",
    """                // Targeted script fitting: at most 2 repair rounds for genuine overflow only.\\n""",
    "update auto-fit policy comment")
replace_once(vm, """                    for (round in 1..3) {\\n""", """                    for (round in 1..2) {\\n""", "cap auto-fit at two rounds")
replace_once(vm, '"Auto-fitting ${reqs.size} overflowing line(s) (round $round/3)..."', '"Auto-fitting ${reqs.size} overflowing line(s) (round $round/2)..."', "show the correct auto-fit round count")

print("Recap Flow MM auto-fit performance patch completed.")
