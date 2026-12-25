package com.recapflow.mm

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.recapflow.mm.core.*
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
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
        notice.value = "Project created. Pipeline setup is the next implementation milestone."
    }
    fun updateNotice(value: String) { notice.value = value }
}
