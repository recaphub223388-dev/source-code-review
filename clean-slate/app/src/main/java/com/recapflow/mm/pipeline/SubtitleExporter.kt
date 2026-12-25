package com.recapflow.mm.pipeline

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.text.Normalizer

object SubtitleExporter {
    fun writeSrt(lines: List<BurmeseScriptLine>, output: File): File {
        require(lines.isNotEmpty()) { "Subtitle script မရှိပါ။" }
        output.parentFile?.mkdirs()
        val sorted = lines.sortedWith(compareBy<BurmeseScriptLine> { it.startMs }.thenBy { it.index })
        output.bufferedWriter(Charsets.UTF_8).use { writer ->
            var cueNumber = 0
            sorted.forEach { line ->
                val text = line.burmeseText.trim()
                if (text.isNotEmpty()) {
                    cueNumber += 1
                    val start = line.startMs.coerceAtLeast(0L)
                    val end = line.endMs.coerceAtLeast(start + 500L)
                    writer.append(cueNumber.toString()).append('\n')
                    writer.append(timestamp(start)).append(" --> ").append(timestamp(end)).append('\n')
                    writer.append(text.replace("-->", "—>").replace('\r', ' ').replace('\n', ' ')).append("\n\n")
                }
            }
        }
        check(output.length() > 0L) { "အသုံးပြုနိုင်တဲ့ Subtitle စာကြောင်း မရှိပါ။" }
        return output
    }

    fun publish(context: Context, source: File, title: String): Uri? {
        if (Build.VERSION.SDK_INT < 29) return null
        val safe = Normalizer.normalize(title, Normalizer.Form.NFKC)
            .replace(Regex("[^\\p{L}\\p{N}._ -]"), "_").trim().take(70).ifBlank { "RecapFlow" }
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, "$safe.mm.srt")
            put(MediaStore.Downloads.MIME_TYPE, "application/x-subrip")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Recap Flow MM")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            resolver.openOutputStream(uri, "w")?.use { out -> source.inputStream().use { it.copyTo(out, 64 * 1024) } }
                ?: error("Subtitle output stream မဖွင့်နိုင်ပါ။")
            resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            uri
        } catch (error: Throwable) {
            resolver.delete(uri, null, null)
            throw error
        }
    }

    private fun timestamp(ms: Long): String {
        val value = ms.coerceAtLeast(0L)
        val hours = value / 3_600_000L
        val minutes = (value % 3_600_000L) / 60_000L
        val seconds = (value % 60_000L) / 1_000L
        val millis = value % 1_000L
        return "%02d:%02d:%02d,%03d".format(hours, minutes, seconds, millis)
    }
}
