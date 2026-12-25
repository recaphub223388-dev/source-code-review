package com.recapflow.mm

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.recapflow.mm.core.*
import com.recapflow.mm.pipeline.ArtifactStore
import com.recapflow.mm.pipeline.WorkflowWorker
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import java.util.UUID

class StudioViewModel(app: Application) : AndroidViewModel(app) {
    private val store = JobStore(app)
    private val vault = ApiKeyVault(app)
    private val selectedUri = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    private val selectedName = kotlinx.coroutines.flow.MutableStateFlow("")
    private val selectedMode = kotlinx.coroutines.flow.MutableStateFlow(ProjectMode.RECAP)
    private val notice = kotlinx.coroutines.flow.MutableStateFlow("Create a new project to begin")
    val state = combine(store.jobs, selectedUri, selectedName, selectedMode, notice) { jobs, uri, name, mode, msg ->
        StudioUiState(uri, name, mode, jobs, vault.assemblyKey().isNotBlank(), vault.geminiKey().isNotBlank(), false, msg)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), StudioUiState())

    fun selectVideo(uri: Uri, displayName: String) {
        selectedUri.value = uri.toString()
        selectedName.value = displayName
        notice.value = "Video selected. Choose a workflow and create the project."
    }
    fun selectMode(mode: ProjectMode) { selectedMode.value = mode }
    fun saveAssemblyKey(value: String) { vault.saveAssemblyKey(value); notice.value = "AssemblyAI key saved securely on this device." }
    fun saveGeminiKey(value: String) { vault.saveGeminiKey(value); notice.value = "Gemini key saved securely on this device." }
    fun createProject() {
        val uri = selectedUri.value ?: run { notice.value = "Select a video first."; return }
        val now = System.currentTimeMillis()
        val job = ProjectJob(UUID.randomUUID().toString(), selectedName.value.ifBlank { "Untitled video" }, uri, selectedMode.value, createdAt=now, updatedAt=now)
        store.upsert(job)
        notice.value = "Project created. Start processing from Projects."
    }
    fun startJob(id: String) {
        if (vault.assemblyKey().isBlank()) { notice.value = "AssemblyAI API key အရင်ထည့်ပါ။"; return }
        if (vault.geminiKey().isBlank()) { notice.value = "Gemini API key အရင်ထည့်ပါ။"; return }
        val request = OneTimeWorkRequestBuilder<WorkflowWorker>()
            .setInputData(Data.Builder().putString(WorkflowWorker.KEY_JOB_ID,id).build())
            .addTag("recapflow-" + id).build()
        WorkManager.getInstance(getApplication()).enqueueUniqueWork(id,ExistingWorkPolicy.KEEP,request)
        notice.value = "Pipeline queued. It will continue as a foreground background task."
    }
    fun scriptFor(id: String) = store.find(id)?.scriptPath?.let { path -> runCatching { ArtifactStore(getApplication()).readScript(path) }.getOrNull() }.orEmpty()
    fun updateNotice(value: String) { notice.value = value }
}
