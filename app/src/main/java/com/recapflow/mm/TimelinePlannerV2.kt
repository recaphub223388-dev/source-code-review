package com.recapflow.mm

/**
 * Deterministic timeline planner, separated from decoding, DSP and muxing.
 * It decides where complete TTS clips may be placed before any PCM is modified.
 *
 * Recap modes are narration: Whisper timestamps are hints, not locked dialogue anchors.
 * Dubbing modes preserve source start anchors and reserve a real inter-clip guard.
 * If a complete clip cannot fit within the bounded WSOLA ratio, planning fails before
 * rendering; callers must never truncate speech or invent source silence.
 */
internal object TimelinePlannerV2 {
    const val SAMPLE_RATE = 24_000
    const val SEQUENTIAL_GUARD_MS = 60L
    const val MAX_WSOLA_SPEED = 1.18
    private const val NARRATION_PAUSE_MS = 120L

    data class Input(
        val segmentIndex: Int,
        val sourceStartMs: Long,
        val sourceEndMs: Long,
        val audioSamples: Int,
        val role: SegmentRole,
        /** End of a source-audio quiet run verified by the source analyser; null means none. */
        val verifiedQuietEndMs: Long? = null
    )

    data class Placement(
        val segmentIndex: Int,
        val startSample: Long,
        val outputSamples: Int,
        val sourceSamples: Int,
        val requiredSpeed: Double,
        val isSourceAnchored: Boolean
    )

    data class Failure(
        val segmentIndex: Int,
        val sourceSamples: Int,
        val availableSamples: Int,
        val requiredSpeed: Double,
        val reason: String
    )

    data class Result(val placements: List<Placement>, val failures: List<Failure>) {
        val isValid: Boolean get() = failures.isEmpty()
    }

    fun plan(mode: AppMode, inputs: List<Input>): Result {
        val ordered = inputs.filter { it.audioSamples > 0 }.sortedBy { it.sourceStartMs }
        if (ordered.isEmpty()) return Result(emptyList(), emptyList())
        return if (mode == AppMode.RECAP || mode == AppMode.TRANSLATE_RECAP) {
            planNarration(ordered)
        } else {
            planSourceAnchored(ordered)
        }
    }

    private fun planNarration(inputs: List<Input>): Result {
        val out = ArrayList<Placement>(inputs.size)
        var cursor = 0L
        for (item in inputs) {
            val hint = msToSamples(item.sourceStartMs.coerceAtLeast(0L))
            val start = maxOf(cursor, hint)
            out += Placement(item.segmentIndex, start, item.audioSamples, item.audioSamples, 1.0, false)
            cursor = start + item.audioSamples + msToSamples(NARRATION_PAUSE_MS)
        }
        return Result(out, emptyList())
    }

    private fun planSourceAnchored(inputs: List<Input>): Result {
        val out = ArrayList<Placement>(inputs.size)
        val failures = ArrayList<Failure>()
        for (i in inputs.indices) {
            val item = inputs[i]
            val startMs = item.sourceStartMs.coerceAtLeast(0L)
            val nextStartMs = inputs.getOrNull(i + 1)?.sourceStartMs?.coerceAtLeast(0L)
            val ownEndMs = maxOf(item.sourceEndMs, startMs + 1L)
            val verifiedEndMs = item.verifiedQuietEndMs?.coerceAtLeast(ownEndMs) ?: ownEndMs
            val safeEndMs = if (nextStartMs == null) {
                verifiedEndMs
            } else {
                minOf(verifiedEndMs, nextStartMs - SEQUENTIAL_GUARD_MS)
            }
            val availableMs = (safeEndMs - startMs).coerceAtLeast(0L)
            val availableSamples = msToSamples(availableMs).coerceAtLeast(0L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            if (availableSamples <= 0) {
                failures += Failure(item.segmentIndex, item.audioSamples, availableSamples, Double.POSITIVE_INFINITY,
                    "No source-time window remains after preserving the ${SEQUENTIAL_GUARD_MS}ms dialogue guard")
                continue
            }
            val outputSamples = minOf(item.audioSamples, availableSamples)
            val requiredSpeed = item.audioSamples.toDouble() / outputSamples.toDouble()
            if (requiredSpeed > MAX_WSOLA_SPEED) {
                failures += Failure(item.segmentIndex, item.audioSamples, availableSamples, requiredSpeed,
                    "Complete TTS clip exceeds source window at bounded WSOLA speed")
                continue
            }
            out += Placement(item.segmentIndex, msToSamples(startMs), outputSamples, item.audioSamples,
                requiredSpeed, true)
        }
        return Result(out, failures)
    }

    private fun msToSamples(ms: Long): Long = (ms.coerceAtLeast(0L) * SAMPLE_RATE.toLong()) / 1000L
}
