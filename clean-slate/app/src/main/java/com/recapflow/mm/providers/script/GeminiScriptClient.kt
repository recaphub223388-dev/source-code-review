package com.recapflow.mm.providers.script

import com.recapflow.mm.pipeline.BurmeseScriptLine
import com.recapflow.mm.pipeline.ProviderException
import com.recapflow.mm.pipeline.TranscriptLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class GeminiScriptClient(
    private val http: OkHttpClient = OkHttpClient.Builder().callTimeout(180, TimeUnit.SECONDS).build(),
    private val model: String = "gemini-2.5-flash"
) {
    suspend fun createBurmeseScript(transcript: List<TranscriptLine>, apiKey: String, title: String, mode: String, onProgress: (Int, Int) -> Unit = { _, _ -> }): List<BurmeseScriptLine> = withContext(Dispatchers.IO) {
        require(apiKey.isNotBlank()) { "Gemini API key မထည့်ရသေးပါ။" }
        if (transcript.isEmpty()) throw ProviderException("Transcript မရှိပါ။")
        val output = mutableListOf<BurmeseScriptLine>()
        val batches = transcript.chunked(24)
        var previousContext = ""
        val modeInstruction = when {
            mode.contains("Movie Recap",true) -> "Create a concise Burmese movie-recap voiceover. Focus on plot events, cause and effect, character choices and reveals. Remove repeated dialogue, greetings and filler. Keep chronology and never invent events."
            mode.contains("Recap Translate",true) -> "Translate the existing recap narration into natural spoken Burmese. Preserve narrator intent, story facts and chronology."
            mode.contains("Dubbing",true) -> "Translate each spoken line faithfully into natural conversational Burmese. Preserve speaker identity, emotion, intent and dialogue order."
            mode.contains("Video Translate",true) -> "Translate each spoken line into concise, natural Burmese for a translated video. Preserve the original meaning and order."
            mode.contains("Subtitle",true) -> "Translate each line into concise Burmese subtitle text. Keep meaning clear and avoid unnecessarily long lines."
            else -> "Write clear, natural Burmese narration while preserving the source meaning and chronology."
        }
        batches.forEachIndexed { batchIndex, batch ->
            val input = JSONArray()
            batch.forEach { line ->
                input.put(JSONObject().put("index", line.index).put("start_ms", line.startMs).put("end_ms", line.endMs).put("text", line.text).put("speaker", line.speaker ?: ""))
            }
            val prompt = """
                You are a professional Burmese-language film adaptation writer.
                Write natural, clear Myanmar Unicode Burmese for spoken narration.
                Project title: $title
                Workflow: $mode
                Task rules: $modeInstruction
                Preserve original order, names and speaker identity.
                Do not output Chinese, Thai, Latin transliteration or explanations.
                Keep every input index in the JSON response and do not invent facts.
                Previous Burmese continuity context: $previousContext
                Return ONLY JSON: {"segments":[{"index":0,"burmese_text":"..."}]}
                Input segments:
                $input
            """.trimIndent()
            val payload = JSONObject()
                .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))))
                .put("generationConfig", JSONObject().put("temperature", 0.55).put("responseMimeType", "application/json"))
            val request = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent?key=" + apiKey)
                .post(payload.toString().toRequestBody("application/json".toMediaType())).build()
            val responseJson = http.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) throw ProviderException("Gemini script failed (" + response.code + "): " + body.take(700))
                JSONObject(body)
            }
            val raw = responseJson.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")
                ?.optJSONArray("parts")?.optJSONObject(0)?.optString("text")
                ?: throw ProviderException("Gemini က Script မထုတ်ပေးခဲ့ပါ။")
            val parsed = runCatching { JSONObject(raw) }.getOrElse { throw ProviderException("Gemini JSON format မမှန်ပါ။") }
            val segments = parsed.optJSONArray("segments") ?: throw ProviderException("Gemini response မှာ segments မပါပါ။")
            val byIndex = (0 until segments.length()).associate { i ->
                val item = segments.getJSONObject(i)
                item.optInt("index") to item.optString("burmese_text")
            }
            batch.forEach { line ->
                val text = byIndex[line.index].orEmpty().trim()
                if (text.isBlank()) throw ProviderException("Scene " + (line.index + 1) + " အတွက် မြန်မာ Script မထွက်ပါ။")
                if (text.none { it.code in 0x1000..0x109F || it.code in 0xAA60..0xAA7F || it.code in 0xA9E0..0xA9FF }) {
                    throw ProviderException("Scene " + (line.index + 1) + " မှာ မြန်မာ Unicode မတွေ့ပါ။")
                }
                if (text.any { it.code in 0x4E00..0x9FFF || it.code in 0x3400..0x4DBF }) {
                    throw ProviderException("Scene " + (line.index + 1) + " မှာ Chinese character တွေ့ပါတယ်။")
                }
                output += BurmeseScriptLine(line.index, line.startMs, line.endMs, line.text, text, line.speaker)
            }
            previousContext = output.takeLast(3).joinToString(" | ") { it.burmeseText }
            onProgress(batchIndex + 1, batches.size)
        }
        output
    }
}
