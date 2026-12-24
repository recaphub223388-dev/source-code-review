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

api_insert = r'''    /**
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
            append("You are analyzing ordered visual samples from a complete movie/video for a Burmese localization workflow.\n")
            if (movieTitle.isNotBlank()) append("Title hint: $movieTitle\n")
            append("The attached images are sampled in chronological order from the beginning to the end of the source video. They are sparse samples, NOT a complete scene record.\n")
            append("Create a concise visual story map (max 1800 characters): identify recurring visible characters, their apparent relationships only when supported, major locations, visible actions, and broad story progression in chronological order.\n")
            append("Do NOT invent dialogue, names, motives, unseen events, or exact plot details. Mark uncertain details as unknown. Do not infer gender or kinship from appearance alone unless unmistakable.\n")
            append("For RECAP, emphasize story continuity and important visual events. For DUBBING/VIDEO_TRANSLATE, emphasize recurring character identity and who appears to be speaking in the visible samples.\n")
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
    "    /**\n     * Extracts evidence-backed speaker genders and family relationships across the whole script\n",
    api_insert + "    /**\n     * Extracts evidence-backed speaker genders and family relationships across the whole script\n",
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
vm_new = r'''                    val keyframes = if (scriptUri != null) {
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
                        if (videoContext.isNotBlank()) append("VIDEO VISUAL CONTEXT (sparse chronological samples; do not invent missing events):\n$videoContext\n\n")
                        if (state.prevContext.isNotBlank()) append(state.prevContext)
                    }
                    val generated = ApiClient.generateBurmeseScript(
'''
replace_once(vm_path, vm_old, vm_new, "add video-first context to one-tap AI Script")
replace_once(
    vm_path,
    "                        prevContext = state.prevContext,\n                        movieTitle = state.movieTitle,\n",
    "                        prevContext = combinedContext,\n                        movieTitle = state.movieTitle,\n",
    "feed visual context into every script batch",
)
replace_once(
    vm_path,
    "            val fractions = listOf(0.10, 0.35, 0.65, 0.85)\n",
    "            // Twelve chronological samples provide broad coverage for videos up to two hours\n            // without uploading hundreds of frames or creating excessive API latency.\n            val fractions = listOf(0.04, 0.12, 0.20, 0.28, 0.36, 0.44, 0.52, 0.60, 0.68, 0.76, 0.84, 0.92)\n",
    "sample 12 points across a long video",
)
replace_once(vm_path, "                    val maxW = 512\n", "                    val maxW = 448\n", "reduce sampled frame payload size")
replace_once(
    vm_path,
    "                    target.compress(android.graphics.Bitmap.CompressFormat.JPEG, 65, baos)\n",
    "                    target.compress(android.graphics.Bitmap.CompressFormat.JPEG, 55, baos)\n",
    "compress sampled frames efficiently",
)
replace_once(
    vm_path,
    "     * Extracts up to 4 lightweight JPEG keyframes (10%, 35%, 65%, 85%, max 512px wide, q=65)\n     * so Gemini can visually identify character genders (e.g. teenage son vs daughter)\n     * even when the Chinese transcript never explicitly says 儿子/女儿.\n",
    "     * Extracts 12 lightweight JPEG keyframes evenly across the full source video (max 448px wide, q=55)\n     * This provides broad visual continuity for the one-tap script pipeline without uploading every frame.\n",
    "update frame sampler documentation",
)

print("Two-hour video-first script patch completed.")


api_voice_old = r'''        val edgeFallbackId = if (voice.isGemini) {
            if (voice in listOf(EdgeVoice.KHINKHIN, EdgeVoice.HNINHNIN, EdgeVoice.SUSU)) EdgeVoice.NILAR.id else EdgeVoice.THIHA.id
        } else voice.id

        val geminiFallbackId = if (!voice.isGemini) {
            if (voice == EdgeVoice.NILAR || voice == EdgeVoice.JENNY) EdgeVoice.KHINKHIN.id else EdgeVoice.ZAWZAW.id
        } else voice.id

        return when (engine) {
            AudioEngineOption.EDGE_ONLY -> synthesizeEdgeTts(text, edgeFallbackId, bakedSpeed, ttsServerUrl, outFile)
            AudioEngineOption.GEMINI_ONLY -> synthesizeGeminiTts(text, geminiFallbackId, geminiKeys, outFile)
            AudioEngineOption.AUTO -> {
                if (voice.isGemini) {
                    try {
                        synthesizeGeminiTts(text, geminiFallbackId, geminiKeys, outFile)
                    } catch (gErr: Exception) {
                        try {
                            synthesizeEdgeTts(text, edgeFallbackId, bakedSpeed, ttsServerUrl, outFile)
                        } catch (eErr: Exception) {
                            throw IllegalStateException("Gemini failed (${gErr.message}) | Edge fallback failed (${eErr.message})")
                        }
                    }
                } else {
                    try {
                        synthesizeEdgeTts(text, edgeFallbackId, bakedSpeed, ttsServerUrl, outFile)
                    } catch (eErr: Exception) {
                        if (geminiKeys.isNotEmpty()) {
                            try {
                                synthesizeGeminiTts(text, geminiFallbackId, geminiKeys, outFile)
                            } catch (gErr: Exception) {
                                throw IllegalStateException("Edge failed (${eErr.message}) | Gemini fallback failed (${gErr.message})")
                            }
                        } else {
                            throw eErr
                        }
                    }
                }
            }
        }
'''
api_voice_new = r'''        // Never silently substitute another speaker: provider fallback previously made many
        // distinct Gemini voice IDs sound like the same Thiha/Nilar Edge voice.
        return when (engine) {
            AudioEngineOption.EDGE_ONLY -> {
                if (voice.isGemini) throw IllegalStateException("ဒီအသံက Gemini TTS ဖြစ်လို့ Audio Engine ကို AUTO သို့မဟုတ် GEMINI_ONLY ရွေးပါ")
                synthesizeEdgeTts(text, voice.id, bakedSpeed, ttsServerUrl, outFile)
            }
            AudioEngineOption.GEMINI_ONLY -> {
                if (!voice.isGemini) throw IllegalStateException("ဒီအသံက Edge TTS ဖြစ်လို့ Audio Engine ကို AUTO သို့မဟုတ် EDGE_ONLY ရွေးပါ")
                synthesizeGeminiTts(text, voice.id, geminiKeys, outFile)
            }
            AudioEngineOption.AUTO -> {
                if (voice.isGemini) synthesizeGeminiTts(text, voice.id, geminiKeys, outFile)
                else synthesizeEdgeTts(text, voice.id, bakedSpeed, ttsServerUrl, outFile)
            }
        }
'''
replace_once(api_path, api_voice_old, api_voice_new, "prevent silent voice substitution")

api_context_old = r'''                        val localCtx = if (startIdx > 0) {
                            workingSegments.subList(maxOf(0, startIdx - 10), startIdx)
                                .joinToString(" | ") { "${it.index}: ${it.originalText}" }
                                .take(900)
                        } else prevContext
'''
api_context_new = r'''                        val recentSourceContext = if (startIdx > 0) {
                            workingSegments.subList(maxOf(0, startIdx - 10), startIdx)
                                .joinToString(" | ") { "${it.index}: ${it.originalText}" }
                                .take(900)
                        } else ""
                        val localCtx = buildString {
                            if (prevContext.isNotBlank()) append("Whole-video visual/story context:\n").append(prevContext).append("\n")
                            if (recentSourceContext.isNotBlank()) append("Recent source context:\n").append(recentSourceContext)
                        }.take(1500)
'''
replace_once(api_path, api_context_old, api_context_new, "carry video context into every parallel script batch")

ui_old = r'''            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Button(
                    onClick = { vm.runWhisperTranscribe() },
                    enabled = !state.isBusy,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1B2850))
                ) {
                    Text("Whisper", fontSize = 11.sp, maxLines = 1, softWrap = false)
                }
                Button(
                    onClick = { vm.runAiScript() },
                    enabled = !state.isBusy,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = VioletAccent)
                ) {
                    Text("AI Script", fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                }
                OutlinedButton(
                    onClick = { vm.addScene() },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp)
                ) {
                    Text("+ Scene", fontSize = 11.sp, maxLines = 1, softWrap = false)
                }
            }
'''
ui_new = r'''            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Button(
                    onClick = { vm.runAiScript() },
                    enabled = !state.isBusy,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = VioletAccent)
                ) {
                    Text("AI Script · Auto", fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                }
                OutlinedButton(
                    onClick = { vm.addScene() },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp)
                ) {
                    Text("+ Scene", fontSize = 11.sp, maxLines = 1, softWrap = false)
                }
            }
'''
replace_once(root / "app/src/main/java/com/recapflow/mm/MainActivity.kt", ui_old, ui_new, "replace two-step Whisper/Script buttons with one-tap AI Script")


# Long-video speed and continuity improvements.
replace_once(
    vm_path,
    "import kotlinx.coroutines.Dispatchers\n",
    "import kotlinx.coroutines.Dispatchers\nimport kotlinx.coroutines.async\nimport kotlinx.coroutines.awaitAll\nimport kotlinx.coroutines.coroutineScope\nimport kotlinx.coroutines.sync.Semaphore\nimport kotlinx.coroutines.sync.withPermit\n",
    "add bounded coroutine support for parallel Whisper chunks",
)
replace_once(
    vm_path,
    "                    val raw = mutableListOf<SubtitleSegment>()\n                    for (c in chunks) raw += ApiClient.transcribeGroqWhisper(c.file, state.keys.groqKey, c.startMs)\n                    baseSegments = raw.mapIndexed { idx, s -> s.copy(index = idx) }\n",
    "                    val transcribedChunks = coroutineScope {\n                        val gate = Semaphore(3)\n                        chunks.map { c ->\n                            async(Dispatchers.IO) {\n                                gate.withPermit { ApiClient.transcribeGroqWhisper(c.file, state.keys.groqKey, c.startMs) }\n                            }\n                        }.awaitAll()\n                    }\n                    baseSegments = transcribedChunks.flatten().mapIndexed { idx, s -> s.copy(index = idx) }\n",
    "transcribe long-video WAV chunks with bounded parallelism",
)
replace_once(
    api_path,
    "        val transcript = segments.take(220).joinToString(\"\\n\") { \"\${it.index}: \${it.originalText}\" }.take(12_000)\n",
    "        val transcriptSampleIndices = if (segments.size <= 360) segments.indices.toList() else {\n            (0 until 360).map { sample -> (sample.toLong() * (segments.size - 1).toLong() / 359L).toInt() }.distinct()\n        }\n        val transcript = transcriptSampleIndices.joinToString(\"\\n\") { idx ->\n            val seg = segments[idx]\n            \"\${seg.index} [\${seg.startMs / 1000L}s]: \${seg.originalText}\"\n        }.take(18_000)\n",
    "sample character evidence across the full two-hour transcript",
)
