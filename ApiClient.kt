package com.recapflow.mm

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

object ApiClient {
    /** Groq whisper-large-v3 returns no reliable speaker diarization. */
    const val SPEAKER_DIARIZATION_AVAILABLE = false

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(55, TimeUnit.SECONDS)
        .build()

    private val fastClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .callTimeout(28, TimeUnit.SECONDS)
        .build()

    private val GEMINI_MODELS = listOf(
        "gemini-3.8-flash",
        "gemini-3.8-flash-lite",
        "gemini-3.5-flash",
        "gemini-3.5-flash-lite",
        "gemini-2.5-flash",
        "gemini-2.5-flash-lite",
        "gemini-2.0-flash"
    )

    private val GEMINI_TTS_MODELS = listOf(
        "gemini-2.5-flash-preview-tts",
        "gemini-2.5-pro-preview-tts"
    )

    private val MODEL_SUGGEST_REGEX = Regex("""models/(gemini-[a-zA-Z0-9.\-_]+)""")

    @Volatile
    private var discoveredModel: String? = null

    /**
     * Multimodal Gemini Flash call supporting lightweight JPEG keyframes (inline_data)
     * plus plain-text output (no forced application/json mime type) for character/gender grounding.
     */
    private suspend fun callGeminiMultimodalWithPool(
        prompt: String,
        jpegFramesBase64: List<String>,
        geminiKeys: List<String>
    ): String = withContext(Dispatchers.IO) {
        if (geminiKeys.isEmpty()) throw IllegalStateException("No Gemini API key configured")
        val parts = JSONArray().apply {
            put(JSONObject().put("text", prompt))
            for (b64 in jpegFramesBase64.take(4)) {
                if (b64.isNotBlank()) {
                    put(JSONObject().put("inline_data", JSONObject().apply {
                        put("mime_type", "image/jpeg")
                        put("data", b64)
                    }))
                }
            }
        }
        val payload = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.2)
            })
        }
        val modelsToTry = buildList {
            discoveredModel?.let { add(it) }
            addAll(GEMINI_MODELS)
        }.distinct().toMutableList()

        var lastErr = "Unknown Gemini multimodal error"
        var idx = 0
        while (idx < modelsToTry.size) {
            val model = modelsToTry[idx]
            var modelNotFound = false
            for (key in geminiKeys) {
                val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$key"
                val req = Request.Builder()
                    .url(url)
                    .post(payload.toString().toRequestBody("application/json".toMediaType()))
                    .build()
                try {
                    client.newCall(req).execute().use { resp ->
                        val raw = resp.body?.string() ?: ""
                        if (resp.isSuccessful) {
                            discoveredModel = model
                            val root = JSONObject(raw)
                            return@withContext root.getJSONArray("candidates")
                                .getJSONObject(0)
                                .getJSONObject("content")
                                .getJSONArray("parts")
                                .getJSONObject(0)
                                .getString("text")
                        }
                        lastErr = "Gemini ($model) ${resp.code}: $raw"
                        if (resp.code == 404) {
                            modelNotFound = true
                        } else if (resp.code != 429 && resp.code != 503) {
                            throw IllegalStateException(lastErr)
                        }
                    }
                } catch (e: java.io.IOException) {
                    lastErr = "Gemini ($model) network timeout: ${e.message}"
                }
                if (modelNotFound) break
            }
            idx++
        }
        throw IllegalStateException(lastErr)
    }

    private fun extractSuggestedModels(raw: String): List<String> {
        return MODEL_SUGGEST_REGEX.findAll(raw)
            .map { it.groupValues[1] }
            .filter { !it.contains("tts", ignoreCase = true) }
            .distinct()
            .toList()
    }

    private fun discoverFlashModels(geminiKeys: List<String>): List<String> {
        for (key in geminiKeys) {
            try {
                val req = Request.Builder()
                    .url("https://generativelanguage.googleapis.com/v1beta/models?key=$key")
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val bodyStr = resp.body?.string() ?: return@use
                    val json = JSONObject(bodyStr)
                    val models = json.optJSONArray("models") ?: return@use
                    val candidates = mutableListOf<String>()
                    for (i in 0 until models.length()) {
                        val m = models.getJSONObject(i)
                        val name = m.optString("name", "").removePrefix("models/")
                        val methods = m.optJSONArray("supportedGenerationMethods")?.toString() ?: ""
                        if (methods.contains("generateContent") &&
                            name.contains("flash", ignoreCase = true) &&
                            !name.contains("tts", ignoreCase = true) &&
                            !name.contains("image", ignoreCase = true) &&
                            !name.contains("audio", ignoreCase = true)
                        ) {
                            candidates.add(name)
                        }
                    }
                    if (candidates.isNotEmpty()) {
                        return candidates.sortedWith(
                            compareByDescending<String> {
                                Regex("""(\d+\.\d+)""").find(it)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
                            }.thenBy { it.contains("exp", ignoreCase = true) || it.contains("thinking", ignoreCase = true) }
                        )
                    }
                }
            } catch (_: Exception) {
            }
        }
        return emptyList()
    }

    suspend fun transcribeGroqWhisper(
        wavFile: File,
        groqKey: String,
        offsetMs: Long
    ): List<SubtitleSegment> = withContext(Dispatchers.IO) {
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", wavFile.name, wavFile.asRequestBody("audio/wav".toMediaType()))
            .addFormDataPart("model", "whisper-large-v3")
            .addFormDataPart("response_format", "verbose_json")
            .addFormDataPart("timestamp_granularities[]", "segment")
            .build()

        val req = Request.Builder()
            .url("https://api.groq.com/openai/v1/audio/transcriptions")
            .header("Authorization", "Bearer $groqKey")
            .post(body)
            .build()

        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: ""
            if (!resp.isSuccessful) throw IllegalStateException("Groq Whisper error ${resp.code}: $raw")
            val json = JSONObject(raw)
            val segmentsArr = json.optJSONArray("segments") ?: JSONArray()
            val list = mutableListOf<SubtitleSegment>()
            for (i in 0 until segmentsArr.length()) {
                val obj = segmentsArr.getJSONObject(i)
                val start = (obj.optDouble("start", 0.0) * 1000).toLong() + offsetMs
                val end = (obj.optDouble("end", 0.0) * 1000).toLong() + offsetMs
                val text = obj.optString("text", "").trim()
                if (text.isNotEmpty()) {
                    list.add(SubtitleSegment(i, start, maxOf(end, start + 500L), text, ""))
                }
            }
            list
        }
    }

    private fun callGeminiWithPool(
        prompt: String,
        geminiKeys: List<String>
    ): String {
        if (geminiKeys.isEmpty()) throw IllegalStateException("Gemini API Key မရှိသေးပါ")
        val payload = JSONObject().apply {
            put("contents", JSONArray().put(
                JSONObject().put("parts", JSONArray().put(
                    JSONObject().put("text", prompt)
                ))
            ))
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.45)
                put("responseMimeType", "application/json")
            })
        }

        val modelsToTry = buildList {
            discoveredModel?.let { add(it) }
            addAll(GEMINI_MODELS)
        }.distinct().toMutableList()

        var lastErr = "Unknown Gemini error"
        var triedDiscovery = false

        var idx = 0
        while (idx < modelsToTry.size) {
            val model = modelsToTry[idx]
            var modelNotFound = false
            for (key in geminiKeys) {
                val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$key"
                val req = Request.Builder()
                    .url(url)
                    .post(payload.toString().toRequestBody("application/json".toMediaType()))
                    .build()
                try {
                    client.newCall(req).execute().use { resp ->
                        val raw = resp.body?.string() ?: ""
                        if (resp.isSuccessful) {
                            discoveredModel = model
                            val root = JSONObject(raw)
                            return root.getJSONArray("candidates")
                                .getJSONObject(0)
                                .getJSONObject("content")
                                .getJSONArray("parts")
                                .getJSONObject(0)
                                .getString("text")
                        }
                        lastErr = "Gemini ($model) ${resp.code}: $raw"
                        if (resp.code == 404) {
                            modelNotFound = true
                            extractSuggestedModels(raw).forEach { suggested ->
                                if (suggested !in modelsToTry) {
                                    modelsToTry.add(idx + 1, suggested)
                                }
                            }
                        } else if (resp.code != 429 && resp.code != 503) {
                            throw IllegalStateException(lastErr)
                        }
                    }
                } catch (e: java.io.IOException) {
                    lastErr = "Gemini ($model) network timeout: ${e.message}"
                }
                if (modelNotFound) break
            }
            idx++
            if (idx == modelsToTry.size && modelNotFound && !triedDiscovery) {
                triedDiscovery = true
                discoverFlashModels(geminiKeys).forEach { found ->
                    if (found !in modelsToTry) {
                        modelsToTry.add(found)
                    }
                }
            }
        }
        throw IllegalStateException(lastErr)
    }

    suspend fun testGeminiKey(key: String): String = withContext(Dispatchers.IO) {
        val modelsReq = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models?key=$key")
            .get()
            .build()
        var bestModel: String? = null
        fastClient.newCall(modelsReq).execute().use { resp ->
            val raw = resp.body?.string() ?: ""
            if (!resp.isSuccessful) {
                return@withContext "ERR ${resp.code}: ${raw.take(80)}"
            }
            val models = JSONObject(raw).optJSONArray("models")
            val candidates = mutableListOf<String>()
            if (models != null) {
                for (i in 0 until models.length()) {
                    val m = models.getJSONObject(i)
                    val name = m.optString("name", "").removePrefix("models/")
                    val methods = m.optJSONArray("supportedGenerationMethods")?.toString() ?: ""
                    if (methods.contains("generateContent") &&
                        name.contains("flash", ignoreCase = true) &&
                        !name.contains("tts", ignoreCase = true) &&
                        !name.contains("image", ignoreCase = true) &&
                        !name.contains("audio", ignoreCase = true)
                    ) {
                        candidates.add(name)
                    }
                }
            }
            bestModel = candidates.sortedWith(
                compareByDescending<String> {
                    Regex("(\\d+\\.\\d+)").find(it)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
                }.thenBy { it.contains("exp", ignoreCase = true) || it.contains("thinking", ignoreCase = true) }
            ).firstOrNull() ?: GEMINI_MODELS.first()
        }
        val model = bestModel ?: return@withContext "OK (Key Valid)"
        discoveredModel = model
        val payload = JSONObject().apply {
            put("contents", JSONArray().put(
                JSONObject().put("parts", JSONArray().put(
                    JSONObject().put("text", "OK")
                ))
            ))
        }
        val pingReq = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$key")
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()
        return@withContext try {
            fastClient.newCall(pingReq).execute().use { resp ->
                if (resp.isSuccessful) "OK ($model)"
                else if (resp.code == 503 || resp.code == 429) "OK ($model · Busy ${resp.code})"
                else "OK ($model)"
            }
        } catch (_: Exception) {
            "OK ($model)"
        }
    }

    suspend fun testGroqKey(key: String): String = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("https://api.groq.com/openai/v1/models")
            .header("Authorization", "Bearer $key")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            if (resp.isSuccessful) "OK (Whisper Ready)" else "ERR ${resp.code}"
        }
    }

    suspend fun testServerHealth(baseUrl: String): String = withContext(Dispatchers.IO) {
        val clean = baseUrl.trimEnd('/')
        val req = Request.Builder().url("$clean/health").get().build()
        client.newCall(req).execute().use { resp ->
            if (resp.isSuccessful) "Online (200 OK)" else "Status ${resp.code}"
        }
    }

    private data class ScriptRoleEntry(
        val mm: String,
        val role: SegmentRole,
        val confidence: Float,
        val reason: String?
    )

    private fun parseScriptRoleMap(rawOut: String, mode: AppMode): Map<Int, ScriptRoleEntry> {
        val cleaned = rawOut.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val isRecapMode = mode == AppMode.RECAP || mode == AppMode.TRANSLATE_RECAP
        val map = mutableMapOf<Int, ScriptRoleEntry>()
        try {
            val outArr = JSONArray(cleaned)
            for (k in 0 until outArr.length()) {
                val item = outArr.getJSONObject(k)
                val idx = item.optInt("i", -1)
                if (idx < 0) continue
                val text = BurmeseSanitizer.clean(item.optString("mm", "").trim().trim('"'))
                if (isRecapMode) {
                    map[idx] = ScriptRoleEntry(text, SegmentRole.NARRATOR, 1.0f, "recap_mode")
                    continue
                }
                val rawRole = item.optString("role", "").trim().uppercase()
                val rawConf = item.optDouble("conf", Double.NaN)
                val conf = if (rawConf.isNaN()) 0.0f else rawConf.toFloat().coerceIn(0f, 1f)
                val rawReason = item.optString("reason", "").trim().takeIf { it.isNotEmpty() }
                val parsedRole = when (rawRole) {
                    "NARRATOR", "NARRATION" -> SegmentRole.NARRATOR
                    "CHARACTER_DIALOGUE", "DIALOGUE" -> SegmentRole.CHARACTER_DIALOGUE
                    else -> SegmentRole.UNCERTAIN
                }
                val (finalRole, finalReason) = when {
                    parsedRole == SegmentRole.UNCERTAIN ->
                        SegmentRole.UNCERTAIN to (rawReason ?: "missing_or_ambiguous_role")
                    conf < ROLE_CONFIDENCE_THRESHOLD ->
                        SegmentRole.UNCERTAIN to "low_confidence_${String.format("%.2f", conf)}_${rawReason ?: parsedRole.name.lowercase()}"
                    else ->
                        parsedRole to rawReason
                }
                map[idx] = ScriptRoleEntry(text, finalRole, conf, finalReason)
            }
            if (map.isNotEmpty()) return map
        } catch (_: Exception) {
        }
        // Fallback to plain mm-only parser; assign UNCERTAIN safely for DUBBING / VIDEO_TRANSLATE
        val fallback = parseScriptJsonMap(rawOut)
        for ((idx, text) in fallback) {
            if (isRecapMode) {
                map[idx] = ScriptRoleEntry(text, SegmentRole.NARRATOR, 1.0f, "recap_mode")
            } else {
                map[idx] = ScriptRoleEntry(text, SegmentRole.UNCERTAIN, 0.0f, "json_fallback_no_role")
            }
        }
        return map
    }

    private fun parseScriptJsonMap(rawOut: String): Map<Int, String> {
        val cleaned = rawOut.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val map = mutableMapOf<Int, String>()
        try {
            val outArr = JSONArray(cleaned)
            for (k in 0 until outArr.length()) {
                val item = outArr.getJSONObject(k)
                val idx = item.optInt("i", -1)
                if (idx >= 0) {
                    val text = item.optString("mm", "").trim().trim('"')
                    map[idx] = BurmeseSanitizer.clean(text)
                }
            }
            if (map.isNotEmpty()) return map
        } catch (_: Exception) {
        }
        // Resilient fallback if a single item has an unescaped quote or newline
        val itemRegex = Regex("""\{\s*"i"\s*:\s*(\d+)\s*,\s*"mm"\s*:\s*"(.*?)"\s*\}(?=\s*[,\]])""", setOf(RegexOption.DOT_MATCHES_ALL))
        for (m in itemRegex.findAll(cleaned)) {
            val idx = m.groupValues[1].toIntOrNull() ?: continue
            val rawMm = m.groupValues[2].replace("\\\"", "\"").replace("\\n", " ").trim().trim('"')
            map[idx] = BurmeseSanitizer.clean(rawMm)
        }
        return map
    }

    private fun groupSegmentsForRecap(
        segments: List<SubtitleSegment>,
        recapLength: RecapLength
    ): List<SubtitleSegment> {
        if (segments.size <= 3) return segments
        val targetChunkMs = when (recapLength) {
            RecapLength.MIN_5 -> 20_000L
            RecapLength.MIN_10 -> 15_000L
            RecapLength.MIN_15 -> 12_000L
            RecapLength.FULL -> 10_000L
        }
        val grouped = mutableListOf<SubtitleSegment>()
        var chunkStart = segments.first().startMs
        var chunkEnd = segments.first().endMs
        val sb = StringBuilder()
        var outIdx = 0

        for (seg in segments) {
            val txt = seg.originalText.trim()
            if (txt.isEmpty()) continue
            if (sb.isNotEmpty() && (seg.endMs - chunkStart) > targetChunkMs) {
                grouped.add(
                    SubtitleSegment(
                        index = outIdx++,
                        startMs = chunkStart,
                        endMs = maxOf(chunkEnd, chunkStart + 2000L),
                        originalText = sb.toString().trim(),
                        burmeseText = ""
                    )
                )
                sb.clear()
                chunkStart = seg.startMs
            }
            if (sb.isNotEmpty()) sb.append(" / ")
            sb.append(txt)
            chunkEnd = maxOf(chunkEnd, seg.endMs)
        }
        if (sb.isNotEmpty()) {
            grouped.add(
                SubtitleSegment(
                    index = outIdx,
                    startMs = chunkStart,
                    endMs = maxOf(chunkEnd, chunkStart + 2000L),
                    originalText = sb.toString().trim(),
                    burmeseText = ""
                )
            )
        }
        return grouped.ifEmpty { segments }
    }

    suspend fun generateBurmeseScript(
        segments: List<SubtitleSegment>,
        mode: AppMode,
        recapLength: RecapLength,
        prevContext: String,
        movieTitle: String,
        geminiKeys: List<String>,
        keyframeBase64List: List<String> = emptyList(),
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ): List<SubtitleSegment> = withContext(Dispatchers.IO) {
        if (segments.isEmpty()) return@withContext emptyList()

        // For Movie Recap, group rapid 1-2s dialogue lines into ~10-20s story beats so Gemini narrates instead of dubbing
        val workingSegments = if (mode == AppMode.RECAP) {
            groupSegmentsForRecap(segments, recapLength)
        } else {
            segments
        }

        // Larger batches = fewer HTTP round-trips + better pronoun/story continuity across lines
        val batchSize = if (mode == AppMode.RECAP) 25 else 45
        val batches = workingSegments.indices.step(batchSize).map { startIdx ->
            val endIdx = minOf(startIdx + batchSize, workingSegments.size)
            startIdx to endIdx
        }
        val totalBatches = batches.size
        val completed = AtomicInteger(0)
        val concurrency = if (geminiKeys.size >= 2) minOf(6, maxOf(4, geminiKeys.size * 2)) else 4
        val semaphore = Semaphore(concurrency)
        val results = workingSegments.toMutableList()

        val lengthGuide = when {
            mode != AppMode.RECAP -> ""
            recapLength.targetMinutes != null ->
                "Keep the pacing suited for a ~${recapLength.targetMinutes}-minute recap video."
            else -> "Keep the storytelling detailed, natural, and well-paced."
        }
        val titleHint = if (movieTitle.isNotBlank()) "Movie Title: $movieTitle\n" else ""
        val needsGlossary = mode == AppMode.DUBBING || mode == AppMode.VIDEO_TRANSLATE || mode == AppMode.SUBTITLE
        val relationshipGlossary = if (needsGlossary && workingSegments.size >= 2) {
            extractRelationshipGlossary(workingSegments, geminiKeys, keyframeBase64List)
        } else ""
        val glossaryHint = if (relationshipGlossary.isNotBlank()) {
            "Verified Character & Family Relationship Sheet (use consistently across ALL lines; NEVER override evidence):\n$relationshipGlossary\n\n"
        } else ""

        val modeInstruction = when (mode) {
            AppMode.RECAP ->
                "You are a popular Burmese Movie Recap YouTuber (ဇာတ်လမ်းပြန်ပြောပြသူ). " +
                "Summarize and narrate each grouped scene block in THIRD-PERSON spoken Burmese storytelling style " +
                "(e.g. ကောင်လေးက..., ကောင်မလေးက..., သူမက..., အဲ့ဒီနောက်..., ...လို့ မေးလိုက်ပါတယ်, ...လို့ ပြန်ဖြေလိုက်ပါတယ်). " +
                "CRITICAL: Do NOT translate dialogue word-for-word as first-person dubbing (NEVER write ဗျ, ရှင့်, ငါ, မင်း, ဟုတ်ပါတယ်ဗျ as spoken dialogue). " +
                "Instead, describe what is happening in the story smoothly as a narrator! Each segment gives `sec` and `max_chars` for 1.0x Burmese TTS — keep narration concise so it fits within its scene duration without drifting! $lengthGuide"

            AppMode.TRANSLATE_RECAP ->
                "You are translating an existing movie recap script into natural, engaging THIRD-PERSON spoken Burmese narration " +
                "(ဇာတ်လမ်းပြန်ပြောပြသလို စကားပြေချောချောမွေ့မွေ့ ပြန်ဆိုပါ). " +
                "CRITICAL TIME-SYNC BUDGET (1.0x TTS): Burmese speech is longer than Chinese! Each input segment gives its exact duration `sec` and `max_chars` budget. " +
                "Keep EVERY Burmese line concise, punchy, and within `max_chars` so the 1.0x narrator finishes on time with the exact scene cut (zero cumulative drift!). " +
                "Drop unnecessary filler adjectives/repetitions while preserving 100% of the plot and emotion. Fix obvious speech-to-text homophone errors from story context (e.g. grave robbers = သင်္ချိုင်းဖောက်တွေ) and keep character names 100% consistent across all scenes. HYBRID DIALOGUE RULE: When the source recap switches to an actual character dialogue clip, keep it as NATURAL FIRST-PERSON SPOKEN BURMESE DIALOGUE matching the character emotion (never turn embedded dialogue clips into third-person narration)."

            AppMode.DUBBING ->
                "You are an experienced Burmese drama voice dubbing scriptwriter. CRITICAL: Short dramas often mix NARRATOR voice-over (e.g., opening recap or mid-video story bridges) and CHARACTER_DIALOGUE. " +
                "For EVERY segment independently (using surrounding context — NEVER assume the whole video has one style!), classify `role` as `NARRATOR`, `CHARACTER_DIALOGUE`, or `UNCERTAIN` with confidence `conf` (0.0-1.0) and brief `reason`. " +
                "If `role` is `NARRATOR`: translate into smooth THIRD-PERSON Burmese storytelling voice-over (never convert it into spoken first-person character dialogue!). " +
                "If `role` is `CHARACTER_DIALOGUE`: translate into COMPLETE, NATURAL, EXPRESSIVE FIRST-PERSON spoken Burmese " +
                "that sounds like real Myanmar actors talking in a drama — NEVER choppy keywords or incomplete fragments! " +
                "Preserve the FULL meaning, tone, and emotion of the original line (anger, teasing, warmth, shock, sadness, negotiation). " +
                "Use smooth, everyday spoken Burmese grammar (e.g. ကျွန်တော်က..., ဘာဖြစ်လို့လဲ, ဒီလိုလုပ်ရအောင်, ငွေလက်ခံရရှိပါတယ်, စရန်ငွေ တစ်သိန်းပေးရမယ်). " +
                "CRITICAL SPEAKER SELF-REFERENCE vs. ADDRESSEE KINSHIP RULE (NEVER CONFUSE WHO IS SPEAKING vs. WHO IS LISTENING!): " +
                "1) SELF-REFERENCE (I): Male speaker uses ကျွန်တော်/ကိုယ်/ငါ (and သား when a son speaks to his parent). " +
                "Female speaker uses ကျွန်မ/ငါ (and သမီး when a daughter speaks to her parent — NEVER assign သမီး to a listener!). " +
                "2) ADDRESSEE KINSHIP (YOU): Use the ENTIRE story context, Verified Relationship Sheet, speaker identity, and dialogue history — " +
                "do NOT require an explicit Chinese kinship word like 儿子 or 女儿 inside the single line before using natural Burmese kinship terms! " +
                "When story context clearly establishes a parent addressing their SON -> use natural သား or သားလေး (NEVER သမီး!). " +
                "When story context clearly establishes a parent addressing their DAUGHTER -> use natural သမီး (NEVER သား!). " +
                "Do NOT automatically strip out kinship terms just because the Chinese sentence lacks a kinship noun. " +
                "Male addressing female -> ခင်ဗျား/နင်/ညီမ/မင်း (NEVER ရှင်/ရှင့်). Female addressing male -> ရှင်/ကို/ဦး/ဒေါက်တာ (NEVER ဗျ/ခင်ဗျ). " +
                "3) INSUFFICIENT EVIDENCE: Do NOT infer a child's gender from a bare name like 小冬 alone. " +
                "If the full story genuinely does not establish gender, use natural, complete, warm spoken Burmese (avoid robotic fragments or guessing သား/သမီး). " +
                "ANTI-SPAM ENDING RULE: Do NOT overuse 'ဗျ' or 'ရှင့်/ရှင်' at sentence ends. Use natural endings (...ပါ, ...လေ, ...နော်, ...ပဲ, ...တာ, ...တယ်, ...မယ်, ...လား). " +
                "CONCISE DUBBING PACING (NO TRUNCATION): Fit each line smoothly inside its `target_sec` duration using crisp, natural everyday spoken Burmese. Drop unnecessary polite filler, redundant pronouns, and extra address words NOT spoken in the source — while preserving 100% of facts, names, meaning, and emotion. NEVER drop syllables or output broken fragments."

            AppMode.VIDEO_TRANSLATE ->
                "For EVERY segment independently using surrounding context (NEVER assume one style for the whole video!), classify `role` as `NARRATOR`, `CHARACTER_DIALOGUE`, or `UNCERTAIN` with `conf` (0.0-1.0) and brief `reason`. " +
                "Translate `NARRATOR` segments into natural third-person Burmese narration and `CHARACTER_DIALOGUE` segments into natural conversational Burmese matching the original video's timing and structure. " +
                "The original video audio stays intact, so keep lines clear and easy to read. " +
                "SPEAKER vs. ADDRESSEE KINSHIP RULE: Separate speaker self-reference (I) from the person being addressed (you) using the full story context and Relationship Sheet (do NOT require explicit 儿子/女儿 inside each single sentence). " +
                "Established parent -> SON uses natural သား/သားလေး (NEVER သမီး); established parent -> DAUGHTER uses natural သမီး (NEVER သား). " +
                "Son/Daughter -> parent self-ref matches child gender when known. Do NOT guess gender from a bare name like 小冬 alone; when genuinely unknown, use natural complete Burmese wording. " +
                "MALE uses ကျွန်တော်/ခင်ဗျား (NEVER ရှင်/ကျွန်မ); FEMALE uses ကျွန်မ/ရှင် (NEVER ကျွန်တော်/ဗျ). Avoid spamming 'ဗျ'/'ရှင့်'. Keep lines concise and natural to fit `target_sec` without losing meaning."

            AppMode.SUBTITLE ->
                "Translate each line into SHORT, punchy, easy-to-read Burmese movie subtitles (max 1-2 short lines per scene). " +
                "SPEAKER vs. ADDRESSEE KINSHIP RULE: Separate self-reference (I) from listener (you) using the Relationship Sheet. " +
                "Parent -> SON = သား (NEVER သမီး); Parent -> DAUGHTER = သမီး (NEVER သား). Son/Daughter -> parent self-ref matches child gender only when known. " +
                "MALE = ကျွန်တော် (NEVER ရှင်/ကျွန်မ); FEMALE = ကျွန်မ/ရှင် (NEVER ကျွန်တော်/ဗျ). If gender is ambiguous, stay gender-neutral; avoid spamming 'ဗျ'/'ရှင့်'."
        }

        val batchOutputs = coroutineScope {
            batches.mapIndexed { batchIdx, (startIdx, endIdx) ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        val isRecapMode = mode == AppMode.RECAP || mode == AppMode.TRANSLATE_RECAP
                        val batch = workingSegments.subList(startIdx, endIdx)
                        val inputArray = JSONArray()
                        batch.forEach { seg ->
                            val durSec = ((seg.endMs - seg.startMs).coerceAtLeast(800L) / 1000.0)
                            inputArray.put(JSONObject().apply {
                                put("i", seg.index)
                                put("sec", String.format(java.util.Locale.US, "%.2f", durSec).toDouble())
                                if (!isRecapMode) {
                                    put("target_sec", String.format(java.util.Locale.US, "%.2f", durSec).toDouble())
                                }
                                // Recap modes use an initial character budget; DUBBING/VIDEO_TRANSLATE omit hard char caps
                                // so Gemini never truncates or drops Burmese syllables to squeeze short dialogue lines.
                                if (isRecapMode) {
                                    put("max_chars", maxOf(12, (durSec * 10.5).toInt()))
                                }
                                put("text", seg.originalText)
                            })
                        }
                        val localCtx = if (startIdx > 0) {
                            workingSegments.subList(maxOf(0, startIdx - 10), startIdx)
                                .joinToString(" | ") { "${it.index}: ${it.originalText}" }
                                .take(900)
                        } else prevContext

                        val prompt = buildString {
                            append(titleHint)
                            append(glossaryHint)
                            append(modeInstruction)
                            append("\nStrict Rules:\n")
                            if (mode == AppMode.DUBBING || mode == AppMode.VIDEO_TRANSLATE) {
                                append("1. Output ONLY JSON array format: [{\"i\":0,\"role\":\"NARRATOR|CHARACTER_DIALOGUE|UNCERTAIN\",\"conf\":0.90,\"reason\":\"brief_cue\",\"mm\":\"...\"}, ...] with pure Myanmar Unicode in `mm`. Do NOT invent speaker names; use `UNCERTAIN` if unsure.\n")
                            } else {
                                append("1. Output ONLY pure Myanmar Unicode (Burmese) text in JSON array format: [{\"i\":0,\"mm\":\"...\"}, ...].\n")
                            }
                            append("2. Return one JSON object for every input index i.\n")
                            append("3. Never use Thai, Chinese, Japanese, Korean, or archaic words.\n")
                            append("4. NATURAL SPOKEN BURMESE (ALL MODES): Write how real Burmese people speak in everyday life — smooth, natural, everyday vocabulary (e.g. ကောင်လေး, ကောင်မလေး). NEVER use formal textbook Burmese, literary/old-fashioned written style (e.g. သည်။/၏/၌/၍), stiff word-for-word translation, repetitive AI filler, or overly complicated sentences. Keep character names and terms consistent across scenes, avoid random formal/casual switching, and preserve the exact original meaning without inventing new facts.\n")
                            append("5. Do not put double quotes or newlines inside the mm text.\n")
                            when (mode) {
                                AppMode.RECAP, AppMode.TRANSLATE_RECAP ->
                                    append("6. STRICT LENGTH (NO TRUNCATION): For every segment, keep `mm` concise and within `max_chars` so 1.0x Burmese TTS finishes before the next scene cut (drop wordy filler, NEVER truncate words, drop syllables, or produce broken fragments like \"မ ဖြစ်နေ\" — write complete words like \"နေမကောင်းဖြစ်နေ\" / \"မအီမသာဖြစ်နေ\"). Do NOT copy a broken word from an earlier segment.\n")
                                AppMode.DUBBING ->
                                    append("6. NATURAL DUBBING DIALOGUE (NO TRUNCATION): Keep every line a complete, natural, expressive spoken Burmese sentence. NEVER abbreviate, truncate, drop syllables, or produce broken fragments (e.g. NEVER write broken \"မ ဖြစ်နေ\"; write complete words like \"နေမကောင်းဖြစ်နေ\", \"မအီမသာဖြစ်နေ\", \"မသက်မသာဖြစ်နေ\", or \"အဆင်မပြေဖြစ်နေ\"). Do NOT copy a broken word from an earlier segment.\n")
                                AppMode.VIDEO_TRANSLATE, AppMode.SUBTITLE ->
                                    append("6. CLEAR SUBTITLE (NO TRUNCATION): Keep every line complete, accurate, and easy to read in natural modern spoken Burmese. NEVER abbreviate, drop syllables, or produce broken phrases (e.g. write \"နေမကောင်းဖြစ်နေ\" / \"မအီမသာဖြစ်နေ\", NEVER broken \"မ ဖြစ်နေ\").\n")
                            }
                            append("7. TTS-FRIENDLY & SELF-CHECK: Use natural punctuation and easy-to-speak sentence lengths (no tongue-twisters or awkward clauses). Match emotion (anger, sadness, romance, sarcasm, surprise) for dialogue, and smooth connected storytelling for narration. Before finalizing each `mm`, silently check: \"Would a real Burmese person naturally say this sentence in this situation?\" If not, rewrite it naturally while preserving meaning.\n")
                            if (localCtx.isNotBlank()) {
                                append("Previous story context (for continuity only, do not output):\n")
                                append(localCtx)
                                append("\n\n")
                            }
                            append("Input segments:\n")
                            append(inputArray.toString())
                        }

                        // Rotate Gemini keys across parallel batches to spread quota & avoid 429/503
                        val rotatedKeys = if (geminiKeys.size > 1) {
                            val shift = batchIdx % geminiKeys.size
                            geminiKeys.drop(shift) + geminiKeys.take(shift)
                        } else geminiKeys

                        val textOut = callGeminiWithPool(prompt, rotatedKeys)
                        val map = parseScriptRoleMap(textOut, mode)
                        val done = completed.incrementAndGet()
                        onProgress(done, totalBatches)
                        Triple(startIdx, endIdx, map)
                    }
                }
            }.awaitAll()
        }

        for ((startIdx, endIdx, map) in batchOutputs) {
            for (j in startIdx until endIdx) {
                val seg = results[j]
                val entry = map[seg.index]
                if (entry != null) {
                    results[j] = seg.copy(
                        burmeseText = entry.mm,
                        role = entry.role,
                        roleConfidence = entry.confidence,
                        roleReason = entry.reason
                    )
                } else {
                    val fallbackRole = if (mode == AppMode.RECAP || mode == AppMode.TRANSLATE_RECAP) {
                        SegmentRole.NARRATOR
                    } else {
                        SegmentRole.UNCERTAIN
                    }
                    results[j] = seg.copy(
                        burmeseText = BurmeseSanitizer.clean(seg.originalText),
                        role = fallbackRole,
                        roleConfidence = if (fallbackRole == SegmentRole.NARRATOR) 1.0f else 0.0f,
                        roleReason = "missing_from_batch_response"
                    )
                }
            }
        }
        results
    }

    /**
     * Extracts evidence-backed speaker genders and family relationships across the whole script
     * BEFORE parallel batch translation begins, so every batch shares identical relationship truth.
     */
    suspend fun extractRelationshipGlossary(
        segments: List<SubtitleSegment>,
        geminiKeys: List<String>,
        keyframeBase64List: List<String> = emptyList()
    ): String = withContext(Dispatchers.IO) {
        if (segments.isEmpty() || geminiKeys.isEmpty()) return@withContext ""
        val transcript = segments.take(220).joinToString("\n") { "${it.index}: ${it.originalText}" }.take(12_000)
        val hasFrames = keyframeBase64List.any { it.isNotBlank() }
        val prompt = buildString {
            append("Analyze this dialogue transcript")
            if (hasFrames) append(" AND the attached video keyframes")
            append(" to identify exact character genders and family relationships.\n")
            if (hasFrames) {
                append("VISUAL EVIDENCE FIRST: Look carefully at the people visible in the video keyframes (hair, build, clothing, school uniform, age, parent/child appearance) to determine each character's real gender!\n")
            }
            append("Use the ENTIRE transcript's dialogue history and context (do NOT require 儿子/女儿 in every single line once a relationship is established visually or elsewhere in the story).\n")
            append("Do NOT infer a child's gender from a bare name like 小冬 alone when neither visual frames nor story context support it.\n")
            append("Return ONLY compact plain text (max 8 lines) with:\n")
            append("- Identified characters & gender (MALE / FEMALE / UNKNOWN) + brief visual/text cue\n")
            append("- Exact Burmese kinship rules for EVERY pair (e.g. Mother -> Son: address as သား/သားလေး, Son -> Mother self-ref: သား, NEVER သမီး! | Mother -> Daughter: သမီး, Daughter -> Mother self-ref: သမီး, NEVER သား!)\n")
            append("- Any character still genuinely ambiguous marked UNKNOWN.\n\n")
            append("Transcript:\n")
            append(transcript)
        }
        return@withContext try {
            callGeminiMultimodalWithPool(prompt, keyframeBase64List, geminiKeys).trim().take(1200)
        } catch (_: Exception) {
            ""
        }
    }

    data class OverflowTightenRequest(
        val index: Int,
        val originalText: String,
        val currentBurmese: String,
        val availableSlotMs: Long,
        val actualTtsMs: Long,
        val nextIndex: Int? = null,
        val nextOriginalText: String? = null,
        val nextCurrentBurmese: String? = null,
        val nextSlotMs: Long? = null
    )

    data class OverflowTightenResult(
        val index: Int,
        val burmeseText: String?,
        val cannotFitWithoutLoss: Boolean,
        val reason: String = ""
    )

    /**
     * Targeted Pass 2 script tightening ONLY for segments whose measured TTS audio exceeded
     * their locked source slot at MAX_WSOLA_SPEED = 1.18f.
     * Preserves 100% of meaning, names, facts, emotions, and Burmese family relationship terms.
     * Returns cannotFitWithoutLoss=true rather than dropping facts or outputting broken fragments.
     */
    suspend fun tightenOverflowingSegments(
        requests: List<OverflowTightenRequest>,
        mode: AppMode,
        relationshipGlossary: String,
        geminiKeys: List<String>
    ): Map<Int, OverflowTightenResult> = withContext(Dispatchers.IO) {
        if (requests.isEmpty() || geminiKeys.isEmpty()) return@withContext emptyMap()
        val arr = JSONArray()
        for (r in requests) {
            val maxNaturalMs = (r.availableSlotMs * 1.16).toLong().coerceAtLeast(300L)
            arr.put(JSONObject().apply {
                put("i", r.index)
                put("src", r.originalText)
                put("mm", r.currentBurmese)
                put("slot_ms", r.availableSlotMs)
                put("tts_ms", r.actualTtsMs)
                put("target_max_tts_ms", maxNaturalMs)
                if (r.nextIndex != null && r.nextCurrentBurmese != null) {
                    put("split_pair_next_i", r.nextIndex)
                    put("split_pair_next_src", r.nextOriginalText ?: "")
                    put("split_pair_next_mm", r.nextCurrentBurmese)
                    put("split_pair_next_slot_ms", r.nextSlotMs ?: 0L)
                }
            })
        }
        val prompt = buildString {
            append("You are an expert Burmese dubbing script editor (mode=${mode.name}).\n")
            if (relationshipGlossary.isNotBlank()) {
                append("Verified Relationship Sheet (MUST preserve strictly):\n$relationshipGlossary\n\n")
            }
            append("Each item below has measured TTS audio LONGER than its locked source slot (even at 1.18x speed).\n")
            append("Rewrite ONLY these lines into tighter, crisp, everyday spoken Burmese so natural 1.0x–1.16x speech finishes within `target_max_tts_ms`.\n")
            append("STRICT RULES:\n")
            append("1. Preserve ALL core meaning, names, numbers, facts, negation, and speaker emotion. Do NOT summarize away information.\n")
            append("2. Remove redundant polite padding, repeated subjects, or extra address words not spoken in source.\n")
            append("3. NEVER drop Burmese syllables or produce broken fragments (e.g. NEVER 'မ ဖြစ်နေ').\n")
            append("4. Keep established Burmese kinship terms (parent->son = သား/သားလေး, parent->daughter = သမီး) consistent with the Relationship Sheet; do NOT strip them arbitrarily, and do NOT guess gender from a bare name alone.\n")
            append("5. If a line includes `split_pair_next_i`, you may redistribute phrasing cleanly at a natural Burmese clause boundary across `i` and `split_pair_next_i` without losing any meaning.\n")
            append("6. If shortening further would lose important meaning or become unnatural, return `cannot_fit_without_loss: true` and keep `mm` empty.\n")
            append("Output ONLY JSON array: [{\"i\":0,\"mm\":\"...\",\"cannot_fit_without_loss\":false,\"reason\":\"brief\"}, ...]\n\n")
            append("Items:\n")
            append(arr.toString())
        }
        val out = mutableMapOf<Int, OverflowTightenResult>()
        try {
            val raw = callGeminiWithPool(prompt, geminiKeys)
                .trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
            val start = raw.indexOf('[')
            val end = raw.lastIndexOf(']')
            if (start >= 0 && end > start) {
                val parsed = JSONArray(raw.substring(start, end + 1))
                for (k in 0 until parsed.length()) {
                    val o = parsed.getJSONObject(k)
                    val idx = o.getInt("i")
                    val cantFit = o.optBoolean("cannot_fit_without_loss", false)
                    val mm = o.optString("mm", "").trim()
                    val reason = o.optString("reason", "")
                    if (cantFit || mm.isBlank()) {
                        out[idx] = OverflowTightenResult(idx, null, true, reason)
                    } else {
                        out[idx] = OverflowTightenResult(idx, BurmeseSanitizer.clean(mm), false, reason)
                    }
                }
            }
        } catch (_: Exception) {}
        out
    }

    suspend fun generateStoryScript(
        topic: String,
        style: StoryStyle,
        geminiKeys: List<String>
    ): List<SubtitleSegment> = withContext(Dispatchers.IO) {
        val prompt = "Create a 6-scene engaging Burmese narration script for a \"${style.label}\" video about: \"$topic\". " +
            "Output ONLY a JSON array: [{\"i\":0,\"mm\":\"...\"}, ...] with 2-3 natural spoken Burmese sentences per scene. " +
            "Use pure modern spoken Myanmar Unicode only."
        val textOut = callGeminiWithPool(prompt, geminiKeys)
        val cleanedJson = textOut.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val arr = JSONArray(cleanedJson)
        val list = mutableListOf<SubtitleSegment>()
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val mm = BurmeseSanitizer.clean(obj.optString("mm", ""))
            list.add(SubtitleSegment(i, i * 8000L, (i + 1) * 8000L, "Scene ${i + 1}", mm))
        }
        list
    }

    suspend fun synthesizeVoice(
        text: String,
        voice: EdgeVoice,
        bakedSpeed: Float,
        ttsServerUrl: String,
        geminiKeys: List<String>,
        engine: AudioEngineOption,
        outFile: File
    ): File {
        val edgeFallbackId = if (voice.isGemini) {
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
    }

    suspend fun synthesizeEdgeTts(
        text: String,
        voiceId: String,
        bakedSpeed: Float,
        ttsServerUrl: String,
        outFile: File
    ): File = withContext(Dispatchers.IO) {
        val ratePct = ((bakedSpeed - 1.0f) * 100).toInt()
        val rateStr = if (ratePct >= 0) "+${ratePct}%" else "${ratePct}%"
        val json = JSONObject().apply {
            put("text", text)
            put("voice", voiceId)
            put("rate", rateStr)
        }
        val baseUrl = ttsServerUrl.trimEnd('/')
        val req = Request.Builder()
            .url("$baseUrl/tts")
            .post(json.toString().toRequestBody("application/json".toMediaType()))
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                val err = resp.body?.string() ?: ""
                throw IllegalStateException("Edge TTS error ${resp.code}: $err")
            }
            val contentType = resp.header("Content-Type").orEmpty()
            val bytes = resp.body?.bytes() ?: throw IllegalStateException("Edge TTS returned empty body")
            if (bytes.size < 256 || contentType.contains("json", ignoreCase = true) || contentType.contains("html", ignoreCase = true)) {
                val preview = String(bytes, 0, minOf(bytes.size, 180)).replace("\n", " ")
                throw IllegalStateException("Edge TTS returned invalid audio ($contentType, ${bytes.size} bytes): $preview")
            }
            outFile.writeBytes(bytes)
            outFile
        }
    }

    suspend fun synthesizeGeminiTts(
        text: String,
        voiceName: String,
        geminiKeys: List<String>,
        outFile: File
    ): File = withContext(Dispatchers.IO) {
        if (geminiKeys.isEmpty()) throw IllegalStateException("Gemini API Key မရှိသေးပါ")
        val payload = JSONObject().apply {
            put("contents", JSONArray().put(
                JSONObject().put("parts", JSONArray().put(
                    JSONObject().put("text", text)
                ))
            ))
            put("generationConfig", JSONObject().apply {
                put("responseModalities", JSONArray().put("AUDIO"))
                put("speechConfig", JSONObject().put(
                    "voiceConfig", JSONObject().put(
                        "prebuiltVoiceConfig", JSONObject().put("voiceName", voiceName)
                    )
                ))
            })
        }

        val cleanText = text.trim()
        if (cleanText.isEmpty()) throw IllegalStateException("TTS text is empty")

        var lastErr = "Gemini TTS failed"
        for (model in GEMINI_TTS_MODELS) {
            for (key in geminiKeys) {
                val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$key"
                val req = Request.Builder()
                    .url(url)
                    .post(payload.toString().toRequestBody("application/json".toMediaType()))
                    .build()
                var was404 = false
                try {
                    client.newCall(req).execute().use { resp ->
                        val raw = resp.body?.string() ?: ""
                        if (resp.isSuccessful) {
                            val root = JSONObject(raw)
                            val blockReason = root.optJSONObject("promptFeedback")?.optString("blockReason", "").orEmpty()
                            val candidates = root.optJSONArray("candidates")
                            if (candidates == null || candidates.length() == 0) {
                                lastErr = "Gemini TTS ($model): no candidates (blockReason=${blockReason.ifBlank { "none" }})"
                                return@use
                            }
                            val cand = candidates.optJSONObject(0)
                            val finishReason = cand?.optString("finishReason", "").orEmpty()
                            val parts = cand?.optJSONObject("content")?.optJSONArray("parts")
                            if (parts == null || parts.length() == 0) {
                                // ROOT CAUSE FIX: Gemini occasionally returns HTTP 200 with finishReason=OTHER/SAFETY and NO "content" object!
                                lastErr = "Gemini TTS ($model): missing audio content (finishReason=${finishReason.ifBlank { "empty" }}, blockReason=${blockReason.ifBlank { "none" }})"
                                return@use
                            }
                            // Scan ALL parts for inlineData instead of assuming parts[0] always has audio
                            var b64: String? = null
                            for (pIdx in 0 until parts.length()) {
                                val inline = parts.optJSONObject(pIdx)?.optJSONObject("inlineData")
                                val data = inline?.optString("data", "").orEmpty()
                                if (data.isNotBlank()) {
                                    b64 = data
                                    break
                                }
                            }
                            if (b64.isNullOrBlank()) {
                                lastErr = "Gemini TTS ($model): no inlineData audio (finishReason=${finishReason.ifBlank { "empty" }})"
                                return@use
                            }
                            val pcm = Base64.decode(b64, Base64.DEFAULT)
                            if (pcm.size < 200) {
                                lastErr = "Gemini TTS ($model): decoded PCM too small (${pcm.size} bytes)"
                                return@use
                            }
                            writePcmAsWav(pcm, 24000, outFile)
                            return@withContext outFile
                        }
                        lastErr = "Gemini TTS ($model) HTTP ${resp.code}: ${raw.take(220)}"
                        if (resp.code == 404) was404 = true
                    }
                } catch (e: Exception) {
                    lastErr = "Gemini TTS ($model) network/parse error: ${e.message}"
                }
                if (was404) break
            }
        }
        throw IllegalStateException(lastErr)
    }

    private fun writePcmAsWav(pcm: ByteArray, sampleRate: Int, outFile: File) {
        val totalDataLen = pcm.size + 36
        val byteRate = sampleRate * 2
        val header = ByteArray(44)
        header[0] = 'R'.code.toByte(); header[1] = 'I'.code.toByte(); header[2] = 'F'.code.toByte(); header[3] = 'F'.code.toByte()
        header[4] = (totalDataLen and 0xff).toByte(); header[5] = (totalDataLen shr 8 and 0xff).toByte()
        header[6] = (totalDataLen shr 16 and 0xff).toByte(); header[7] = (totalDataLen shr 24 and 0xff).toByte()
        header[8] = 'W'.code.toByte(); header[9] = 'A'.code.toByte(); header[10] = 'V'.code.toByte(); header[11] = 'E'.code.toByte()
        header[12] = 'f'.code.toByte(); header[13] = 'm'.code.toByte(); header[14] = 't'.code.toByte(); header[15] = ' '.code.toByte()
        header[16] = 16; header[20] = 1; header[22] = 1
        header[24] = (sampleRate and 0xff).toByte(); header[25] = (sampleRate shr 8 and 0xff).toByte()
        header[26] = (sampleRate shr 16 and 0xff).toByte(); header[27] = (sampleRate shr 24 and 0xff).toByte()
        header[28] = (byteRate and 0xff).toByte(); header[29] = (byteRate shr 8 and 0xff).toByte()
        header[30] = (byteRate shr 16 and 0xff).toByte(); header[31] = (byteRate shr 24 and 0xff).toByte()
        header[32] = 2; header[34] = 16
        header[36] = 'd'.code.toByte(); header[37] = 'a'.code.toByte(); header[38] = 't'.code.toByte(); header[39] = 'a'.code.toByte()
        header[40] = (pcm.size and 0xff).toByte(); header[41] = (pcm.size shr 8 and 0xff).toByte()
        header[42] = (pcm.size shr 16 and 0xff).toByte(); header[43] = (pcm.size shr 24 and 0xff).toByte()
        FileOutputStream(outFile).use { fos ->
            fos.write(header)
            fos.write(pcm)
        }
    }

    suspend fun fetchDownloaderInfo(
        videoUrl: String,
        downloaderServerUrl: String
    ): JSONObject = withContext(Dispatchers.IO) {
        val baseUrl = downloaderServerUrl.trimEnd('/')
        val encodedUrl = java.net.URLEncoder.encode(videoUrl, "UTF-8")
        val payload = JSONObject().apply { put("url", videoUrl) }
        val jsonBody = payload.toString().toRequestBody("application/json".toMediaType())

        fun cleanError(code: Int, raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.contains("<html", ignoreCase = true) || trimmed.contains("<!doctype", ignoreCase = true)) {
                val stripped = trimmed
                    .replace(Regex("""<style[\s\S]*?</style>""", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("""<script[\s\S]*?</script>""", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("<[^>]+>"), " ")
                    .replace(Regex("""\s+"""), " ")
                    .trim()
                return "Server HTTP $code: ${stripped.take(140)}"
            }
            return try {
                val obj = JSONObject(trimmed)
                obj.optString("error", obj.optString("message", "HTTP $code: ${trimmed.take(160)}"))
            } catch (_: Exception) {
                "Server HTTP $code: ${trimmed.take(160)}"
            }
        }

        // Primary: official recapflow-ytdlp backend uses /download (POST/GET)
        val reqDownload = Request.Builder()
            .url("$baseUrl/download")
            .post(jsonBody)
            .build()

        try {
            client.newCall(reqDownload).execute().use { resp ->
                val contentType = resp.header("Content-Type", "").orEmpty().lowercase()
                if (resp.isSuccessful) {
                    if (contentType.contains("video/") || contentType.contains("octet-stream")) {
                        val disp = resp.header("Content-Disposition", "").orEmpty()
                        val fnMatch = Regex("""filename\*?=(?:UTF-8'')?"?([^";]+)"?""", RegexOption.IGNORE_CASE).find(disp)
                        val title = fnMatch?.groupValues?.getOrNull(1)
                            ?.let { java.net.URLDecoder.decode(it, "UTF-8") }
                            ?.substringBeforeLast('.')
                            ?.ifBlank { null } ?: "Downloaded Video"
                        return@withContext JSONObject().apply {
                            put("title", title)
                            put("url", "$baseUrl/download?url=$encodedUrl")
                            put("direct_stream", true)
                        }
                    }
                    val raw = resp.body?.string().orEmpty()
                    return@withContext JSONObject(raw)
                }
                if (resp.code != 404) {
                    val raw = resp.body?.string().orEmpty()
                    throw IllegalStateException(cleanError(resp.code, raw))
                }
            }
        } catch (e: IllegalStateException) {
            throw e
        } catch (_: Exception) {
            // Fall through to /info for custom self-hosted servers
        }

        // Fallback: support custom self-hosted servers exposing POST /info
        val reqInfo = Request.Builder()
            .url("$baseUrl/info")
            .post(jsonBody)
            .build()

        client.newCall(reqInfo).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException(cleanError(resp.code, raw))
            }
            JSONObject(raw)
        }
    }

    suspend fun downloadFile(url: String, outFile: File): File = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url).build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Download failed ${resp.code}")
            val body = resp.body ?: throw IllegalStateException("Empty file")
            body.byteStream().use { input ->
                FileOutputStream(outFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                    }
                    output.flush()
                }
            }
            outFile
        }
    }
}
