package com.recapflow.mm.providers.tts

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Base64
import com.recapflow.mm.pipeline.ProviderException
import com.recapflow.mm.pipeline.GeneratedClip
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

class EdgeTtsClient(private val http:OkHttpClient=OkHttpClient.Builder().callTimeout(180,TimeUnit.SECONDS).build()){
    suspend fun synthesizeToWav(text:String,voice:String,rate:Float,serverUrl:String,output:File):GeneratedClip=withContext(Dispatchers.IO){
        if(serverUrl.isBlank())throw ProviderException("Edge TTS server URL မထည့်ရသေးပါ။")
        val ratePct=((rate-1f)*100).toInt()
        val rateString=if(ratePct>=0)"+$ratePct%" else "$ratePct%"
        val body=JSONObject().put("text",text).put("voice",voice).put("rate",rateString)
        val request=Request.Builder().url(serverUrl.trimEnd('/')+"/tts")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        val bytes=http.newCall(request).execute().use{response->
            val data=response.body?.bytes()?:ByteArray(0)
            if(!response.isSuccessful)throw ProviderException("Edge TTS failed ("+response.code+"): "+String(data).take(300))
            val type=response.header("Content-Type").orEmpty()
            if(data.size<256||type.contains("json",true)||type.contains("html",true))throw ProviderException("Edge TTS က အသံဖိုင်မှန် မပေးပါ။")
            data
        }
        output.parentFile?.mkdirs()
        val mp3=File(output.parentFile,output.nameWithoutExtension+".mp3")
        mp3.writeBytes(bytes)
        Mp3PcmDecoder.decode(mp3,output)
        val info=readWavInfo(output)
        GeneratedClip(-1,0L,output,(output.length()-44L)*1000L/(info.first.toLong()*info.second*2L))
    }
    private fun readWavInfo(file:File):Pair<Int,Int>{
        val b=ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        return b.getInt(24) to b.getShort(22).toInt()
    }
}

private object Mp3PcmDecoder{
    fun decode(input:File,output:File){
        val extractor=MediaExtractor()
        var codec:MediaCodec?=null
        val raw=File(output.parentFile,output.name+".pcm")
        try{
            extractor.setDataSource(input.absolutePath)
            val track=(0 until extractor.trackCount).firstOrNull{extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/")==true}
                ?:throw ProviderException("Edge TTS audio stream မဖတ်နိုင်ပါ။")
            extractor.selectTrack(track)
            val format=extractor.getTrackFormat(track)
            codec=MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(format,null,null,0);codec.start()
            var inputDone=false;var outputDone=false
            var sampleRate=24000;var channels=1;var pcmEncoding=MediaCodecInfoCompat.PCM_16BIT
            FileOutputStream(raw).use{out->
                val info=MediaCodec.BufferInfo()
                while(!outputDone){
                    if(!inputDone){
                        val idx=codec.dequeueInputBuffer(10_000)
                        if(idx>=0){
                            val buffer=codec.getInputBuffer(idx)!!;buffer.clear()
                            val size=extractor.readSampleData(buffer,0)
                            if(size<0){codec.queueInputBuffer(idx,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM);inputDone=true}
                            else{codec.queueInputBuffer(idx,0,size,extractor.sampleTime,extractor.sampleFlags);extractor.advance()}
                        }
                    }
                    val outIndex=codec.dequeueOutputBuffer(info,10_000)
                    when{
                        outIndex==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED->{
                            val o=codec.outputFormat
                            sampleRate=o.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            channels=o.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            pcmEncoding=runCatching{o.getInteger(MediaFormat.KEY_PCM_ENCODING)}.getOrDefault(MediaCodecInfoCompat.PCM_16BIT)
                        }
                        outIndex>=0->{
                            val buffer=codec.getOutputBuffer(outIndex)!!
                            if(info.size>0){
                                buffer.position(info.offset);buffer.limit(info.offset+info.size)
                                val data=ByteArray(info.size);buffer.get(data)
                                if(pcmEncoding==MediaCodecInfoCompat.PCM_FLOAT){
                                    val floats=ByteBuffer.wrap(data).order(ByteOrder.nativeOrder()).asFloatBuffer()
                                    val pcm=ByteBuffer.allocate(floats.remaining()*2).order(ByteOrder.LITTLE_ENDIAN)
                                    while(floats.hasRemaining())pcm.putShort((floats.get().coerceIn(-1f,1f)*32767f).toInt().toShort())
                                    out.write(pcm.array())
                                }else out.write(data)
                            }
                            if(info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM!=0)outputDone=true
                            codec.releaseOutputBuffer(outIndex,false)
                        }
                    }
                }
            }
            val pcm=raw.readBytes()
            output.parentFile?.mkdirs()
            FileOutputStream(output).use{out->
                out.write("RIFF".toByteArray());writeInt(out,36+pcm.size)
                out.write("WAVEfmt ".toByteArray());writeInt(out,16);writeShort(out,1);writeShort(out,channels)
                writeInt(out,sampleRate);writeInt(out,sampleRate*channels*2);writeShort(out,channels*2);writeShort(out,16)
                out.write("data".toByteArray());writeInt(out,pcm.size);out.write(pcm)
            }
        }finally{runCatching{codec?.stop()};codec?.release();extractor.release();raw.delete()}
    }
    private fun writeInt(out:FileOutputStream,v:Int){out.write(v and 255);out.write((v shr 8) and 255);out.write((v shr 16) and 255);out.write((v shr 24) and 255)}
    private fun writeShort(out:FileOutputStream,v:Int){out.write(v and 255);out.write((v shr 8)and 255)}
}
private object MediaCodecInfoCompat{const val PCM_16BIT=2;const val PCM_FLOAT=4}
