package com.recapflow.mm.media

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

object OriginalAudioDecoder {
    suspend fun decode(context:Context,source:Uri,output:File):File?=withContext(Dispatchers.IO){
        val extractor=MediaExtractor();var codec:MediaCodec?=null
        val raw=File(output.parentFile,output.name+".pcm")
        try{
            context.contentResolver.openFileDescriptor(source,"r")?.use{extractor.setDataSource(it.fileDescriptor)} ?: error("Video ဖိုင်ကိုဖွင့်မရပါ။")
            val track=(0 until extractor.trackCount).firstOrNull{extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/")==true} ?: return@withContext null
            extractor.selectTrack(track)
            val format=extractor.getTrackFormat(track)
            codec=MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(format,null,null,0);codec.start()
            var inputDone=false;var outputDone=false;var rate=44100;var channels=2;var encoding=2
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
                            val o=codec.outputFormat;rate=o.getInteger(MediaFormat.KEY_SAMPLE_RATE);channels=o.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            encoding=runCatching{o.getInteger(MediaFormat.KEY_PCM_ENCODING)}.getOrDefault(2)
                        }
                        outIndex>=0->{
                            val buffer=codec.getOutputBuffer(outIndex)!!
                            if(info.size>0){
                                buffer.position(info.offset);buffer.limit(info.offset+info.size)
                                val data=ByteArray(info.size);buffer.get(data)
                                when(encoding){
                                    4->{val floats=ByteBuffer.wrap(data).order(ByteOrder.nativeOrder()).asFloatBuffer();val pcm=ByteBuffer.allocate(floats.remaining()*2).order(ByteOrder.LITTLE_ENDIAN);while(floats.hasRemaining())pcm.putShort((floats.get().coerceIn(-1f,1f)*32767f).toInt().toShort());out.write(pcm.array())}
                                    3->{data.forEach{out.write(((it.toInt() and 255)-128 shl 8) and 255);out.write((((it.toInt() and 255)-128) shr 8) and 255)}}
                                    else->out.write(data)
                                }
                            }
                            if(info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM!=0)outputDone=true
                            codec.releaseOutputBuffer(outIndex,false)
                        }
                    }
                }
            }
            if(!raw.exists()||raw.length()==0L)return@withContext null
            val pcmSize=raw.length()
            require(pcmSize<=0x7FFFFFFFL) { "Original audio WAV size က 2GB ကျော်နေပါတယ်။" }
            output.parentFile?.mkdirs()
            FileOutputStream(output).use{out->
                out.write("RIFF".toByteArray());writeInt(out,36+pcmSize.toInt());out.write("WAVEfmt ".toByteArray());writeInt(out,16)
                writeShort(out,1);writeShort(out,channels);writeInt(out,rate);writeInt(out,rate*channels*2);writeShort(out,channels*2);writeShort(out,16)
                out.write("data".toByteArray());writeInt(out,pcmSize.toInt())
                raw.inputStream().use{input->input.copyTo(out,1024*1024)}
            }
            output
        }finally{runCatching{codec?.stop()};codec?.release();extractor.release();raw.delete()}
    }
    private fun writeInt(out:FileOutputStream,v:Int){out.write(v and 255);out.write((v shr 8) and 255);out.write((v shr 16) and 255);out.write((v shr 24) and 255)}
    private fun writeShort(out:FileOutputStream,v:Int){out.write(v and 255);out.write((v shr 8) and 255)}
}
