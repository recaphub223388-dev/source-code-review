from pathlib import Path
root = Path("project")
vm = root / "app/src/main/java/com/recapflow/mm/RecapFlowViewModel.kt"
service = root / "app/src/main/java/com/recapflow/mm/RecapFlowService.kt"
def replace_once(path, old, new, label):
    s = path.read_text(encoding="utf-8")
    if new in s:
        print("Already applied:", label); return
    if old not in s: raise SystemExit("Patch precondition failed: " + label)
    path.write_text(s.replace(old, new, 1), encoding="utf-8")
    print("Applied:", label)
replace_once(vm, """    private fun formatWorkflowDuration(ms: Long): String {
""", """    private suspend fun awaitThermalSafe(appCtx: Context, stageLabel: String) {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) return
        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        var thermal = pm.currentThermalStatus
        if (thermal < PowerManager.THERMAL_STATUS_SEVERE) return
        while (thermal >= PowerManager.THERMAL_STATUS_MODERATE) {
            val message = "ဖုန်းအပူချိန်မြင့်နေ၍ $stageLabel ကို ခဏရပ်ထားပါတယ်။ အေးလာတာနဲ့ အလိုအလျောက်ဆက်လုပ်ပါမယ်။"
            _uiState.update { it.copy(statusLog = message) }
            RecapFlowService.update(appCtx, "RecapFlow MM · အပူချိန်ကာကွယ်မှု", message)
            delay(15_000L)
            thermal = pm.currentThermalStatus
        }
        val resumed = "$stageLabel ကို ပြန်ဆက်လုပ်နေပါတယ်။"
        _uiState.update { it.copy(statusLog = resumed) }
        RecapFlowService.update(appCtx, "RecapFlow MM", resumed)
    }

    private fun formatWorkflowDuration(ms: Long): String {
""", "add automatic thermal pause and cool-down resume helper")
replace_once(vm, """                            if (android.os.Build.VERSION.SDK_INT >= 29 && powerManager.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
                                throw IllegalStateException("ဖုန်းအပူချိန်မြင့်နေပါတယ်။ ခဏအေးအောင်ထားပြီး ပြန်စပါ။ ပြီးပြီးသား Whisper chunks တွေကို သိမ်းထားပြီးသားဖြစ်လို့ ပြန်မလုပ်ရပါ။")
                            }
""", """                            awaitThermalSafe(appCtx, "Whisper " + (chunkIndex + 1) + "/" + chunks.size + "")
""", "pause and auto-resume Whisper instead of failing the workflow")
replace_once(vm, """                for (idx in updated.indices) {
                    val seg = updated[idx]
                    if (seg.burmeseText.isBlank()) continue
""", """                for (idx in updated.indices) {
                    val seg = updated[idx]
                    if (seg.burmeseText.isBlank()) continue
                    awaitThermalSafe(appCtx, "TTS " + (idx + 1) + "/" + updated.size + "")
""", "thermal pause between TTS segments")
replace_once(vm, """                            try {
                                ApiClient.synthesizeVoice(
                                    newText, lockedVoice, lockedBakedSpeed,
""", """                            try {
                                awaitThermalSafe(appCtx, "TTS auto-fit")
                                ApiClient.synthesizeVoice(
                                    newText, lockedVoice, lockedBakedSpeed,
""", "thermal pause before TTS auto-fit regeneration")
replace_once(vm, """                val bundle = VideoExporter.exportVideoWithReport(appCtx, uri, state.segments, state.exportConfig, workDir, state.sourceSyncMap)
""", """                awaitThermalSafe(appCtx, "MP4 Export")
                val bundle = VideoExporter.exportVideoWithReport(appCtx, uri, state.segments, state.exportConfig, workDir, state.sourceSyncMap)
""", "thermal check before MP4 export")
replace_once(service, """    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel(this)
        acquireLocks()
    }
""", """    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel(this)
    }
""", "do not acquire indefinite wake lock before foreground promotion")
replace_once(service, """        ensureNotificationChannel(this)
        acquireLocks()
""", """        ensureNotificationChannel(this)
""", "defer locks until foreground promotion")
replace_once(service, """    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
""", """    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopForegroundCompat()
            releaseLocks()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        when (intent.action) {
""", "avoid phantom service after process recreation")
print("Recap Flow MM thermal and foreground-service lifecycle patch completed.")
