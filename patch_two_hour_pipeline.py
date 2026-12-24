from pathlib import Path
import sys

root = Path(sys.argv[1]) if len(sys.argv) > 1 else Path("project")
source_root = root / "app/src/main/java/com/recapflow/mm"
api_path = source_root / "ApiClient.kt"
vm_path = source_root / "RecapFlowViewModel.kt"


def replace_once(path: Path, old: str, new: str, label: str) -> None:
    text = path.read_text(encoding="utf-8")
    if new in text:
        print(f"Already applied: {label}")
        return
    if old not in text:
        raise SystemExit(f"Patch precondition failed for {label}: expected source text not found in {path}")
    path.write_text(text.replace(old, new, 1), encoding="utf-8")
    print(f"Applied: {label}")


replace_once(
    api_path,
    "for (b64 in jpegFramesBase64.take(4)) {",
    "for (b64 in jpegFramesBase64.take(12)) {",
    "send up to 12 chronological visual samples to Gemini",
)

api_insert = '''    /**
     * Builds a compact visual story map from evenly sampled frames across the complete source video.
     * This is contextual grounding only; source speech timing still comes from the automatic audio pass.
     */
    suspend fun summarizeVideoContext(
        keyframeBase64List: List<String>,
        movieTitle: String,
        mode: AppMode,
        geminiKeys: List<String>
    ): String = withContext(Dispatchers.IO) {
        val frames = keyframeBase64List.filter { it.isNotBlank() }.take(12)
        if (frames.isEmpty() || geminiKeys.isEmpty()) return@withContext ""
        val prompt = buildString {
            append("You are analyzing ordered visual samples from a complete movie/video for a Burmese localization workflow.\\n")
            if (movieTitle.isNotBlank()) append("Title hint: $movieTitle\\n")
            append("The attached images are sampled in chronological order from the beginning to the end of the source video. They are sparse samples, NOT a complete scene record.\\n")
            append("Create a concise visual story map (max 1800 characters): identify recurring visible characters, their apparent relationships only when supported, major locations, visible actions, and broad story progression in chronological order.\\n")
            append("Do NOT invent dialogue, names, motives, unseen events, or exact plot details. Mark uncertain details as unknown. Do not infer gender or kinship from appearance alone unless unmistakable.\\n")
            append("For RECAP, emphasize story continuity and important visual events. For DUBBING/VIDEO_TRANSLATE, emphasize recurring character identity and who appears to be speaking in the visible samples.\\n")
            append("Mode: ${mode.name}. Return plain text only, no markdown.")
        }
        try {
            callGeminiMultimodalWithPool(prompt, frames, geminiKeys).trim().take(2400)
        } catch (_: Exception) {
            ""
        }
    }

'''
replace_once(
    api_path,
    "    /**\\n     * Extracts evidence-backed speaker genders and family relationships across the whole script\\n",
    api_insert + "    /**\\n     * Extracts evidence-backed speaker genders and family relationships across the whole script\\n",
    "add multimodal whole-video context analysis",
)

vm_old = '''                    val keyframes = if (scriptUri != null &&
                        (state.exportConfig.mode == AppMode.DUBBING ||
                            state.exportConfig.mode == AppMode.VIDEO_TRANSLATE ||
                            state.exportConfig.mode == AppMode.SUBTITLE)
                    ) {
                        _uiState.update { it.copy(statusLog = "ဇာတ်ကောင်အမျိုးအစား စစ်ရန် video frame နမူနာယူနေပါတယ်...") }
                        extractSampledKeyframesBase64(appCtx, scriptUri)
                    } else emptyList()
                    val generated = ApiClient.generateBurmeseScript(
'''
vm_new = '''                    val keyframes = if (scriptUri != null) {
                        _uiState.update { it.copy(statusLog = "Video တစ်ပုဒ်လုံးကို AI နားလည်နိုင်ဖို့ frame နမူနာယူနေပါတယ်...") }
                        extractSampledKeyframesBase64(appCtx, scriptUri)
                    } else emptyList()
                    val videoContext = if (keyframes.isNotEmpty()) {
                        _uiState.update { it.copy(statusLog = "AI က ဇာတ်လမ်းအစအဆုံးနဲ့ ဇာတ်ကောင်တွေကို ချိတ်ဆက်စစ်ဆေးနေပါတယ်...") }
                        ApiClient.summarizeVideoContext(
                            keyframeBase64List = keyframes,
                            movieTitle = state.movieTitle,
                            mode = state.exportConfig.mode,
                            geminiKeys = state.keys.geminiKeys
                        )
                    } else ""
                    val combinedContext = buildString {
                        if (videoContext.isNotBlank()) append("VIDEO VISUAL CONTEXT (sparse chronological samples; do not invent missing events):\\n$videoContext\\n\\n")
                        if (state.prevContext.isNotBlank()) append(state.prevContext)
                    }
                    val generated = ApiClient.generateBurmeseScript(
'''
replace_once(vm_path, vm_old, vm_new, "add video-first context to one-tap AI Script")
replace_once(
    vm_path,
    "                        prevContext = state.prevContext,\\n                        movieTitle = state.movieTitle,\\n",
    "                        prevContext = combinedContext,\\n                        movieTitle = state.movieTitle,\\n",
    "feed visual context into every script batch",
)
replace_once(
    vm_path,
    "            val fractions = listOf(0.10, 0.35, 0.65, 0.85)\\n",
    "            // Twelve chronological samples provide broad coverage for videos up to two hours\\n            // without uploading hundreds of frames or creating excessive API latency.\\n            val fractions = listOf(0.04, 0.12, 0.20, 0.28, 0.36, 0.44, 0.52, 0.60, 0.68, 0.76, 0.84, 0.92)\\n",
    "sample 12 points across a long video",
)
replace_once(vm_path, "                    val maxW = 512\\n", "                    val maxW = 448\\n", "reduce sampled frame payload size")
replace_once(
    vm_path,
    "                    target.compress(android.graphics.Bitmap.CompressFormat.JPEG, 65, baos)\\n",
    "                    target.compress(android.graphics.Bitmap.CompressFormat.JPEG, 55, baos)\\n",
    "compress sampled frames efficiently",
)
replace_once(
    vm_path,
    "     * Extracts up to 4 lightweight JPEG keyframes (10%, 35%, 65%, 85%, max 512px wide, q=65)\\n     * so Gemini can visually identify character genders (e.g. teenage son vs daughter)\\n     * even when the Chinese transcript never explicitly says 儿子/女儿.\\n",
    "     * Extracts 12 lightweight JPEG keyframes evenly across the full source video (max 448px wide, q=55)\\n     * This provides broad visual continuity for the one-tap script pipeline without uploading every frame.\\n",
    "update frame sampler documentation",
)

print("Two-hour video-first script patch completed.")
