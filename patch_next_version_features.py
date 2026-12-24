from pathlib import Path

root = Path("project")
vm = root / "app/src/main/java/com/recapflow/mm/RecapFlowViewModel.kt"
ui = root / "app/src/main/java/com/recapflow/mm/MainActivity.kt"

old = """                    val workDir = File(appCtx.cacheDir, "recapflow_work").apply { mkdirs() }
                    val (chunks, syncMap) = AudioExtractor.extractWavChunksWithSyncMap(appCtx, uri, workDir)
                    _uiState.update { it.copy(sourceSyncMap = syncMap) }
                    val transcribedChunks = coroutineScope {
                        val gate = Semaphore(3)
                        chunks.map { c ->
                            async(Dispatchers.IO) {
                                gate.withPermit { ApiClient.transcribeGroqWhisper(c.file, state.keys.groqKey, c.startMs) }
                            }
                        }.awaitAll()
                    }
                    baseSegments = transcribedChunks.flatten().mapIndexed { idx, s -> s.copy(index = idx) }
"""

new = """                    // Persistent per-chunk checkpointing: a 429, network loss, or app close
                    // will not discard Whisper results already completed for this source video.
                    val sourceId = JobCacheManager.computeUriSha256(appCtx, uri)
                    val syncProbe = AudioExtractor.probeTrackSyncMap(appCtx, uri)
                    val jobId = JobCacheManager.buildJobId(sourceId.sha256, state.exportConfig.mode)
                    val dirs = JobCacheManager.getJobDirs(appCtx, jobId)
                    JobCacheManager.cleanStaleTempFiles(dirs.persistentRoot)
                    val syncMap = syncProbe
                    val existingWavs = dirs.whisperWavDir.listFiles()
                        ?.filter { it.isFile && it.name.matches(Regex("chunk_\\\\d+\\\\.wav")) }
                        ?.sortedBy { it.name.substringAfter("chunk_").substringBefore(".").toIntOrNull() ?: Int.MAX_VALUE }
                        ?: emptyList()
                    val existingWavDurationMs = existingWavs.sumOf { (((it.length() - 44L).coerceAtLeast(0L) * 1000L) / 32_000L) }
                    val expectedAudioDurationMs = syncProbe.audioDurationUs / 1000L
                    val durationToleranceMs = maxOf(5_000L, expectedAudioDurationMs / 50L)
                    val reusableWavs = existingWavs.isNotEmpty() &&
                        kotlin.math.abs(existingWavDurationMs - expectedAudioDurationMs) <= durationToleranceMs &&
                        existingWavs.indices.all { idx ->
                            existingWavs[idx].name == "chunk_${idx}.wav" && existingWavs[idx].length() > 44L &&
                                try { existingWavs[idx].inputStream().use { input ->
                                    val h = ByteArray(12)
                                    input.read(h) == 12 && h[0] == 'R'.code.toByte() && h[1] == 'I'.code.toByte() &&
                                        h[2] == 'F'.code.toByte() && h[3] == 'F'.code.toByte() &&
                                        h[8] == 'W'.code.toByte() && h[9] == 'A'.code.toByte() &&
                                        h[10] == 'V'.code.toByte() && h[11] == 'E'.code.toByte()
                                } } catch (_: Exception) { false }
                        }
                    val chunks = if (reusableWavs) {
                        var offsetMs = 0L
                        existingWavs.map { file ->
                            val durationMs = (((file.length() - 44L).coerceAtLeast(0L) * 1000L) / 32_000L).coerceAtLeast(1L)
                            WavChunk(file, offsetMs, durationMs).also { offsetMs += durationMs }
                        }
                    } else {
                        AudioExtractor.extractWavChunksWithSyncMap(appCtx, uri, dirs.whisperWavDir).first
                    }
                    if (chunks.isEmpty()) throw IllegalStateException("Audio track မတွေ့ပါ")
                    _uiState.update { it.copy(sourceSyncMap = syncMap) }
                    var manifest = JobCacheManager.loadManifest(dirs.manifestFile)
                        ?.takeIf { it.sourceSha256 == sourceId.sha256 && it.sourceByteLength == sourceId.byteLength && it.mode == state.exportConfig.mode }
                        ?: JobManifest(
                            jobId = jobId,
                            sourceSha256 = sourceId.sha256,
                            sourceByteLength = sourceId.byteLength,
                            sourceDurationUs = syncProbe.videoDurationUs,
                            mode = state.exportConfig.mode,
                            sourceUriString = uri.toString(),
                            movieTitle = state.movieTitle,
                            videoWidth = state.videoWidth,
                            videoHeight = state.videoHeight,
                            sourceSyncMap = syncMap
                        )
                    val chunkMeta = manifest.whisperChunks.toMutableMap()
                    val allSegments = mutableListOf<SubtitleSegment>()
                    var cacheHits = 0
                    var cacheMisses = 0
                    val whisperStartedAt = System.currentTimeMillis()
                    val powerManager = appCtx.getSystemService(Context.POWER_SERVICE) as PowerManager
                    for ((chunkIndex, chunk) in chunks.withIndex()) {
                        val key = JobCacheManager.whisperChunkKey(sourceId.sha256, chunkIndex, chunk.startMs, chunk.durationMs)
                        val cachedFile = File(dirs.whisperJsonDir, "chunk_${chunkIndex}.json")
                        val cachedMeta = chunkMeta[key]
                        if (cachedMeta != null && JobCacheManager.verifyJsonArtifact(cachedFile, cachedMeta)) {
                            allSegments += JobCacheManager.deserializeSegments(cachedFile.readText(Charsets.UTF_8))
                            cacheHits++
                        } else {
                            if (android.os.Build.VERSION.SDK_INT >= 29 && powerManager.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
                                throw IllegalStateException("ဖုန်းအပူချိန်မြင့်နေပါတယ်။ ခဏအေးအောင်ထားပြီး ပြန်စပါ။ ပြီးပြီးသား Whisper chunks တွေကို သိမ်းထားပြီးသားဖြစ်လို့ ပြန်မလုပ်ရပါ။")
                            }
                            val elapsedSec = (System.currentTimeMillis() - whisperStartedAt) / 1000L
                            val progress = "Auto Whisper ${chunkIndex + 1}/${chunks.size} · Cache $cacheHits · ${elapsedSec}s"
                            _uiState.update { it.copy(statusLog = progress) }
                            RecapFlowService.update(appCtx, "RecapFlow MM · Whisper", progress)
                            val segments = ApiClient.transcribeGroqWhisper(chunk.file, state.keys.groqKey, chunk.startMs)
                            JobCacheManager.atomicWriteText(cachedFile, JobCacheManager.serializeSegments(segments))
                            chunkMeta[key] = CachedArtifactMeta(
                                key = key,
                                relativePath = "whisper_chunks/${cachedFile.name}",
                                byteSize = cachedFile.length(),
                                durationMs = chunk.durationMs,
                                sha256 = JobCacheManager.computeFileSha256(cachedFile)
                            )
                            cacheMisses++
                            manifest = manifest.copy(
                                sourceUriString = uri.toString(),
                                sourceSyncMap = syncMap,
                                whisperChunks = chunkMeta.toMap(),
                                metrics = manifest.metrics.copy(
                                    whisperMs = System.currentTimeMillis() - whisperStartedAt,
                                    whisperCacheHits = cacheHits,
                                    whisperCacheMisses = cacheMisses
                                )
                            )
                            JobCacheManager.saveManifestAtomic(dirs.manifestFile, manifest)
                            allSegments += segments
                        }
                    }
                    manifest = manifest.copy(
                        jobStage = JobStage.WHISPER_DONE,
                        sourceSyncMap = syncMap,
                        whisperChunks = chunkMeta.toMap(),
                        metrics = manifest.metrics.copy(
                            whisperMs = System.currentTimeMillis() - whisperStartedAt,
                            whisperCacheHits = cacheHits,
                            whisperCacheMisses = cacheMisses
                        )
                    )
                    JobCacheManager.saveManifestAtomic(dirs.manifestFile, manifest)
                    baseSegments = allSegments.mapIndexed { idx, s -> s.copy(index = idx) }
                    _uiState.update { it.copy(statusLog = "Whisper ပြီးပါပြီ · ${baseSegments.size} scenes · Cache $cacheHits/${chunks.size}") }
"""

def replace_once(path, before, after, label):
    text = path.read_text(encoding="utf-8")
    if after in text:
        print("Already applied:", label)
        return
    if before not in text:
        raise SystemExit("Patch precondition failed: " + label)
    path.write_text(text.replace(before, after, 1), encoding="utf-8")
    print("Applied:", label)

replace_once(vm, old, new, "persistent Auto Whisper chunk cache, WAV reuse, elapsed timer, and thermal guard")

replace_once(
    ui,
    '            Text("Use your own provider keys. Never share them with anyone.", color = TextMuted, fontSize = 12.sp, modifier = Modifier.padding(top = 2.dp, bottom = 6.dp))\n',
    '            Text("Use your own provider keys. Never share them with anyone.", color = TextMuted, fontSize = 12.sp, modifier = Modifier.padding(top = 2.dp, bottom = 6.dp))\n            Text("Quota အကြောင်း: API Key အများကြီးထည့်ထားတာနဲ့ quota မတိုးပါ။ Groq quota က Organization / model / time window အလိုက်၊ Gemini quota က Project / model အလိုက် မျှသုံးရနိုင်ပါတယ်။ Key မတူပေမဲ့ quota တူနေနိုင်ပါတယ်။ Provider စည်းမျဉ်းကိုလိုက်နာပြီး ကိုယ်ပိုင်ခွင့်ပြုထားတဲ့ key တွေကိုသာ သုံးပါ။", color = Color(0xFFFFD18A), fontSize = 11.sp, modifier = Modifier.padding(bottom = 6.dp))\n',
    "show shared quota explanation in API settings"
)

print("Recap Flow MM next-version reliability patch completed.")
