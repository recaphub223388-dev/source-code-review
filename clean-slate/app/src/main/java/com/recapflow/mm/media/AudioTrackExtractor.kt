package com.recapflow.mm.media

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaMuxer
import android.media.MediaCodec
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer

object AudioTrackExtractor {
    suspend fun extract(context: Context, source: Uri, output: File): File = withContext(Dispatchers.IO) {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        val descriptor=context.contentResolver.openFileDescriptor(source,"r") ?: error("Video ဖိုင်ကို ဖွင့်မရပါ။")
        try {
            extractor.setDataSource(descriptor.fileDescriptor)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: error("ဒီ Video မှာ Audio Track မတွေ့ပါ။")
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            output.parentFile?.mkdirs()
            if (output.exists()) output.delete()
            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outTrack = muxer.addTrack(format)
            muxer.start()
            val maxSize = runCatching { format.getInteger(android.media.MediaFormat.KEY_MAX_INPUT_SIZE) }.getOrDefault(1024 * 1024).coerceAtLeast(256 * 1024)
            val buffer = ByteBuffer.allocateDirect(maxSize)
            val info = MediaCodec.BufferInfo()
            while (true) {
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                buffer.position(0)
                buffer.limit(size)
                info.offset = 0
                info.size = size
                info.presentationTimeUs = extractor.sampleTime
                info.flags = extractor.sampleFlags
                muxer.writeSampleData(outTrack, buffer, info)
                if (!extractor.advance()) break
            }
            muxer.stop()
            check(output.exists() && output.length() > 0L) { "Audio extraction output ဗလာဖြစ်နေပါတယ်။" }
            output
        } finally {
            runCatching { muxer?.release() }
            descriptor.close()
            extractor.release()
        }
    }
}
