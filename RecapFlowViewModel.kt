package com.recapflow.mm

import android.app.Application
import android.content.Context
import android.os.PowerManager
import android.media.MediaPlayer
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class StudioUiState(
    val activeTab: AppTab = AppTab.HOME,
    val selectedVideoUri: Uri? = null,
    val videoWidth: Int = 16,
    val videoHeight: Int = 9,
    val movieTitle: String = "",
    val selectedFont: MyanmarFont = MyanmarFont.NOTO_SANS,
    val selectedVoice: EdgeVoice = EdgeVoice.NILAR,
    val recapLength: RecapLength = RecapLength.FULL,
    val prevContext: String = "",
    val exportConfig: ExportConfig = ExportConfig(),
    val keys: ApiKeysState = ApiKeysState(),
    val geminiTestResult: String = "",
    val groqTestResult: String = "",
    val serverTestResult: String = "",
    val segments: List<SubtitleSegment> = emptyList(),
    val sourceSyncMap: SourceSyncMap? = null,
    val lastSyncReport: SyncVerificationReport? = null,
    val isBusy: Boolean = false,
    val statusLog: String = "Ready — Tool တစ်ခုရွေးပြီး စတင်နိုင်ပါပြီ bro!",
    val ttsReadyCount: Int = 0,
    val exportedFile: File? = null,
    val downloadUrlInput: String = "",
    val dlTitle: String = "",
    val dlDirectUrl: String = "",
    val storyTopic: String = "",
    val storyStyle: StoryStyle = StoryStyle.CARTOON_3D,
    val history: List<ProjectHistoryItem> = emptyList(),
    val resumableJobs: List<ResumableJobSummary> = emptyList(),
    val pendingRelinkJobId: String? = null,
    val showQuickCreateSheet: Boolean = false
)

class RecapFlowViewModel(application: Application) : AndroidViewModel(application) {
    private val prefs = application.getSharedPreferences("recapflow_prefs", Context.MODE_PRIVATE)
    private var mediaPlayer: MediaPlayer? = null

    private val _uiState = MutableStateFlow(
        StudioUiState(
            keys = ApiKeysState(
                geminiKeys = loadGeminiKeys(prefs.getString("gemini_key", "") ?: ""),
                groqKey = prefs.getString("groq_key", "") ?: "",
                falKey = prefs.getString("fal_key", "") ?: "",
                ttsUrl = prefs.getString("tts_url", "https://recapflow-edge-tts.onrender.com")
                    ?: "https://recapflow-edge-tts.onrender.com",
                downloaderUrl = prefs.getString("dl_url", "https://recapflow-ytdlp.onrender.com")
                    ?: "https://recapflow-ytdlp.onrender.com"
            ),
            history = loadHistory(prefs.getString("project_history", "[]") ?: "[]")
        )
    )
    val uiState: StateFlow<StudioUiState> = _uiState.asStateFlow()

    init {
        refreshResumableJobs()
    }

    fun refreshResumableJobs() {
        viewModelScope.launch(Dispatchers.IO) {
            val found = JobCacheManager.listResumableJobs(getApplication())
            _uiState.update { it.copy(resumableJobs = found) }
        }
    }

    fun resumeJob(jobId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val appCtx = getApplication<Application>()
            val dirs = JobCacheManager.getJobDirs(appCtx, jobId)
            JobCacheManager.cleanStaleTempFiles(dirs.persistentRoot)
            JobCacheManager.cleanStaleTempFiles(dirs.disposableRoot)
            val manifest = JobCacheManager.loadManifest(dirs.manifestFile) ?: run {
                _uiState.update { it.copy(statusLog = "Resume Error: Job manifest not found or corrupted") }
                refreshResumableJobs()
                return@launch
            }
            val uriStr = manifest.sourceUriString
            if (!JobCacheManager.hasReadableUriPermission(appCtx, uriStr)) {
                _uiState.update {
                    it.copy(
                        pendingRelinkJobId = jobId,
                        statusLog = "Video permission expired after Force Stop. Please re-select the exact source video to verify SHA-256 and resume."
                    )
                }
                return@launch
            }
            val verifiedUri = Uri.parse(uriStr!!)
            val currentSource = try {
                JobCacheManager.computeUriSha256(appCtx, verifiedUri)
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        pendingRelinkJobId = jobId,
                        statusLog = "Source video unreadable — re-select exact file to verify SHA-256: ${e.message}"
                    )
                }
                return@launch
            }
            if (currentSource.sha256 != manifest.sourceSha256 || currentSource.byteLength != manifest.sourceByteLength) {
                _uiState.update {
                    it.copy(
                        pendingRelinkJobId = jobId,
                        statusLog = "Resume blocked: source video SHA-256 mismatch. Re-select the exact original video."
                    )
                }
                return@launch
            }
            restoreManifestIntoStudio(appCtx, dirs, manifest, verifiedUri)
        }
    }

    fun relinkAndResumeJob(jobId: String, newUri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val appCtx = getApplication<Application>()
            val dirs = JobCacheManager.getJobDirs(appCtx, jobId)
            val manifest = JobCacheManager.loadManifest(dirs.manifestFile) ?: run {
                _uiState.update { it.copy(pendingRelinkJobId = null, statusLog = "Resume Error: Job manifest missing") }
                return@launch
            }
            _uiState.update { it.copy(isBusy = true, statusLog = "Verifying full source SHA-256 before resume...") }
            val candidate = try {
                JobCacheManager.computeUriSha256(appCtx, newUri)
            } catch (e: Exception) {
                _uiState.update { it.copy(isBusy = false, statusLog = "Cannot read selected video: ${e.message}") }
                return@launch
            }
            if (candidate.sha256 != manifest.sourceSha256 || candidate.byteLength != manifest.sourceByteLength) {
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        statusLog = "Resume refused: selected video SHA-256 does NOT match original job (even if filename matches)."
                    )
                }
                return@launch
            }
            val updatedManifest = manifest.copy(sourceUriString = newUri.toString())
            JobCacheManager.saveManifestAtomic(dirs.manifestFile, updatedManifest)
            restoreManifestIntoStudio(appCtx, dirs, updatedManifest, newUri)
        }
    }

    private fun restoreManifestIntoStudio(
        appCtx: Application,
        dirs: JobCacheManager.JobDirs,
        manifest: JobManifest,
        verifiedUri: Uri
    ) {
        val loadedSegments = JobCacheManager.loadActiveSegmentsSnapshot(dirs, manifest)
            ?: emptyList()
        val lockedEngine = manifest.lockedProvider
        val lockedVoiceId = manifest.lockedVoiceId
        val lockedBakedSpeed = manifest.lockedBakedSpeed
        val restoredVoice = lockedVoiceId?.let { vid -> EdgeVoice.values().firstOrNull { it.id == vid } }

        // Verify every cached TTS clip with full streaming SHA-256 before restoring audioPath
        val verifiedSegments = loadedSegments.map { seg ->
            if (seg.burmeseText.isBlank() || lockedEngine == null || lockedVoiceId == null || lockedBakedSpeed == null) {
                seg.copy(audioPath = null)
            } else {
                val ext = if (lockedEngine == AudioEngineOption.GEMINI_ONLY) "wav" else "mp3"
                val key = JobCacheManager.ttsClipKey(
                    sourceText = seg.originalText,
                    burmeseText = seg.burmeseText,
                    mode = manifest.mode,
                    lockedProvider = lockedEngine,
                    voiceId = lockedVoiceId,
                    bakedSpeed = lockedBakedSpeed,
                    ttsSettingsVersion = manifest.ttsSettingsVersion,
                    outputFormat = ext
                )
                val meta = manifest.ttsClips[key]
                val clipFile = File(dirs.ttsCacheDir, "${key}.$ext")
                if (meta != null && JobCacheManager.verifyAudioArtifact(clipFile, meta)) {
                    seg.copy(audioPath = clipFile.absolutePath)
                } else {
                    seg.copy(audioPath = null)
                }
            }
        }
        val readyCount = verifiedSegments.count { it.audioPath != null }
        val totalCount = verifiedSegments.count { it.burmeseText.isNotBlank() }

        _uiState.update { st ->
            st.copy(
                isBusy = false,
                pendingRelinkJobId = null,
                activeTab = AppTab.STUDIO,
                selectedVideoUri = verifiedUri,
                videoWidth = manifest.videoWidth.coerceAtLeast(1),
                videoHeight = manifest.videoHeight.coerceAtLeast(1),
                movieTitle = manifest.movieTitle,
                sourceSyncMap = manifest.sourceSyncMap,
                segments = verifiedSegments,
                ttsReadyCount = readyCount,
                selectedVoice = restoredVoice ?: st.selectedVoice,
                exportConfig = st.exportConfig.copy(
                    mode = manifest.mode,
                    audioEngine = lockedEngine ?: st.exportConfig.audioEngine,
                    voiceBakedSpeed = lockedBakedSpeed ?: st.exportConfig.voiceBakedSpeed
                ),
                statusLog = "Job restored (${manifest.mode.shortLabel} · ${manifest.jobStage.label} · $readyCount/$totalCount verified TTS clips)"
            )
        }
        refreshResumableJobs()
    }

    private fun loadGeminiKeys(raw: String): List<String> =
        raw.lines().map { it.trim() }.filter { it.isNotEmpty() }

    fun setTab(tab: AppTab) = _uiState.update { it.copy(activeTab = tab) }
    fun setQuickCreateSheet(show: Boolean) = _uiState.update { it.copy(showQuickCreateSheet = show) }

    fun openTool(mode: AppMode) {
        val keepOrig = mode == AppMode.VIDEO_TRANSLATE || mode == AppMode.SUBTITLE
        _uiState.update {
            it.copy(
                activeTab = AppTab.STUDIO,
                showQuickCreateSheet = false,
                exportConfig = it.exportConfig.copy(mode = mode, keepOriginalAudio = keepOrig)
            )
        }
    }

    fun setVideoUri(uri: Uri?) {
        if (uri == null) return
        val (w, h, _) = VideoExporter.probeVideoMeta(getApplication(), uri)
        _uiState.update {
            it.copy(
                selectedVideoUri = uri,
                videoWidth = w.coerceAtLeast(1),
                videoHeight = h.coerceAtLeast(1),
                exportedFile = null,
                exportConfig = it.exportConfig.copy(mirror = true),
                statusLog = "Video loaded (Auto Mirror ON) (${w}x${h}) — Step 1 နှိပ်နိုင်ပါပြီ"
            )
        }
    }

    fun setMovieTitle(t: String) = _uiState.update { it.copy(movieTitle = t) }
    fun setFont(font: MyanmarFont) = _uiState.update { it.copy(selectedFont = font, exportConfig = it.exportConfig.copy(font = font)) }
    fun setVoice(voice: EdgeVoice) = _uiState.update { it.copy(selectedVoice = voice) }
    fun setRecapLength(len: RecapLength) = _uiState.update { it.copy(recapLength = len) }
    fun setAspectRatio(ar: AspectRatioOption) = _uiState.update { it.copy(exportConfig = it.exportConfig.copy(aspectRatio = ar)) }
    fun setSubSize(sz: Float) = _uiState.update { it.copy(exportConfig = it.exportConfig.copy(fontSizeSp = sz)) }
    fun setSubColor(c: SubtitleColorOption) = _uiState.update { it.copy(exportConfig = it.exportConfig.copy(subtitleColor = c)) }
    fun setSubBg(bg: SubtitleBgOption) = _uiState.update { it.copy(exportConfig = it.exportConfig.copy(subtitleBg = bg)) }
    fun setSubPosY(y: Float) = _uiState.update { it.copy(exportConfig = it.exportConfig.copy(subPosYFrac = y.coerceIn(0.15f, 0.92f))) }
    fun setCropZoom(z: Float) = _uiState.update { it.copy(exportConfig = it.exportConfig.copy(cropZoom = z)) }
    fun setCropX(x: Float) = _uiState.update { it.copy(exportConfig = it.exportConfig.copy(cropX = x)) }
    fun setCropY(y: Float) = _uiState.update { it.copy(exportConfig = it.exportConfig.copy(cropY = y)) }
    fun resetCrop() = _uiState.update { it.copy(exportConfig = it.exportConfig.copy(cropZoom = 1f, cropX = 0f, cropY = 0f)) }

    fun setOriginalVolume(v: Float) = _uiState.update {
        it.copy(exportConfig = it.exportConfig.copy(originalVolume = v, keepOriginalAudio = v > 0.01f))
    }
    fun toggleCoverOldSub(enabled: Boolean) = _uiState.update { it.copy(exportConfig = it.exportConfig.copy(coverOldSub = enabled)) }
    fun toggleMirror(enabled: Boolean) = _uiState.update { it.copy(exportConfig = it.exportConfig.copy(mirror = enabled)) }
    fun toggleVisualRemixShield(enabled: Boolean) = _uiState.update { it.copy(exportConfig = it.exportConfig.copy(visualRemixShield = enabled)) }
    fun setVoiceSpeed(speed: Float) = _uiState.update { it.copy(exportConfig = it.exportConfig.copy(voiceSpeed = speed)) }

    fun addBlurBox() = _uiState.update {
        val nextId = (it.exportConfig.blurBoxes.maxOfOrNull { b -> b.id } ?: 0) + 1
        val offset = ((it.exportConfig.blurBoxes.size % 4) * 0.05f)
        it.copy(exportConfig = it.exportConfig.copy(blurBoxes = it.exportConfig.blurBoxes + BlurBox(nextId, yFrac = 0.72f - offset)))
    }
    fun moveBlurBox(id: Int, dxFrac: Float, dyFrac: Float) = _uiState.update { st ->
        val updated = st.exportConfig.blurBoxes.map { b ->
            if (b.id == id) b.copy(
                xFrac = (b.xFrac + dxFrac).coerceIn(0f, 1f - b.wFrac),
                yFrac = (b.yFrac + dyFrac).coerceIn(0f, 1f - b.hFrac)
            ) else b
        }
        st.copy(exportConfig = st.exportConfig.copy(blurBoxes = updated))
    }
    fun resizeBlurBox(id: Int, dwFrac: Float, dhFrac: Float) = _uiState.update { st ->
        val updated = st.exportConfig.blurBoxes.map { b ->
            if (b.id == id) b.copy(
                wFrac = (b.wFrac + dwFrac).coerceIn(0.12f, 1f - b.xFrac),
                hFrac = (b.hFrac + dhFrac).coerceIn(0.06f, 1f - b.yFrac)
            ) else b
        }
        st.copy(exportConfig = st.exportConfig.copy(blurBoxes = updated))
    }
    fun removeBlurBox(id: Int) = _uiState.update { st ->
        st.copy(exportConfig = st.exportConfig.copy(blurBoxes = st.exportConfig.blurBoxes.filterNot { it.id == id }))
    }
    fun toggleAutoSubtitle(enabled: Boolean) = _uiState.update {
        it.copy(exportConfig = it.exportConfig.copy(autoSubtitle = enabled))
    }
    fun setAudioEngine(engine: AudioEngineOption) = _uiState.update {
        it.copy(exportConfig = it.exportConfig.copy(audioEngine = engine))
    }
    fun setLogoUri(uri: Uri?) = _uiState.update {
        it.copy(exportConfig = it.exportConfig.copy(logoUri = uri?.toString()))
    }
    fun clearLogo() = _uiState.update {
        it.copy(exportConfig = it.exportConfig.copy(logoUri = null))
    }
    fun moveLogo(dxFrac: Float, dyFrac: Float) = _uiState.update { st ->
        st.copy(exportConfig = st.exportConfig.copy(
            logoXFrac = (st.exportConfig.logoXFrac + dxFrac).coerceIn(0.02f, 1f - st.exportConfig.logoSizeFrac),
            logoYFrac = (st.exportConfig.logoYFrac + dyFrac).coerceIn(0.02f, 0.88f)
        ))
    }
    fun resizeLogo(dwFrac: Float) = _uiState.update { st ->
        val newSz = (st.exportConfig.logoSizeFrac + dwFrac).coerceIn(0.08f, 0.45f)
        st.copy(exportConfig = st.exportConfig.copy(logoSizeFrac = newSz))
    }
    fun moveSubtitle(dxFrac: Float, dyFrac: Float) = _uiState.update { st ->
        st.copy(exportConfig = st.exportConfig.copy(
            subPosXFrac = (st.exportConfig.subPosXFrac + dxFrac).coerceIn(0.15f, 0.85f),
            subPosYFrac = (st.exportConfig.subPosYFrac + dyFrac).coerceIn(0.12f, 0.92f)
        ))
    }
    fun resizeSubtitle(dwFrac: Float, dhFrac: Float) = _uiState.update { st ->
        val newW = (st.exportConfig.subBoxWFrac + dwFrac).coerceIn(0.32f, 0.96f)
        val newSize = (st.exportConfig.fontSizeSp + (dhFrac * 45f) + (dwFrac * 18f)).coerceIn(12f, 36f)
        st.copy(exportConfig = st.exportConfig.copy(subBoxWFrac = newW, fontSizeSp = newSize))
    }
    fun applyCropTransform(zoomFactor: Float, panXFrac: Float, panYFrac: Float) = _uiState.update { st ->
        val newZoom = (st.exportConfig.cropZoom * zoomFactor).coerceIn(1.0f, 2.5f)
        val newX = (st.exportConfig.cropX + panXFrac).coerceIn(-0.4f, 0.4f)
        val newY = (st.exportConfig.cropY + panYFrac).coerceIn(-0.4f, 0.4f)
        st.copy(exportConfig = st.exportConfig.copy(cropZoom = newZoom, cropX = newX, cropY = newY))
    }
    fun clearBlurBoxes() = _uiState.update { it.copy(exportConfig = it.exportConfig.copy(blurBoxes = emptyList())) }

    fun addScene() = _uiState.update {
        val lastEnd = it.segments.lastOrNull()?.endMs ?: 0L
        val next = SubtitleSegment(it.segments.size, lastEnd, lastEnd + 5000L, "Custom Scene", "")
        it.copy(segments = it.segments + next)
    }
    fun updateSceneBurmese(index: Int, text: String) = _uiState.update {
        val updated = it.segments.mapIndexed { i, seg -> if (i == index) seg.copy(burmeseText = text) else seg }
        it.copy(segments = updated)
    }
    fun deleteScene(index: Int) = _uiState.update {
        val updated = it.segments.filterIndexed { i, _ -> i != index }.mapIndexed { i, seg -> seg.copy(index = i) }
        it.copy(segments = updated)
    }

    // Separate Key Management (+ Add, Delete, Update, Test)
    fun addGeminiKey(newKey: String) {
        val clean = newKey.trim()
        if (clean.isBlank()) return
        val updated = (_uiState.value.keys.geminiKeys + clean).distinct()
        prefs.edit().putString("gemini_key", updated.joinToString("\n")).apply()
        _uiState.update { it.copy(keys = it.keys.copy(geminiKeys = updated), geminiTestResult = "Added Key (${updated.size} total)") }
    }

    fun removeGeminiKey(index: Int) {
        val updated = _uiState.value.keys.geminiKeys.filterIndexed { i, _ -> i != index }
        prefs.edit().putString("gemini_key", updated.joinToString("\n")).apply()
        _uiState.update { it.copy(keys = it.keys.copy(geminiKeys = updated)) }
    }

    fun testAllGeminiKeys() {
        val keys = _uiState.value.keys.geminiKeys
        if (keys.isEmpty()) {
            _uiState.update { it.copy(geminiTestResult = "Key မရှိသေးပါ") }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(geminiTestResult = "Testing ${keys.size} keys...") }
            val lines = keys.mapIndexed { idx, k ->
                val res = ApiClient.testGeminiKey(k)
                "Key ${idx + 1} (••${k.takeLast(4)}): $res"
            }
            _uiState.update { it.copy(geminiTestResult = lines.joinToString("\n")) }
        }
    }

    fun saveGroqKey(key: String) {
        val clean = key.trim()
        prefs.edit().putString("groq_key", clean).apply()
        _uiState.update { it.copy(keys = it.keys.copy(groqKey = clean), groqTestResult = "Groq Key Saved!") }
    }

    fun testGroqKey() {
        val k = _uiState.value.keys.groqKey
        if (k.isBlank()) { _uiState.update { it.copy(groqTestResult = "Groq Key ထည့်ပါ") }; return }
        viewModelScope.launch {
            _uiState.update { it.copy(groqTestResult = "Testing Groq...") }
            val res = ApiClient.testGroqKey(k)
            _uiState.update { it.copy(groqTestResult = res) }
        }
    }

    fun saveFalKey(key: String) {
        val clean = key.trim()
        prefs.edit().putString("fal_key", clean).apply()
        _uiState.update { it.copy(keys = it.keys.copy(falKey = clean), statusLog = "FAL Key Saved!") }
    }

    fun saveServerUrls(tts: String, dl: String) {
        prefs.edit().putString("tts_url", tts.trim()).putString("dl_url", dl.trim()).apply()
        _uiState.update { it.copy(keys = it.keys.copy(ttsUrl = tts.trim(), downloaderUrl = dl.trim()), serverTestResult = "Server URLs Saved!") }
    }

    fun testServers() {
        val k = _uiState.value.keys
        viewModelScope.launch {
            _uiState.update { it.copy(serverTestResult = "Checking servers...") }
            val ttsRes = try { ApiClient.testServerHealth(k.ttsUrl) } catch (e: Exception) { e.message ?: "Offline" }
            val dlRes = try { ApiClient.testServerHealth(k.downloaderUrl) } catch (e: Exception) { e.message ?: "Offline" }
            _uiState.update { it.copy(serverTestResult = "TTS: $ttsRes | DL: $dlRes") }
        }
    }

    fun runWhisperTranscribe() {
        val state = _uiState.value
        val uri = state.selectedVideoUri ?: run {
            _uiState.update { it.copy(statusLog = "အရင်ဆုံး Video File ရွေးပေးပါ bro") }
            return
        }
        if (state.keys.groqKey.isBlank()) {
            _uiState.update { it.copy(activeTab = AppTab.KEYS, statusLog = "Keys tab မှာ Groq API Key ထည့်ပေးပါ bro") }
            return
        }
        viewModelScope.launch(Dispatchers.Default) {
            try {
                val appCtx = getApplication<Application>()
                _uiState.update { it.copy(isBusy = true, statusLog = "Source SHA-256 & Storage preflight စစ်နေပါတယ်...") }
                val sourceId = JobCacheManager.computeUriSha256(appCtx, uri)
                val syncProbe = AudioExtractor.probeTrackSyncMap(appCtx, uri)
                val plannedProvider = when (state.exportConfig.audioEngine) {
                    AudioEngineOption.EDGE_ONLY -> AudioEngineOption.EDGE_ONLY
                    AudioEngineOption.GEMINI_ONLY -> AudioEngineOption.GEMINI_ONLY
                    AudioEngineOption.AUTO -> if (state.selectedVoice.isGemini) AudioEngineOption.GEMINI_ONLY else AudioEngineOption.EDGE_ONLY
                }
                val preflight = JobCacheManager.checkStoragePreflight(
                    context = appCtx,
                    durationUs = syncProbe.videoDurationUs,
                    lockedOrPlannedProvider = plannedProvider,
                    includeBackgroundAudio = state.exportConfig.keepOriginalAudio && state.exportConfig.originalVolume > 0.01f,
                    includeTempMp4 = true
                )
                if (!preflight.passed) throw IllegalStateException(preflight.summary)

                val jobId = JobCacheManager.buildJobId(sourceId.sha256, state.exportConfig.mode)
                val dirs = JobCacheManager.getJobDirs(appCtx, jobId)
                JobCacheManager.cleanStaleTempFiles(dirs.persistentRoot)
                JobCacheManager.cleanStaleTempFiles(dirs.disposableRoot)
                var manifest = JobCacheManager.loadManifest(dirs.manifestFile)
                    ?.takeIf {
                        it.sourceSha256 == sourceId.sha256 &&
                            it.sourceByteLength == sourceId.byteLength &&
                            it.mode == state.exportConfig.mode
                    }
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
                        sourceSyncMap = syncProbe,
                        jobStage = JobStage.CREATED
                    )
                JobCacheManager.saveManifestAtomic(dirs.manifestFile, manifest)

                _uiState.update { it.copy(statusLog = "Audio extract & <18MB WAV chunk ခွဲနေပါတယ်...") }
                val extractStartMs = System.currentTimeMillis()
                val (chunks, syncMap) = AudioExtractor.extractWavChunksWithSyncMap(appCtx, uri, dirs.whisperWavDir)
                val extractMs = System.currentTimeMillis() - extractStartMs
                if (chunks.isEmpty()) throw IllegalStateException("Audio track မတွေ့ပါ")

                _uiState.update { it.copy(statusLog = "Groq Whisper (${chunks.size} chunks) စာသားဖော်နေပါတယ်...") }
                val whisperStartMs = System.currentTimeMillis()
                val raw = mutableListOf<SubtitleSegment>()
                var wHits = 0
                var wMisses = 0
                val chunkMetaMap = manifest.whisperChunks.toMutableMap()
                for ((cIdx, c) in chunks.withIndex()) {
                    val key = JobCacheManager.whisperChunkKey(sourceId.sha256, cIdx, c.startMs, c.durationMs)
                    val cachedMeta = chunkMetaMap[key]
                    val cachedFile = File(dirs.whisperJsonDir, "chunk_$cIdx.json")
                    if (cachedMeta != null && JobCacheManager.verifyJsonArtifact(cachedFile, cachedMeta)) {
                        raw += JobCacheManager.deserializeSegments(cachedFile.readText(Charsets.UTF_8))
                        wHits++
                    } else {
                        val segs = ApiClient.transcribeGroqWhisper(c.file, state.keys.groqKey, c.startMs)
                        val json = JobCacheManager.serializeSegments(segs)
                        JobCacheManager.atomicWriteText(cachedFile, json)
                        val sha = JobCacheManager.computeFileSha256(cachedFile)
                        chunkMetaMap[key] = CachedArtifactMeta(
                            key = key,
                            relativePath = "whisper_chunks/${cachedFile.name}",
                            byteSize = cachedFile.length(),
                            durationMs = c.durationMs,
                            sha256 = sha
                        )
                        manifest = manifest.copy(
                            whisperChunks = chunkMetaMap.toMap(),
                            metrics = manifest.metrics.copy(
                                extractMs = extractMs,
                                whisperMs = System.currentTimeMillis() - whisperStartMs,
                                whisperCacheHits = wHits,
                                whisperCacheMisses = wMisses + 1
                            )
                        )
                        JobCacheManager.saveManifestAtomic(dirs.manifestFile, manifest)
                        raw += segs
                        wMisses++
                    }
                }
                val whisperMs = System.currentTimeMillis() - whisperStartMs
                manifest = manifest.copy(
                    whisperChunks = chunkMetaMap.toMap(),
                    metrics = manifest.metrics.copy(
                        extractMs = extractMs,
                        whisperMs = whisperMs,
                        whisperCacheHits = wHits,
                        whisperCacheMisses = wMisses
                    )
                )
                JobCacheManager.saveManifestAtomic(dirs.manifestFile, manifest)
                val reindexed = raw.mapIndexed { idx, s -> s.copy(index = idx) }
                val snapMeta = JobCacheManager.saveActiveSegmentsSnapshot(dirs, reindexed)
                manifest = manifest.copy(
                    sourceUriString = uri.toString(),
                    movieTitle = state.movieTitle,
                    videoWidth = state.videoWidth,
                    videoHeight = state.videoHeight,
                    sourceSyncMap = syncMap,
                    jobStage = JobStage.WHISPER_DONE,
                    segmentsSnapshotMeta = snapMeta,
                    totalTtsCount = reindexed.size
                )
                JobCacheManager.saveManifestAtomic(dirs.manifestFile, manifest)
                refreshResumableJobs()
                _uiState.update { it.copy(isBusy = false, segments = reindexed, sourceSyncMap = syncMap, statusLog = "Whisper ပြီးပါပြီ (${reindexed.size} scenes, hit=$wHits/miss=$wMisses, lead=${syncMap.audioLeadOffsetUs/1000}ms)! AI Script နှိပ်ပါ") }
            } catch (e: Exception) {
                _uiState.update { it.copy(isBusy = false, statusLog = "Whisper Error: ${e.message}") }
            }
        }
    }

    fun runAiScript() {
        val state = _uiState.value
        if (state.keys.geminiKeys.isEmpty()) {
            _uiState.update { it.copy(activeTab = AppTab.KEYS, statusLog = "Keys tab မှာ Gemini API Key ထည့်ပေးပါ bro") }
            return
        }
        viewModelScope.launch(Dispatchers.Default) {
            val appCtx = getApplication<Application>()
            RecapFlowService.start(appCtx, "RecapFlow MM · AI Script", "မြန်မာ ${state.exportConfig.mode.label} ရေးနေပါတယ်...")
            try {
                _uiState.update { it.copy(isBusy = true) }
                var baseSegments = state.segments
                if (baseSegments.isEmpty()) {
                    val uri = state.selectedVideoUri ?: throw IllegalStateException("Video File သို့မဟုတ် Scene များ အရင်ထည့်ပါ")
                    if (state.keys.groqKey.isBlank()) throw IllegalStateException("Groq Key ထည့်ပါ (သို့) + Scene နှိပ်ပါ")
                    _uiState.update { it.copy(statusLog = "Auto Whisper extract လုပ်နေပါတယ်...") }
                    RecapFlowService.update(appCtx, "RecapFlow MM · Whisper", "Audio extract & transcribe လုပ်နေပါတယ်...")
                    val workDir = File(appCtx.cacheDir, "recapflow_work").apply { mkdirs() }
                    val (chunks, syncMap) = AudioExtractor.extractWavChunksWithSyncMap(appCtx, uri, workDir)
                    _uiState.update { it.copy(sourceSyncMap = syncMap) }
                    val raw = mutableListOf<SubtitleSegment>()
                    for (c in chunks) raw += ApiClient.transcribeGroqWhisper(c.file, state.keys.groqKey, c.startMs)
                    baseSegments = raw.mapIndexed { idx, s -> s.copy(index = idx) }
                }
                val scriptStartMs = System.currentTimeMillis()
                val scriptUri = state.selectedVideoUri
                var scriptManifest: JobManifest? = null
                var scriptDirs: JobCacheManager.JobDirs? = null
                var scriptKey: String? = null
                var cachedMmSegments: List<SubtitleSegment>? = null
                if (scriptUri != null) {
                    val sourceId = JobCacheManager.computeUriSha256(appCtx, scriptUri)
                    val jobId = JobCacheManager.buildJobId(sourceId.sha256, state.exportConfig.mode)
                    val dirs = JobCacheManager.getJobDirs(appCtx, jobId)
                    JobCacheManager.cleanStaleTempFiles(dirs.persistentRoot)
                    scriptDirs = dirs
                    val existing = JobCacheManager.loadManifest(dirs.manifestFile)
                        ?.takeIf { it.sourceSha256 == sourceId.sha256 && it.sourceByteLength == sourceId.byteLength && it.mode == state.exportConfig.mode }
                        ?: JobManifest(
                            jobId = jobId,
                            sourceSha256 = sourceId.sha256,
                            sourceByteLength = sourceId.byteLength,
                            sourceDurationUs = state.sourceSyncMap?.videoDurationUs ?: 0L,
                            mode = state.exportConfig.mode
                        )
                    scriptManifest = existing
                    val key = JobCacheManager.scriptBatchKey(
                        sourceSha256 = sourceId.sha256,
                        mode = state.exportConfig.mode,
                        batchStartIdx = 0,
                        batchEndIdx = baseSegments.size,
                        originalTexts = baseSegments.map { it.originalText }
                    )
                    scriptKey = key
                    val meta = existing.scriptBatches[key]
                    val cachedFile = File(dirs.scriptJsonDir, "script_${key.take(16)}.json")
                    if (meta != null && JobCacheManager.verifyJsonArtifact(cachedFile, meta)) {
                        cachedMmSegments = JobCacheManager.deserializeSegments(cachedFile.readText(Charsets.UTF_8))
                    }
                }
                val mmSegments = if (cachedMmSegments != null) {
                    val m = scriptManifest!!
                    JobCacheManager.saveManifestAtomic(
                        scriptDirs!!.manifestFile,
                        m.copy(metrics = m.metrics.copy(scriptCacheHits = m.metrics.scriptCacheHits + 1))
                    )
                    cachedMmSegments
                } else {
                    _uiState.update { it.copy(statusLog = "Gemini AI (Parallel Fast Mode) မြန်မာ ${state.exportConfig.mode.label} ရေးနေပါတယ်...") }
                    val keyframes = if (scriptUri != null &&
                        (state.exportConfig.mode == AppMode.DUBBING ||
                            state.exportConfig.mode == AppMode.VIDEO_TRANSLATE ||
                            state.exportConfig.mode == AppMode.SUBTITLE)
                    ) {
                        _uiState.update { it.copy(statusLog = "ဇာတ်ကောင်အမျိုးအစား စစ်ရန် video frame နမူနာယူနေပါတယ်...") }
                        extractSampledKeyframesBase64(appCtx, scriptUri)
                    } else emptyList()
                    val generated = ApiClient.generateBurmeseScript(
                        segments = baseSegments,
                        mode = state.exportConfig.mode,
                        recapLength = state.recapLength,
                        prevContext = state.prevContext,
                        movieTitle = state.movieTitle,
                        geminiKeys = state.keys.geminiKeys,
                        keyframeBase64List = keyframes,
                        onProgress = { done, total ->
                            val msg = "မြန်မာ ${state.exportConfig.mode.label} ရေးနေပါတယ် ($done/$total batches)..."
                            _uiState.update { it.copy(statusLog = msg) }
                            RecapFlowService.update(appCtx, "RecapFlow MM · AI Script", msg)
                        }
                    )
                    if (scriptDirs != null && scriptManifest != null && scriptKey != null) {
                        val outFile = File(scriptDirs.scriptJsonDir, "script_${scriptKey.take(16)}.json")
                        JobCacheManager.atomicWriteText(outFile, JobCacheManager.serializeSegments(generated))
                        val sha = JobCacheManager.computeFileSha256(outFile)
                        val batches = scriptManifest.scriptBatches.toMutableMap()
                        batches[scriptKey] = CachedArtifactMeta(
                            key = scriptKey,
                            relativePath = "script_batches/${outFile.name}",
                            byteSize = outFile.length(),
                            sha256 = sha
                        )
                        val snapMeta = JobCacheManager.saveActiveSegmentsSnapshot(scriptDirs, generated)
                        JobCacheManager.saveManifestAtomic(
                            scriptDirs.manifestFile,
                            scriptManifest.copy(
                                sourceUriString = scriptUri?.toString() ?: scriptManifest.sourceUriString,
                                movieTitle = state.movieTitle.ifBlank { scriptManifest.movieTitle },
                                videoWidth = state.videoWidth,
                                videoHeight = state.videoHeight,
                                sourceSyncMap = state.sourceSyncMap ?: scriptManifest.sourceSyncMap,
                                jobStage = JobStage.SCRIPT_DONE,
                                segmentsSnapshotMeta = snapMeta,
                                totalTtsCount = generated.count { it.burmeseText.isNotBlank() },
                                scriptBatches = batches.toMap(),
                                metrics = scriptManifest.metrics.copy(
                                    translationMs = System.currentTimeMillis() - scriptStartMs,
                                    scriptCacheMisses = scriptManifest.metrics.scriptCacheMisses + 1
                                )
                            )
                        )
                        refreshResumableJobs()
                    }
                    generated
                }
                val nCnt = mmSegments.count { it.role == SegmentRole.NARRATOR }
                val dCnt = mmSegments.count { it.role == SegmentRole.CHARACTER_DIALOGUE }
                val uCnt = mmSegments.count { it.role == SegmentRole.UNCERTAIN }
                val roleInfo = if (state.exportConfig.mode == AppMode.DUBBING || state.exportConfig.mode == AppMode.VIDEO_TRANSLATE) {
                    " [N=$nCnt, D=$dCnt, ?=$uCnt]"
                } else ""
                _uiState.update { it.copy(isBusy = false, segments = mmSegments, statusLog = "မြန်မာ Script ရပါပြီ (${mmSegments.size} scenes$roleInfo)! စစ်ဆေးပြီး TTS နှိပ်ပါ") }
            } catch (e: Exception) {
                _uiState.update { it.copy(isBusy = false, statusLog = "AI Script Error: ${e.message}") }
            } finally {
                RecapFlowService.stop(appCtx)
            }
        }
    }

    fun previewVoice() {
        val state = _uiState.value
        val sample = state.segments.firstOrNull { it.burmeseText.isNotBlank() }?.burmeseText
            ?: "မင်္ဂလာပါ bro — RecapFlow MM မြန်မာအသံ စမ်းသပ်နေပါတယ်"
        viewModelScope.launch {
            try {
                _uiState.update { it.copy(statusLog = "Voice preview ဖွင့်နေပါတယ်...") }
                val ext = if (state.selectedVoice.isGemini || state.exportConfig.audioEngine == AudioEngineOption.GEMINI_ONLY) "wav" else "mp3"
                val previewFile = File(getApplication<Application>().cacheDir, "voice_preview.$ext")
                ApiClient.synthesizeVoice(sample, state.selectedVoice, state.exportConfig.voiceSpeed, state.keys.ttsUrl, state.keys.geminiKeys, state.exportConfig.audioEngine, previewFile)
                mediaPlayer?.release()
                mediaPlayer = MediaPlayer().apply {
                    setDataSource(previewFile.absolutePath)
                    prepare()
                    start()
                }
                _uiState.update { it.copy(statusLog = "Voice preview ဖွင့်နေပါပြီ!") }
            } catch (e: Exception) {
                _uiState.update { it.copy(statusLog = "Preview Error: ${e.message}") }
            }
        }
    }

    fun runGenerateTts() {
        val state = _uiState.value
        val valid = state.segments.filter { it.burmeseText.isNotBlank() }
        if (valid.isEmpty()) {
            _uiState.update { it.copy(statusLog = "အရင်ဆုံး မြန်မာ Script ထုတ်ပေးပါ bro") }
            return
        }
        viewModelScope.launch(Dispatchers.Default) {
            val appCtx = getApplication<Application>()
            RecapFlowService.start(appCtx, "RecapFlow MM · TTS", "TTS အသံထုတ်နေပါတယ် (0/${state.segments.size})...")
            try {
                _uiState.update { it.copy(isBusy = true, ttsReadyCount = 0) }
                val ttsStartMs = System.currentTimeMillis()
                val sourceUri = state.selectedVideoUri
                val sourceId = if (sourceUri != null) {
                    JobCacheManager.computeUriSha256(appCtx, sourceUri)
                } else {
                    val synthetic = state.segments.joinToString("") { "${it.startMs}:${it.endMs}:${it.originalText}" }
                    JobCacheManager.SourceIdentity(JobCacheManager.sha256Hex(synthetic), synthetic.toByteArray(Charsets.UTF_8).size.toLong())
                }
                val jobId = JobCacheManager.buildJobId(sourceId.sha256, state.exportConfig.mode)
                val dirs = JobCacheManager.getJobDirs(appCtx, jobId)
                JobCacheManager.cleanStaleTempFiles(dirs.persistentRoot)
                JobCacheManager.cleanStaleTempFiles(dirs.disposableRoot)

                var manifest = JobCacheManager.loadManifest(dirs.manifestFile)
                    ?.takeIf {
                        it.sourceSha256 == sourceId.sha256 &&
                            it.sourceByteLength == sourceId.byteLength &&
                            it.mode == state.exportConfig.mode
                    }
                    ?: JobManifest(
                        jobId = jobId,
                        sourceSha256 = sourceId.sha256,
                        sourceByteLength = sourceId.byteLength,
                        sourceDurationUs = state.sourceSyncMap?.videoDurationUs ?: 0L,
                        mode = state.exportConfig.mode
                    )

                // ATOMIC PRE-TTS PROVIDER & VOICE LOCK:
                // Persist lockedProvider + lockedVoiceId + lockedBakedSpeed BEFORE the first TTS call.
                // On resume, strictly honor the persisted lock — NEVER silently switch providers or voices.
                val requestedEngine = state.exportConfig.audioEngine
                val lockedEngine: AudioEngineOption = manifest.lockedProvider ?: when (requestedEngine) {
                    AudioEngineOption.EDGE_ONLY -> AudioEngineOption.EDGE_ONLY
                    AudioEngineOption.GEMINI_ONLY -> AudioEngineOption.GEMINI_ONLY
                    AudioEngineOption.AUTO -> if (state.selectedVoice.isGemini) AudioEngineOption.GEMINI_ONLY else AudioEngineOption.EDGE_ONLY
                }
                val lockedVoiceId: String = manifest.lockedVoiceId ?: state.selectedVoice.id
                val lockedVoice: EdgeVoice = EdgeVoice.values().firstOrNull { it.id == lockedVoiceId } ?: state.selectedVoice
                val lockedBakedSpeed: Float = manifest.lockedBakedSpeed ?: state.exportConfig.voiceBakedSpeed

                val preflight = JobCacheManager.checkStoragePreflight(
                    context = appCtx,
                    durationUs = (state.sourceSyncMap?.videoDurationUs ?: 0L).coerceAtLeast(60_000_000L),
                    lockedOrPlannedProvider = lockedEngine,
                    includeBackgroundAudio = state.exportConfig.keepOriginalAudio && state.exportConfig.originalVolume > 0.01f,
                    includeTempMp4 = true
                )
                if (!preflight.passed) throw IllegalStateException(preflight.summary)

                if (manifest.lockedProvider == null || manifest.lockedVoiceId == null || manifest.lockedBakedSpeed == null) {
                    val snapMeta = JobCacheManager.saveActiveSegmentsSnapshot(dirs, state.segments)
                    manifest = manifest.copy(
                        sourceUriString = sourceUri?.toString() ?: manifest.sourceUriString,
                        movieTitle = state.movieTitle.ifBlank { manifest.movieTitle },
                        videoWidth = state.videoWidth,
                        videoHeight = state.videoHeight,
                        sourceSyncMap = state.sourceSyncMap ?: manifest.sourceSyncMap,
                        jobStage = JobStage.TTS_IN_PROGRESS,
                        segmentsSnapshotMeta = snapMeta,
                        totalTtsCount = state.segments.count { it.burmeseText.isNotBlank() },
                        lockedProvider = lockedEngine,
                        lockedVoiceId = lockedVoice.id,
                        lockedBakedSpeed = lockedBakedSpeed,
                        ttsSettingsVersion = TTS_SETTINGS_VERSION
                    )
                    JobCacheManager.saveManifestAtomic(dirs.manifestFile, manifest)
                    refreshResumableJobs()
                }

                val providerLabel = if (lockedEngine == AudioEngineOption.GEMINI_ONLY) "Gemini" else "Edge"
                val ext = if (lockedEngine == AudioEngineOption.GEMINI_ONLY) "wav" else "mp3"
                val clipMetaMap = manifest.ttsClips.toMutableMap()
                val updated = state.segments.toMutableList()
                var readyCount = 0
                var ttsHits = 0
                var ttsMisses = 0
                var ttsRetries = 0

                for (idx in updated.indices) {
                    val seg = updated[idx]
                    if (seg.burmeseText.isBlank()) continue
                    val msg = "TTS အသံထုတ်နေပါတယ် ($providerLabel · ${idx + 1}/${updated.size})..."
                    _uiState.update { it.copy(statusLog = msg) }
                    if (idx % 3 == 0 || idx == updated.lastIndex) {
                        RecapFlowService.update(appCtx, "RecapFlow MM · TTS", msg)
                    }
                    val clipKey = JobCacheManager.ttsClipKey(
                        sourceText = seg.originalText,
                        burmeseText = seg.burmeseText,
                        mode = state.exportConfig.mode,
                        lockedProvider = lockedEngine,
                        voiceId = lockedVoice.id,
                        bakedSpeed = lockedBakedSpeed,
                        ttsSettingsVersion = TTS_SETTINGS_VERSION,
                        outputFormat = ext
                    )
                    val out = File(dirs.ttsCacheDir, "${clipKey}.$ext")
                    val cachedMeta = clipMetaMap[clipKey]
                    if (cachedMeta != null && JobCacheManager.verifyAudioArtifact(out, cachedMeta)) {
                        updated[idx] = seg.copy(audioPath = out.absolutePath)
                        readyCount++
                        ttsHits++
                        if (readyCount % 5 == 0 || idx == updated.lastIndex) {
                            _uiState.update { it.copy(segments = updated.toList(), ttsReadyCount = readyCount) }
                        }
                        continue
                    }

                    val tmp = File(dirs.ttsCacheDir, "${clipKey}.$ext.tmp")
                    var lastSegErr: Exception? = null
                    var ok = false
                    for (attempt in 1..2) {
                        try {
                            ApiClient.synthesizeVoice(
                                seg.burmeseText, lockedVoice, lockedBakedSpeed,
                                state.keys.ttsUrl, state.keys.geminiKeys, lockedEngine, tmp
                            )
                            if (!tmp.exists() || tmp.length() < 200L) {
                                throw IllegalStateException("empty or corrupt audio (${tmp.length()} bytes)")
                            }
                            JobCacheManager.commitTempFile(tmp, out)
                            val sha = JobCacheManager.computeFileSha256(out)
                            clipMetaMap[clipKey] = CachedArtifactMeta(
                                key = clipKey,
                                relativePath = "tts_cache/${out.name}",
                                byteSize = out.length(),
                                durationMs = (seg.endMs - seg.startMs).coerceAtLeast(0L),
                                sha256 = sha
                            )
                            ttsMisses++
                            manifest = manifest.copy(
                                jobStage = JobStage.TTS_IN_PROGRESS,
                                completedTtsCount = readyCount + 1,
                                totalTtsCount = updated.count { it.burmeseText.isNotBlank() },
                                ttsClips = clipMetaMap.toMap(),
                                metrics = manifest.metrics.copy(
                                    ttsMs = System.currentTimeMillis() - ttsStartMs,
                                    ttsCacheHits = ttsHits,
                                    ttsCacheMisses = ttsMisses,
                                    ttsRetryCount = ttsRetries,
                                    ttsConcurrency = 1
                                )
                            )
                            JobCacheManager.saveManifestAtomic(dirs.manifestFile, manifest)
                            ok = true
                            break
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            try { tmp.delete() } catch (_: Exception) {}
                            throw e
                        } catch (e: Exception) {
                            lastSegErr = e
                            try { tmp.delete() } catch (_: Exception) {}
                            if (attempt == 1) {
                                ttsRetries++
                                kotlinx.coroutines.delay(500L)
                            }
                        }
                    }
                    if (!ok) {
                        // Pause cleanly preserving all completed persistent clips; NEVER switch providers/voices.
                        manifest = manifest.copy(
                            ttsClips = clipMetaMap.toMap(),
                            metrics = manifest.metrics.copy(
                                ttsMs = System.currentTimeMillis() - ttsStartMs,
                                ttsCacheHits = ttsHits,
                                ttsCacheMisses = ttsMisses,
                                ttsRetryCount = ttsRetries,
                                ttsConcurrency = 1
                            )
                        )
                        JobCacheManager.saveManifestAtomic(dirs.manifestFile, manifest)
                        _uiState.update { it.copy(segments = updated.toList(), ttsReadyCount = readyCount) }
                        throw IllegalStateException("Paused at Scene ${idx + 1} ($providerLabel locked, $readyCount ready, resumable): ${lastSegErr?.message ?: "TTS failed"}")
                    }
                    updated[idx] = seg.copy(audioPath = out.absolutePath)
                    readyCount++
                    if (readyCount % 5 == 0 || idx == updated.lastIndex) {
                        _uiState.update { it.copy(segments = updated.toList(), ttsReadyCount = readyCount) }
                    }
                }
                // Targeted Pass 2 script fitting (max 2 rounds) ONLY for segments overflowing at MAX_WSOLA_SPEED = 1.18f.
                // Never alters fitting clips (cache hits preserved), never truncates PCM, never moves locked anchors.
                var tightenNote = ""
                if (state.keys.geminiKeys.isNotEmpty() &&
                    (state.exportConfig.mode == AppMode.DUBBING ||
                        state.exportConfig.mode == AppMode.VIDEO_TRANSLATE ||
                        state.exportConfig.mode == AppMode.TRANSLATE_RECAP)
                ) {
                    val glossaryForTighten = try {
                        if (state.exportConfig.mode == AppMode.DUBBING || state.exportConfig.mode == AppMode.VIDEO_TRANSLATE) {
                            ApiClient.extractRelationshipGlossary(updated, state.keys.geminiKeys, sourceUri?.let { extractSampledKeyframesBase64(appCtx, it) } ?: emptyList())
                        } else ""
                    } catch (_: Exception) { "" }

                    var fixedCount = 0
                    val maxSpeed = 1.18
                    for (round in 1..3) {
                        val reqs = mutableListOf<ApiClient.OverflowTightenRequest>()
                        for (i in updated.indices) {
                            val seg = updated[i]
                            val path = seg.audioPath ?: continue
                            if (seg.burmeseText.isBlank()) continue
                            val nextSeg = updated.getOrNull(i + 1)
                            val nextStart = nextSeg?.startMs ?: (seg.endMs + 2000L)
                            val availMs = (minOf(nextStart - 60L, seg.endMs + 80L) - seg.startMs).coerceAtLeast(200L)
                            val durMs = measureAudioDurationMs(File(path))
                            if (durMs > (availMs * maxSpeed).toLong()) {
                                val gapToNext = if (nextSeg != null) (nextSeg.startMs - seg.endMs) else Long.MAX_VALUE
                                val isSplitPair = nextSeg != null && nextSeg.role == seg.role && gapToNext in -50L..150L
                                val nextSlot = if (isSplitPair && nextSeg != null) {
                                    val nnStart = updated.getOrNull(i + 2)?.startMs ?: (nextSeg.endMs + 2000L)
                                    (minOf(nnStart - 60L, nextSeg.endMs + 80L) - nextSeg.startMs).coerceAtLeast(200L)
                                } else null
                                reqs.add(
                                    ApiClient.OverflowTightenRequest(
                                        index = seg.index,
                                        originalText = seg.originalText,
                                        currentBurmese = seg.burmeseText,
                                        availableSlotMs = availMs,
                                        actualTtsMs = durMs,
                                        nextIndex = if (isSplitPair) nextSeg?.index else null,
                                        nextOriginalText = if (isSplitPair) nextSeg?.originalText else null,
                                        nextCurrentBurmese = if (isSplitPair) nextSeg?.burmeseText else null,
                                        nextSlotMs = nextSlot
                                    )
                                )
                            }
                        }
                        if (reqs.isEmpty()) break
                        _uiState.update { it.copy(statusLog = "Auto-fitting ${reqs.size} overflowing line(s) (round $round/3)...") }
                        val rewrites = ApiClient.tightenOverflowingSegments(
                            requests = reqs,
                            mode = state.exportConfig.mode,
                            relationshipGlossary = glossaryForTighten,
                            geminiKeys = state.keys.geminiKeys
                        )
                        var changedThisRound = 0
                        for (i in updated.indices) {
                            val seg = updated[i]
                            val rw = rewrites[seg.index] ?: continue
                            val newText = rw.burmeseText?.takeIf { !rw.cannotFitWithoutLoss && it.isNotBlank() && it != seg.burmeseText } ?: continue
                            val newKey = JobCacheManager.ttsClipKey(
                                sourceText = seg.originalText,
                                burmeseText = newText,
                                mode = state.exportConfig.mode,
                                lockedProvider = lockedEngine,
                                voiceId = lockedVoice.id,
                                bakedSpeed = lockedBakedSpeed,
                                ttsSettingsVersion = TTS_SETTINGS_VERSION,
                                outputFormat = ext
                            )
                            val newOut = File(dirs.ttsCacheDir, "${newKey}.$ext")
                            val newTmp = File(dirs.ttsCacheDir, "${newKey}.$ext.tmp")
                            val cachedMeta = clipMetaMap[newKey]
                            if (cachedMeta != null && JobCacheManager.verifyAudioArtifact(newOut, cachedMeta)) {
                                updated[i] = seg.copy(burmeseText = newText, audioPath = newOut.absolutePath)
                                changedThisRound++
                                fixedCount++
                                continue
                            }
                            try {
                                ApiClient.synthesizeVoice(
                                    newText, lockedVoice, lockedBakedSpeed,
                                    state.keys.ttsUrl, state.keys.geminiKeys, lockedEngine, newTmp
                                )
                                if (newTmp.exists() && newTmp.length() >= 200L) {
                                    JobCacheManager.commitTempFile(newTmp, newOut)
                                    val sha = JobCacheManager.computeFileSha256(newOut)
                                    clipMetaMap[newKey] = CachedArtifactMeta(
                                        key = newKey,
                                        relativePath = "tts_cache/${newOut.name}",
                                        byteSize = newOut.length(),
                                        durationMs = (seg.endMs - seg.startMs).coerceAtLeast(0L),
                                        sha256 = sha
                                    )
                                    updated[i] = seg.copy(burmeseText = newText, audioPath = newOut.absolutePath)
                                    ttsMisses++
                                    changedThisRound++
                                    fixedCount++
                                    val snapMid = JobCacheManager.saveActiveSegmentsSnapshot(dirs, updated)
                                    manifest = manifest.copy(
                                        segmentsSnapshotMeta = snapMid,
                                        ttsClips = clipMetaMap.toMap()
                                    )
                                    JobCacheManager.saveManifestAtomic(dirs.manifestFile, manifest)
                                } else {
                                    try { newTmp.delete() } catch (_: Exception) {}
                                }
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                try { newTmp.delete() } catch (_: Exception) {}
                                throw e
                            } catch (_: Exception) {
                                try { newTmp.delete() } catch (_: Exception) {}
                            }
                        }
                        if (changedThisRound == 0) break
                    }
                    if (fixedCount > 0) {
                        tightenNote = " · tightened $fixedCount line(s)"
                    }
                }

                val finalTtsMs = System.currentTimeMillis() - ttsStartMs
                val finalSnap = JobCacheManager.saveActiveSegmentsSnapshot(dirs, updated)
                manifest = manifest.copy(
                    jobStage = JobStage.TTS_DONE,
                    segmentsSnapshotMeta = finalSnap,
                    completedTtsCount = readyCount,
                    totalTtsCount = updated.count { it.burmeseText.isNotBlank() },
                    ttsClips = clipMetaMap.toMap(),
                    metrics = manifest.metrics.copy(
                        ttsMs = finalTtsMs,
                        ttsCacheHits = ttsHits,
                        ttsCacheMisses = ttsMisses,
                        ttsRetryCount = ttsRetries,
                        ttsConcurrency = 1
                    )
                )
                JobCacheManager.saveManifestAtomic(dirs.manifestFile, manifest)
                refreshResumableJobs()
                _uiState.update { it.copy(isBusy = false, segments = updated.toList(), ttsReadyCount = readyCount, statusLog = "TTS အသံ $readyCount ဖိုင် အဆင်သင့်ဖြစ်ပါပြီ! ($providerLabel locked, hit=$ttsHits, miss=$ttsMisses$tightenNote) Export MP4 နှိပ်နိုင်ပါပြီ") }
            } catch (e: kotlinx.coroutines.CancellationException) {
                _uiState.update { it.copy(isBusy = false, statusLog = "TTS generation cancelled") }
            } catch (e: Exception) {
                _uiState.update { it.copy(isBusy = false, statusLog = "TTS Error: ${e.message}") }
            } finally {
                RecapFlowService.stop(appCtx)
            }
        }
    }

    fun runExportMp4() {
        val state = _uiState.value
        val uri = state.selectedVideoUri ?: run {
            _uiState.update { it.copy(statusLog = "Video File အရင်ရွေးပေးပါ bro") }
            return
        }
        viewModelScope.launch(Dispatchers.Default) {
            val appCtx = getApplication<Application>()
            RecapFlowService.start(appCtx, "RecapFlow MM · Export", "Timestamp sync + Media3 Export လုပ်နေပါတယ်...")
            try {
                _uiState.update { it.copy(isBusy = true, exportedFile = null, statusLog = "Timestamp sync + Media3 Export လုပ်နေပါတယ်...") }
                val workDir = File(appCtx.cacheDir, "recapflow_export").apply { mkdirs() }
                val bundle = VideoExporter.exportVideoWithReport(appCtx, uri, state.segments, state.exportConfig, workDir, state.sourceSyncMap)
                try {
                    val srcId = JobCacheManager.computeUriSha256(appCtx, uri)
                    val jId = JobCacheManager.buildJobId(srcId.sha256, state.exportConfig.mode)
                    val dirs = JobCacheManager.getJobDirs(appCtx, jId)
                    JobCacheManager.loadManifest(dirs.manifestFile)?.let { m ->
                        JobCacheManager.saveManifestAtomic(dirs.manifestFile, m.copy(jobStage = JobStage.EXPORTED))
                    }
                    refreshResumableJobs()
                } catch (_: Exception) {}
                saveHistoryItem(state.movieTitle.ifBlank { "RecapFlow Project" }, state.exportConfig.mode.shortLabel, state.segments.size, "Exported")
                val reportMsg = bundle.postReport.shortSummary()
                _uiState.update { it.copy(isBusy = false, exportedFile = bundle.outputFile, lastSyncReport = bundle.postReport, statusLog = "Export ပြီးပါပြီ! $reportMsg") }
            } catch (e: Exception) {
                _uiState.update { it.copy(isBusy = false, statusLog = "Export Error: ${e.message}") }
            } finally {
                RecapFlowService.stop(appCtx)
            }
        }
    }

    fun setStoryTopic(t: String) = _uiState.update { it.copy(storyTopic = t) }
    fun setStoryStyle(s: StoryStyle) = _uiState.update { it.copy(storyStyle = s) }

    fun runStoryStudio() {
        val state = _uiState.value
        if (state.storyTopic.isBlank()) return
        if (state.keys.geminiKeys.isEmpty()) {
            _uiState.update { it.copy(activeTab = AppTab.KEYS, statusLog = "Gemini Key အရင်ထည့်ပါ bro") }
            return
        }
        viewModelScope.launch(Dispatchers.Default) {
            try {
                _uiState.update { it.copy(isBusy = true, statusLog = "AI Story Studio Script ရေးနေပါတယ်...") }
                val segs = ApiClient.generateStoryScript(state.storyTopic, state.storyStyle, state.keys.geminiKeys)
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        segments = segs,
                        movieTitle = state.storyTopic,
                        activeTab = AppTab.STUDIO,
                        statusLog = "Story Script (${segs.size} scenes) Studio ထဲ ပို့ပြီးပါပြီ!"
                    )
                }
            } catch (e: Exception) {
                _uiState.update { it.copy(isBusy = false, statusLog = "Story Error: ${e.message}") }
            }
        }
    }

    fun setDownloadUrl(url: String) {
        val match = Regex("https?://[^\\s]+").find(url)
        _uiState.update { it.copy(downloadUrlInput = match?.value ?: url.trim()) }
    }

    fun fetchDownloadLinks() {
        val url = _uiState.value.downloadUrlInput.trim()
        if (url.isBlank()) return
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, statusLog = "yt-dlp server ချိတ်ဆက်နေပါတယ်...") }
            try {
                val info = ApiClient.fetchDownloaderInfo(url, _uiState.value.keys.downloaderUrl)
                val title = info.optString("title", "Video")
                val dlUrl = info.optString("url", info.optString("download_url", ""))
                _uiState.update { it.copy(isBusy = false, dlTitle = title, dlDirectUrl = dlUrl, statusLog = "Download link ရပါပြီ!") }
            } catch (e: Exception) {
                _uiState.update { it.copy(isBusy = false, statusLog = "Downloader Error: ${e.message}") }
            }
        }
    }

    fun sendDownloadedToStudio() {
        val url = _uiState.value.dlDirectUrl
        if (url.isBlank()) return
        viewModelScope.launch(Dispatchers.Default) {
            val appCtx = getApplication<Application>()
            RecapFlowService.start(appCtx, "RecapFlow MM · Download", "Video ကို Studio ထဲ Download ဆွဲနေပါတယ်...")
            try {
                _uiState.update { it.copy(isBusy = true, statusLog = "Video ကို Studio ထဲ Download ဆွဲနေပါတယ်...") }
                val out = File(appCtx.cacheDir, "dl_${System.currentTimeMillis()}.mp4")
                ApiClient.downloadFile(url, out)
                val uri = Uri.fromFile(out)
                val (w, h, _) = VideoExporter.probeVideoMeta(appCtx, uri)
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        selectedVideoUri = uri,
                        videoWidth = w,
                        videoHeight = h,
                        movieTitle = it.dlTitle,
                        activeTab = AppTab.STUDIO,
                        statusLog = "Video Studio ထဲ ရောက်ပါပြီ!"
                    )
                }
            } catch (e: Exception) {
                _uiState.update { it.copy(isBusy = false, statusLog = "Send Error: ${e.message}") }
            } finally {
                RecapFlowService.stop(appCtx)
            }
        }
    }

    private fun saveHistoryItem(title: String, mode: String, count: Int, status: String) {
        val time = SimpleDateFormat("MMM dd, yyyy", Locale.getDefault()).format(Date())
        val item = ProjectHistoryItem(System.currentTimeMillis(), title, mode, count, status, time)
        val updated = (listOf(item) + _uiState.value.history).take(20)
        val arr = JSONArray()
        updated.forEach {
            arr.put(JSONObject().apply {
                put("id", it.id); put("title", it.title); put("mode", it.mode)
                put("sceneCount", it.sceneCount); put("status", it.status); put("timestampLabel", it.timestampLabel)
            })
        }
        prefs.edit().putString("project_history", arr.toString()).apply()
        _uiState.update { it.copy(history = updated) }
    }

    fun clearHistory() {
        prefs.edit().putString("project_history", "[]").apply()
        _uiState.update { it.copy(history = emptyList()) }
    }

    private fun loadHistory(raw: String): List<ProjectHistoryItem> {
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                ProjectHistoryItem(
                    o.getLong("id"), o.getString("title"), o.getString("mode"),
                    o.getInt("sceneCount"), o.optString("status", "Completed"), o.getString("timestampLabel")
                )
            }
        } catch (_: Exception) { emptyList() }
    }

    /**
     * Extracts up to 4 lightweight JPEG keyframes (10%, 35%, 65%, 85%, max 512px wide, q=65)
     * so Gemini can visually identify character genders (e.g. teenage son vs daughter)
     * even when the Chinese transcript never explicitly says 儿子/女儿.
     */
    private fun extractSampledKeyframesBase64(context: Context, videoUri: Uri): List<String> {
        val mmr = android.media.MediaMetadataRetriever()
        val out = mutableListOf<String>()
        return try {
            mmr.setDataSource(context, videoUri)
            val durMs = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            if (durMs <= 0L) return emptyList()
            val fractions = listOf(0.10, 0.35, 0.65, 0.85)
            for (frac in fractions) {
                val timeUs = ((durMs * frac) * 1000.0).toLong().coerceAtLeast(0L)
                val rawBmp = try {
                    mmr.getFrameAtTime(timeUs, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                } catch (_: Exception) { null } ?: continue
                var scaled: android.graphics.Bitmap? = null
                try {
                    val maxW = 512
                    val target = if (rawBmp.width > maxW) {
                        val h = ((rawBmp.height.toLong() * maxW) / rawBmp.width.toLong()).toInt().coerceAtLeast(1)
                        android.graphics.Bitmap.createScaledBitmap(rawBmp, maxW, h, true).also { scaled = it }
                    } else rawBmp
                    val baos = java.io.ByteArrayOutputStream()
                    target.compress(android.graphics.Bitmap.CompressFormat.JPEG, 65, baos)
                    val bytes = baos.toByteArray()
                    if (bytes.isNotEmpty() && bytes.size < 250_000) {
                        out.add(android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
                    }
                } finally {
                    if (scaled != null && scaled !== rawBmp) try { scaled!!.recycle() } catch (_: Exception) {}
                    try { rawBmp.recycle() } catch (_: Exception) {}
                }
            }
            out
        } catch (_: Exception) {
            emptyList()
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }
    }

    private fun measureAudioDurationMs(file: File): Long {
        if (!file.exists() || file.length() < 200L) return 0L
        val mmr = android.media.MediaMetadataRetriever()
        return try {
            mmr.setDataSource(file.absolutePath)
            mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
            0L
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }
    }

    override fun onCleared() {
        super.onCleared()
        mediaPlayer?.release()
    }
}
