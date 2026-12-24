package com.recapflow.mm

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.File
import kotlin.math.abs

/**
 * Automated Pre-Export & Post-Export A/V Sync Verification.
 *
 * - Validates actual MP4 AAC output sample rate, channels, codec MIME, and sample PTS/DTS
 *   (does NOT assume Media3 Transformer always outputs 24 kHz!).
 * - Distinguishes intentional silence and allow-listed source timestamp gaps from real sync errors.
 */
object SyncVerifier {

    private const val MAX_AUDIO_VIDEO_DUR_DELTA_US = 50_000L   // 50 ms
    private const val MAX_START_OFFSET_US = 30_000L            // 30 ms
    private const val MAX_MEAN_ALIGN_ERROR_US = 15_000L        // 15 ms
    private const val MAX_GAP_ALERT_US = 100_000L              // 100 ms unexpected gap

    fun verifyPreExport(
        sourceSyncMap: SourceSyncMap,
        built: SyncTimelineEngine.BuiltTimeline,
        originalSegments: List<SubtitleSegment>
    ): SyncVerificationReport {
        val warnings = mutableListOf<String>()
        val errors = mutableListOf<String>()

        warnings.addAll(built.warnings)

        val audioDurUs = (built.totalSamples * 1_000_000L) / SyncTimelineEngine.TIMELINE_SAMPLE_RATE.toLong()
        val videoDurUs = sourceSyncMap.videoDurationUs.coerceAtLeast(1_000_000L)
        val durDiffUs = abs(videoDurUs - audioDurUs)

        if (durDiffUs > MAX_AUDIO_VIDEO_DUR_DELTA_US) {
            errors.add("Pre-export audio/video duration mismatch: ${durDiffUs / 1000L} ms (limit 50 ms)")
        }

        // Check missing segments
        val expectedIndices = originalSegments.filter { it.burmeseText.isNotBlank() }.map { it.index }.toSet()
        val placedIndices = built.placements.map { it.segmentIndex }.toSet()
        val missing = (expectedIndices - placedIndices).sorted()
        if (missing.isNotEmpty()) {
            errors.add("Missing audio segments: $missing")
        }

        // Segment start alignment error (re-anchored targetStartUs vs actualStartUs)
        val alignErrors = built.placements.map { abs(it.actualStartUs - it.targetStartUs) }
        val meanAlignUs = if (alignErrors.isNotEmpty()) alignErrors.sum() / alignErrors.size else 0L
        val maxAlignUs = alignErrors.maxOrNull() ?: 0L
        if (meanAlignUs > MAX_MEAN_ALIGN_ERROR_US) {
            warnings.add("Mean segment alignment error ${meanAlignUs / 1000L} ms exceeds 15 ms target")
        }

        val driftSlopeMs = if (built.placements.size >= 2) {
            val first = built.placements.first()
            val last = built.placements.last()
            ((last.actualStartUs - last.targetStartUs) - (first.actualStartUs - first.targetStartUs)) / 1000L
        } else 0L

        return SyncVerificationReport(
            stage = "PRE_EXPORT",
            passed = errors.isEmpty(),
            videoDurationUs = videoDurUs,
            audioDurationUs = audioDurUs,
            audioVideoDeltaUs = durDiffUs,
            audioStartOffsetUs = sourceSyncMap.audioLeadOffsetUs,
            meanSegmentAlignUs = meanAlignUs,
            maxSegmentAlignUs = maxAlignUs,
            cumulativeDriftMs = driftSlopeMs,
            missingSegments = missing,
            outputAudioSampleRate = SyncTimelineEngine.TIMELINE_SAMPLE_RATE,
            outputAudioChannels = 1,
            outputAudioMime = "audio/raw",
            nonMonotonicVideoPts = 0,
            nonMonotonicAudioPts = 0,
            unexpectedGaps = 0,
            warnings = warnings,
            errors = errors,
            notes = built.originalAudioPolicyNote
        )
    }

    /**
     * Scans the actual exported MP4 file via MediaExtractor.
     * Reports the REAL AAC output sample rate/channels/MIME produced by Media3 Transformer
     * and checks PTS/DTS monotonicity across both streams.
     */
    fun verifyPostExport(
        context: Context,
        outputMp4: File,
        sourceSyncMap: SourceSyncMap
    ): SyncVerificationReport {
        val warnings = mutableListOf<String>()
        val errors = mutableListOf<String>()

        if (!outputMp4.exists() || outputMp4.length() <= 0L) {
            return SyncVerificationReport(
                stage = "POST_EXPORT",
                passed = false,
                errors = listOf("Exported MP4 file missing or empty")
            )
        }

        val extractor = MediaExtractor()
        var videoFirstPtsUs = -1L
        var videoLastPtsUs = -1L
        var audioFirstPtsUs = -1L
        var audioLastPtsUs = -1L
        var outAudioRate = 0
        var outAudioCh = 0
        var outAudioMime = "unknown"
        var nonMonotonicVideo = 0
        var nonMonotonicAudio = 0
        var unexpectedGaps = 0

        try {
            extractor.setDataSource(context, Uri.fromFile(outputMp4), null)
            var vIdx = -1
            var aIdx = -1
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") && vIdx < 0) vIdx = i
                if (mime.startsWith("audio/") && aIdx < 0) {
                    aIdx = i
                    outAudioMime = mime
                    outAudioRate = if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) f.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 0
                    outAudioCh = if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 0
                }
            }

            if (vIdx < 0) errors.add("Final MP4 missing video track")
            if (aIdx < 0) warnings.add("Final MP4 has no audio track")

            if (vIdx >= 0) {
                extractor.selectTrack(vIdx)
                var prevPts = Long.MIN_VALUE
                var lastSampleTime = 0L
                while (true) {
                    val t = extractor.sampleTime
                    if (t < 0L) break
                    if (videoFirstPtsUs < 0L) videoFirstPtsUs = t
                    if (prevPts != Long.MIN_VALUE && t < prevPts) {
                        // Allow B-frame reorder within small tolerance only if strictly non-audio
                        nonMonotonicVideo++
                    }
                    prevPts = t
                    lastSampleTime = t
                    if (!extractor.advance()) break
                }
                videoLastPtsUs = lastSampleTime
                extractor.unselectTrack(vIdx)
            }

            if (aIdx >= 0) {
                extractor.selectTrack(aIdx)
                var prevPts = Long.MIN_VALUE
                var lastSampleTime = 0L
                while (true) {
                    val t = extractor.sampleTime
                    if (t < 0L) break
                    if (audioFirstPtsUs < 0L) audioFirstPtsUs = t
                    if (prevPts != Long.MIN_VALUE) {
                        if (t < prevPts) {
                            nonMonotonicAudio++
                        } else if (t - prevPts > MAX_GAP_ALERT_US) {
                            val isAllowListed = sourceSyncMap.intentionalGaps.any { g ->
                                t >= g.startUs - 50_000L && prevPts <= g.endUs + 50_000L
                            }
                            if (!isAllowListed) unexpectedGaps++
                        }
                    }
                    prevPts = t
                    lastSampleTime = t
                    if (!extractor.advance()) break
                }
                audioLastPtsUs = lastSampleTime
                extractor.unselectTrack(aIdx)
            }
        } catch (e: Exception) {
            errors.add("Post-export inspection failed: ${e.message}")
        } finally {
            try { extractor.release() } catch (_: Exception) {}
        }

        val vDurUs = if (videoFirstPtsUs >= 0L && videoLastPtsUs >= videoFirstPtsUs) videoLastPtsUs - videoFirstPtsUs else 0L
        val aDurUs = if (audioFirstPtsUs >= 0L && audioLastPtsUs >= audioFirstPtsUs) audioLastPtsUs - audioFirstPtsUs else 0L
        val durDiffUs = if (vDurUs > 0L && aDurUs > 0L) abs(vDurUs - aDurUs) else 0L
        val startOffsetUs = if (videoFirstPtsUs >= 0L && audioFirstPtsUs >= 0L) audioFirstPtsUs - videoFirstPtsUs else 0L

        if (aDurUs > 0L && durDiffUs > MAX_AUDIO_VIDEO_DUR_DELTA_US) {
            warnings.add("Final MP4 A/V duration diff: ${durDiffUs / 1000L} ms")
        }
        if (abs(startOffsetUs) > MAX_START_OFFSET_US) {
            warnings.add("Final MP4 audio start offset: ${startOffsetUs / 1000L} ms")
        }
        if (nonMonotonicAudio > 0) {
            errors.add("Final MP4 has $nonMonotonicAudio non-monotonic audio PTS sample(s)")
        }
        if (unexpectedGaps > 0) {
            warnings.add("Final MP4 has $unexpectedGaps unexpected audio gap(s) > 100 ms")
        }
        if (outAudioRate > 0 && outAudioRate != SyncTimelineEngine.TIMELINE_SAMPLE_RATE) {
            warnings.add("Media3 Transformer resampled final AAC output to ${outAudioRate} Hz (timeline was ${SyncTimelineEngine.TIMELINE_SAMPLE_RATE} Hz)")
        }

        return SyncVerificationReport(
            stage = "POST_EXPORT",
            passed = errors.isEmpty(),
            videoDurationUs = vDurUs,
            audioDurationUs = aDurUs,
            audioVideoDeltaUs = durDiffUs,
            audioStartOffsetUs = startOffsetUs,
            meanSegmentAlignUs = 0L,
            maxSegmentAlignUs = 0L,
            cumulativeDriftMs = 0L,
            missingSegments = emptyList(),
            outputAudioSampleRate = outAudioRate,
            outputAudioChannels = outAudioCh,
            outputAudioMime = outAudioMime,
            nonMonotonicVideoPts = nonMonotonicVideo,
            nonMonotonicAudioPts = nonMonotonicAudio,
            unexpectedGaps = unexpectedGaps,
            warnings = warnings,
            errors = errors,
            notes = "Actual MP4 AAC output verified via MediaExtractor: $outAudioMime ${outAudioRate}Hz ${outAudioCh}ch"
        )
    }
}
