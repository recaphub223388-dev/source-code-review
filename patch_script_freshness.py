from pathlib import Path
import sys
root=Path(sys.argv[1] if len(sys.argv)>1 else "project")
base=root/"app/src/main/java/com/recapflow/mm"
vm=base/"RecapFlowViewModel.kt"; ui=base/"MainActivity.kt"; models=base/"Models.kt"
def rep(p,o,n,label):
 s=p.read_text(encoding="utf-8")
 if n in s: print("Already:",label); return
 if s.count(o)!=1: raise SystemExit(f"Patch anchor failed: {label} ({s.count(o)} matches)")
 p.write_text(s.replace(o,n,1),encoding="utf-8"); print("Applied:",label)
rep(vm,'''    fun setVideoUri(uri: Uri?) {
        if (uri == null) return
        val (w, h, _) = VideoExporter.probeVideoMeta(getApplication(), uri)
        _uiState.update {
            it.copy(
                selectedVideoUri = uri,
                videoWidth = w.coerceAtLeast(1),
                videoHeight = h.coerceAtLeast(1),
                exportedFile = null,
                exportConfig = it.exportConfig.copy(mirror = true),
                statusLog = "Video loaded (Auto Mirror ON) (\${w}x\${h}) — Step 1 နှိပ်နိုင်ပါပြီ"
            )
        }
    }
''','''    fun setVideoUri(uri: Uri?) {
        if (uri == null) return
        val (w, h, _) = VideoExporter.probeVideoMeta(getApplication(), uri)
        workflowTimerJob?.cancel()
        workflowTimerJob = null
        prefs.edit().remove("workflow_started_at_ms").putLong("workflow_elapsed_ms", 0L).apply()
        _uiState.update {
            it.copy(
                selectedVideoUri = uri, videoWidth = w.coerceAtLeast(1), videoHeight = h.coerceAtLeast(1),
                segments = emptyList(), sourceSyncMap = null, lastSyncReport = null, ttsReadyCount = 0,
                exportedFile = null, workflowStartedAtMs = 0L, workflowElapsedMs = 0L, workflowRunning = false,
                exportConfig = it.exportConfig.copy(mirror = true),
                statusLog = "Video အသစ်တင်ပြီးပါပြီ — အရင် Script နဲ့ Timer ကို ရှင်းပြီး အသစ်စတင်ပါမယ်"
            )
        }
    }
''',"reset previous video script/cache view and timer")
rep(vm,"    fun runAiScript() {","    fun runAiScript(forceRegenerate: Boolean = false) {","add force-regenerate argument")
rep(vm,"                        originalTexts = baseSegments.map { it.originalText }\n","""                        originalTexts = baseSegments.map { it.originalText } +
                            if (forceRegenerate) listOf("FORCE_REGENERATE:\${System.currentTimeMillis()}") else emptyList()
""","force a new cache key on regeneration")
rep(vm,'''                    _uiState.update { it.copy(statusLog = "Gemini AI (Parallel Fast Mode) မြန်မာ \${state.exportConfig.mode.label} ရေးနေပါတယ်...") }
''','''                    _uiState.update { it.copy(statusLog = if (forceRegenerate) "Gemini က Script အသစ်ပြန်ရေးနေပါတယ်..." else "Gemini AI (Parallel Fast Mode) မြန်မာ \${state.exportConfig.mode.label} ရေးနေပါတယ်...") }
''',"show regeneration progress")
rep(vm,'''                    )
                    if (scriptDirs != null && scriptManifest != null && scriptKey != null) {
                        val outFile = File(scriptDirs.scriptJsonDir, "script_\${scriptKey.take(16)}.json")
                        JobCacheManager.atomicWriteText(outFile, JobCacheManager.serializeSegments(generated))
''','''                    )
                    val scriptResult = if (forceRegenerate) generated.map { it.copy(audioPath = null) } else generated
                    val invalidLines = scriptResult.filter { seg ->
                        seg.burmeseText.isNotBlank() && seg.burmeseText.none { ch ->
                            ch.code in 0x1000..0x109F || ch.code in 0xAA60..0xAA7F || ch.code in 0xA9E0..0xA9FF
                        }
                    }
                    if (invalidLines.isNotEmpty()) {
                        val sample = invalidLines.take(5).joinToString(", ") { "Scene \${it.index + 1}" }
                        throw IllegalStateException("မြန်မာစာမဟုတ်တဲ့ စာသား \${invalidLines.size} ခု တွေ့ပါတယ် ($sample)။ Script ပြန် Generate လုပ်ပါ။")
                    }
                    if (scriptResult.none { it.burmeseText.isNotBlank() }) throw IllegalStateException("မြန်မာ Script မထွက်လာပါ။ ပြန် Generate လုပ်ပါ။")
                    if (scriptDirs != null && scriptManifest != null && scriptKey != null) {
                        val outFile = File(scriptDirs.scriptJsonDir, "script_\${scriptKey.take(16)}.json")
                        JobCacheManager.atomicWriteText(outFile, JobCacheManager.serializeSegments(scriptResult))
''',"reject non-Burmese output and clear old TTS audio on regeneration")
rep(vm,"val snapMeta = JobCacheManager.saveActiveSegmentsSnapshot(scriptDirs, generated)","val snapMeta = JobCacheManager.saveActiveSegmentsSnapshot(scriptDirs, scriptResult)","save regenerated script snapshot")
rep(vm,"totalTtsCount = generated.count { it.burmeseText.isNotBlank() },","totalTtsCount = scriptResult.count { it.burmeseText.isNotBlank() },","update script scene count")
rep(vm,"                    generated\n                }\n                val nCnt","                    scriptResult\n                }\n                val nCnt","return validated script")
rep(vm,'''                _uiState.update { it.copy(isBusy = false, segments = mmSegments, statusLog = "မြန်မာ Script ရပါပြီ (\${mmSegments.size} scenes$roleInfo)! စစ်ဆေးပြီး TTS နှိပ်ပါ") }
''','''                _uiState.update { it.copy(isBusy = false, segments = mmSegments, ttsReadyCount = mmSegments.count { seg -> seg.audioPath != null }, statusLog = if (forceRegenerate) "Script အသစ်ပြီးပါပြီ — TTS ကို အသစ်ပြန်ထုတ်ပါ" else "မြန်မာ Script ရပါပြီ (\${mmSegments.size} scenes$roleInfo)! စစ်ဆေးပြီး TTS နှိပ်ပါ") }
''',"reset TTS count and report fresh script")
rep(ui,'''                Button(
                    onClick = { vm.runAiScript() },
                    enabled = !state.isBusy,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = VioletAccent)
                ) {
                    Text("AI Script · Auto", fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                }
                OutlinedButton(
''','''                Button(
                    onClick = { vm.runAiScript() },
                    enabled = !state.isBusy,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = VioletAccent)
                ) { Text("AI Script", fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false) }
                OutlinedButton(
                    onClick = { vm.runAiScript(forceRegenerate = true) },
                    enabled = !state.isBusy && state.segments.isNotEmpty(),
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 5.dp, vertical = 10.dp)
                ) { Text("↻ Regenerate", fontSize = 10.sp, maxLines = 1, softWrap = false) }
                OutlinedButton(
''',"add visible Regenerate Script control")
rep(models,'const val SCRIPT_PROMPT_VERSION = "v4"','const val SCRIPT_PROMPT_VERSION = "v5"',"invalidate previous script cache prompt version")
print("Script freshness patch complete.")
