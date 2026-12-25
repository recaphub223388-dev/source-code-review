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
        val descriptor=context.contentResolver.openFileDescriptor(source,"r") ?: error("Video ဖိုင်ကိုဖွင့်မရပါ။")
        try{
            extractor.setDataSource(descriptor.fileDescriptor)
            val track=(0 until extractor.trackCount).firstOrNull{extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/")==true} ?: return@withContext null
            extractor.selectTrack(track)
            val format=extractor.getTrackFormat(track)
            codec=MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(format,null,null,0);codec.start()
            var inputDone=false;var outputDone=false
            var rate=runCatching{format.getInteger(MediaFormat.KEY_SAMPLE_RATE)}.getOrDefault(44100)
            var sourceChannels=runCatching{format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)}.getOrDefault(2)
            var outputChannels=sourceChannels.coerceAtMost(2)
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
                            sourceChannels=decoded.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            outputChannels=sourceChannels.coerceAtMost(2)
                            encoding=runCatching{decoded.getInteger(MediaFormat.KEY_PCM_ENCODING)}.getOrDefault(2)
                        }
                        outIndex>=0->{
                            val buffer=codec.getOutputBuffer(outIndex)!!
                            if(info.size>0){
                                buffer.position(info.offset);buffer.limit(info.offset+info.size)
                                val data=ByteArray(info.size);buffer.get(data)
                                val pcm16=toPcm16(data,encoding)
                                if(sourceChannels>2) out.write(downmixToStereo(pcm16,sourceChannels))
                                else out.write(pcm16)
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
                out.write("WAVEfmt ".toByteArray());writeInt(out,16);writeShort(out,1);writeShort(out,outputChannels)
                writeInt(out,rate);writeInt(out,rate.toLong()*outputChannels*2L);writeShort(out,outputChannels*2);writeShort(out,16)
                out.write("data".toByteArray());writeInt(out,dataSize)
            }
            output
        }finally{runCatching{codec?.stop()};codec?.release();descriptor.close();extractor.release()}
    }
    private fun toPcm16(data:ByteArray,encoding:Int):ByteArray=when(encoding){
        4->{
            val floats=ByteBuffer.wrap(data).order(ByteOrder.nativeOrder()).asFloatBuffer()
            val pcm=ByteBuffer.allocate(floats.remaining()*2).order(ByteOrder.LITTLE_ENDIAN)
            while(floats.hasRemaining())pcm.putShort((floats.get().coerceIn(-1f,1f)*32767f).toInt().toShort())
            pcm.array()
        }
        3->{
            val pcm=ByteArray(data.size*2)
            data.forEachIndexed{i,sample->
                val value=((sample.toInt() and 255)-128) shl 8
                pcm[i*2]=(value and 255).toByte();pcm[i*2+1]=((value shr 8) and 255).toByte()
            }
            pcm
        }
        else->data
    }
    private fun downmixToStereo(pcm:ByteArray,channels:Int):ByteArray{
        val frameBytes=channels*2;val frames=pcm.size/frameBytes
        val input=ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        val output=ByteBuffer.allocate(frames*4).order(ByteOrder.LITTLE_ENDIAN)
        repeat(frames){
            val samples=IntArray(channels){input.short.toInt()}
            val center=if(channels==3||channels==5||channels>=6)samples[2]*0.707 else 0.0
            val lfe=if(channels>=6)samples[3]*0.5 else 0.0
            val leftSurround=when{channels==4->samples[2]*0.707;channels>=5->samples[channels-2]*0.707;else->0.0}
            val rightSurround=when{channels==4->samples[3]*0.707;channels>=5->samples[channels-1]*0.707;else->0.0}
            val left=(samples[0]+center+leftSurround+lfe).toInt().coerceIn(-32768,32767)
            val right=(samples[1]+center+rightSurround+lfe).toInt().coerceIn(-32768,32767)
            output.putShort(left.toShort());output.putShort(right.toShort())
        }
        return output.array()
    }
    private fun writeInt(out:RandomAccessFile,v:Long){out.write((v and 255).toInt());out.write(((v shr 8) and 255).toInt());out.write(((v shr 16) and 255).toInt());out.write(((v shr 24) and 255).toInt())}
    private fun writeInt(out:RandomAccessFile,v:Int)=writeInt(out,v.toLong())
    private fun writeShort(out:RandomAccessFile,v:Int){out.write(v and 255);out.write((v shr 8) and 255)}
}
