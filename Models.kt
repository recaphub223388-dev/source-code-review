package com.recapflow.mm

import androidx.annotation.FontRes

enum class AppTab(val label: String) {
    HOME("Home"),
    PROJECTS("Library"),
    TOOLS("Tools"),
    KEYS("Keys"),
    PROFILE("Profile"),
    STUDIO("Studio"),
    DOWNLOADER("Downloader")
}

enum class AppMode(val label: String, val shortLabel: String, val desc: String) {
    RECAP("Movie Recap", "Recap", "ဇာတ်လမ်းအကျဉ်းချုပ် + Burmese Voice"),
    TRANSLATE_RECAP("Translate Recap", "Recap Translate", "Script ကို မြန်မာလိုပြန်ပြီး Recap ထုတ်မယ်"),
    DUBBING("Video Dubbing", "Dubbing", "မူရင်းအသံနေရာမှာ မြန်မာအသံထပ်မယ်"),
    VIDEO_TRANSLATE("Video Translate", "Video Translate", "အသံ + စာတန်း မြန်မာလိုပြောင်းမယ်"),
    SUBTITLE("Myanmar Subtitle", "Myanmar Sub", "မြန်မာစာတန်းထိုး (Hardsub) သီးသန့်")
}

enum class RecapLength(val label: String, val targetMinutes: Int?) {
    FULL("Full", null),
    MIN_15("15m", 15),
    MIN_10("10m", 10),
    MIN_5("5m", 5)
}

enum class MyanmarFont(val displayName: String, @FontRes val fontResId: Int) {
    NOTO_SANS("Noto Sans Myanmar", R.font.noto_sans_myanmar),
    NOTO_SERIF("Noto Serif Myanmar", R.font.noto_serif_myanmar),
    PADAUK_BOLD("Padauk Bold", R.font.padauk_bold),
    THARLON("Tharlon", R.font.tharlon_regular)
}

enum class EdgeVoice(val id: String, val label: String, val isGemini: Boolean = false) {
    THIHA("my-MM-ThihaNeural", "Thiha (Male MM) · Edge", false),
    NILAR("my-MM-NilarNeural", "Nilar (Female MM) · Edge", false),
    GUY("en-US-GuyNeural", "Guy (Male EN) · Edge", false),
    JENNY("en-US-JennyNeural", "Jenny (Female EN) · Edge", false),
    ZAWZAW("Charon", "ဇော်ဇော် · Gemini (ကျား)", true),
    KYAWKYAW("Fenrir", "ကျော်ကျော် · Gemini (ကျား)", true),
    AUNGAUNG("Orus", "အောင်အောင် · Gemini (ကျား)", true),
    THURA("Puck", "သူရ · Gemini (ကျား)", true),
    MINMIN("Zephyr", "မင်းမင်း · Gemini (ကျား)", true),
    KHINKHIN("Kore", "ခင်ခင် · Gemini (မ)", true),
    HNINHNIN("Aoede", "နှင်းနှင်း · Gemini (မ)", true),
    SUSU("Leda", "ဆုဆု · Gemini (မ)", true)
}

enum class AudioEngineOption(val label: String) {
    AUTO("Auto (Edge → Gemini)"),
    EDGE_ONLY("Edge TTS Only"),
    GEMINI_ONLY("Gemini TTS Only")
}

enum class AspectRatioOption(val label: String, val ratio: Float?) {
    ORIGINAL("Original", null),
    RATIO_9_16("9:16", 9f / 16f),
    RATIO_16_9("16:9", 16f / 9f),
    RATIO_1_1("1:1", 1f),
    RATIO_4_3("4:3", 4f / 3f)
}

enum class SubtitleColorOption(val label: String, val hex: Long) {
    WHITE("White", 0xFFFFFFFF),
    YELLOW("Yellow", 0xFFFACC15),
    CYAN("Cyan", 0xFF22D3EE),
    LIME("Green", 0xFF84CC16),
    ORANGE("Orange", 0xFFF97316),
    PINK("Pink", 0xFFEC4899),
    BLACK("Black", 0xFF111827),
    RED("Red", 0xFFEF4444)
}

enum class SubtitleBgOption(val label: String) {
    TRANSPARENT("None"),
    DARK_FROSTED("Dark"),
    BLACK_BOX("Black Box")
}

enum class StoryStyle(val label: String) {
    CARTOON_3D("3D Cartoon Short"),
    EVIDENCE_DOC("Evidence Documentary")
}

/**
 * Segment speech role for future multi-speaker support.
 * Note: Current Groq Whisper transcription does NOT provide speaker diarization;
 * automatic multi-speaker assignment remains disabled until a real diarizer is added.
 */
enum class SegmentRole {
    NARRATOR,
    CHARACTER_DIALOGUE,
    UNCERTAIN
}

const val ROLE_CONFIDENCE_THRESHOLD = 0.65f

data class BlurBox(
    val id: Int,
    val xFrac: Float = 0.15f,
    val yFrac: Float = 0.72f,
    val wFrac: Float = 0.70f,
    val hFrac: Float = 0.14f
)

data class SubtitleSegment(
    val index: Int,
    val startMs: Long,
    val endMs: Long,
    val originalText: String,
    val burmeseText: String,
    val audioPath: String? = null,
    val role: SegmentRole = SegmentRole.UNCERTAIN,
    val roleConfidence: Float = 0.0f,
    val roleReason: String? = null,
    val speakerTag: String? = null,
    val voiceIdOverride: String? = null
)

data class TimestampGap(
    val startUs: Long,
    val endUs: Long,
    val kind: String
)

data class SourceSyncMap(
    val videoFirstPtsUs: Long = 0L,
    val videoLastPtsUs: Long = 0L,
    val audioFirstPtsUs: Long = 0L,
    val audioLastPtsUs: Long = 0L,
    val basePtsUs: Long = 0L,
    val audioLeadOffsetUs: Long = 0L,
    val videoDurationUs: Long = 0L,
    val audioDurationUs: Long = 0L,
    val intentionalGaps: List<TimestampGap> = emptyList()
)

data class SyncVerificationReport(
    val stage: String,
    val passed: Boolean,
    val videoDurationUs: Long = 0L,
    val audioDurationUs: Long = 0L,
    val audioVideoDeltaUs: Long = 0L,
    val audioStartOffsetUs: Long = 0L,
    val meanSegmentAlignUs: Long = 0L,
    val maxSegmentAlignUs: Long = 0L,
    val cumulativeDriftMs: Long = 0L,
    val missingSegments: List<Int> = emptyList(),
    val outputAudioSampleRate: Int = 0,
    val outputAudioChannels: Int = 0,
    val outputAudioMime: String = "",
    val nonMonotonicVideoPts: Int = 0,
    val nonMonotonicAudioPts: Int = 0,
    val unexpectedGaps: Int = 0,
    val warnings: List<String> = emptyList(),
    val errors: List<String> = emptyList(),
    val notes: String = ""
) {
    fun shortSummary(): String {
        val status = if (passed) "OK" else "FAIL"
        val diffMs = audioVideoDeltaUs / 1000L
        val rateStr = if (outputAudioSampleRate > 0) "${outputAudioSampleRate}Hz" else "?"
        val warnStr = if (warnings.isNotEmpty()) ", ${warnings.size} warn" else ""
        return "Sync[$stage:$status] Δ=${diffMs}ms | AAC=$rateStr$warnStr"
    }
}

data class ExportConfig(
    val mode: AppMode = AppMode.RECAP,
    val autoSubtitle: Boolean = true,
    val font: MyanmarFont = MyanmarFont.NOTO_SANS,
    val fontSizeSp: Float = 20f,
    val subtitleColor: SubtitleColorOption = SubtitleColorOption.WHITE,
    val subtitleBg: SubtitleBgOption = SubtitleBgOption.TRANSPARENT,
    val subPosXFrac: Float = 0.50f,
    val subPosYFrac: Float = 0.84f,
    val subBoxWFrac: Float = 0.86f,
    val logoUri: String? = null,
    val logoXFrac: Float = 0.78f,
    val logoYFrac: Float = 0.06f,
    val logoSizeFrac: Float = 0.16f,
    val aspectRatio: AspectRatioOption = AspectRatioOption.ORIGINAL,
    val cropZoom: Float = 1.0f,
    val cropX: Float = 0f,
    val cropY: Float = 0f,
    val coverOldSub: Boolean = false,
    val mirror: Boolean = true,
    val visualRemixShield: Boolean = true,
    val blurBoxes: List<BlurBox> = emptyList(),
    val audioEngine: AudioEngineOption = AudioEngineOption.AUTO,
    val voiceSpeed: Float = 1.0f,
    val voiceBakedSpeed: Float = 1.0f,
    val keepOriginalAudio: Boolean = false,
    val originalVolume: Float = 0.15f
)

data class ApiKeysState(
    val geminiKeys: List<String> = emptyList(),
    val groqKey: String = "",
    val falKey: String = "",
    val ttsUrl: String = "https://recapflow-edge-tts.onrender.com",
    val downloaderUrl: String = "https://recapflow-ytdlp.onrender.com"
)

data class ProjectHistoryItem(
    val id: Long,
    val title: String,
    val mode: String,
    val sceneCount: Int,
    val status: String,
    val timestampLabel: String
)


const val JOB_CACHE_SCHEMA_VERSION = 1
const val TTS_SETTINGS_VERSION = "v1"
const val WHISPER_MODEL_ID = "whisper-large-v3-turbo"
const val SCRIPT_PROMPT_VERSION = "v4"

data class CachedArtifactMeta(
    val key: String,
    val relativePath: String,
    val byteSize: Long,
    val durationMs: Long = 0L,
    val sha256: String
)

data class StorageBudgetEstimate(
    val persistentRequiredBytes: Long,
    val disposableRequiredBytes: Long,
    val persistentAvailableBytes: Long,
    val disposableAvailableBytes: Long,
    val samePartition: Boolean,
    val safetyMultiplier: Double = 1.25,
    val passed: Boolean,
    val summary: String
)

data class PipelineMetrics(
    val extractMs: Long = 0L,
    val whisperMs: Long = 0L,
    val translationMs: Long = 0L,
    val ttsMs: Long = 0L,
    val timelineMixMs: Long = 0L,
    val videoEncodeMs: Long = 0L,
    val whisperCacheHits: Int = 0,
    val whisperCacheMisses: Int = 0,
    val scriptCacheHits: Int = 0,
    val scriptCacheMisses: Int = 0,
    val ttsCacheHits: Int = 0,
    val ttsCacheMisses: Int = 0,
    val ttsRetryCount: Int = 0,
    val ttsConcurrency: Int = 1
)

enum class JobStage(val label: String) {
    CREATED("Created"),
    WHISPER_DONE("Whisper Ready"),
    SCRIPT_DONE("Script Ready"),
    TTS_IN_PROGRESS("TTS In Progress"),
    TTS_DONE("TTS Ready"),
    EXPORTED("Exported")
}

data class ResumableJobSummary(
    val jobId: String,
    val movieTitle: String,
    val mode: AppMode,
    val stage: JobStage,
    val sourceUriString: String?,
    val completedTtsCount: Int,
    val totalTtsCount: Int,
    val lockedProvider: AudioEngineOption?,
    val lockedVoiceId: String?,
    val updatedAtMs: Long,
    val needsVideoRelink: Boolean
)

data class JobManifest(
    val schemaVersion: Int = JOB_CACHE_SCHEMA_VERSION,
    val jobId: String,
    val sourceSha256: String,
    val sourceByteLength: Long,
    val sourceDurationUs: Long,
    val mode: AppMode,
    val sourceUriString: String? = null,
    val movieTitle: String = "",
    val videoWidth: Int = 16,
    val videoHeight: Int = 9,
    val sourceSyncMap: SourceSyncMap? = null,
    val jobStage: JobStage = JobStage.CREATED,
    val segmentsSnapshotMeta: CachedArtifactMeta? = null,
    val completedTtsCount: Int = 0,
    val totalTtsCount: Int = 0,
    val lockedProvider: AudioEngineOption? = null,
    val lockedVoiceId: String? = null,
    val lockedBakedSpeed: Float? = null,
    val ttsSettingsVersion: String = TTS_SETTINGS_VERSION,
    val whisperChunks: Map<String, CachedArtifactMeta> = emptyMap(),
    val scriptBatches: Map<String, CachedArtifactMeta> = emptyMap(),
    val ttsClips: Map<String, CachedArtifactMeta> = emptyMap(),
    val metrics: PipelineMetrics = PipelineMetrics(),
    val updatedAtMs: Long = System.currentTimeMillis()
)
