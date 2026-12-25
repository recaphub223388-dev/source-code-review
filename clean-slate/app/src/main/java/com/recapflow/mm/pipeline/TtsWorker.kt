package com.recapflow.mm.pipeline

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.recapflow.mm.core.ApiKeyVault
import com.recapflow.mm.core.JobStage
import com.recapflow.mm.core.JobStore
import com.recapflow.mm.providers.tts.TtsBatchService
import kotlinx.coroutines.CancellationException
import java.io.File

class TtsWorker(context:Context,params:WorkerParameters):CoroutineWorker(context,params) {
    private val store=JobStore.get(context)
    private val vault=ApiKeyVault(context)
    private val artifacts=ArtifactStore(context)
    override suspend fun doWork():Result {
        val id=inputData.getString(KEY_JOB_ID) ?: return Result.failure()
        var job=store.find(id) ?: return Result.failure()
        return try {
            if(job.startedAt==0L){job=job.copy(startedAt=System.currentTimeMillis());store.upsert(job)}
            val scriptPath=job.scriptPath ?: error("Script မရှိပါ။ အရင် Script Generate လုပ်ပါ။")
            val lines=artifacts.readScript(scriptPath)
            if(lines.isEmpty()) error("Script ဗလာဖြစ်နေပါတယ်။")
            setForeground(info(if(vault.ttsProvider().equals("EDGE",true)) "Edge TTS စတင်နေပါတယ်" else "Gemini TTS စတင်နေပါတယ်"))
            job=job.copy(stage=JobStage.TTS,progress=62,message=if(vault.ttsProvider().equals("EDGE",true)) "Edge TTS အသံထုတ်နေပါတယ်" else "Gemini TTS အသံထုတ်နေပါတယ်",updatedAt=System.currentTimeMillis());store.upsert(job)
            val clips=TtsBatchService().generate(lines,vault.geminiKey(),File(applicationContext.filesDir,"projects-v2/"+id+"/audio"),
                voiceFor={ line -> if(vault.ttsProvider().equals("EDGE",true)) { when(line.speaker?.uppercase()) { "B","2" -> "my-MM-NilarNeural"; else -> "my-MM-ThihaNeural" } } else { when(line.speaker?.uppercase()) { "B","2" -> vault.femaleVoice(); else -> vault.maleVoice() } } },
                concurrency=2,onProgress={ done,total ->
                    job=job.copy(progress=60+(done*30/total),message="Voice clips "+done+"/"+total,updatedAt=System.currentTimeMillis(),elapsedMs=System.currentTimeMillis()-job.startedAt);store.upsert(job)
                },provider=vault.ttsProvider(),edgeServerUrl=vault.edgeServerUrl())
            val manifest=artifacts.writeClips(id,clips)
            job=job.copy(stage=JobStage.TIMELINE,progress=90,message="Voice clips အားလုံးပြီးပါပြီ။ Timeline စစ်ဆေးပြီး Export ဆက်လုပ်နိုင်ပါတယ်။",updatedAt=System.currentTimeMillis(),elapsedMs=System.currentTimeMillis()-job.startedAt)
            store.upsert(job)
            Result.success()
        } catch(c:CancellationException){throw c}
        catch(e:Throwable){job=job.copy(stage=JobStage.FAILED,message=e.message ?: "TTS failed",updatedAt=System.currentTimeMillis());store.upsert(job);Result.failure()}
    }
    private fun info(text:String):ForegroundInfo {
        val manager=applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if(Build.VERSION.SDK_INT>=26) manager.createNotificationChannel(NotificationChannel("recapflow_tts","Recap Flow voice generation",NotificationManager.IMPORTANCE_LOW))
        val n=NotificationCompat.Builder(applicationContext,"recapflow_tts").setSmallIcon(android.R.drawable.stat_sys_upload).setContentTitle("Recap Flow MM").setContentText(text).setOngoing(true).build()
        return if(Build.VERSION.SDK_INT>=29) ForegroundInfo(9022,n,ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else ForegroundInfo(9022,n)
    }
    companion object { const val KEY_JOB_ID="job_id" }
}
