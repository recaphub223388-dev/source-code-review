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
import com.recapflow.mm.core.ApiKeyVault
import com.recapflow.mm.core.JobStage
import com.recapflow.mm.core.JobStore
import com.recapflow.mm.media.AudioTrackExtractor
import com.recapflow.mm.providers.asr.AssemblyAiClient
import com.recapflow.mm.providers.script.GeminiScriptClient
import kotlinx.coroutines.CancellationException
import java.io.File

class WorkflowWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val store = JobStore.get(context)
    private val vault = ApiKeyVault(context)
    private val artifacts = ArtifactStore(context)

    override suspend fun doWork(): Result {
        val id = inputData.getString(KEY_JOB_ID) ?: return Result.failure()
        var job = store.find(id) ?: return Result.failure()
        val regenerateOnly = inputData.getBoolean(KEY_REGENERATE_ONLY,false)
        if(job.startedAt==0L){job=job.copy(startedAt=System.currentTimeMillis());store.upsert(job)}
        suspend fun checkpoint(stage: JobStage, progress: Int, message: String) {
            job = job.copy(stage=stage,progress=progress,message=message,updatedAt=System.currentTimeMillis(),
                elapsedMs=System.currentTimeMillis()-job.startedAt)
            store.upsert(job); setProgress(androidx.work.workDataOf("progress" to progress,"message" to message))
            setForeground(foregroundInfo(message))
        }
        return try {
            setForeground(foregroundInfo(if(regenerateOnly) "Regenerating script" else "Preparing media"))
            val transcript = if (regenerateOnly || artifacts.hasTranscript(id)) {
                checkpoint(JobStage.SCRIPT,35,"သိမ်းထားတဲ့ Transcript ကိုသုံးပြီး Script ရေးနေပါတယ်")
                artifacts.readTranscript(id)
            } else {
                checkpoint(JobStage.UPLOAD,5,"Video မှ Audio Track ထုတ်နေပါတယ်")
                val audio = AudioTrackExtractor.extract(applicationContext, Uri.parse(job.videoUri),
                    File(applicationContext.cacheDir,"rfmm_jobs/"+id+"/source.m4a"))
                checkpoint(JobStage.TRANSCRIBE,12,"AssemblyAI သို့ audio ပို့နေပါတယ်")
                val lines=AssemblyAiClient().transcribe(audio,vault.assemblyKey(),
                    onUploadProgress={ pct -> job=job.copy(progress=12+(pct*18/100),message="Audio upload "+pct+"%",updatedAt=System.currentTimeMillis());store.upsert(job) },
                    onStatus={ msg -> job=job.copy(message=msg,updatedAt=System.currentTimeMillis(),elapsedMs=System.currentTimeMillis()-job.startedAt);store.upsert(job) })
                artifacts.writeTranscript(id,lines)
                audio.delete()
                lines
            }
            if(transcript.isEmpty()) error("Transcript မရှိပါ။")
            checkpoint(JobStage.SCRIPT,35,"Gemini က မြန်မာ Script ရေးနေပါတယ်")
            val script = GeminiScriptClient().createBurmeseScript(transcript,vault.geminiKey(),job.title,job.mode.title) { done,total ->
                job=job.copy(progress=35+(done*25/total),message="Script batch "+done+"/"+total,updatedAt=System.currentTimeMillis());store.upsert(job)
            }
            val scriptFile=artifacts.writeScript(id,script)
            if (job.mode == com.recapflow.mm.core.ProjectMode.SUBTITLE) {
                checkpoint(JobStage.EXPORT,75,"Myanmar SRT subtitle ဖန်တီးနေပါတယ်")
                val srt = SubtitleExporter.writeSrt(script, File(applicationContext.filesDir,"projects-v2/"+id+"/Myanmar-Subtitles.srt"))
                val published = SubtitleExporter.publish(applicationContext,srt,job.title)
                job=job.copy(stage=JobStage.COMPLETE,progress=100,
                    message=if(published!=null) "Myanmar SRT အောင်မြင်ပါပြီ · Downloads/Recap Flow MM ထဲသိမ်းပြီးပါပြီ" else "Myanmar SRT အောင်မြင်ပါပြီ · App storage ထဲသိမ်းထားပါတယ်",
                    scriptPath=scriptFile.absolutePath,exportPath=published?.toString() ?: srt.absolutePath,
                    updatedAt=System.currentTimeMillis(),elapsedMs=System.currentTimeMillis()-job.startedAt)
                store.upsert(job)
                return Result.success()
            }
            job=job.copy(stage=JobStage.REVIEW,progress=60,message="မြန်မာ Script ရပါပြီ။ စစ်ဆေးပြီး TTS ဆက်လုပ်နိုင်ပါတယ်။",
                scriptPath=scriptFile.absolutePath,updatedAt=System.currentTimeMillis(),elapsedMs=System.currentTimeMillis()-job.startedAt)
            store.upsert(job); Result.success()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Throwable) {
            job=job.copy(stage=JobStage.FAILED,message=error.message ?: "Pipeline failed",updatedAt=System.currentTimeMillis(),elapsedMs=System.currentTimeMillis()-job.startedAt)
            store.upsert(job); Result.failure(androidx.work.workDataOf("error" to (error.message ?: "unknown")))
        }
    }
    private fun foregroundInfo(message: String): ForegroundInfo {
        val manager=applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT>=Build.VERSION_CODES.O) manager.createNotificationChannel(NotificationChannel(CHANNEL,"Recap Flow processing",NotificationManager.IMPORTANCE_LOW))
        val notification=NotificationCompat.Builder(applicationContext,CHANNEL).setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Recap Flow MM").setContentText(message).setOngoing(true).setOnlyAlertOnce(true).build()
        return if (Build.VERSION.SDK_INT>=29) ForegroundInfo(NOTIFICATION_ID,notification,ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(NOTIFICATION_ID,notification)
    }
    companion object {
        const val KEY_JOB_ID="job_id"
        const val KEY_REGENERATE_ONLY="regenerate_only"
        private const val CHANNEL="recapflow_jobs"
        private const val NOTIFICATION_ID=9021
    }
}
