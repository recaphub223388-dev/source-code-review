package com.recapflow.mm.pipeline

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.recapflow.mm.core.JobStage
import com.recapflow.mm.core.JobStore
import com.recapflow.mm.media.Mp4MuxExporter
import com.recapflow.mm.media.OriginalAudioDecoder
import com.recapflow.mm.media.TimelineMixer
import kotlinx.coroutines.CancellationException
import java.io.File

class ExportWorker(context:Context,params:WorkerParameters):CoroutineWorker(context,params){
    private val store=JobStore.get(context)
    private val artifacts=ArtifactStore(context)
    override suspend fun doWork():Result{
        val id=inputData.getString(KEY_JOB_ID)?:return Result.failure()
        var job=store.find(id)?:return Result.failure()
        val tempDir=File(applicationContext.cacheDir,"rfmm_jobs/"+id).apply{mkdirs()}
        val sourceBackground=File(tempDir,"source_background.wav")
        val mixed=File(tempDir,"timeline_48k.wav")
        return try{
            if(job.startedAt==0L){job=job.copy(startedAt=System.currentTimeMillis());store.upsert(job)}
            val clips=artifacts.readClips(id)
            if(clips.isEmpty())error("TTS clips မရှိပါ။")
            setForeground(info("Timeline audio mix စတင်နေပါတယ်"))
            job=job.copy(stage=JobStage.TIMELINE,progress=90,message="Audio timeline တည်ဆောက်နေပါတယ်",updatedAt=System.currentTimeMillis());store.upsert(job)
            val video=Uri.parse(job.videoUri)
            val duration=Mp4MuxExporter.videoDurationMs(applicationContext,video)
            val background=OriginalAudioDecoder.decode(applicationContext,video,sourceBackground)
            TimelineMixer.mix(clips,duration,mixed,background,0.15){pct->
                job=job.copy(progress=90+(pct/5),message="Timeline mix "+pct+"%",updatedAt=System.currentTimeMillis(),elapsedMs=System.currentTimeMillis()-job.startedAt);store.upsert(job)
            }
            job=job.copy(stage=JobStage.EXPORT,progress=95,message="Video နဲ့ AAC audio ပေါင်းနေပါတယ်",updatedAt=System.currentTimeMillis());store.upsert(job)
            val output=File(applicationContext.filesDir,"projects-v2/"+id+"/RecapFlow-"+id.take(8)+".mp4")
            Mp4MuxExporter.export(applicationContext,video,mixed,output){pct->
                job=job.copy(progress=95+(pct/20),message="MP4 export "+pct+"%",updatedAt=System.currentTimeMillis(),elapsedMs=System.currentTimeMillis()-job.startedAt);store.upsert(job)
            }
            mixed.delete()
            background?.delete()
            job=job.copy(stage=JobStage.COMPLETE,progress=100,message="Export အောင်မြင်ပါပြီ",exportPath=output.absolutePath,updatedAt=System.currentTimeMillis(),elapsedMs=System.currentTimeMillis()-job.startedAt)
            store.upsert(job);Result.success()
        }catch(c:CancellationException){throw c}
        catch(e:Throwable){
            job=job.copy(stage=JobStage.FAILED,message=e.message ?: "Export failed",updatedAt=System.currentTimeMillis(),elapsedMs=System.currentTimeMillis()-job.startedAt)
            store.upsert(job);Result.failure()
        }
    }
    private fun info(text:String):ForegroundInfo{
        val manager=applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if(Build.VERSION.SDK_INT>=26)manager.createNotificationChannel(NotificationChannel("recapflow_export","Recap Flow export",NotificationManager.IMPORTANCE_LOW))
        val n=NotificationCompat.Builder(applicationContext,"recapflow_export").setSmallIcon(android.R.drawable.stat_sys_upload).setContentTitle("Recap Flow MM").setContentText(text).setOngoing(true).build()
        return if(Build.VERSION.SDK_INT>=29)ForegroundInfo(9023,n,ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else ForegroundInfo(9023,n)
    }
    companion object{const val KEY_JOB_ID="job_id"}
}
