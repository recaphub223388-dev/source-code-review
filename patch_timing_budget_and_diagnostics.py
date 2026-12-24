from pathlib import Path
import sys

root = Path(sys.argv[1]) if len(sys.argv) > 1 else Path("project")
base = root / "app/src/main/java/com/recapflow/mm"
api = base / "ApiClient.kt"
vm = base / "RecapFlowViewModel.kt"
engine = base / "SyncTimelineEngine.kt"
planner = base / "TimelinePlannerV2.kt"

def replace_once(path, old, new, label):
    data = path.read_text(encoding="utf-8")
    if new in data:
        print("Already applied:", label)
        return
    if old not in data:
        raise SystemExit("Patch precondition failed: " + label)
    path.write_text(data.replace(old, new, 1), encoding="utf-8")
    print("Applied:", label)

replace_once(api,
    '            val targetSec = availableMs / 1000.0\n',
    '            val targetSec = (availableMs * 0.82) / 1000.0\n',
    "reserve 18 percent timing headroom in initial script generation")

replace_once(api,
'''                                put("target_sec", String.format(java.util.Locale.US, "%.2f", targetSec).toDouble())
                                // Recap modes use the true available slot, not the raw subtitle duration.
                                if (isRecapMode) {
                                    put("max_chars", maxOf(10, (targetSec * 9.5).toInt()))
                                }
''',
'''                                put("target_sec", String.format(java.util.Locale.US, "%.2f", targetSec).toDouble())
                                // Soft pacing hint for every mode; keep complete Burmese words and sentences.
                                put("target_chars", maxOf(8, (targetSec * 9.5).toInt()))
                                if (isRecapMode) {
                                    put("max_chars", maxOf(8, (targetSec * 9.5).toInt()))
                                }
''',
    "provide a soft Burmese character budget in every mode")

replace_once(api,
'                            append("2A. TIME BUDGET IS MANDATORY: \`target_sec\` is the measured available speech slot after accounting for the next scene/line boundary. Write a complete natural Burmese line that a normal human voice can finish within this slot at near-normal pace. Aim for about 90% of the slot; do not rely on fast TTS or later auto-fitting. Preserve essential meaning; if impossible, prioritize a complete natural sentence over broken wording.\\n")\n',
'                            append("2A. TIME BUDGET IS MANDATORY: \`target_sec\` already includes an 18% safety reserve inside the measured source slot. Write a complete natural Burmese line that a normal human voice can finish within target_sec at near-normal pace. Treat \`target_chars\` as a soft concision guide, not permission to break words. Remove redundant wording and do not add explanations absent from the source. Preserve all essential meaning; never create fragments.\\n")\n',
    "enforce first-pass time budget with headroom")

old_scan = '''                        val reqs = mutableListOf<ApiClient.OverflowTightenRequest>()
                        for (i in updated.indices) {
                            val seg = updated[i]
                            val path = seg.audioPath ?: continue
                            if (seg.burmeseText.isBlank()) continue
                            val nextSeg = updated.getOrNull(i + 1)
                            val nextStart = nextSeg?.startMs ?: (seg.endMs + 2000L)
                            val availMs = (minOf(nextStart - 60L, seg.endMs + 80L) - seg.startMs).coerceAtLeast(200L)
                            val durMs = measureAudioDurationMs(File(path))
                            if (durMs > (availMs * maxSpeed).toLong()) {
                                val gapToNext = if (nextSeg != null) (nextSeg.startMs - seg.endMs) else Long.MAX_VALUE
                                val isSplitPair = nextSeg != null && nextSeg.role == seg.role && gapToNext in -50L..150L
                                val nextSlot = if (isSplitPair && nextSeg != null) {
                                    val nnStart = updated.getOrNull(i + 2)?.startMs ?: (nextSeg.endMs + 2000L)
                                    (minOf(nnStart - 60L, nextSeg.endMs + 80L) - nextSeg.startMs).coerceAtLeast(200L)
                                } else null
                                reqs.add(
                                    ApiClient.OverflowTightenRequest(
                                        index = seg.index,
                                        originalText = seg.originalText,
                                        currentBurmese = seg.burmeseText,
                                        availableSlotMs = availMs,
                                        actualTtsMs = durMs,
                                        nextIndex = if (isSplitPair) nextSeg?.index else null,
                                        nextOriginalText = if (isSplitPair) nextSeg?.originalText else null,
                                        nextCurrentBurmese = if (isSplitPair) nextSeg?.burmeseText else null,
                                        nextSlotMs = nextSlot
                                    )
                                )
                            }
                        }
'''
new_scan = '''                        val reqs = mutableListOf<ApiClient.OverflowTightenRequest>()
                        val measured = mutableListOf<Triple<Int, Long, Long>>() // list index, available ms, measured TTS ms
                        for (i in updated.indices) {
                            val seg = updated[i]
                            val path = seg.audioPath ?: continue
                            if (seg.burmeseText.isBlank()) continue
                            val nextSeg = updated.getOrNull(i + 1)
                            val nextStart = nextSeg?.startMs ?: (seg.endMs + 2000L)
                            val availMs = (minOf(nextStart - 60L, seg.endMs + 80L) - seg.startMs).coerceAtLeast(200L)
                            val durMs = measureAudioDurationMs(File(path))
                            measured.add(Triple(i, availMs, durMs))
                        }
                        val projectedDriftMs = measured.sumOf { (it.third - it.second).coerceAtLeast(0L) }
                        val critical = measured.filter { it.third > (it.second * maxSpeed).toLong() }
                        val cumulativeCandidates = if (projectedDriftMs > 180L) {
                            measured.filter { it.third > it.second && it.third <= (it.second * maxSpeed).toLong() }
                                .sortedByDescending { it.third - it.second }
                                .take(12)
                        } else emptyList()
                        val selectedIndices = (critical + cumulativeCandidates).map { it.first }.toSet()
                        for ((i, availMs, durMs) in measured) {
                            if (i !in selectedIndices) continue
                            val seg = updated[i]
                            val nextSeg = updated.getOrNull(i + 1)
                            val gapToNext = if (nextSeg != null) (nextSeg.startMs - seg.endMs) else Long.MAX_VALUE
                            val isSplitPair = nextSeg != null && nextSeg.role == seg.role && gapToNext in -50L..150L
                            val nextSlot = if (isSplitPair && nextSeg != null) {
                                val nnStart = updated.getOrNull(i + 2)?.startMs ?: (nextSeg.endMs + 2000L)
                                (minOf(nnStart - 60L, nextSeg.endMs + 80L) - nextSeg.startMs).coerceAtLeast(200L)
                            } else null
                            reqs.add(
                                ApiClient.OverflowTightenRequest(
                                    index = seg.index,
                                    originalText = seg.originalText,
                                    currentBurmese = seg.burmeseText,
                                    availableSlotMs = availMs,
                                    actualTtsMs = durMs,
                                    nextIndex = if (isSplitPair) nextSeg?.index else null,
                                    nextOriginalText = if (isSplitPair) nextSeg?.originalText else null,
                                    nextCurrentBurmese = if (isSplitPair) nextSeg?.burmeseText else null,
                                    nextSlotMs = nextSlot
                                )
                            )
                        }
'''
replace_once(vm, old_scan, new_scan,
    "detect cumulative drift and cap repair batch to 12 extra lines")

replace_once(api,
    '            val maxNaturalMs = (r.availableSlotMs * 1.16).toLong().coerceAtLeast(300L)\n',
    '            val maxNaturalMs = (r.availableSlotMs * 0.90).toLong().coerceAtLeast(250L)\n',
    "tighten rewritten speech to 90 percent of its slot to repay accumulated drift")

replace_once(api,
'            append("Rewrite ONLY these lines into tighter, crisp, everyday spoken Burmese so natural 1.0x–1.16x speech finishes within \`target_max_tts_ms\`.\\n")\n',
'            append("Rewrite ONLY these lines into tighter, crisp, everyday spoken Burmese so natural near-1.0x speech finishes within \`target_max_tts_ms\` (90% of the source slot). This headroom is required to repay cumulative timing drift across scenes.\\n")\n',
    "tell overflow repair to repay accumulated timing drift")

replace_once(engine,
'''                val overflowMs = (sourceMs - availableMs).coerceAtLeast(0L)
                OverflowItem(
                    segmentIndex = failure.segmentIndex,
                    availableSlotMs = availableMs,
                    generatedDurationMs = sourceMs,
                    overflowMs = overflowMs,
                    diagnosticTag = if (failure.reason.contains("locked dialogue anchor")) "DIALOGUE_OVERLAP_BLOCKED" else "GENUINE_OVERFLOW",
                    diagnosticNote = failure.reason,
                    role = failure.role,
                    trimNeededMs = overflowMs.coerceAtLeast(1L)
                )
''',
'''                val overflowMs = (sourceMs - availableMs).coerceAtLeast(0L)
                val shiftMs = Regex("""shift (\\d+)ms""").find(failure.reason)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
                val shiftExcessMs = (shiftMs - 450L).coerceAtLeast(0L)
                OverflowItem(
                    segmentIndex = failure.segmentIndex,
                    availableSlotMs = availableMs,
                    generatedDurationMs = sourceMs,
                    overflowMs = overflowMs,
                    diagnosticTag = if (failure.reason.contains("locked dialogue anchor")) "DIALOGUE_OVERLAP_BLOCKED" else if (shiftMs > 0L) "CUMULATIVE_SHIFT_LIMIT" else "GENUINE_OVERFLOW",
                    diagnosticNote = failure.reason,
                    role = failure.role,
                    startDevMs = shiftMs,
                    trimNeededMs = if (shiftMs > 0L) shiftExcessMs.coerceAtLeast(1L) else overflowMs.coerceAtLeast(1L)
                )
''',
    "report actual source slot and cumulative shift excess in export errors")

replace_once(planner,
'''                failures += Failure(item.segmentIndex, item.audioSamples, availableToVideoEnd,
                    requiredSpeed, item.role, reason)
''',
'''                // Report the source speech window, not all remaining video time.
                // The latter made a 2-second slot look like a 247-second slot in Export errors.
                failures += Failure(item.segmentIndex, item.audioSamples, sourceWindowSamples,
                    requiredSpeed, item.role, reason)
''',
    "fix planner failure slot diagnostics")

print("Recap Flow MM timing-budget, cumulative-drift, and diagnostics patch completed.")
