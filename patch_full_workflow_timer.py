from pathlib import Path

root = Path("project")
vm = root / "app/src/main/java/com/recapflow/mm/RecapFlowViewModel.kt"
ui = root / "app/src/main/java/com/recapflow/mm/MainActivity.kt"

def replace_once(path, old, new, label):
    s = path.read_text(encoding="utf-8")
    if new in s:
        print("Already applied:", label)
        return
    if old not in s:
        raise SystemExit("Patch precondition failed: " + label)
    path.write_text(s.replace(old, new, 1), encoding="utf-8")
    print("Applied:", label)

replace_once(vm,
    "import kotlinx.coroutines.launch\n",
    "import kotlinx.coroutines.launch\nimport kotlinx.coroutines.Job\nimport kotlinx.coroutines.delay\n",
    "import workflow timer coroutine support")

replace_once(vm,
    "    val showQuickCreateSheet: Boolean = false\n",
    "    val showQuickCreateSheet: Boolean = false,\n    val workflowStartedAtMs: Long = 0L,\n    val workflowElapsedMs: Long = 0L,\n    val workflowRunning: Boolean = false\n",
    "add full-video workflow timer state")

replace_once(vm,
    "    private var mediaPlayer: MediaPlayer? = null\n",
    """    private var mediaPlayer: MediaPlayer? = null
    private var workflowTimerJob: Job? = null

    /** Starts once at the first processing stage and continues through Script, TTS and Export. */
    private fun startWorkflowTimer() {
        val current = _uiState.value
        if (current.workflowRunning && workflowTimerJob?.isActive == true) return
        val now = System.currentTimeMillis()
        val startAt = if (current.workflowStartedAtMs > 0L) current.workflowStartedAtMs else now
        prefs.edit().putLong("workflow_started_at_ms", startAt).apply()
        _uiState.update { it.copy(workflowStartedAtMs = startAt, workflowRunning = true) }
        workflowTimerJob?.cancel()
        workflowTimerJob = viewModelScope.launch {
            while (_uiState.value.workflowRunning) {
                val elapsed = (System.currentTimeMillis() - _uiState.value.workflowStartedAtMs).coerceAtLeast(0L)
                _uiState.update { it.copy(workflowElapsedMs = elapsed) }
                if (elapsed % 10_000L < 1_000L) prefs.edit().putLong("workflow_elapsed_ms", elapsed).apply()
                delay(1_000L)
            }
        }
    }

    /** Stops only after a successful final MP4 export; failed stages remain resumable. */
    private fun finishWorkflowTimer(): Long {
        val s = _uiState.value
        val elapsed = if (s.workflowStartedAtMs > 0L) {
            (System.currentTimeMillis() - s.workflowStartedAtMs).coerceAtLeast(0L)
        } else s.workflowElapsedMs
        workflowTimerJob?.cancel()
        workflowTimerJob = null
        prefs.edit().putLong("workflow_elapsed_ms", elapsed).remove("workflow_started_at_ms").apply()
        _uiState.update { it.copy(workflowElapsedMs = elapsed, workflowRunning = false, workflowStartedAtMs = 0L) }
        return elapsed
    }

    private fun formatWorkflowDuration(ms: Long): String {
        val total = (ms / 1000L).coerceAtLeast(0L)
        val hours = total / 3600L
        val minutes = (total % 3600L) / 60L
        val seconds = total % 60L
        return if (hours > 0L) String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
        else String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
""",
    "add persistent cross-stage workflow timer helpers")

# Restore a previously running timer after process recreation.
replace_once(vm,
    "            history = loadHistory(prefs.getString(\"project_history\", \"[]\") ?: \"[]\")\n",
    """            history = loadHistory(prefs.getString("project_history", "[]") ?: "[]"),
            workflowElapsedMs = prefs.getLong("workflow_elapsed_ms", 0L),
            workflowStartedAtMs = prefs.getLong("workflow_started_at_ms", 0L),
            workflowRunning = prefs.getLong("workflow_started_at_ms", 0L) > 0L
""",
    "restore workflow timer after app restart")

replace_once(vm,
    "    init {\n        refreshResumableJobs()\n    }\n",
    """    init {
        if (_uiState.value.workflowRunning) startWorkflowTimer()
        refreshResumableJobs()
    }
""",
    "resume live timer after process restart")

# Start only after each stage's input/key validation has passed.
replace_once(vm,
    "        if (state.keys.groqKey.isBlank()) {\n            _uiState.update { it.copy(activeTab = AppTab.KEYS, statusLog = \"Keys tab မှာ Groq API Key ထည့်ပေးပါ bro\") }\n            return\n        }\n        viewModelScope.launch(Dispatchers.Default) {\n",
    "        if (state.keys.groqKey.isBlank()) {\n            _uiState.update { it.copy(activeTab = AppTab.KEYS, statusLog = \"Keys tab မှာ Groq API Key ထည့်ပေးပါ bro\") }\n            return\n        }\n        startWorkflowTimer()\n        viewModelScope.launch(Dispatchers.Default) {\n",
    "start timer after Whisper validation")
replace_once(vm,
    "        if (state.keys.geminiKeys.isEmpty()) {\n            _uiState.update { it.copy(activeTab = AppTab.KEYS, statusLog = \"Keys tab မှာ Gemini API Key ထည့်ပေးပါ bro\") }\n            return\n        }\n        viewModelScope.launch(Dispatchers.Default) {\n",
    "        if (state.keys.geminiKeys.isEmpty()) {\n            _uiState.update { it.copy(activeTab = AppTab.KEYS, statusLog = \"Keys tab မှာ Gemini API Key ထည့်ပေးပါ bro\") }\n            return\n        }\n        startWorkflowTimer()\n        viewModelScope.launch(Dispatchers.Default) {\n",
    "start timer after AI Script validation")
replace_once(vm,
    "        if (valid.isEmpty()) {\n            _uiState.update { it.copy(statusLog = \"အရင်ဆုံး မြန်မာ Script ထုတ်ပေးပါ bro\") }\n            return\n        }\n        viewModelScope.launch(Dispatchers.Default) {\n",
    "        if (valid.isEmpty()) {\n            _uiState.update { it.copy(statusLog = \"အရင်ဆုံး မြန်မာ Script ထုတ်ပေးပါ bro\") }\n            return\n        }\n        startWorkflowTimer()\n        viewModelScope.launch(Dispatchers.Default) {\n",
    "start timer after TTS validation")
replace_once(vm,
    "        val uri = state.selectedVideoUri ?: run {\n            _uiState.update { it.copy(statusLog = \"Video File အရင်ရွေးပေးပါ bro\") }\n            return\n        }\n        viewModelScope.launch(Dispatchers.Default) {\n",
    "        val uri = state.selectedVideoUri ?: run {\n            _uiState.update { it.copy(statusLog = \"Video File အရင်ရွေးပေးပါ bro\") }\n            return\n        }\n        startWorkflowTimer()\n        viewModelScope.launch(Dispatchers.Default) {\n",
    "start timer after Export validation")

replace_once(vm,
    '                val reportMsg = bundle.postReport.shortSummary()\n',
    '''                val reportMsg = bundle.postReport.shortSummary()
                val totalWorkflowMs = finishWorkflowTimer()
                val totalWorkflowLabel = formatWorkflowDuration(totalWorkflowMs)
''',
    "calculate total workflow time after successful export")

replace_once(vm,
    'statusLog = "Export ပြီးပါပြီ! $reportMsg"',
    'statusLog = "Export ပြီးပါပြီ! · စုစုပေါင်းကြာချိန် $totalWorkflowLabel · $reportMsg"',
    "show total end-to-end processing time in export result")

replace_once(ui,
    '            Text(state.statusLog, color = CyanAccent, fontSize = 12.sp)\n',
    '''            Text(state.statusLog, color = CyanAccent, fontSize = 12.sp)
            val workflowMs = if (state.workflowRunning && state.workflowStartedAtMs > 0L) {
                (System.currentTimeMillis() - state.workflowStartedAtMs).coerceAtLeast(0L)
            } else state.workflowElapsedMs
            val workflowSeconds = workflowMs / 1000L
            val workflowClock = if (workflowSeconds >= 3600L) {
                String.format(java.util.Locale.US, "%02d:%02d:%02d", workflowSeconds / 3600L, (workflowSeconds % 3600L) / 60L, workflowSeconds % 60L)
            } else {
                String.format(java.util.Locale.US, "%02d:%02d", workflowSeconds / 60L, workflowSeconds % 60L)
            }
            if (state.workflowRunning || workflowMs > 0L) {
                Text(
                    if (state.workflowRunning) "ဗီဒီယိုတစ်ပုဒ်လုံး လုပ်ဆောင်ချိန်: $workflowClock" else "နောက်ဆုံး Workflow ကြာချိန်: $workflowClock",
                    color = Color(0xFFFFD18A), fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(top = 5.dp)
                )
            }
''',
    "display live full-video elapsed timer beside processing status")

print("Recap Flow MM full-workflow timer patch completed.")
