package com.recapflow.mm.media

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

object Mp4MuxExporter {
    suspend fun videoDurationMs(context:Context,uri:Uri):Long=withContext(Dispatchers.IO){
        val retriever=MediaMetadataRetriever()
        try { retriever.setDataSource(context,uri); retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: error("Video duration မဖတ်နိုင်ပါ။") }
        finally { retriever.release() }
    }

    suspend fun export(context:Context,video:Uri,mixedWav:File,output:File,onProgress:(Int)->Unit={}):File=withContext(Dispatchers.IO){
        val audioOnly=File(output.parentFile,output.nameWithoutExtension+"_audio.mp4")
        val videoExtractor=MediaExtractor()
        val audioExtractor=MediaExtractor()
        var muxer:MediaMuxer?=null
        var descriptor:android.os.ParcelFileDescriptor?=null
        try {
            encodeAac(mixedWav,audioOnly)
            descriptor=context.contentResolver.openFileDescriptor(video,"r") ?: error("Video ဖိုင်ကိုဖွင့်မရပါ။")
            videoExtractor.setDataSource(descriptor!!.fileDescriptor)
            audioExtractor.setDataSource(audioOnly.absolutePath)
            val videoTrack=(0 until videoExtractor.trackCount).firstOrNull{videoExtractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/")==true} ?: error("Video track မတွေ့ပါ။")
            val audioTrack=(0 until audioExtractor.trackCount).firstOrNull{audioExtractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/")==true} ?: error("AAC audio track မတွေ့ပါ။")
            val videoFormat=videoExtractor.getTrackFormat(videoTrack)
            val audioFormat=audioExtractor.getTrackFormat(audioTrack)
            videoExtractor.selectTrack(videoTrack);audioExtractor.selectTrack(audioTrack)
            output.parentFile?.mkdirs();if(output.exists())output.delete()
            muxer=MediaMuxer(output.absolutePath,MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outVideo=muxer.addTrack(videoFormat);val outAudio=muxer.addTrack(audioFormat)
            val rotation=runCatching{videoFormat.getInteger("rotation-degrees")}.getOrDefault(0)
            if(rotation!=0)muxer.setOrientationHint(rotation)
            muxer.start()
            var vDone=false;var aDone=false
            var buffer=ByteBuffer.allocateDirect(if(Build.VERSION.SDK_INT>=28) 4*1024*1024 else 16*1024*1024)
            val info=MediaCodec.BufferInfo()
            while(!vDone || !aDone){
                val chooseVideo=when{vDone->false;aDone->true;else->videoExtractor.sampleTime<=audioExtractor.sampleTime}
                val extractor=if(chooseVideo)videoExtractor else audioExtractor
                if((chooseVideo&&vDone)||(!chooseVideo&&aDone))continue
                val size=if(Build.VERSION.SDK_INT>=28) extractor.sampleSize else buffer.capacity().toLong()
                if(size<0){if(chooseVideo)vDone=true else aDone=true;continue}
                if(size>buffer.capacity())buffer=ByteBuffer.allocateDirect(size.toInt())
                buffer.clear()
                val read=extractor.readSampleData(buffer,0)
                if(read<0){if(chooseVideo)vDone=true else aDone=true;continue}
                buffer.position(0);buffer.limit(read)
                info.offset=0;info.size=read;info.presentationTimeUs=extractor.sampleTime;info.flags=extractor.sampleFlags
                muxer.writeSampleData(if(chooseVideo)outVideo else outAudio,buffer,info)
                if(chooseVideo){onProgress((extractor.sampleTime*100/(videoDurationUs(videoExtractor,videoFormat).coerceAtLeast(1))).toInt().coerceIn(0,99))}
                extractor.advance()
            }
            muxer.stop()
            check(output.exists()&&output.length()>0){"MP4 output မထွက်လာပါ။"}
            onProgress(100)
            output
        } finally {
            runCatching{muxer?.release()};videoExtractor.release();audioExtractor.release();runCatching{descriptor?.close()};audioOnly.delete()
        }
    }

    private fun videoDurationUs(extractor:MediaExtractor,format:MediaFormat):Long =
        runCatching{format.getLong(MediaFormat.KEY_DURATION)}.getOrDefault(1L)

    private fun encodeAac(wav:File,output:File){
        require(wav.isFile&&wav.length()>44){"Mixed WAV မရှိပါ။"}
        if(output.exists()) output.delete()
        val format=MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC,TimelineMixer.OUTPUT_RATE,TimelineMixer.OUTPUT_CHANNELS)
        format.setInteger(MediaFormat.KEY_AAC_PROFILE,MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        format.setInteger(MediaFormat.KEY_BIT_RATE,192000);format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE,65536)
        val codec=MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        var muxer:MediaMuxer?=null
        try{
            codec.configure(format,null,null,MediaCodec.CONFIGURE_FLAG_ENCODE);codec.start()
            muxer=MediaMuxer(output.absolutePath,MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var track=-1;var muxerStarted=false;var inputDone=false;var outputDone=false;var totalBytes=0L
            FileInputStream(wav).use{input->
                input.skip(44)
                val info=MediaCodec.BufferInfo()
                while(!outputDone){
                    if(!inputDone){
                        val inputIndex=codec.dequeueInputBuffer(10_000)
                        if(inputIndex>=0){
                            val inBuffer=codec.getInputBuffer(inputIndex)!!
                            inBuffer.clear()
                            val temp=ByteArray(minOf(inBuffer.remaining(),65536))
                            var count=0
                            var reachedEof=false
                            while(count<temp.size && !reachedEof){
                                val n=input.read(temp,count,temp.size-count)
                                if(n<0) reachedEof=true else if(n==0) break else count+=n
                            }
                            val pts=totalBytes*1_000_000L/(TimelineMixer.OUTPUT_RATE*TimelineMixer.OUTPUT_CHANNELS*2L)
                            if(count<=0){
                                codec.queueInputBuffer(inputIndex,0,0,pts,MediaCodec.BUFFER_FLAG_END_OF_STREAM);inputDone=true
                            }else{
                                val aligned=count-(count%4)
                                inBuffer.put(temp,0,aligned)
                                val flags=if(reachedEof) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                                codec.queueInputBuffer(inputIndex,0,aligned,pts,flags);totalBytes+=aligned
                                if(flags!=0) inputDone=true
                            }
                        }
                    }
                    val outputIndex=codec.dequeueOutputBuffer(info,10_000)
                    when{
                        outputIndex==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED->{track=muxer.addTrack(codec.outputFormat);muxer.start();muxerStarted=true}
                        outputIndex>=0->{
                            val outBuffer=codec.getOutputBuffer(outputIndex)!!
                            if(info.size>0&&muxerStarted){outBuffer.position(info.offset);outBuffer.limit(info.offset+info.size);muxer.writeSampleData(track,outBuffer,info)}
                            if(info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM!=0)outputDone=true
                            codec.releaseOutputBuffer(outputIndex,false)
                        }
                    }
                }
            }
            check(muxerStarted){"AAC encoder output format မရပါ။"}
            muxer.stop()
        }finally{runCatching{codec.stop()};codec.release();runCatching{muxer?.release()}}
    }
}
