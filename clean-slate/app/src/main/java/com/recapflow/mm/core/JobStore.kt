package com.recapflow.mm.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class JobStore private constructor(context: Context) {
    private val file = File(context.filesDir, "projects-v2.json")
    private val mutable = MutableStateFlow(readAll())
    val jobs: StateFlow<List<ProjectJob>> = mutable.asStateFlow()
    @Synchronized fun upsert(job: ProjectJob) {
        val next = mutable.value.filterNot { it.id == job.id } + job
        writeAll(next)
        mutable.value = next.sortedByDescending { it.updatedAt }
    }
    @Synchronized fun find(id: String): ProjectJob? = mutable.value.firstOrNull { it.id == id }
    private fun readAll(): List<ProjectJob> = runCatching {
        if (!file.exists()) return emptyList()
        val arr=JSONArray(file.readText())
        (0 until arr.length()).map { i ->
            val o=arr.getJSONObject(i)
            ProjectJob(
                id=o.getString("id"),title=o.getString("title"),videoUri=o.getString("videoUri"),
                mode=ProjectMode.valueOf(o.getString("mode")),stage=JobStage.valueOf(o.getString("stage")),
                progress=o.optInt("progress"),message=o.optString("message"),createdAt=o.optLong("createdAt"),
                updatedAt=o.optLong("updatedAt"),elapsedMs=o.optLong("elapsedMs"),startedAt=o.optLong("startedAt"),
                scriptPath=o.optString("scriptPath").ifBlank{null},exportPath=o.optString("exportPath").ifBlank{null}
            )
        }
    }.getOrDefault(emptyList())
    private fun writeAll(items:List<ProjectJob>){
        val arr=JSONArray()
        items.forEach{j->arr.put(JSONObject().put("id",j.id).put("title",j.title).put("videoUri",j.videoUri)
            .put("mode",j.mode.name).put("stage",j.stage.name).put("progress",j.progress).put("message",j.message)
            .put("createdAt",j.createdAt).put("updatedAt",j.updatedAt).put("elapsedMs",j.elapsedMs).put("startedAt",j.startedAt)
            .put("scriptPath",j.scriptPath?:"").put("exportPath",j.exportPath?:""))}
        val temp=File(file.parentFile,"projects-v2.tmp")
        temp.writeText(arr.toString())
        if(file.exists())file.delete()
        check(temp.renameTo(file)){"Could not commit project state"}
    }
    companion object {
        private val instances=ConcurrentHashMap<String,JobStore>()
        fun get(context:Context):JobStore {
            val app=context.applicationContext
            return instances.getOrPut(app.filesDir.absolutePath){JobStore(app)}
        }
    }
}
