package com.recapflow.mm.providers.tts

import android.util.Base64
import com.recapflow.mm.pipeline.BurmeseScriptLine
import com.recapflow.mm.pipeline.ProviderException
import com.recapflow.mm.pipeline.GeneratedClip
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import java.security.MessageDigest
import java.io.RandomAccessFile

class GeminiTtsClient(
    private val http: OkHttpClient = OkHttpClient.Builder().callTimeout(180,TimeUnit.SECONDS).build(),
    private val model: String = "gemini-2.5-flash-preview-tts"
) {
    suspend fun synthesize(text: String, apiKey: String, voiceName: String, output: File): GeneratedClip = withContext(Dispatchers.IO) {
        require(text.isNotBlank()) { "TTS text ဗလာဖြစ်နေပါတယ်။" }
        require(apiKey.isNotBlank()) { "Gemini API key မရှိပါ။" }
        val prompt = JSONObject()
            .put("contents",JSONArray().put(JSONObject().put("parts",JSONArray().put(JSONObject().put("text",text)))))
            .put("generationConfig",JSONObject()
                .put("responseModalities",JSONArray().put("AUDIO"))
                .put("speechConfig",JSONObject().put("voiceConfig",JSONObject()
                    .put("prebuiltVoiceConfig",JSONObject().put("voiceName",voiceName)))))
        val request=Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/"+model+":generateContent?key="+apiKey)
            .post(prompt.toString().toRequestBody("application/json".toMediaType())).build()
        val payload=http.newCall(request).execute().use { response ->
            val body=response.body?.string().orEmpty()
            if(!response.isSuccessful) throw ProviderException("Gemini TTS failed ("+response.code+"): "+body.take(600))
            JSONObject(body)
        }
        val inline=payload.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")
            ?.optJSONArray("parts")?.let { parts ->
                (0 until parts.length()).map { parts.getJSONObject(it) }.firstOrNull { it.has("inlineData") }?.optJSONObject("inlineData")
            } ?: throw ProviderException("Gemini TTS audio data မရပါ။")
        val encoded=inline.optString("data")
        if(encoded.isBlank()) throw ProviderException("Gemini TTS audio ဗလာဖြစ်နေပါတယ်။")
        val bytes=Base64.decode(encoded,Base64.DEFAULT)
        val mime=inline.optString("mimeType")
        output.parentFile?.mkdirs()
        var sampleRate=Regex("rate=(\\d+)").find(mime)?.groupValues?.get(1)?.toIntOrNull() ?: 24000
        if(mime.contains("wav",true)) {
            output.writeBytes(bytes)
            if(bytes.size>=28) sampleRate=java.nio.ByteBuffer.wrap(bytes,24,4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
        } else writePcmWav(output,bytes,sampleRate,1)
        val headerBytes=if(mime.contains("wav",true)) 44L else 44L
        val duration=if(output.length()>headerBytes) ((output.length()-headerBytes)*1000L/(sampleRate.toLong()*2L)) else 0L
        GeneratedClip(-1,0L,output,duration)
    }

    private fun writePcmWav(file: File, pcm: ByteArray, sampleRate: Int, channels: Int) {
        val bits=16
        val byteRate=sampleRate*channels*bits/8
        FileOutputStream(file).use { out ->
            out.write("RIFF".toByteArray(Charsets.US_ASCII))
            writeInt(out,36+pcm.size)
            out.write("WAVEfmt ".toByteArray(Charsets.US_ASCII))
            writeInt(out,16); writeShort(out,1); writeShort(out,channels)
            writeInt(out,sampleRate); writeInt(out,byteRate); writeShort(out,channels*bits/8); writeShort(out,bits)
            out.write("data".toByteArray(Charsets.US_ASCII)); writeInt(out,pcm.size); out.write(pcm)
        }
    }
    private fun writeInt(out: FileOutputStream,v:Int){ out.write(v and 255);out.write((v shr 8) and 255);out.write((v shr 16) and 255);out.write((v shr 24) and 255) }
    private fun writeShort(out: FileOutputStream,v:Int){ out.write(v and 255);out.write((v shr 8) and 255) }
}

class TtsBatchService(private val client: GeminiTtsClient = GeminiTtsClient()) {
    suspend fun generate(
        lines: List<BurmeseScriptLine>, apiKey: String, outputDir: File,
        voiceFor: (BurmeseScriptLine) -> String,
        concurrency: Int = 2, onProgress: (Int,Int) -> Unit = { _, _ -> },
        provider: String = "GEMINI", edgeServerUrl: String = ""
    ): List<GeneratedClip> = coroutineScope {
        val semaphore=Semaphore(concurrency.coerceIn(1,3))
        var finished=0
        val clips=lines.map { line ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    val file=File(outputDir,"scene_"+line.index.toString().padStart(5,'0')+".wav")
                    val voice=voiceFor(line)
                    val fingerprint=sha256(line.burmeseText+"|"+voice+"|"+provider+"|"+edgeServerUrl+"|1.0")
                    val meta=File(file.absolutePath+".meta")
                    val cached=if(file.isFile&&file.length()>44L&&meta.isFile&&runCatching{meta.readText()==fingerprint}.getOrDefault(false)) {
                        runCatching{readCachedClip(file,line.index,line.startMs)}.getOrNull()
                    } else null
                    val clip=cached ?: if(provider.equals("EDGE",true)) {
                        EdgeTtsClient().synthesizeToWav(line.burmeseText,voice,1.0f,edgeServerUrl,file)
                    } else client.synthesize(line.burmeseText,apiKey,voice,file).also { meta.writeText(fingerprint) }
                    if(cached!=null && !meta.exists()) meta.writeText(fingerprint)
                    if(provider.equals("EDGE",true)&&cached==null) meta.writeText(fingerprint)
                    synchronized(this@TtsBatchService) { finished++; onProgress(finished,lines.size) }
                    clip.copy(sceneIndex=line.index,startMs=line.startMs)
                }
            }
        }.awaitAll()
        clips.sortedBy { it.sceneIndex }
    }
    private fun sha256(value:String):String=MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString(""){"%02x".format(it)}
    private fun readCachedClip(file:File,index:Int,startMs:Long):GeneratedClip {
        RandomAccessFile(file,"r").use { raf ->
            raf.seek(22);val channels=java.lang.Short.toUnsignedInt(java.lang.Short.reverseBytes(raf.readShort()))
            raf.seek(24);val rate=Integer.reverseBytes(raf.readInt())
            raf.seek(34);val bits=java.lang.Short.toUnsignedInt(java.lang.Short.reverseBytes(raf.readShort()))
            require(channels in 1..2 && rate>0 && bits==16)
            val duration=(raf.length()-44L)*1000L/(rate.toLong()*channels*bits/8)
            return GeneratedClip(index,startMs,file,duration)
        }
    }
}
