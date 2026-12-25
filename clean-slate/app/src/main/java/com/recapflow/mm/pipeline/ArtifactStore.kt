package com.recapflow.mm.pipeline

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class ArtifactStore(context: Context) {
    private val root = File(context.filesDir, "projects-v2").apply { mkdirs() }
    fun writeTranscript(jobId: String, lines: List<TranscriptLine>): File {
        val arr = JSONArray()
        lines.forEach { arr.put(JSONObject().put("index",it.index).put("startMs",it.startMs).put("endMs",it.endMs).put("text",it.text).put("speaker",it.speaker ?: "")) }
        return atomicWrite(jobId, "transcript.json", arr.toString())
    }
    fun readTranscript(jobId: String): List<TranscriptLine> {
        val arr = JSONArray(File(File(root,jobId),"transcript.json").readText())
        return (0 until arr.length()).map { i ->
            val o=arr.getJSONObject(i)
            TranscriptLine(o.getInt("index"),o.getLong("startMs"),o.getLong("endMs"),o.getString("text"),o.optString("speaker").ifBlank { null })
        }
    }
    fun writeScript(jobId: String, lines: List<BurmeseScriptLine>): File {
        val arr = JSONArray()
        lines.forEach { arr.put(JSONObject().put("index",it.index).put("startMs",it.startMs).put("endMs",it.endMs).put("sourceText",it.sourceText).put("burmeseText",it.burmeseText).put("speaker",it.speaker ?: "").put("voiceId",it.voiceId ?: "")) }
        return atomicWrite(jobId, "script.json", arr.toString())
    }
    fun readScript(path: String): List<BurmeseScriptLine> {
        val arr = JSONArray(File(path).readText())
        return (0 until arr.length()).map { i ->
            val o=arr.getJSONObject(i)
            BurmeseScriptLine(o.getInt("index"),o.getLong("startMs"),o.getLong("endMs"),o.getString("sourceText"),o.getString("burmeseText"),o.optString("speaker").ifBlank { null },o.optString("voiceId").ifBlank { null })
        }
    }
    private fun atomicWrite(jobId: String, name: String, text: String): File {
        val dir=File(root,jobId).apply { mkdirs() }
        val target=File(dir,name); val temp=File(dir,name+".tmp")
        temp.writeText(text)
        check(temp.renameTo(target) || run { target.delete(); temp.renameTo(target) }) { "Artifact commit failed" }
        return target
    }
}
