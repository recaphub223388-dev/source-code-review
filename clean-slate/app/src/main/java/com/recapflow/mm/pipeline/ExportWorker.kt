package com.recapflow.mm.pipeline

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.content.ContentValues
import android.provider.MediaStore
import android.os.Environment
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.recapflow.mm.core.JobStage
import com.recapflow.mm.core.ApiKeyVault
import com.recapflow.mm.core.JobStore
import com.recapflow.mm.media.Mp4MuxExporter
import com.recapflow.mm.media.OriginalAudioDecoder
import com.recapflow.mm.media.TimelineMixer
import kotlinx.coroutines.CancellationException
import java.io.File

class ExportWorker(context:Context,params:WorkerParameters):CoroutineWorker(context,params){
    private val store=JobStore.get(context)
    private val vault=ApiKeyVault(context)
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
            val sourceBytes=applicationContext.contentResolver.openFileDescriptor(video,"r")?.use{it.statSize} ?: -1L
            val pcmBytes=duration*TimelineMixer.OUTPUT_RATE*TimelineMixer.OUTPUT_CHANNELS*2L/1000L+44L
            val bgVolume=vault.backgroundVolume()
            val required=pcmBytes*(if(bgVolume>0f) 2L else 1L)+(if(sourceBytes>0L) sourceBytes else 0L)+256L*1024L*1024L
            val available=tempDir.usableSpace
            require(available>required) {
                "Export storage မလုံလောက်ပါ။ ခန့်မှန်းလိုအပ်ချက် "+(required/1_000_000_000.0).let{"%.1f".format(it)}+" GB, လက်ရှိ "+(available/1_000_000_000.0).let{"%.1f".format(it)}+" GB ရှိပါတယ်။"
            }
            val background=if(bgVolume>0f) OriginalAudioDecoder.decode(applicationContext,video,sourceBackground) else null
            TimelineMixer.mix(clips,duration,mixed,background,bgVolume.toDouble()){pct->
                job=job.copy(progress=90+(pct/20),message="Timeline mix "+pct+"%",updatedAt=System.currentTimeMillis(),elapsedMs=System.currentTimeMillis()-job.startedAt);store.upsert(job)
            }
            job=job.copy(stage=JobStage.EXPORT,progress=95,message="Video နဲ့ AAC audio ပေါင်းနေပါတယ်",updatedAt=System.currentTimeMillis());store.upsert(job)
            val output=File(applicationContext.filesDir,"projects-v2/"+id+"/RecapFlow-"+id.take(8)+".mp4")
            Mp4MuxExporter.export(applicationContext,video,mixed,output){pct->
                job=job.copy(progress=95+(pct/20),message="MP4 export "+pct+"%",updatedAt=System.currentTimeMillis(),elapsedMs=System.currentTimeMillis()-job.startedAt);store.upsert(job)
            }
            mixed.delete()
            background?.delete()
            val published=publishToGallery(output)
            if(published!=null) output.delete()
            job=job.copy(stage=JobStage.COMPLETE,progress=100,message=if(published!=null) "Export အောင်မြင်ပါပြီ · Movies/Recap Flow MM ထဲသိမ်းပြီးပါပြီ" else "Export အောင်မြင်ပါပြီ · App storage ထဲသိမ်းထားပါတယ်",exportPath=published?.toString() ?: output.absolutePath,updatedAt=System.currentTimeMillis(),elapsedMs=System.currentTimeMillis()-job.startedAt)
            store.upsert(job);Result.success()
        }catch(c:CancellationException){throw c}
        catch(e:Throwable){
            job=job.copy(stage=JobStage.FAILED,message=e.message ?: "Export failed",updatedAt=System.currentTimeMillis(),elapsedMs=System.currentTimeMillis()-job.startedAt)
            store.upsert(job);Result.failure()
        }
    }
    private fun publishToGallery(file:File):Uri? {
        if(Build.VERSION.SDK_INT<29) return null
        val values=ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME,file.name)
            put(MediaStore.Video.Media.MIME_TYPE,"video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH,Environment.DIRECTORY_MOVIES+"/Recap Flow MM")
            put(MediaStore.Video.Media.IS_PENDING,1)
        }
        val resolver=applicationContext.contentResolver
        val uri=resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,values) ?: return null
        return try {
            resolver.openOutputStream(uri,"w")?.use { output ->
                file.inputStream().use { input -> input.copyTo(output,1024*1024) }
            } ?: error("Gallery output stream မဖွင့်နိုင်ပါ။")
            val done=ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING,0) }
            resolver.update(uri,done,null,null)
            uri
        } catch(error:Throwable) {
            resolver.delete(uri,null,null)
            null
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
