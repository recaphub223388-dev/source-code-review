package com.recapflow.mm.media

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

object OriginalAudioDecoder {
    suspend fun decode(context:Context,source:Uri,output:File):File?=withContext(Dispatchers.IO){
        val extractor=MediaExtractor();var codec:MediaCodec?=null
        try{
            context.contentResolver.openFileDescriptor(source,"r")?.use{extractor.setDataSource(it.fileDescriptor)} ?: error("Video ဖိုင်ကိုဖွင့်မရပါ။")
            val track=(0 until extractor.trackCount).firstOrNull{extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/")==true} ?: return@withContext null
            extractor.selectTrack(track)
            val format=extractor.getTrackFormat(track)
            codec=MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(format,null,null,0);codec.start()
            var inputDone=false;var outputDone=false
            var rate=runCatching{format.getInteger(MediaFormat.KEY_SAMPLE_RATE)}.getOrDefault(44100)
            var channels=runCatching{format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)}.getOrDefault(2)
            var encoding=2
            output.parentFile?.mkdirs()
            RandomAccessFile(output,"rw").use{out->
                out.setLength(0);out.write(ByteArray(44))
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
                            val decoded=codec.outputFormat
                            rate=decoded.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            channels=decoded.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            encoding=runCatching{decoded.getInteger(MediaFormat.KEY_PCM_ENCODING)}.getOrDefault(2)
                        }
                        outIndex>=0->{
                            val buffer=codec.getOutputBuffer(outIndex)!!
                            if(info.size>0){
                                buffer.position(info.offset);buffer.limit(info.offset+info.size)
                                val data=ByteArray(info.size);buffer.get(data)
                                when(encoding){
                                    4->{
                                        val floats=ByteBuffer.wrap(data).order(ByteOrder.nativeOrder()).asFloatBuffer()
                                        val pcm=ByteBuffer.allocate(floats.remaining()*2).order(ByteOrder.LITTLE_ENDIAN)
                                        while(floats.hasRemaining())pcm.putShort((floats.get().coerceIn(-1f,1f)*32767f).toInt().toShort())
                                        out.write(pcm.array())
                                    }
                                    3->{
                                        data.forEach{sample->
                                            val value=((sample.toInt() and 255)-128) shl 8
                                            out.write(value and 255);out.write((value shr 8) and 255)
                                        }
                                    }
                                    else->out.write(data)
                                }
                            }
                            if(info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM!=0)outputDone=true
                            codec.releaseOutputBuffer(outIndex,false)
                        }
                    }
                }
                val dataSize=out.length()-44L
                require(dataSize>0L && dataSize<=0x7FFFFFFFL){"Original audio PCM size မမှန်ပါ။"}
                out.seek(0)
                out.write("RIFF".toByteArray());writeInt(out,36L+dataSize)
                out.write("WAVEfmt ".toByteArray());writeInt(out,16);writeShort(out,1);writeShort(out,channels)
                writeInt(out,rate);writeInt(out,rate.toLong()*channels*2L);writeShort(out,channels*2);writeShort(out,16)
                out.write("data".toByteArray());writeInt(out,dataSize)
            }
            output
        }finally{runCatching{codec?.stop()};codec?.release();extractor.release()}
    }
    private fun writeInt(out:RandomAccessFile,v:Long){out.write((v and 255).toInt());out.write(((v shr 8)and 255).toInt());out.write(((v shr 16)and 255).toInt());out.write(((v shr 24)and 255).toInt())}
    private fun writeInt(out:RandomAccessFile,v:Int)=writeInt(out,v.toLong())
    private fun writeShort(out:RandomAccessFile,v:Int){out.write(v and 255);out.write((v shr 8) and 255)}
}
