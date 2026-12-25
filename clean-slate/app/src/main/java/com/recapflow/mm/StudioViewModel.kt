package com.recapflow.mm

import android.app.Application
import android.net.Uri
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.Data
import androidx.work.Constraints
import androidx.work.NetworkType
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.recapflow.mm.core.*
import com.recapflow.mm.pipeline.ArtifactStore
import com.recapflow.mm.pipeline.BurmeseScriptLine
import com.recapflow.mm.pipeline.WorkflowWorker
import com.recapflow.mm.pipeline.TtsWorker
import com.recapflow.mm.pipeline.ExportWorker
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import java.util.UUID

class StudioViewModel(app:Application):AndroidViewModel(app){
    private val store=JobStore.get(app);private val vault=ApiKeyVault(app)
    private val selectedUri=kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    private val selectedName=kotlinx.coroutines.flow.MutableStateFlow("")
    private val selectedMode=kotlinx.coroutines.flow.MutableStateFlow(ProjectMode.RECAP)
    private val notice=kotlinx.coroutines.flow.MutableStateFlow("Create a new project to begin")
    val state=combine(store.jobs,selectedUri,selectedName,selectedMode,notice){jobs,uri,name,mode,msg->
        StudioUiState(uri,name,mode,jobs,vault.assemblyKey().isNotBlank(),vault.geminiKey().isNotBlank(),false,msg)
    }.stateIn(viewModelScope,SharingStarted.WhileSubscribed(5_000),StudioUiState())
    fun selectVideo(uri:Uri,displayName:String){selectedUri.value=uri.toString();selectedName.value=displayName;notice.value="Video selected. Choose a workflow and create the project."}
    fun selectMode(mode:ProjectMode){selectedMode.value=mode}
    fun saveAssemblyKey(value:String){vault.saveAssemblyKey(value);notice.value="AssemblyAI key saved securely on this device."}
    fun saveGeminiKey(value:String){vault.saveGeminiKey(value);notice.value="Gemini key saved securely on this device."}
    fun saveVoices(male:String,female:String){vault.saveVoices(male,female);notice.value="Speaker voice mapping saved."}
    fun voiceProfiles():Pair<String,String> = vault.maleVoice() to vault.femaleVoice()
    fun ttsConfig():Pair<String,String> = vault.ttsProvider() to vault.edgeServerUrl()
    fun backgroundVolume():Float=vault.backgroundVolume()
    fun saveBackgroundVolume(value:Float){vault.saveBackgroundVolume(value);notice.value="Original background volume saved."}
    fun saveTtsConfig(provider:String,url:String){vault.saveTtsConfig(provider,url);notice.value="TTS provider settings saved."}
    fun createProject(){
        val uri=selectedUri.value?:run{notice.value="Select a video first.";return}
        val now=System.currentTimeMillis()
        store.upsert(ProjectJob(UUID.randomUUID().toString(),selectedName.value.ifBlank{"Untitled video"},uri,selectedMode.value,createdAt=now,updatedAt=now))
        notice.value="Project created. Start processing from Projects."
    }
    private fun networkConstraints()=Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
    fun startJob(id:String){
        val current=store.find(id)
        if(current!=null && current.stage!=JobStage.CREATED && current.stage!=JobStage.FAILED){notice.value="ဒီ Project က လုပ်ဆောင်နေဆဲ သို့မဟုတ် နောက်အဆင့်ရောက်နေပါပြီ။";return}
        if(vault.assemblyKey().isBlank()){notice.value="AssemblyAI API key အရင်ထည့်ပါ။";return}
        if(vault.geminiKey().isBlank()){notice.value="Gemini API key အရင်ထည့်ပါ။";return}
        val req=OneTimeWorkRequestBuilder<WorkflowWorker>().setInputData(Data.Builder().putString(WorkflowWorker.KEY_JOB_ID,id).build()).setConstraints(networkConstraints()).build()
        WorkManager.getInstance(getApplication()).enqueueUniqueWork(id,ExistingWorkPolicy.KEEP,req)
        notice.value="Pipeline queued."
    }
    fun regenerateScript(id:String){
        val current=store.find(id)
        if(current?.scriptPath.isNullOrBlank()){notice.value="ပြန်ထုတ်ဖို့ Script/Transcript မရှိပါ။";return}
        if(current?.stage!=JobStage.REVIEW && current?.stage!=JobStage.FAILED){notice.value="လက်ရှိအဆင့်ပြီးမှ Script ပြန်ထုတ်ပါ။";return}
        if(vault.geminiKey().isBlank()){notice.value="Gemini API key အရင်ထည့်ပါ။";return}
        val data=Data.Builder().putString(WorkflowWorker.KEY_JOB_ID,id).putBoolean(WorkflowWorker.KEY_REGENERATE_ONLY,true).build()
        val req=OneTimeWorkRequestBuilder<WorkflowWorker>().setInputData(data).setConstraints(networkConstraints()).build()
        WorkManager.getInstance(getApplication()).enqueueUniqueWork(id,ExistingWorkPolicy.KEEP,req)
        notice.value="Gemini Script regeneration queued."
    }
    fun generateVoices(id:String){
        val current=store.find(id)
        if(current?.scriptPath.isNullOrBlank()){notice.value="TTS မလုပ်ခင် Script ရှိရပါမယ်။";return}
        if(current?.stage!=JobStage.REVIEW && current?.stage!=JobStage.FAILED){notice.value="Script review ပြီးမှ TTS စတင်ပါ။";return}
        if(vault.ttsProvider().equals("EDGE",true) && vault.edgeServerUrl().isBlank()){notice.value="Edge TTS server URL မထည့်ရသေးပါ။";return}
        if(!vault.ttsProvider().equals("EDGE",true) && vault.geminiKey().isBlank()){notice.value="Gemini API key အရင်ထည့်ပါ။";return}
        val req=OneTimeWorkRequestBuilder<TtsWorker>().setInputData(Data.Builder().putString(TtsWorker.KEY_JOB_ID,id).build()).setConstraints(networkConstraints()).build()
        WorkManager.getInstance(getApplication()).enqueueUniqueWork(id,ExistingWorkPolicy.KEEP,req)
        notice.value="Voice generation queued."
    }
    fun exportVideo(id:String){
        val current=store.find(id)
        if(current?.stage!=JobStage.TIMELINE && current?.stage!=JobStage.FAILED){notice.value="Voice clips ပြီးမှ Export လုပ်နိုင်ပါတယ်။";return}
        val req=OneTimeWorkRequestBuilder<ExportWorker>().setInputData(Data.Builder().putString(ExportWorker.KEY_JOB_ID,id).build()).build()
        WorkManager.getInstance(getApplication()).enqueueUniqueWork(id,ExistingWorkPolicy.KEEP,req)
        notice.value="Video export queued."
    }
    fun openExport(path:String?){
        if(path.isNullOrBlank()){notice.value="Export file မရှိပါ။";return}
        runCatching{
            val context=getApplication<Application>()
            val uri=if(path.startsWith("content://")) Uri.parse(path) else FileProvider.getUriForFile(context,context.packageName+".files",File(path))
            val intent=Intent(Intent.ACTION_VIEW).setDataAndType(uri,"video/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }.onFailure{notice.value="Video ဖွင့်မရပါ။ Gallery ထဲက Recap Flow MM folder ကိုစစ်ပါ။"}
    }
    fun openSubtitle(path:String?) {
        if(path.isNullOrBlank()){notice.value="Subtitle file မရှိပါ။";return}
        runCatching {
            val context=getApplication<Application>()
            val uri=if(path.startsWith("content://")) Uri.parse(path) else FileProvider.getUriForFile(context,context.packageName+".files",File(path))
            val intent=Intent(Intent.ACTION_VIEW).setDataAndType(uri,"application/x-subrip")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }.onFailure { notice.value="SRT ဖွင့်မရပါ။ Downloads/Recap Flow MM ထဲက file ကိုစစ်ပါ။" }
    }
    fun scriptFor(id:String):List<BurmeseScriptLine> = store.find(id)?.scriptPath?.let{runCatching{ArtifactStore(getApplication()).readScript(it)}.getOrNull()}.orEmpty()
    fun saveScript(id:String,lines:List<BurmeseScriptLine>){
        val file=ArtifactStore(getApplication()).writeScript(id,lines)
        store.find(id)?.let{store.upsert(it.copy(scriptPath=file.absolutePath,message="Script edits saved. TTS can use this version.",updatedAt=System.currentTimeMillis()))}
        notice.value="Script edits saved."
    }
}
