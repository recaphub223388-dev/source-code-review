package com.recapflow.mm

import java.io.File

/**
 * Thin delegating wrapper over SyncTimelineEngine.
 * All 4 tools share ONE synchronization engine (zero per-mode sync divergence).
 */
object AudioTrackBuilder {

    fun buildSyncedDubTrack(
        segments: List<SubtitleSegment>,
        totalDurationMs: Long,
        speedRatio: Float,
        outWavFile: File,
        mode: AppMode = AppMode.DUBBING
    ): Pair<File, List<SubtitleSegment>>? {
        val built = SyncTimelineEngine.buildSyncedTimeline(
            segments = segments,
            videoDurationUs = totalDurationMs.coerceAtLeast(1000L) * 1000L,
            speedRatio = speedRatio,
            mode = mode,
            outWavFile = outWavFile
        )
        return built.masterWavFile to built.syncedSubtitles
    }
}
