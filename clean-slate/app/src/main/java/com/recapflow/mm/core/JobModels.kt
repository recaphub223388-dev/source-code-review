package com.recapflow.mm.core

enum class ProjectMode(val title: String) {
    RECAP("Movie Recap"), RECAP_TRANSLATE("Recap Translate"), DUBBING("Video Dubbing"),
    VIDEO_TRANSLATE("Video Translate"), SUBTITLE("Myanmar Subtitle")
}
enum class JobStage(val title: String) {
    CREATED("Ready"), UPLOAD("Preparing media"), TRANSCRIBE("Transcribing"),
    SCRIPT("Writing Burmese script"), REVIEW("Script review"), TTS("Generating voices"),
    TIMELINE("Building timeline"), EXPORT("Rendering video"), COMPLETE("Complete"), FAILED("Failed")
}
data class ProjectJob(
    val id: String, val title: String, val videoUri: String, val mode: ProjectMode,
    val stage: JobStage = JobStage.CREATED, val progress: Int = 0,
    val message: String = "Ready to start", val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(), val elapsedMs: Long = 0L, val startedAt: Long = 0L,
    val scriptPath: String? = null, val exportPath: String? = null
)
data class StudioUiState(
    val selectedVideoUri: String? = null, val selectedVideoName: String = "",
    val mode: ProjectMode = ProjectMode.RECAP, val projects: List<ProjectJob> = emptyList(),
    val assemblyKeyPresent: Boolean = false, val geminiKeyPresent: Boolean = false,
    val busy: Boolean = false, val notice: String = "Create a new project to begin"
)
