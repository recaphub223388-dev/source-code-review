package com.recapflow.mm

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.StatFs
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Shared Audio/Video Synchronization Engine used by ALL 4 modes:
 * - Movie Recap (RECAP)
 * - Recap Translate (TRANSLATE_RECAP)
 * - Dubbing (DUBBING)
 * - Video Translate (VIDEO_TRANSLATE)
 *
 * Canonical timeline rate: 24,000 Hz mono PCM16 (exact 1:1 native match for Edge TTS,
 * Gemini TTS, and inactive VoxCPM2; exact rational 3:2 upsample for Offline MMS 16 kHz).
 *
 * Key guarantees:
 * 1. Every clip is strictly re-anchored to its original targetStartUs (ZERO one-way snowball drift).
 * 2. Never silently skips failed/missing audio segments — throws SyncBuildException listing failures.
 * 3. Distinguishes genuine simultaneous original speech (additive mix, NO crossfade, NO ducking)
 *    from TTS duration overflow (gap-borrow -> bounded WSOLA -> overflow-only micro-crossfade/duck).
 * 4. Preserves exact trailing sample count equal to videoTrackDurationUs.
 * 5. For VIDEO_TRANSLATE / DUBBING background preservation: ducking and mid-channel attenuation
 *    are documented approximations, NOT guaranteed neural vocal separation.
 */
object SyncTimelineEngine {

    const val TIMELINE_SAMPLE_RATE = 24_000
    private const val CHUNK_SAMPLES = 4096
    private const val MICRO_OVERLAP_US = 80_000L       // 80 ms overflow micro-crossfade limit
    private const val MODERATE_OVERLAP_US = 350_000L   // 350 ms overflow ducking window limit
    private const val MAX_WSOLA_SPEED = 1.18f
    private const val DUCK_GAIN_SPEECH = 0.05f         // ~ -26 dB suppression during active speech
    private const val DUCK_GAIN_SPEECH_VTRANS = 0.10f  // ~ -20 dB suppression for VIDEO_TRANSLATE
    private const val DUBBING_GAP_GAIN_CAP = 0.20f     // prevent untranslated dialogue bursting in gaps
    private const val DUCK_GAIN_OVERFLOW_TAIL = 0.50f  // -6 dB tail duck strictly on TTS overflow
    private const val SIMULTANEOUS_HEADROOM = 0.707f   // -3 dB per voice when mixing verified simultaneous dialogue
    private const val MIN_SEQUENTIAL_GAP_US = 60_000L  // 60 ms natural breath gap between sequential clips
    private const val RMS_WARN_DRIFT_US = 500_000L       // warn when drift exceeds 500 ms (NO truncation!)
    private const val TARGET_SPEECH_RMS = 3200.0         // ~ -20 dBFS gentle target
    private const val RMS_MIN_GAIN = 0.70f               // ~ -3.1 dB max cut
    private const val RMS_MAX_GAIN = 1.60f               // ~ +4.1 dB max boost
    private const val RMS_PEAK_CEILING = 29490.0         // ~ -0.9 dBFS peak safety
    private const val TAIL_FADE_SAMPLES = 360          // 15 ms cosine fade-out @ 24 kHz to avoid clicks
    private const val ONSET_SCAN_LIMIT_US = 5_000_000L // scan first 5 s dynamically (never hardcoded offset)
    private const val SILENCE_GUARD_TAIL_US = 80_000L  // allow only 80 ms natural breath past source endMs
    private const val MAX_NARRATOR_START_SHIFT_MS = 450L
    private const val SILENCE_FRAME_SAMPLES = 480      // 20 ms frame @ 24 kHz
    private const val SILENCE_EDGE_GUARD_FRAMES = 3    // 60 ms guard on both sides of active/uncertain frames
    private const val MIN_VERIFIED_SILENCE_FRAMES = 9  // 180 ms unbroken verified quiet minimum
    private const val MIN_VERIFIED_SILENCE_MS = 180L
    private const val MIN_SILENCE_RMS_FLOOR = 250.0
    private const val MAX_SILENCE_RMS = 600.0          // ~ -35 dBFS ceiling; BGM fails closed
    private const val DIGITAL_ZERO_RMS = 25.0
    private const val MAX_SILENCE_ZCR = 0.15
    private const val STABILITY_DELTA_MIN = 60.0
    private const val TEMP_DISK_SAFETY_MARGIN = 1.25

    class SyncBuildException(message: String, val missingSegmentIndices: List<Int>) : IllegalStateException(message)

    data class OverflowItem(
        val segmentIndex: Int,
        val availableSlotMs: Long,
        val generatedDurationMs: Long,
        val overflowMs: Long,
        val diagnosticTag: String = "GENUINE_OVERFLOW",
        val diagnosticNote: String = "",
        val role: SegmentRole = SegmentRole.UNCERTAIN,
        val startDevMs: Long = 0L,
        val verifiedSilentGapMs: Long = 0L,
        val trimNeededMs: Long = overflowMs
    )

    class SyncOverflowException(
        val items: List<OverflowItem>
    ) : IllegalStateException(
        buildString {
            append("Export blocked: ${items.size} segment(s) violate safe sync bounds at MAX_WSOLA_SPEED=${MAX_WSOLA_SPEED}x (no words truncated, no silence filled): ")
            append(items.joinToString("; ") {
                val notePart = if (it.diagnosticNote.isNotBlank()) " - ${it.diagnosticNote}" else ""
                "Scene ${it.segmentIndex + 1} [${it.role}/${it.diagnosticTag}] (slot=${it.availableSlotMs}ms, tts=${it.generatedDurationMs}ms, startDev=+${it.startDevMs}ms, verifiedGap=${it.verifiedSilentGapMs}ms, trim=${it.trimNeededMs}ms$notePart)"
            })
        }
    )

    data class PlacementRecord(
        val segmentIndex: Int,
        val targetStartUs: Long,
        val targetEndUs: Long,
        val actualStartUs: Long,
        val actualEndUs: Long,
        val wsolaSpeed: Float,
        val isGenuineOverlap: Boolean,
        val overflowResolution: String,
        val encoderDelaySource: String,
        val role: SegmentRole = SegmentRole.UNCERTAIN,
        val roleConfidence: Float = 0.0f,
        val startDevMs: Long = 0L,
        val endDevMs: Long = 0L,
        val chainPushMs: Long = 0L,
        val verifiedSilentGapMs: Long = 0L,
        val reanchorDevMs: Long = 0L,
        val isReanchor: Boolean = false
    )

    data class SyncTelemetry(
        val maxAbsDialogueStartDevMs: Long = 0L,
        val maxAbsNarratorStartDevMs: Long = 0L,
        val meanAbsStartDevMs: Double = 0.0,
        val p95AbsStartDevMs: Long = 0L,
        val maxChainGrossOverrunMs: Long = 0L,
        val reanchorCount: Int = 0,
        val unverifiedGapCount: Int = 0,
        val longestNarratorShiftChain: Int = 0,
        val silenceHeuristicNote: String = "RMS + envelope stability + ZCR (conservative fail-closed heuristic; NOT guaranteed speech detection — steady low-level voiced speech can pass)."
    )

    data class BuiltTimeline(
        val masterWavFile: File,
        val syncedSubtitles: List<SubtitleSegment>,
        val placements: List<PlacementRecord>,
        val totalSamples: Long,
        val warnings: List<String>,
        val originalAudioPolicyNote: String,
        val telemetry: SyncTelemetry = SyncTelemetry()
    )

    /**
     * Conservative fail-closed source-audio silence map built from un-attenuated 20 ms mono frames
     * using RMS + envelope stability + Zero-Crossing Rate (ZCR).
     *
     * Limitation: This heuristic is NOT guaranteed speech detection. Steady, sustained, low-level
     * voiced speech (below RMS 250 with small frame delta and ZCR <= 0.15) can falsely pass.
     * Any ambiguous low-energy frame fails closed and is marked UNAVAILABLE.
     */
    class SourceSilenceMap(
        val rmsFrames: FloatArray,
        val zcrFrames: FloatArray,
        val noiseFloor: Double,
        val silenceThresh: Double,
        val stabilityThresh: Double,
        val verifiedSilentFlags: BooleanArray
    ) {
        private val frameDurationUs = (SILENCE_FRAME_SAMPLES.toLong() * 1_000_000L) / TIMELINE_SAMPLE_RATE.toLong()

        fun verifyQuietGapMs(fromUs: Long, toUs: Long): Long {
            if (toUs <= fromUs || verifiedSilentFlags.isEmpty()) return 0L
            val startIdx = (fromUs.coerceAtLeast(0L) / frameDurationUs).toInt().coerceIn(0, verifiedSilentFlags.size)
            val endIdx = (toUs.coerceAtLeast(0L) / frameDurationUs).toInt().coerceIn(0, verifiedSilentFlags.size)
            if (endIdx - startIdx < MIN_VERIFIED_SILENCE_FRAMES) return 0L
            for (k in startIdx until endIdx) {
                if (!verifiedSilentFlags[k]) return 0L
            }
            return ((endIdx - startIdx).toLong() * frameDurationUs) / 1000L
        }

        fun findVerifiedQuietEndUs(startUs: Long, limitUs: Long): Long {
            if (limitUs <= startUs || verifiedSilentFlags.isEmpty()) return startUs
            val startIdx = (startUs.coerceAtLeast(0L) / frameDurationUs).toInt().coerceIn(0, verifiedSilentFlags.size)
            val limitIdx = (limitUs.coerceAtLeast(0L) / frameDurationUs).toInt().coerceIn(0, verifiedSilentFlags.size)
            var runEnd = startIdx
            while (runEnd < limitIdx && verifiedSilentFlags[runEnd]) {
                runEnd++
            }
            return if (runEnd - startIdx >= MIN_VERIFIED_SILENCE_FRAMES) {
                min(limitUs, runEnd.toLong() * frameDurationUs)
            } else {
                startUs
            }
        }

        companion object {
            fun fromFrameMetrics(rmsList: List<Float>, zcrList: List<Float>): SourceSilenceMap {
                val n = min(rmsList.size, zcrList.size)
                if (n == 0) {
                    return SourceSilenceMap(
                        FloatArray(0), FloatArray(0), 0.0,
                        MIN_SILENCE_RMS_FLOOR, STABILITY_DELTA_MIN, BooleanArray(0)
                    )
                }
                val rmsArr = FloatArray(n) { rmsList[it] }
                val zcrArr = FloatArray(n) { zcrList[it] }
                val sorted = rmsArr.copyOf().also { it.sort() }
                val noiseFloor = sorted[(n * 0.10).toInt().coerceIn(0, n - 1)].toDouble()
                val silenceThresh = min(MAX_SILENCE_RMS, max(MIN_SILENCE_RMS_FLOOR, noiseFloor * 2.0))
                val stabilityThresh = max(STABILITY_DELTA_MIN, noiseFloor * 0.5)

                val rawSilent = BooleanArray(n)
                for (i in 0 until n) {
                    val rms = rmsArr[i].toDouble()
                    val zcr = zcrArr[i].toDouble()
                    val lowEnergy = rms <= silenceThresh
                    val stable = if (i == 0) true else kotlin.math.abs(rms - rmsArr[i - 1].toDouble()) <= stabilityThresh
                    val quietSpectrum = rms <= DIGITAL_ZERO_RMS || zcr <= MAX_SILENCE_ZCR
                    rawSilent[i] = lowEnergy && stable && quietSpectrum
                }

                // Apply 60 ms (3-frame) edge guard on both sides of any non-silent frame
                val guarded = rawSilent.copyOf()
                for (i in 0 until n) {
                    if (!rawSilent[i]) {
                        val lo = (i - SILENCE_EDGE_GUARD_FRAMES).coerceAtLeast(0)
                        val hi = (i + SILENCE_EDGE_GUARD_FRAMES).coerceAtMost(n - 1)
                        for (j in lo..hi) {
                            guarded[j] = false
                        }
                    }
                }
                return SourceSilenceMap(rmsArr, zcrArr, noiseFloor, silenceThresh, stabilityThresh, guarded)
            }
        }
    }

    private data class SourceAudioScanResult(
        val bgPcmFile: File?,
        val silenceMap: SourceSilenceMap?
    )

    data class BackgroundMixConfig(
        val sourceUri: Uri,
        val mode: AppMode,
        val keepOriginalAudio: Boolean,
        val originalVolume: Float,
        val useMidChannelAttenuation: Boolean = false
    )

    fun buildSyncedTimeline(
        segments: List<SubtitleSegment>,
        videoDurationUs: Long,
        speedRatio: Float,
        mode: AppMode,
        outWavFile: File,
        context: Context? = null,
        backgroundMix: BackgroundMixConfig? = null,
        sourceUri: Uri? = backgroundMix?.sourceUri
    ): BuiltTimeline {
        val nonEmpty = segments.filter { it.burmeseText.isNotBlank() }
            .sortedBy { it.startMs }

        val targetTotalSamples = ((videoDurationUs.coerceAtLeast(1_000_000L) * TIMELINE_SAMPLE_RATE.toLong()) / 1_000_000L)
        if (nonEmpty.isEmpty()) {
            // Write silent timeline matching exact video duration
            writeSilentWav(outWavFile, targetTotalSamples)
            return BuiltTimeline(
                masterWavFile = outWavFile,
                syncedSubtitles = segments,
                placements = emptyList(),
                totalSamples = targetTotalSamples,
                warnings = emptyList(),
                originalAudioPolicyNote = "No narration segments; silent timeline created."
            )
        }

        // Strict pre-build validation: NEVER silently skip missing/empty/corrupt audio segments
        val missingIndices = mutableListOf<Int>()
        val decodedMap = HashMap<Int, CodecDelayReader.DecodedAudio>(nonEmpty.size)
        for (seg in nonEmpty) {
            val path = seg.audioPath
            if (path.isNullOrBlank()) {
                missingIndices.add(seg.index)
                continue
            }
            val file = File(path)
            if (!file.exists() || file.length() <= 0L) {
                missingIndices.add(seg.index)
                continue
            }
            val decoded = CodecDelayReader.decodeToMono(file, TIMELINE_SAMPLE_RATE)
            if (decoded == null || decoded.samples.isEmpty()) {
                missingIndices.add(seg.index)
                continue
            }
            decodedMap[seg.index] = decoded
        }

        if (missingIndices.isNotEmpty()) {
            throw SyncBuildException(
                "Audio export stopped: ${missingIndices.size} segment(s) missing or unreadable: ${missingIndices.take(10)}",
                missingIndices
            )
        }

        val clampedBaseSpeed = speedRatio.coerceIn(0.80f, 1.50f)
        val warnings = mutableListOf<String>()
        val placements = mutableListOf<PlacementRecord>()
        val syncedSubs = mutableListOf<SubtitleSegment>()

        // Pre-compute each clip's anchored placement and WSOLA stretch BEFORE mixing
        data class PreparedClip(
            val seg: SubtitleSegment,
            val pcm: ShortArray,
            val startSample: Long,
            val targetStartUs: Long,
            val targetEndUs: Long,
            val genuineOverlapWithPrev: Boolean,
            val overflowOverlapSamples: Int,
            val overflowMode: String,
            val wsolaSpeed: Float,
            val delaySource: String
        )

        // Dynamic first-speech onset detection from actual source audio (Segment 0 ONLY; never hardcoded)
        val effectiveSourceUri = sourceUri ?: backgroundMix?.sourceUri
        val detectedFirstOnsetUs: Long? = if (context != null && effectiveSourceUri != null) {
            detectLeadingSpeechOnsetUs(context, effectiveSourceUri)
        } else {
            null
        }

        // Single-pass source audio scan (and optional background PCM extraction) BEFORE placement.
        // Reuses the exact same decoded PCM file for background mixing when keepOriginalAudio == true.
        val shouldMixOrigInEngine = context != null && backgroundMix != null && backgroundMix.keepOriginalAudio && backgroundMix.originalVolume > 0.01f
        val bgPcmOutFile = if (shouldMixOrigInEngine) File(outWavFile.parentFile, "orig_bg_24k.pcm") else null
        val sourceScan: SourceAudioScanResult = if (context != null && effectiveSourceUri != null) {
            extractSourceAudioAndMetrics(
                context = context,
                sourceUri = effectiveSourceUri,
                outBgFile = bgPcmOutFile,
                useMidAttenuation = backgroundMix?.useMidChannelAttenuation ?: false,
                expectedDurationUs = videoDurationUs
            )
        } else {
            SourceAudioScanResult(null, null)
        }
        val silenceMap = sourceScan.silenceMap
        val bgPcmFile = sourceScan.bgPcmFile

        // Decode and trim once, then create a deterministic plan before rendering.
        // The plan reserves the 60 ms dialogue guard in the actual output sample budget.
        val trimmedPcmByIndex = HashMap<Int, ShortArray>(nonEmpty.size)
        val plannerInputs = nonEmpty.mapIndexed { index, segment ->
            val decoded = decodedMap[segment.index]!!
            val trimmed = trimSilenceAdaptive(decoded.samples).let { if (it.isEmpty()) decoded.samples else it }
            trimmedPcmByIndex[segment.index] = trimmed
            val rawStartMs = segment.startMs.coerceAtLeast(0L)
            val adjustedStartMs = if (
                index == 0 && detectedFirstOnsetUs != null &&
                detectedFirstOnsetUs > rawStartMs * 1000L + MIN_SEQUENTIAL_GAP_US &&
                detectedFirstOnsetUs < maxOf(segment.endMs, segment.startMs + 200L) * 1000L
            ) detectedFirstOnsetUs / 1000L else rawStartMs
            val endMs = maxOf(segment.endMs, segment.startMs + 200L)
            val nextStartUs = nonEmpty.getOrNull(index + 1)?.startMs?.coerceAtLeast(0L)?.times(1000L) ?: videoDurationUs
            val quietLimitUs = nextStartUs - MIN_SEQUENTIAL_GAP_US
            val quietEndUs = silenceMap?.findVerifiedQuietEndUs(endMs * 1000L, quietLimitUs) ?: endMs * 1000L
            TimelinePlannerV2.Input(
                segmentIndex = segment.index,
                sourceStartMs = adjustedStartMs,
                sourceEndMs = endMs,
                audioSamples = trimmed.size,
                role = segment.role,
                verifiedQuietEndMs = if (quietEndUs > endMs * 1000L) quietEndUs / 1000L else null
            )
        }
        val timelinePlan = TimelinePlannerV2.plan(mode, plannerInputs, videoDurationUs / 1000L, clampedBaseSpeed.toDouble())
        if (!timelinePlan.isValid) {
            try { bgPcmFile?.delete() } catch (_: Exception) {}
            throw SyncOverflowException(timelinePlan.failures.map { failure ->
                val sourceMs = failure.sourceSamples.toLong() * 1000L / TIMELINE_SAMPLE_RATE
                val availableMs = failure.availableSamples.toLong() * 1000L / TIMELINE_SAMPLE_RATE
                val overflowMs = (sourceMs - availableMs).coerceAtLeast(0L)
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
            })
        }
        val plannedByIndex = timelinePlan.placements.associateBy { it.segmentIndex }

        val prepared = mutableListOf<PreparedClip>()
        val overflowItems = mutableListOf<OverflowItem>()
        val minGapSamples = (MIN_SEQUENTIAL_GAP_US * TIMELINE_SAMPLE_RATE.toLong()) / 1_000_000L
        var lastSeqEndSample = 0L
        var unverifiedGapCount = 0
        var reanchorCount = 0
        var inNarratorShiftChain = false
        var activeChainGrossOverrunMs = 0L
        var activeChainMaxStartDevMs = 0L
        var maxChainGrossOverrunMs = 0L
        var activeNarratorShiftLen = 0
        var longestNarratorShiftChain = 0
        var maxAbsDialogueStartDevMs = 0L
        var maxAbsNarratorStartDevMs = 0L
        val allAbsStartDevs = ArrayList<Long>(nonEmpty.size)

        try {
        for (i in nonEmpty.indices) {
            val seg = nonEmpty[i]
            val decoded = decodedMap[seg.index]!!
            val rawTargetStartUs = seg.startMs.coerceAtLeast(0L) * 1000L
            val targetEndUs = maxOf(seg.endMs.coerceAtLeast(seg.startMs + 200L), seg.startMs + 200L) * 1000L
            // Apply dynamic onset correction ONLY to Segment 0 when Whisper's timestamp lies in leading silence
            val targetStartUs = if (
                i == 0 &&
                detectedFirstOnsetUs != null &&
                detectedFirstOnsetUs > rawTargetStartUs + MIN_SEQUENTIAL_GAP_US &&
                detectedFirstOnsetUs < targetEndUs
            ) {
                warnings.add("Segment #${seg.index} onset aligned from ${rawTargetStartUs / 1000L}ms to source speech onset ${detectedFirstOnsetUs / 1000L}ms.")
                detectedFirstOnsetUs
            } else {
                rawTargetStartUs
            }
            val slotUs = targetEndUs - targetStartUs

            // Reuse the exact PCM measured by TimelinePlannerV2.
            val pcm = trimmedPcmByIndex[seg.index] ?: decoded.samples
            val plannedPlacement = plannedByIndex[seg.index]
                ?: throw SyncBuildException("Timeline plan missing segment " + seg.index, listOf(seg.index))

            // Apply user base playback speed if meaningfully != 1.0x
            var effSpeed = clampedBaseSpeed
            val nextSeg = nonEmpty.getOrNull(i + 1)
            val prevSeg = nonEmpty.getOrNull(i - 1)

            val prevTargetEndUs = prevSeg?.let { maxOf(it.endMs, it.startMs + 200L) * 1000L } ?: Long.MIN_VALUE
            val nextTargetStartUs = nextSeg?.let { it.startMs.coerceAtLeast(0L) * 1000L } ?: videoDurationUs

            // CRITICAL FIX: Only allow additive simultaneous mix when BOTH segments have
            // VERIFIED distinct speaker identities from reliable diarization.
            // Groq Whisper has no speaker diarization and frequently outputs jittered
            // overlapping timestamps for sequential single-speaker lines — mixing those
            // additively produces 2-3 Burmese voices talking on top of each other!
            val distinctSpeakersPrev = ApiClient.SPEAKER_DIARIZATION_AVAILABLE &&
                prevSeg != null &&
                !prevSeg.speakerTag.isNullOrBlank() &&
                !seg.speakerTag.isNullOrBlank() &&
                !prevSeg.speakerTag.equals(seg.speakerTag, ignoreCase = true)
            val distinctSpeakersNext = ApiClient.SPEAKER_DIARIZATION_AVAILABLE &&
                nextSeg != null &&
                !nextSeg.speakerTag.isNullOrBlank() &&
                !seg.speakerTag.isNullOrBlank() &&
                !nextSeg.speakerTag.equals(seg.speakerTag, ignoreCase = true)

            val genuineOverlapWithPrev = distinctSpeakersPrev && targetStartUs < prevTargetEndUs
            val genuineOverlapWithNext = distinctSpeakersNext && nextTargetStartUs < targetEndUs

            // Role classification (reuses existing conservative helper):
            // - CHARACTER_DIALOGUE & dialogue-safe UNCERTAIN: start anchor STRICTLY LOCKED at 0 ms.
            // - NARRATOR (and RECAP / TRANSLATE_RECAP / confirmed continuous narration): bounded local shift <= 450 ms.
            val isContinuousNarration = isLikelyContinuousNarration(mode, seg, prevSeg, nextSeg)
            if (seg.role == SegmentRole.UNCERTAIN && !isContinuousNarration && mode != AppMode.RECAP && mode != AppMode.TRANSLATE_RECAP) {
                warnings.add("Segment #${seg.index} has UNCERTAIN role without strong narrator context; kept strict dialogue boundary.")
            }

            val targetStartSample = (targetStartUs * TIMELINE_SAMPLE_RATE.toLong()) / 1_000_000L
            val lastSeqEndUs = (lastSeqEndSample * 1_000_000L) / TIMELINE_SAMPLE_RATE.toLong()
            val earliestSafeStartUs = if (i == 0 || genuineOverlapWithPrev) {
                targetStartUs
            } else {
                lastSeqEndUs + MIN_SEQUENTIAL_GAP_US
            }
            val startSample = plannedPlacement.startSample
            val startUs = (startSample * 1_000_000L) / TIMELINE_SAMPLE_RATE.toLong()
            val actualStartUs = startUs
            val startDevMs = ((actualStartUs - targetStartUs) / 1000L).coerceAtLeast(0L)
            var overflowMode = if (startDevMs > 0L) "narrator_shift_${startDevMs}ms" else "none"

            // Detect verified-silence re-anchor for an active narrator shift chain
            var isReanchor = false
            var reanchorDevMs = 0L
            if (inNarratorShiftChain && !genuineOverlapWithPrev && startDevMs == 0L) {
                val gapQuietMs = silenceMap?.verifyQuietGapMs(earliestSafeStartUs, targetStartUs) ?: 0L
                if (gapQuietMs >= MIN_VERIFIED_SILENCE_MS) {
                    isReanchor = true
                    reanchorDevMs = startDevMs
                    reanchorCount++
                    warnings.add(
                        "Segment #${seg.index} re-anchored at 0ms after verified quiet gap (${gapQuietMs}ms); " +
                            "pre-reanchor maxStartDev=${activeChainMaxStartDevMs}ms, grossOverrun=${activeChainGrossOverrunMs}ms."
                    )
                    inNarratorShiftChain = false
                    activeChainGrossOverrunMs = 0L
                    activeChainMaxStartDevMs = 0L
                    activeNarratorShiftLen = 0
                }
            }

            if (isContinuousNarration) {
                if (startDevMs > 0L) {
                    inNarratorShiftChain = true
                    activeNarratorShiftLen++
                    if (activeNarratorShiftLen > longestNarratorShiftChain) {
                        longestNarratorShiftChain = activeNarratorShiftLen
                    }
                    if (startDevMs > activeChainMaxStartDevMs) activeChainMaxStartDevMs = startDevMs
                }
                if (startDevMs > maxAbsNarratorStartDevMs) maxAbsNarratorStartDevMs = startDevMs
            } else {
                if (startDevMs > maxAbsDialogueStartDevMs) maxAbsDialogueStartDevMs = startDevMs
            }
            allAbsStartDevs.add(startDevMs)

            // Borrow ONLY genuinely source-verified quiet gaps while preserving the 60 ms sequential guard.
            val gapLimitUs = if (!genuineOverlapWithNext && nextSeg != null) {
                nextTargetStartUs - MIN_SEQUENTIAL_GAP_US
            } else {
                videoDurationUs
            }
            val verifiedQuietEndUs = silenceMap?.findVerifiedQuietEndUs(targetEndUs, gapLimitUs) ?: targetEndUs
            val verifiedSilentGapMs = ((verifiedQuietEndUs - targetEndUs).coerceAtLeast(0L)) / 1000L
            if (nextSeg != null && targetEndUs < gapLimitUs && verifiedSilentGapMs == 0L) {
                unverifiedGapCount++
            }
            val sceneBoundaryEndUs = when {
                !genuineOverlapWithNext && nextSeg != null && isContinuousNarration ->
                    gapLimitUs
                !genuineOverlapWithNext && nextSeg != null ->
                    min(gapLimitUs, max(targetEndUs + SILENCE_GUARD_TAIL_US, verifiedQuietEndUs))
                isContinuousNarration ->
                    videoDurationUs
                else ->
                    min(videoDurationUs, max(targetEndUs + SILENCE_GUARD_TAIL_US, verifiedQuietEndUs))
            }
            // The planner's integer sample budget is authoritative. It includes the
            // dialogue guard and only extends into verified source quiet.
            val targetOutputSamples = plannedPlacement.outputSamples.coerceAtLeast(1)
            val availableSlotUs = targetOutputSamples.toLong() * 1_000_000L / TIMELINE_SAMPLE_RATE.toLong()
            val requiresSlotFit = pcm.size > targetOutputSamples
            val requiredSyncSpeed = pcm.size.toDouble() / targetOutputSamples.toDouble()

            if (requiresSlotFit) {
                val wsolaTag = if (requiredSyncSpeed <= MAX_WSOLA_SPEED.toDouble()) {
                    "wsola_exact_${String.format("%.3f", requiredSyncSpeed)}x"
                } else {
                    "wsola_capped_${String.format("%.2f", MAX_WSOLA_SPEED)}x"
                }
                overflowMode = if (overflowMode == "none") wsolaTag else "$overflowMode+$wsolaTag"
                // Preserve the user's requested base speed unless more compression is
                // required to fit the verified slot. Never exceed the sync safety cap.
                effSpeed = max(clampedBaseSpeed, requiredSyncSpeed.toFloat())
                    .coerceAtMost(max(clampedBaseSpeed, MAX_WSOLA_SPEED))
            }

            // Generate an EXACT sample count. A speed-derived rounded duration can land
            // on the wrong side of a millisecond/slot boundary and trigger a false block.
            val requestedOutputSamples = plannedPlacement.outputSamples
            val stretched = if (requestedOutputSamples != pcm.size) {
                timeStretchWsolaToLength(pcm, requestedOutputSamples)
            } else {
                pcm
            }
            if (stretched.size != requestedOutputSamples) {
                throw SyncBuildException(
                    "Timeline renderer length mismatch for Scene " + (seg.index + 1) + ": source=" + pcm.size + ", planned=" + requestedOutputSamples + ", actual=" + stretched.size,
                    listOf(seg.index)
                )
            }

            // Conservative per-segment RMS loudness matching (no pumping, clipping, or voice color change)
            val normalized = normalizeRmsConservative(stretched)

            // Preserve full spoken clip unless it literally exceeds total video duration
            val maxSamplesRemaining = (targetTotalSamples - startSample).toInt().coerceAtLeast(0)
            if (normalized.size > maxSamplesRemaining) {
                throw SyncBuildException(
                    "Scene " + (seg.index + 1) + " would extend beyond the video end; refusing to truncate spoken audio",
                    listOf(seg.index)
                )
            }
            val finalPcm = normalized

            val actualEndSample = startSample + finalPcm.size.toLong()
            val actualEndUs = (actualEndSample * 1_000_000L) / TIMELINE_SAMPLE_RATE.toLong()
            val generatedDurUs = (finalPcm.size.toLong() * 1_000_000L) / TIMELINE_SAMPLE_RATE.toLong()
            val endDevMs = (actualEndUs - targetEndUs) / 1000L
            val chainPushMs = if (!genuineOverlapWithNext && nextSeg != null) {
                max(0L, (actualEndUs + MIN_SEQUENTIAL_GAP_US - nextTargetStartUs) / 1000L)
            } else {
                0L
            }

            // Diagnostic-only gross overrun tracking (NOT a hard-block cap).
            if (isContinuousNarration) {
                val ownSlotMs = ((targetEndUs - targetStartUs).coerceAtLeast(200_000L)) / 1000L
                val ownOverrunMs = max(0L, (generatedDurUs / 1000L) - ownSlotMs)
                if (ownOverrunMs > 0L && chainPushMs > 0L) {
                    inNarratorShiftChain = true
                    activeChainGrossOverrunMs += ownOverrunMs
                    if (activeChainGrossOverrunMs > maxChainGrossOverrunMs) {
                        maxChainGrossOverrunMs = activeChainGrossOverrunMs
                    }
                }
            }

            val narratorStartViolation = isContinuousNarration && mode != AppMode.RECAP && mode != AppMode.TRANSLATE_RECAP && startDevMs > MAX_NARRATOR_START_SHIFT_MS
            val dialogueOverflowViolation = !isContinuousNarration && !genuineOverlapWithNext && generatedDurUs > availableSlotUs
            val dialogueSequentialOverlapViolation = !genuineOverlapWithPrev && i > 0 && actualStartUs < earliestSafeStartUs

            if (narratorStartViolation || dialogueOverflowViolation || dialogueSequentialOverlapViolation) {
                val overMs = max(0L, (generatedDurUs - availableSlotUs) / 1000L)
                val trimNeededMs = when {
                    narratorStartViolation -> startDevMs - MAX_NARRATOR_START_SHIFT_MS
                    dialogueSequentialOverlapViolation -> ((earliestSafeStartUs - actualStartUs) / 1000L).coerceAtLeast(1L)
                    else -> overMs.coerceAtLeast(1L)
                }
                val diagTag = when {
                    narratorStartViolation -> "NARRATOR_START_SHIFT_EXCEEDED"
                    dialogueSequentialOverlapViolation -> "DIALOGUE_OVERLAP_BLOCKED"
                    else -> "GENUINE_OVERFLOW"
                }
                overflowMode = "overflow_blocked_${trimNeededMs}ms"
                val notes = mutableListOf<String>()
                if (narratorStartViolation) {
                    notes.add("Narrator start shift +${startDevMs}ms exceeds ${MAX_NARRATOR_START_SHIFT_MS}ms cap")
                }
                if (dialogueSequentialOverlapViolation) {
                    notes.add("Previous clip would overlap locked dialogue anchor at ${targetStartUs / 1000L}ms (60ms guard violated)")
                }
                if (!isContinuousNarration && verifiedSilentGapMs == 0L) {
                    notes.add("source gap unavailable or unverified by RMS+stability+ZCR")
                }
                overflowItems.add(
                    OverflowItem(
                        segmentIndex = seg.index,
                        availableSlotMs = availableSlotUs / 1000L,
                        generatedDurationMs = generatedDurUs / 1000L,
                        overflowMs = overMs,
                        diagnosticTag = diagTag,
                        diagnosticNote = notes.joinToString(" | "),
                        role = seg.role,
                        startDevMs = startDevMs,
                        verifiedSilentGapMs = verifiedSilentGapMs,
                        trimNeededMs = trimNeededMs
                    )
                )
            } else if (isContinuousNarration && verifiedSilentGapMs > 0L && chainPushMs == 0L && endDevMs > 0L) {
                overflowMode = if (overflowMode == "none") "verified_gap_absorbed_${endDevMs}ms" else "$overflowMode+verified_gap_absorbed_${endDevMs}ms"
            }

            if (!genuineOverlapWithPrev) {
                lastSeqEndSample = max(lastSeqEndSample, actualEndSample)
            }

            if (genuineOverlapWithPrev) {
                overflowMode = "genuine_simultaneous_additive_mix"
            }

            prepared.add(
                PreparedClip(
                    seg = seg,
                    pcm = finalPcm,
                    startSample = startSample,
                    targetStartUs = targetStartUs,
                    targetEndUs = targetEndUs,
                    genuineOverlapWithPrev = genuineOverlapWithPrev,
                    overflowOverlapSamples = 0,
                    overflowMode = overflowMode,
                    wsolaSpeed = effSpeed,
                    delaySource = decoded.delayInfo.source
                )
            )

            placements.add(
                PlacementRecord(
                    segmentIndex = seg.index,
                    targetStartUs = targetStartUs,
                    targetEndUs = targetEndUs,
                    actualStartUs = actualStartUs,
                    actualEndUs = actualEndUs,
                    wsolaSpeed = effSpeed,
                    isGenuineOverlap = genuineOverlapWithPrev,
                    overflowResolution = overflowMode,
                    encoderDelaySource = decoded.delayInfo.source,
                    role = seg.role,
                    roleConfidence = seg.roleConfidence,
                    startDevMs = startDevMs,
                    endDevMs = endDevMs,
                    chainPushMs = chainPushMs,
                    verifiedSilentGapMs = verifiedSilentGapMs,
                    reanchorDevMs = reanchorDevMs,
                    isReanchor = isReanchor
                )
            )
            syncedSubs.add(
                seg.copy(
                    startMs = actualStartUs / 1000L,
                    endMs = maxOf(actualStartUs / 1000L + 200L, actualEndUs / 1000L)
                )
            )
        }

        // PRE-EXPORT OVERFLOW GATE:
        // Block export before muxing if any segment exceeds its source slot at MAX_WSOLA_SPEED = 1.18f,
        // rather than truncating spoken words, overlapping voices, or filling silent acting shots.
        if (overflowItems.isNotEmpty()) {
            throw SyncOverflowException(overflowItems)
        }

        // Total output samples match exact video track duration (padded or clamped strictly)
        val totalSamples = targetTotalSamples

        // Compute measured sync telemetry across all placed segments
        val sortedDevs = allAbsStartDevs.sorted()
        val meanAbsStartDevMs = if (sortedDevs.isNotEmpty()) sortedDevs.average() else 0.0
        val p95AbsStartDevMs = if (sortedDevs.isNotEmpty()) {
            sortedDevs[((sortedDevs.size - 1) * 0.95).roundToInt().coerceIn(0, sortedDevs.lastIndex)]
        } else 0L
        val telemetry = SyncTelemetry(
            maxAbsDialogueStartDevMs = maxAbsDialogueStartDevMs,
            maxAbsNarratorStartDevMs = maxAbsNarratorStartDevMs,
            meanAbsStartDevMs = meanAbsStartDevMs,
            p95AbsStartDevMs = p95AbsStartDevMs,
            maxChainGrossOverrunMs = maxChainGrossOverrunMs,
            reanchorCount = reanchorCount,
            unverifiedGapCount = unverifiedGapCount,
            longestNarratorShiftChain = longestNarratorShiftChain
        )

        // Reuse the single-pass background PCM extracted before placement (no duplicate decode).
        val origAudioPolicyNote = when (mode) {
            AppMode.VIDEO_TRANSLATE ->
                "VIDEO_TRANSLATE uses SharedSyncEngine. Background ducking/mid-channel attenuation is an approximation — NOT guaranteed neural vocal removal."
            AppMode.DUBBING ->
                "DUBBING suppresses original audio during active speech windows (approx. -18 dB ducking) and preserves ambience in gaps."
            AppMode.RECAP, AppMode.TRANSLATE_RECAP ->
                if (shouldMixOrigInEngine) "Original ambient bed mixed at user volume." else "Original audio muted."
            AppMode.SUBTITLE ->
                "SUBTITLE mode retains original audio untouched."
        } + run {
            val nCount = placements.count { it.role == SegmentRole.NARRATOR }
            val dCount = placements.count { it.role == SegmentRole.CHARACTER_DIALOGUE }
            val uCount = placements.count { it.role == SegmentRole.UNCERTAIN }
            if (uCount > 0) {
                val uIds = placements.filter { it.role == SegmentRole.UNCERTAIN }.map { it.segmentIndex }.take(10)
                warnings.add("Uncertain segment role on $uCount segment(s) (conf < $ROLE_CONFIDENCE_THRESHOLD or ambiguous): $uIds")
            }
            " | Roles: NARRATOR=$nCount, DIALOGUE=$dCount, UNCERTAIN=$uCount"
        }

        // Stream-mix to disk in bounded RAM chunks (peak RAM < 8 MB even on 60+ min movies)
        val speechIntervals = prepared.map { it.startSample to (it.startSample + it.pcm.size.toLong()) }
        val pcmChunkBuf = ByteArray(CHUNK_SAMPLES * 2)
        val mixFloat = FloatArray(CHUNK_SAMPLES)
        val overlapCount = IntArray(CHUNK_SAMPLES)

        val bgRaf = bgPcmFile?.takeIf { it.exists() && it.length() >= 2L }?.inputStream()?.buffered()
        val bgBytes = ByteArray(CHUNK_SAMPLES * 2)

        try {
            FileOutputStream(outWavFile).use { rawFos ->
                val out = BufferedOutputStream(rawFos, 32 * 1024)
                // Reserve 44-byte WAV header
                out.write(ByteArray(44))

                var chunkStart = 0L
                while (chunkStart < totalSamples) {
                    val chunkLen = min(CHUNK_SAMPLES.toLong(), totalSamples - chunkStart).toInt()
                    val chunkEnd = chunkStart + chunkLen

                    for (k in 0 until chunkLen) {
                        mixFloat[k] = 0f
                        overlapCount[k] = 0
                    }

                    // Mix optional original background audio with smooth speech-window ducking
                    if (bgRaf != null && backgroundMix != null) {
                        val readBytes = readFullyUpTo(bgRaf, bgBytes, chunkLen * 2)
                        val readSamples = readBytes / 2
                        val baseVol = backgroundMix.originalVolume.coerceIn(0f, 1f)
                        val isDuckMode = mode == AppMode.DUBBING || mode == AppMode.VIDEO_TRANSLATE
                        for (k in 0 until readSamples) {
                            val globalIdx = chunkStart + k
                            val gain = if (isDuckMode) {
                                computeSpeechDuckGain(globalIdx, speechIntervals, baseVol, mode)
                            } else {
                                baseVol
                            }
                            val lo = bgBytes[k * 2].toInt() and 0xFF
                            val hi = bgBytes[k * 2 + 1].toInt()
                            val s = ((hi shl 8) or lo).toShort()
                            mixFloat[k] += (s / 32768f) * gain
                        }
                    }

                    // Mix all prepared TTS clips overlapping this chunk window
                    for (ci in prepared.indices) {
                        val clip = prepared[ci]
                        val clipEnd = clip.startSample + clip.pcm.size.toLong()
                        if (clipEnd <= chunkStart || clip.startSample >= chunkEnd) continue

                        val nextClip = prepared.getOrNull(ci + 1)
                        val from = max(chunkStart, clip.startSample)
                        val to = min(chunkEnd, clipEnd)
                        val isGenuinePair = clip.genuineOverlapWithPrev || (nextClip != null && nextClip.genuineOverlapWithPrev)

                        for (g in from until to) {
                            val localOut = (g - chunkStart).toInt()
                            val localClip = (g - clip.startSample).toInt()
                            // Sequential clips are mathematically guaranteed non-overlapping.
                            // Only verified simultaneous multi-speaker pairs share headroom.
                            val gain = if (isGenuinePair && overlapCount[localOut] > 0) {
                                SIMULTANEOUS_HEADROOM
                            } else {
                                1.0f
                            }

                            mixFloat[localOut] += (clip.pcm[localClip] / 32768f) * gain
                            overlapCount[localOut]++
                        }
                    }

                    // Soft limiter (-1 dBFS ceiling) + write little-endian PCM16
                    for (k in 0 until chunkLen) {
                        var x = mixFloat[k]
                        if (kotlin.math.abs(x) > 0.89f) {
                            // Smooth soft clip via tanh to prevent harsh digital distortion on overlaps
                            x = tanh(x.toDouble()).toFloat() * 0.94f
                        }
                        val s = (x * 32767f).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                        pcmChunkBuf[k * 2] = (s and 0xFF).toByte()
                        pcmChunkBuf[k * 2 + 1] = ((s shr 8) and 0xFF).toByte()
                    }
                    out.write(pcmChunkBuf, 0, chunkLen * 2)
                    chunkStart = chunkEnd
                }
                out.flush()
            }
        } finally {
            try { bgRaf?.close() } catch (_: Exception) {}
        }

        WavHelper.writeWavHeader(outWavFile, totalSamples * 2L, TIMELINE_SAMPLE_RATE, 1, 16)

        return BuiltTimeline(
            masterWavFile = outWavFile,
            syncedSubtitles = syncedSubs,
            placements = placements,
            totalSamples = totalSamples,
            warnings = warnings,
            originalAudioPolicyNote = origAudioPolicyNote,
            telemetry = telemetry
        )
        } finally {
            try { bgPcmFile?.delete() } catch (_: Exception) {}
        }
    }

    private fun computeSpeechDuckGain(
        sampleIdx: Long,
        intervals: List<Pair<Long, Long>>,
        baseVol: Float,
        mode: AppMode
    ): Float {
        val attackSamples = (0.080f * TIMELINE_SAMPLE_RATE).toLong()
        val releaseSamples = (0.180f * TIMELINE_SAMPLE_RATE).toLong()
        val effectiveGapVol = if (mode == AppMode.DUBBING) {
            baseVol * DUBBING_GAP_GAIN_CAP
        } else {
            baseVol
        }
        val speechFactor = if (mode == AppMode.DUBBING) DUCK_GAIN_SPEECH else DUCK_GAIN_SPEECH_VTRANS
        val duckVol = baseVol * speechFactor
        var minGain = effectiveGapVol
        for ((s, e) in intervals) {
            if (sampleIdx in s..e) return duckVol
            if (sampleIdx in (s - attackSamples) until s) {
                val frac = (s - sampleIdx).toFloat() / attackSamples.toFloat()
                val g = duckVol + (effectiveGapVol - duckVol) * frac
                if (g < minGain) minGain = g
            } else if (sampleIdx in (e + 1)..(e + releaseSamples)) {
                val frac = (sampleIdx - e).toFloat() / releaseSamples.toFloat()
                val g = duckVol + (effectiveGapVol - duckVol) * frac
                if (g < minGain) minGain = g
            }
        }
        return minGain
    }

    /**
     * Conservative per-segment RMS loudness matching.
     * Targets gentle conversational level (~ -20 dBFS) with strict gain bounds (-3.1 dB to +4.1 dB)
     * and peak safety ceiling so adjacent clips sound even without clipping, pumping, or timbre shifts.
     */
    private fun normalizeRmsConservative(src: ShortArray): ShortArray {
        if (src.isEmpty()) return src
        var sumSq = 0.0
        var activeCount = 0
        var peak = 0
        for (s in src) {
            val a = kotlin.math.abs(s.toInt())
            if (a > peak) peak = a
            if (a >= 120) {
                val d = s.toDouble()
                sumSq += d * d
                activeCount++
            }
        }
        if (activeCount < 240 || peak == 0) return src
        val activeRms = sqrt(sumSq / activeCount.toDouble())
        if (activeRms < 180.0) return src

        val rawGain = (TARGET_SPEECH_RMS / activeRms).toFloat()
        val boundedGain = rawGain.coerceIn(RMS_MIN_GAIN, RMS_MAX_GAIN)
        val peakSafeGain = (RMS_PEAK_CEILING / peak.toDouble()).toFloat()
        val gain = min(boundedGain, peakSafeGain)
        if (kotlin.math.abs(gain - 1.0f) < 0.04f) return src

        return ShortArray(src.size) { i ->
            (src[i] * gain).roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }

    /**
     * Applies a short 15 ms cosine fade-out when a clip hits the hard end of the video track
     * so trailing boundaries never click or pop.
     */
    private fun clampWithCosineFade(src: ShortArray, keepLen: Int): ShortArray {
        val n = keepLen.coerceIn(0, src.size)
        if (n == 0) return ShortArray(0)
        val out = src.copyOfRange(0, n)
        val fadeLen = min(TAIL_FADE_SAMPLES, n)
        for (i in 0 until fadeLen) {
            val idx = n - fadeLen + i
            val t = i.toFloat() / fadeLen.toFloat().coerceAtLeast(1f)
            val gain = 0.5f * (1f + cos(PI.toFloat() * t))
            out[idx] = (out[idx] * gain).roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }

    /**
     * Exact-output-length WSOLA time-stretcher (pitch preserving).
     * Guarantees no trailing frame loss by padding final window cleanly if needed.
     */
    private fun timeStretchWsolaExact(src: ShortArray, speed: Float): ShortArray {
        if (src.isEmpty() || speed <= 0f) return src
        val outLen = (src.size.toDouble() / speed.toDouble()).roundToInt().coerceAtLeast(1)
        return timeStretchWsolaToLength(src, outLen)
    }

    /**
     * WSOLA with a caller-specified exact output sample count. This avoids duration
     * rounding across millisecond slot boundaries during dialogue synchronization.
     */
    private fun timeStretchWsolaToLength(src: ShortArray, requestedOutLen: Int): ShortArray {
        if (src.isEmpty()) return src
        val outLen = requestedOutLen.coerceAtLeast(1)
        if (outLen == src.size) return src
        if (src.size < 960) return AudioResampler.resampleMono(src, src.size, outLen)
        val speed = src.size.toDouble() / outLen.toDouble()

        val win = 600 // 25 ms @ 24 kHz
        val synHop = win / 2
        val search = 192 // 8 ms search window

        val hanning = FloatArray(win) { i ->
            (0.5 * (1.0 - cos(2.0 * PI * i / (win - 1)))).toFloat()
        }

        val outAcc = FloatArray(outLen + win)
        val normAcc = FloatArray(outLen + win)

        var inPos = 0
        var outPos = 0
        while (outPos < outLen) {
            val expectedIn = (outPos.toDouble() * speed.toDouble()).roundToInt()
            if (outPos > 0) {
                var bestOffset = 0
                var bestCorr = Float.NEGATIVE_INFINITY
                val searchStart = max(0, expectedIn - search)
                val searchEnd = min(max(0, src.size - win), expectedIn + search)
                if (searchEnd >= searchStart) {
                    var cand = searchStart
                    while (cand <= searchEnd) {
                        var corr = 0f
                        var j = 0
                        while (j < synHop) {
                            val oi = outPos + j
                            val si = cand + j
                            if (oi < outAcc.size && si < src.size) {
                                corr += outAcc[oi] * src[si]
                            }
                            j += 4
                        }
                        if (corr > bestCorr) {
                            bestCorr = corr
                            bestOffset = cand - expectedIn
                        }
                        cand += 4
                    }
                }
                inPos = (expectedIn + bestOffset).coerceIn(0, max(0, src.size - 1))
            }

            for (j in 0 until win) {
                val si = inPos + j
                val sample = if (si < src.size) src[si].toFloat() else 0f
                val w = hanning[j]
                outAcc[outPos + j] += sample * w
                normAcc[outPos + j] += w
            }
            outPos += synHop
        }

        val out = ShortArray(outLen)
        for (i in 0 until outLen) {
            val norm = if (normAcc[i] > 1e-4f) normAcc[i] else 1f
            out[i] = (outAcc[i] / norm).roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }

    /**
     * Adaptive RMS noise-floor trimmer that protects soft Burmese leading/trailing consonants.
     */
    private fun trimSilenceAdaptive(src: ShortArray): ShortArray {
        if (src.size < 480) return src
        val win = 240 // 10 ms @ 24 kHz
        val frameRms = mutableListOf<Double>()
        var idx = 0
        while (idx + win <= src.size) {
            var sumSq = 0.0
            for (j in 0 until win) {
                val v = src[idx + j].toDouble()
                sumSq += v * v
            }
            frameRms.add(sqrt(sumSq / win))
            idx += win
        }
        if (frameRms.isEmpty()) return src
        val sorted = frameRms.sorted()
        val noiseFloor = sorted[(sorted.size * 0.10).toInt().coerceIn(0, sorted.lastIndex)]
        val threshold = max(85.0, noiseFloor * 3.0)

        val firstActive = frameRms.indexOfFirst { it > threshold }
        val lastActive = frameRms.indexOfLast { it > threshold }
        if (firstActive < 0 || lastActive < firstActive) return src

        val pad = (0.040f * TIMELINE_SAMPLE_RATE).toInt() // 40 ms breath guard
        val start = (firstActive * win - pad).coerceAtLeast(0)
        val end = ((lastActive + 1) * win + pad).coerceAtMost(src.size)
        return src.copyOfRange(start, end)
    }

    private fun hasEnoughTempDisk(dir: File?, requiredBytes: Long): Boolean {
        if (dir == null || requiredBytes <= 0L) return true
        return try {
            if (!dir.exists()) dir.mkdirs()
            val stat = StatFs(dir.absolutePath)
            stat.availableBytes >= (requiredBytes.toDouble() * TEMP_DISK_SAFETY_MARGIN).toLong()
        } catch (_: Exception) {
            true
        }
    }

    /**
     * Single-pass streaming source audio decode:
     * - Always computes un-attenuated 20 ms mono RMS + ZCR metrics for conservative silence verification.
     * - When outBgFile != null, writes background PCM (mid-attenuated if requested) in the SAME pass,
     *   preventing duplicate full-video audio decoding on 2-4 hour exports.
     */
    private fun extractSourceAudioAndMetrics(
        context: Context,
        sourceUri: Uri,
        outBgFile: File?,
        useMidAttenuation: Boolean,
        expectedDurationUs: Long
    ): SourceAudioScanResult {
        val estimatedPcmBytes = (expectedDurationUs.coerceAtLeast(1_000_000L) / 1_000_000L) * TIMELINE_SAMPLE_RATE.toLong() * 2L
        val writeBgFile = if (outBgFile != null && hasEnoughTempDisk(outBgFile.parentFile, estimatedPcmBytes)) {
            outBgFile
        } else {
            null
        }
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var bgOut: BufferedOutputStream? = null
        val rmsList = ArrayList<Float>()
        val zcrList = ArrayList<Float>()
        var frameSumSq = 0.0
        var frameZeroCrossings = 0
        var framePrevSample = 0
        var frameSampleCount = 0

        fun pushMetricSample(s: Short) {
            val v = s.toInt()
            frameSumSq += v.toDouble() * v.toDouble()
            if (frameSampleCount > 0 && ((v >= 0 && framePrevSample < 0) || (v < 0 && framePrevSample >= 0))) {
                frameZeroCrossings++
            }
            framePrevSample = v
            frameSampleCount++
            if (frameSampleCount >= SILENCE_FRAME_SAMPLES) {
                rmsList.add(sqrt(frameSumSq / frameSampleCount).toFloat())
                zcrList.add(frameZeroCrossings.toFloat() / frameSampleCount.toFloat())
                frameSumSq = 0.0
                frameZeroCrossings = 0
                frameSampleCount = 0
            }
        }

        return try {
            extractor.setDataSource(context, sourceUri, null)
            var trackIdx = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if ((f.getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) {
                    trackIdx = i; format = f; break
                }
            }
            if (trackIdx < 0 || format == null) return SourceAudioScanResult(null, null)
            extractor.selectTrack(trackIdx)

            val mime = format.getString(MediaFormat.KEY_MIME) ?: return SourceAudioScanResult(null, null)
            var srcRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else TIMELINE_SAMPLE_RATE
            var srcCh = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1) else 1

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            var metricResampler = AudioResampler.StreamingResampler(srcRate, TIMELINE_SAMPLE_RATE)
            var bgResampler = if (writeBgFile != null && useMidAttenuation) {
                AudioResampler.StreamingResampler(srcRate, TIMELINE_SAMPLE_RATE)
            } else null
            if (writeBgFile != null) {
                bgOut = BufferedOutputStream(FileOutputStream(writeBgFile), 32 * 1024)
            }

            val info = MediaCodec.BufferInfo()
            var isEOS = false
            var outEOS = false
            var basePtsUs = -1L
            // Track decoded timeline duration rather than only decoded sample frames.
            // Media timestamps can contain gaps; counting inserted silence here prevents
            // the same timestamp gap from being padded again for every later output buffer.
            var emittedSourceDurationUs = 0L

            while (!outEOS) {
                if (!isEOS) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val sz = extractor.readSampleData(buf, 0)
                        if (sz < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            isEOS = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sz, extractor.sampleTime.coerceAtLeast(0L), 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val of = codec.outputFormat
                    val newRate = if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) of.getInteger(MediaFormat.KEY_SAMPLE_RATE) else srcRate
                    srcCh = if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) of.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1) else srcCh
                    if (newRate != srcRate) {
                        srcRate = newRate
                        metricResampler = AudioResampler.StreamingResampler(srcRate, TIMELINE_SAMPLE_RATE)
                        if (bgResampler != null) {
                            bgResampler = AudioResampler.StreamingResampler(srcRate, TIMELINE_SAMPLE_RATE)
                        }
                    }
                } else if (outIdx >= 0) {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size > 0) {
                        if (basePtsUs < 0L) basePtsUs = info.presentationTimeUs.coerceAtLeast(0L)
                        val expectedPtsUs = basePtsUs + emittedSourceDurationUs
                        val gapUs = info.presentationTimeUs - expectedPtsUs
                        if (gapUs > 20_000L) {
                            val padSamples = ((gapUs * TIMELINE_SAMPLE_RATE.toLong()) / 1_000_000L).toInt()
                            if (padSamples > 0 && padSamples < TIMELINE_SAMPLE_RATE * 60) {
                                bgOut?.write(ByteArray(padSamples * 2))
                                repeat(padSamples) { pushMetricSample(0) }
                                // Advance the expected source timeline by the inserted gap.
                                // Without this, every subsequent buffer appears late and
                                // the same silence is appended repeatedly.
                                emittedSourceDurationUs += gapUs
                            }
                        }

                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val bytes = ByteArray(info.size)
                        outBuf.get(bytes)
                        val sb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                        val frames = sb.remaining() / srcCh
                        if (frames > 0) {
                            val rawMono = ShortArray(frames)
                            val bgMono = if (bgResampler != null) ShortArray(frames) else null
                            for (f in 0 until frames) {
                                if (srcCh >= 2 && bgMono != null) {
                                    val l = sb.get().toInt()
                                    val r = sb.get().toInt()
                                    for (c in 2 until srcCh) sb.get()
                                    rawMono[f] = ((l + r) / 2).toShort()
                                    val side = (l - r) * 0.65f
                                    val mid = (l + r) * 0.18f
                                    bgMono[f] = (mid + side).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                                } else {
                                    var sum = 0
                                    for (c in 0 until srcCh) sum += sb.get().toInt()
                                    val m = (sum / srcCh).toShort()
                                    rawMono[f] = m
                                    if (bgMono != null) bgMono[f] = m
                                }
                            }
                            emittedSourceDurationUs += (frames.toLong() * 1_000_000L) / srcRate.toLong()

                            val metricRs = metricResampler.process(rawMono)
                            for (j in metricRs.indices) pushMetricSample(metricRs[j])

                            val bgSamples = if (bgResampler != null && bgMono != null) {
                                bgResampler.process(bgMono)
                            } else {
                                metricRs
                            }
                            if (bgOut != null && bgSamples.isNotEmpty()) {
                                val bb = ByteArray(bgSamples.size * 2)
                                for (j in bgSamples.indices) {
                                    bb[j * 2] = (bgSamples[j].toInt() and 0xFF).toByte()
                                    bb[j * 2 + 1] = ((bgSamples[j].toInt() shr 8) and 0xFF).toByte()
                                }
                                bgOut!!.write(bb)
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outEOS = true
                }
            }
            bgOut?.flush()
            SourceAudioScanResult(
                bgPcmFile = writeBgFile,
                silenceMap = SourceSilenceMap.fromFrameMetrics(rmsList, zcrList)
            )
        } catch (_: Exception) {
            try { writeBgFile?.delete() } catch (_: Exception) {}
            SourceAudioScanResult(null, null)
        } finally {
            try { bgOut?.close() } catch (_: Exception) {}
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    private fun readFullyUpTo(stream: java.io.InputStream, buf: ByteArray, maxBytes: Int): Int {
        var total = 0
        while (total < maxBytes) {
            val n = stream.read(buf, total, maxBytes - total)
            if (n <= 0) break
            total += n
        }
        return total
    }

    private fun writeSilentWav(outFile: File, totalSamples: Long) {
        val zeros = ByteArray(CHUNK_SAMPLES * 2)
        FileOutputStream(outFile).use { fos ->
            BufferedOutputStream(fos, 32 * 1024).use { out ->
                out.write(ByteArray(44))
                var remaining = totalSamples
                while (remaining > 0L) {
                    val n = min(CHUNK_SAMPLES.toLong(), remaining).toInt()
                    out.write(zeros, 0, n * 2)
                    remaining -= n
                }
                out.flush()
            }
        }
        WavHelper.writeWavHeader(outFile, totalSamples * 2L, TIMELINE_SAMPLE_RATE, 1, 16)
    }

    /**
     * Dynamically detects the actual first speech onset within the first 5 seconds of the source audio.
     * Uses 20 ms RMS frames with an adaptive noise-floor threshold across 2 consecutive active frames.
     * Never hardcodes a fixed offset. Returns null if audio cannot be read or is completely silent.
     */
    private fun detectLeadingSpeechOnsetUs(context: Context, sourceUri: Uri): Long? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        return try {
            extractor.setDataSource(context, sourceUri, null)
            var trackIdx = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if ((f.getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) {
                    trackIdx = i; format = f; break
                }
            }
            if (trackIdx < 0 || format == null) return null
            extractor.selectTrack(trackIdx)

            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            var srcRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
            var srcCh = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1) else 1
            val maxFrames = ((ONSET_SCAN_LIMIT_US * srcRate.toLong()) / 1_000_000L).toInt()
            val monoSamples = ArrayList<Short>(min(maxFrames, 48000 * 5))

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val info = MediaCodec.BufferInfo()
            var isEOS = false
            var outEOS = false
            var firstPtsUs = 0L
            var hasPts = false

            while (!outEOS && monoSamples.size < maxFrames) {
                if (!isEOS) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val sz = extractor.readSampleData(buf, 0)
                        if (sz < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            isEOS = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sz, extractor.sampleTime.coerceAtLeast(0L), 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val of = codec.outputFormat
                    srcRate = if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) of.getInteger(MediaFormat.KEY_SAMPLE_RATE) else srcRate
                    srcCh = if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) of.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1) else srcCh
                } else if (outIdx >= 0) {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size > 0) {
                        if (!hasPts) { firstPtsUs = info.presentationTimeUs.coerceAtLeast(0L); hasPts = true }
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val bytes = ByteArray(info.size)
                        outBuf.get(bytes)
                        val sb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                        val frames = sb.remaining() / srcCh
                        for (f in 0 until frames) {
                            if (monoSamples.size >= maxFrames) break
                            var sum = 0
                            for (c in 0 until srcCh) sum += sb.get().toInt()
                            monoSamples.add((sum / srcCh).toShort())
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outEOS = true
                }
            }

            val win = (srcRate / 50).coerceAtLeast(160) // 20 ms window
            if (monoSamples.size < win * 4) return null
            val rmsFrames = ArrayList<Double>()
            var idx = 0
            while (idx + win <= monoSamples.size) {
                var sumSq = 0.0
                for (j in 0 until win) {
                    val v = monoSamples[idx + j].toDouble()
                    sumSq += v * v
                }
                rmsFrames.add(sqrt(sumSq / win))
                idx += win
            }
            if (rmsFrames.isEmpty()) return null
            val sorted = rmsFrames.sorted()
            val noiseFloor = sorted[(sorted.size * 0.10).toInt().coerceIn(0, sorted.lastIndex)]
            val threshold = max(400.0, noiseFloor * 4.0)

            for (k in 0 until rmsFrames.size - 1) {
                if (rmsFrames[k] > threshold && rmsFrames[k + 1] > threshold) {
                    return firstPtsUs + (k.toLong() * win.toLong() * 1_000_000L) / srcRate.toLong()
                }
            }
            null
        } catch (_: Exception) {
            null
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    /**
     * Determines whether a segment may legitimately span silent shots up to nextTargetStartUs - 60ms.
     * Uses surrounding confirmed roles and roleConfidence (NEVER keyword-only checks),
     * so rhetorical questions inside confirmed narration stay continuous while isolated
     * ambiguous UNCERTAIN segments remain strictly bounded to preserve acting pauses.
     */
    private fun isLikelyContinuousNarration(
        mode: AppMode,
        seg: SubtitleSegment,
        prevSeg: SubtitleSegment?,
        nextSeg: SubtitleSegment?
    ): Boolean {
        if (mode == AppMode.RECAP || mode == AppMode.TRANSLATE_RECAP) return true
        return when (seg.role) {
            SegmentRole.NARRATOR -> true
            SegmentRole.CHARACTER_DIALOGUE -> false
            SegmentRole.UNCERTAIN -> {
                val reason = seg.roleReason?.lowercase().orEmpty()
                val explicitDialogueCue = reason.contains("dialogue") || reason.contains("character speech")
                if (explicitDialogueCue) return false
                val prevIsNarr = prevSeg?.role == SegmentRole.NARRATOR
                val nextIsNarr = nextSeg?.role == SegmentRole.NARRATOR
                if (prevIsNarr && nextIsNarr && seg.roleConfidence >= 0.35f) {
                    true
                } else if (prevIsNarr && nextSeg?.role != SegmentRole.CHARACTER_DIALOGUE) {
                    val gapMs = (seg.startMs - maxOf(prevSeg!!.endMs, prevSeg.startMs)).coerceAtLeast(0L)
                    gapMs <= 400L && seg.roleConfidence >= 0.45f
                } else if (nextIsNarr && prevSeg?.role != SegmentRole.CHARACTER_DIALOGUE) {
                    val gapMs = (nextSeg!!.startMs - maxOf(seg.endMs, seg.startMs)).coerceAtLeast(0L)
                    gapMs <= 400L && seg.roleConfidence >= 0.45f
                } else {
                    false
                }
            }
        }
    }

    /**
     * Advisory check identifying adjacent Whisper segments that likely belong to one split sentence.
     * Never merges separate speakers, distinct roles, large gaps, or completed sentences.
     * Does NOT authorize overlapping playback or shifting any locked anchor.
     */
    private fun isLikelySplitSentencePair(prev: SubtitleSegment, next: SubtitleSegment): Boolean {
        if (prev.role != next.role) return false
        if (!prev.speakerTag.isNullOrBlank() && !next.speakerTag.isNullOrBlank() &&
            !prev.speakerTag.equals(next.speakerTag, ignoreCase = true)
        ) {
            return false
        }
        val gapMs = next.startMs - maxOf(prev.endMs, prev.startMs)
        if (gapMs > 120L) return false
        val trimmedOrig = prev.originalText.trim()
        val terminalChars = setOf('。', '！', '？', '.', '!', '?', '။')
        if (trimmedOrig.isNotEmpty() && trimmedOrig.last() in terminalChars) return false
        return true
    }
}
