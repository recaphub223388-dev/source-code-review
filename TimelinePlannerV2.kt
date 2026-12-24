package com.recapflow.mm

import kotlin.math.roundToInt

/** Pure scheduling layer. No decoding, rendering, trimming, or muxing occurs here. */
internal object TimelinePlannerV2 {
    const val SAMPLE_RATE = 24_000
    const val SEQUENTIAL_GUARD_MS = 60L
    const val MAX_WSOLA_SPEED = 1.18
    private const val NARRATION_PAUSE_MS = 120L
    private const val MAX_NARRATOR_SHIFT_MS = 450L
    private const val MAX_DIALOGUE_RIPPLE_SHIFT_MS = 450L

    data class Input(
        val segmentIndex: Int,
        val sourceStartMs: Long,
        val sourceEndMs: Long,
        val audioSamples: Int,
        val role: SegmentRole,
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
        val role: SegmentRole,
        val reason: String
    )
    data class Result(val placements: List<Placement>, val failures: List<Failure>) {
        val isValid: Boolean get() = failures.isEmpty()
    }

    fun plan(mode: AppMode, inputs: List<Input>, videoDurationMs: Long, requestedSpeed: Double): Result {
        val ordered = inputs.filter { it.audioSamples > 0 }.sortedBy { it.sourceStartMs }
        if (ordered.isEmpty()) return Result(emptyList(), emptyList())
        return if (mode == AppMode.RECAP || mode == AppMode.TRANSLATE_RECAP) {
            planNarration(ordered, videoDurationMs, requestedSpeed.coerceIn(0.80, 1.50))
        } else {
            planDubbing(ordered, videoDurationMs, requestedSpeed.coerceIn(0.80, 1.50))
        }
    }

    private fun planNarration(inputs: List<Input>, videoDurationMs: Long, requestedSpeed: Double): Result {
        val placements = ArrayList<Placement>(inputs.size)
        val failures = ArrayList<Failure>()
        val videoSamples = msToSamples(videoDurationMs)
        var cursor = 0L
        for (i in inputs.indices) {
            val item = inputs[i]
            val hint = msToSamples(item.sourceStartMs.coerceAtLeast(0L))
            val start = maxOf(cursor, hint)
            val available = (videoSamples - start).coerceAtLeast(0L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val requestedSamples = (item.audioSamples.toDouble() / requestedSpeed).roundToInt().coerceAtLeast(1)
            if (requestedSamples > available) {
                failures += Failure(item.segmentIndex, item.audioSamples, available,
                    item.audioSamples.toDouble() / available.coerceAtLeast(1).toDouble(), item.role,
                    "Complete narration would extend beyond the video end; speech is not truncated")
                continue
            }
            placements += Placement(item.segmentIndex, start, requestedSamples, item.audioSamples, requestedSpeed, false)
            cursor = start + requestedSamples
            if (i < inputs.lastIndex) cursor += msToSamples(NARRATION_PAUSE_MS)
        }
        return Result(placements, failures)
    }

    private fun planDubbing(inputs: List<Input>, videoDurationMs: Long, requestedSpeed: Double): Result {
        val placements = ArrayList<Placement>(inputs.size)
        val failures = ArrayList<Failure>()
        val videoSamples = msToSamples(videoDurationMs)
        // Dubbing has two independent speech roles. A narrator clip must not push
        // a character-dialogue anchor, and dialogue must not accumulate narrator drift.
        // Cross-role clips may occupy the same source time window; the renderer mixes
        // their prepared PCM on the shared timeline. Each role remains sequential itself.
        var previousNarratorEndSample = -1L
        var previousDialogueEndSample = -1L

        for (i in inputs.indices) {
            val item = inputs[i]
            val isNarrator = item.role == SegmentRole.NARRATOR
            val previousRoleEndSample = if (isNarrator) previousNarratorEndSample else previousDialogueEndSample
            val sourceStartMs = item.sourceStartMs.coerceAtLeast(0L)
            val nextStartMs = inputs.getOrNull(i + 1)?.sourceStartMs?.coerceAtLeast(0L)
            val ownEndMs = maxOf(item.sourceEndMs, sourceStartMs + 1L)
            val verifiedEndMs = item.verifiedQuietEndMs?.coerceAtLeast(ownEndMs) ?: ownEndMs

            // A clip may use its own source interval plus only independently verified quiet.
            // If even the bounded WSOLA duration does not fit, ripple later clips forward
            // instead of truncating speech or pretending unverified source audio is silent.
            val sourceWindowEndMs = if (nextStartMs == null) {
                minOf(verifiedEndMs, videoDurationMs)
            } else {
                minOf(verifiedEndMs, nextStartMs - SEQUENTIAL_GUARD_MS, videoDurationMs)
            }
            val sourceWindowSamples = msToSamples((sourceWindowEndMs - sourceStartMs).coerceAtLeast(0L))
                .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val requestedSamples = (item.audioSamples.toDouble() / requestedSpeed).roundToInt().coerceAtLeast(1)
            val maxAllowedSpeed = maxOf(MAX_WSOLA_SPEED, requestedSpeed)
            val minimumSafeSamples = kotlin.math.ceil(item.audioSamples.toDouble() / maxAllowedSpeed).toLong()
                .coerceAtLeast(1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val outputSamples = if (requestedSamples <= sourceWindowSamples) {
                requestedSamples
            } else {
                minOf(requestedSamples, minimumSafeSamples)
            }

            val sourceAnchorSample = msToSamples(sourceStartMs)
            val earliestAfterPrevious = if (previousRoleEndSample < 0L) sourceAnchorSample
                else previousRoleEndSample + msToSamples(SEQUENTIAL_GUARD_MS)
            val startSample = if (isNarrator) {
                maxOf(sourceAnchorSample, earliestAfterPrevious)
            } else {
                maxOf(sourceAnchorSample, earliestAfterPrevious)
            }
            val startMs = samplesToMs(startSample)
            val shiftMs = (startMs - sourceStartMs).coerceAtLeast(0L)
            val requiredSpeed = if (outputSamples > 0) item.audioSamples.toDouble() / outputSamples.toDouble()
                else Double.POSITIVE_INFINITY
            val availableToVideoEnd = (videoSamples - startSample).coerceAtLeast(0L)
                .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

            val reason = when {
                isNarrator && shiftMs > MAX_NARRATOR_SHIFT_MS ->
                    "Narrator would shift ${shiftMs}ms beyond the ${MAX_NARRATOR_SHIFT_MS}ms limit"
                !isNarrator && shiftMs > MAX_DIALOGUE_RIPPLE_SHIFT_MS ->
                    "Ripple alignment would shift dialogue ${shiftMs}ms beyond the ${MAX_DIALOGUE_RIPPLE_SHIFT_MS}ms safety limit"
                requiredSpeed > maxAllowedSpeed + 0.0001 ->
                    "Complete TTS clip exceeds the bounded WSOLA speed"
                outputSamples > availableToVideoEnd ->
                    "Complete TTS clip would extend beyond video end after ripple alignment"
                else -> null
            }

            if (reason != null) {
                failures += Failure(item.segmentIndex, item.audioSamples, availableToVideoEnd,
                    requiredSpeed, item.role, reason)
                continue
            }

            placements += Placement(item.segmentIndex, startSample, outputSamples, item.audioSamples,
                requiredSpeed, !isNarrator)
            if (isNarrator) {
                previousNarratorEndSample = startSample + outputSamples
            } else {
                previousDialogueEndSample = startSample + outputSamples
            }
        }
        return Result(placements, failures)
    }

    private fun msToSamples(ms: Long): Long = (ms.coerceAtLeast(0L) * SAMPLE_RATE.toLong()) / 1000L
    private fun samplesToMs(samples: Long): Long = (samples.coerceAtLeast(0L) * 1000L) / SAMPLE_RATE.toLong()
}
