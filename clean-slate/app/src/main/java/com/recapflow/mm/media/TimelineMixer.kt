package com.recapflow.mm.media

import com.recapflow.mm.pipeline.GeneratedClip
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

object TimelineMixer {
    const val OUTPUT_RATE=48000
    const val OUTPUT_CHANNELS=2

    fun mix(clips:List<GeneratedClip>,durationMs:Long,output:File,backgroundFile:File?=null,backgroundVolume:Double=0.15,onProgress:(Int)->Unit={}):File {
        require(clips.isNotEmpty()) { "TTS clips မရှိပါ။" }
        require(durationMs>0) { "Video duration မမှန်ပါ။" }
        val readers=clips.sortedBy{it.startMs}.map { ClipReader(it) }
        val background=backgroundFile?.takeIf{it.isFile&&it.length()>44L}?.let{BackgroundReader(it)}
        try {
            readers.forEach { require(it.channels in 1..2 && it.bits==16) { "လက်ရှိ TTS timeline က 16-bit PCM WAV ကိုသာ လက်ခံပါတယ်။" } }
            readers.forEach { require(it.startMs+it.durationMs<=durationMs) { "Scene "+(it.index+1)+" အသံက Video အဆုံးထက်ကျော်နေပါတယ်။" } }
            output.parentFile?.mkdirs()
            val expectedBytes=durationMs*OUTPUT_RATE*OUTPUT_CHANNELS*2L/1000L+44L
            val freeBytes=output.parentFile?.usableSpace ?: output.usableSpace
            require(freeBytes>expectedBytes*1.12) { "Timeline WAV အတွက် storage မလုံလောက်ပါ။ လိုအပ်ချက်ခန့်မှန်း " + (expectedBytes/1_000_000L) + " MB ဖြစ်ပါတယ်။" }
            RandomAccessFile(output,"rw").use { out ->
                out.setLength(0); out.write(ByteArray(44))
                val totalFrames=durationMs*OUTPUT_RATE/1000L
                val blockFrames=4800
                var frameStart=0L
                var nextClip=0
                val active=mutableListOf<ClipReader>()
                while(frameStart<totalFrames) {
                    val count=min(blockFrames.toLong(),totalFrames-frameStart).toInt()
                    val mix=DoubleArray(count*OUTPUT_CHANNELS)
                    val blockStartMs=frameStart*1000.0/OUTPUT_RATE
                    val blockEndMs=(frameStart+count)*1000.0/OUTPUT_RATE
                    while(nextClip<readers.size && readers[nextClip].startMs<blockEndMs) active.add(readers[nextClip++])
                    active.removeAll { clip ->
                        val expired=clip.startMs+clip.durationMs<=blockStartMs
                        if(expired) clip.close()
                        expired
                    }
                    active.forEach { clip ->
                        val overlapStart=max(blockStartMs,clip.startMs.toDouble())
                        val overlapEnd=min(blockEndMs,(clip.startMs+clip.durationMs).toDouble())
                        if(overlapEnd<=overlapStart) return@forEach
                        val srcStart=((overlapStart-clip.startMs)*clip.sampleRate/1000.0).toInt().coerceAtLeast(0)
                        val srcEnd=ceil((overlapEnd-clip.startMs)*clip.sampleRate/1000.0).toInt()+2
                        val totalSourceFrames=((clip.file.length()-44L)/(clip.channels*2L)).toInt()
                        val srcCount=(min(srcEnd,totalSourceFrames)-srcStart).coerceAtLeast(0)
                        if(srcCount<=0) return@forEach
                        val bytes=ByteArray(srcCount*clip.channels*2)
                        clip.file.seek(44L+srcStart.toLong()*clip.channels*2L)
                        val got=runCatching{clip.file.readFully(bytes);bytes.size}.getOrDefault(-1)
                        if(got<=0) return@forEach
                        val availableFrames=got/(clip.channels*2)
                        val firstOut=max(0,((overlapStart-blockStartMs)*OUTPUT_RATE/1000.0).toInt())
                        val lastOut=min(count,ceil((overlapEnd-blockStartMs)*OUTPUT_RATE/1000.0).toInt())
                        for(outFrame in firstOut until lastOut) {
                            val globalMs=blockStartMs+outFrame*1000.0/OUTPUT_RATE
                            val sourcePosition=(globalMs-clip.startMs)*clip.sampleRate/1000.0-srcStart
                            val i0=sourcePosition.toInt().coerceIn(0,max(0,availableFrames-1))
                            val i1=min(availableFrames-1,i0+1)
                            val fraction=(sourcePosition-i0).coerceIn(0.0,1.0)
                            fun sample(frame:Int):Double {
                                val base=frame*clip.channels*2
                                val left=((bytes[base+1].toInt() shl 8) or (bytes[base].toInt() and 255)).toShort().toInt()
                                if(clip.channels==1) return left.toDouble()
                                val right=((bytes[base+3].toInt() shl 8) or (bytes[base+2].toInt() and 255)).toShort().toInt()
                                return (left+right)/2.0
                            }
                            val value=sample(i0)*(1.0-fraction)+sample(i1)*fraction
                            val target=outFrame*2
                            mix[target]+=value*0.88
                            mix[target+1]+=value*0.88
                        }
                    }
                                        if(background!=null && backgroundVolume>0.0) {
                        val bgStart=((frameStart.toDouble()*background.sampleRate)/OUTPUT_RATE).toInt()
                        val bgEnd=ceil(((frameStart+count).toDouble()*background.sampleRate)/OUTPUT_RATE).toInt()+2
                        val bgTotalFrames=((background.file.length()-44L)/(background.channels*2L)).toInt()
                        val bgFrames=(min(bgEnd,bgTotalFrames)-bgStart).coerceAtLeast(0)
                        val bgBytes=ByteArray(bgFrames*background.channels*2)
                        background.file.seek(44L+bgStart.toLong()*background.channels*2L)
                        val bgRead=runCatching{background.file.readFully(bgBytes);bgBytes.size}.getOrDefault(-1)
                        val available=if(bgRead>0) bgRead/(background.channels*2) else 0
                        for(outFrame in 0 until count) {
                            val pos=(frameStart+outFrame).toDouble()*background.sampleRate/OUTPUT_RATE
                            val local=pos-bgStart
                            val i0=local.toInt().coerceIn(0,max(0,available-1))
                            val i1=min(available-1,i0+1)
                            if(available<=0) continue
                            val frac=(local-i0).coerceIn(0.0,1.0)
                            fun bgSample(frame:Int,channel:Int):Double {
                                val ch=if(background.channels==1) 0 else channel
                                val at=(frame*background.channels+ch)*2
                                val lo=bgBytes[at].toInt() and 255
                                val hi=bgBytes[at+1].toInt()
                                return ((hi shl 8) or lo).toShort().toDouble()
                            }
                            val target=outFrame*2
                            for(channel in 0..1) {
                                val value=bgSample(i0,channel)*(1.0-frac)+bgSample(i1,channel)*frac
                                mix[target+channel]+=value*backgroundVolume
                            }
                        }
                    }
                    val buffer=ByteBuffer.allocate(count*OUTPUT_CHANNELS*2).order(ByteOrder.LITTLE_ENDIAN)
                    mix.forEach { buffer.putShort(it.toInt().coerceIn(-32768,32767).toShort()) }
                    out.write(buffer.array())
                    frameStart+=count
                    onProgress((frameStart*100/totalFrames).toInt().coerceIn(0,100))
                }
                val dataBytes=out.length()-44
                out.seek(0)
                out.write("RIFF".toByteArray(Charsets.US_ASCII)); writeInt(out,(36+dataBytes).toInt())
                out.write("WAVEfmt ".toByteArray(Charsets.US_ASCII)); writeInt(out,16); writeShort(out,1)
                writeShort(out,OUTPUT_CHANNELS); writeInt(out,OUTPUT_RATE); writeInt(out,OUTPUT_RATE*OUTPUT_CHANNELS*2)
                writeShort(out,OUTPUT_CHANNELS*2); writeShort(out,16); out.write("data".toByteArray(Charsets.US_ASCII)); writeInt(out,dataBytes.toInt())
            }
            return output
        } finally { readers.forEach { runCatching{it.close()} }; runCatching{background?.file?.close()} }
    }

    private class ClipReader(clip:GeneratedClip) {
        val index=clip.sceneIndex
        val startMs=clip.startMs
        private val path=clip.file
        private var handle:RandomAccessFile?=null
        val file:RandomAccessFile get()=handle ?: RandomAccessFile(path,"r").also{handle=it}
        val sampleRate:Int
        val channels:Int
        val bits:Int
        val durationMs:Long
        init {
            RandomAccessFile(path,"r").use { source ->
                source.seek(22);channels=readShort(source)
                source.seek(24);sampleRate=readInt(source)
                source.seek(34);bits=readShort(source)
                require(source.length()>=44 && sampleRate>0 && channels in 1..2 && bits==16) { "Scene "+(index+1)+" WAV header မမှန်ပါ။" }
                durationMs=(source.length()-44L)*1000L/(sampleRate.toLong()*channels*bits/8)
            }
        }
        fun close(){handle?.close();handle=null}
    }
    private class BackgroundReader(path:File) {
        val file=RandomAccessFile(path,"r")
        val channels:Int
        val sampleRate:Int
        init {
            file.seek(22);channels=readShort(file)
            file.seek(24);sampleRate=readInt(file)
            file.seek(34);val bits=readShort(file)
            require(channels in 1..2 && sampleRate>0 && bits==16) { "Original audio PCM format မထောက်ပံ့ပါ။" }
        }
    }
    private fun readInt(f:RandomAccessFile)=Integer.reverseBytes(f.readInt())
    private fun readShort(f:RandomAccessFile)=java.lang.Short.toUnsignedInt(java.lang.Short.reverseBytes(f.readShort()))
    private fun writeInt(f:RandomAccessFile,v:Int){ f.write(v and 255);f.write((v shr 8) and 255);f.write((v shr 16) and 255);f.write((v shr 24) and 255) }
    private fun writeShort(f:RandomAccessFile,v:Int){ f.write(v and 255);f.write((v shr 8) and 255) }
}
