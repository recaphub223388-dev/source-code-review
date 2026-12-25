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
                Convert each input line into a concise, speakable Burmese line.
                Preserve original order, meaning, names and speaker identity.
                Do not output Chinese, Thai, Latin transliteration or explanations.
                Do not merge or omit scenes. Keep each line index unchanged.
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
                output += BurmeseScriptLine(line.index, line.startMs, line.endMs, line.text, text, line.speaker)
            }
            onProgress(batchIndex + 1, batches.size)
        }
        output
    }
}
