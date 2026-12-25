package com.recapflow.mm.providers.asr

import com.recapflow.mm.pipeline.ProviderException
import com.recapflow.mm.pipeline.TranscriptLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

class AssemblyAiClient(
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(60, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(0, TimeUnit.MILLISECONDS).build()
) {
    suspend fun transcribe(audio: File, apiKey: String, onUploadProgress: (Int) -> Unit = {}, onStatus: (String) -> Unit = {}): List<TranscriptLine> = withContext(Dispatchers.IO) {
        require(apiKey.isNotBlank()) { "AssemblyAI API key မထည့်ရသေးပါ။" }
        require(audio.isFile && audio.length() > 0L) { "Audio file မရှိပါ သို့မဟုတ် ဗလာဖြစ်နေပါတယ်။" }
        onStatus("AssemblyAI သို့ audio upload လုပ်နေပါတယ်")
        val uploadBody = object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = audio.length()
            override fun writeTo(sink: BufferedSink) {
                audio.inputStream().use { input ->
                    val buffer = ByteArray(256 * 1024)
                    var sent = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        sink.write(buffer, 0, count)
                        sent += count
                        onUploadProgress(((sent * 100) / audio.length()).toInt().coerceIn(0, 100))
                    }
                }
            }
        }
        val uploadRequest = Request.Builder().url("https://api.assemblyai.com/v2/upload")
            .header("Authorization", apiKey).post(uploadBody).build()
        val uploadUrl = http.newCall(uploadRequest).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw ProviderException("AssemblyAI upload failed (" + response.code + "): " + body.take(500))
            JSONObject(body).optString("upload_url").takeIf { it.isNotBlank() }
                ?: throw ProviderException("AssemblyAI upload response မှာ upload_url မပါပါ။")
        }
        onStatus("AssemblyAI transcription job စတင်နေပါတယ်")
        val createPayload = JSONObject().put("audio_url", uploadUrl).put("language_detection", true)
            .put("speech_models", org.json.JSONArray().put("universal-2"))\n            .put("speaker_labels", true)
        val createRequest = Request.Builder().url("https://api.assemblyai.com/v2/transcript")
            .header("Authorization", apiKey)
            .post(createPayload.toString().toRequestBody("application/json".toMediaType())).build()
        val transcriptId = http.newCall(createRequest).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw ProviderException("AssemblyAI job create failed (" + response.code + "): " + body.take(700))
            JSONObject(body).optString("id").takeIf { it.isNotBlank() }
                ?: throw ProviderException("AssemblyAI က job ID မပေးခဲ့ပါ။")
        }
        val deadline = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(180)
        var result: JSONObject? = null
        while (System.currentTimeMillis() < deadline) {
            delay(4_000)
            val poll = Request.Builder().url("https://api.assemblyai.com/v2/transcript/" + transcriptId)
                .header("Authorization", apiKey).get().build()
            val payload = http.newCall(poll).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) throw ProviderException("AssemblyAI polling failed (" + response.code + "): " + body.take(500))
                JSONObject(body)
            }
            when (payload.optString("status")) {
                "completed" -> { result = payload; break }
                "error" -> throw ProviderException("AssemblyAI transcription error: " + payload.optString("error"))
                "queued", "processing" -> onStatus("AssemblyAI transcription လုပ်နေပါတယ်…")
                else -> throw ProviderException("AssemblyAI က မသိတဲ့ job status ပြန်ပေးပါတယ်။")
            }
        }
        val completed = result ?: throw ProviderException("AssemblyAI transcription အချိန်ကျော်သွားပါတယ်။")
        val utterances = completed.optJSONArray("utterances")
        if (utterances != null && utterances.length() > 0) {
            (0 until utterances.length()).map { i ->
                val u = utterances.getJSONObject(i)
                TranscriptLine(i, u.optLong("start"), u.optLong("end"), u.optString("text"), u.optString("speaker").ifBlank { null })
            }
        } else {
            val words=completed.optJSONArray("words")
            if(words==null || words.length()==0) throw ProviderException("AssemblyAI က timestamp ပါတဲ့ utterance/word data မပေးပါ။")
            val lines=mutableListOf<TranscriptLine>()
            val text=StringBuilder()
            var start=0L;var end=0L;var speaker:String?=null;var count=0
            fun flush(){
                val value=text.toString().trim()
                if(value.isNotBlank()) lines += TranscriptLine(lines.size,start,end,value,speaker)
                text.clear();count=0;speaker=null
            }
            for(i in 0 until words.length()){
                val word=words.getJSONObject(i)
                val token=word.optString("text").trim()
                if(token.isBlank()) continue
                val wordStart=word.optLong("start");val wordEnd=word.optLong("end")
                val nextSpeaker=word.optString("speaker").ifBlank{null}
                val pause=end>0L && wordStart-end>750L
                val speakerChange=speaker!=null && nextSpeaker!=null && speaker!=nextSpeaker
                if(text.isNotEmpty() && (pause || speakerChange || count>=14)) flush()
                if(text.isEmpty()) { start=wordStart;speaker=nextSpeaker }
                if(text.isNotEmpty()) text.append(' ')
                text.append(token);end=wordEnd;count++
                if(token.endsWith(".")||token.endsWith("?")||token.endsWith("!")) flush()
            }
            flush()
            if(lines.isEmpty()) throw ProviderException("AssemblyAI transcript မှာ အသုံးပြုနိုင်တဲ့ timestamp မရှိပါ။")
            lines
        }
    }
}
