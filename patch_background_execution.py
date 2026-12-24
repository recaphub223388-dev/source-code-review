from pathlib import Path

root = Path("project")
service = root / "app/src/main/java/com/recapflow/mm/RecapFlowService.kt"
vm = root / "app/src/main/java/com/recapflow/mm/RecapFlowViewModel.kt"

def replace_once(path, old, new, label):
    s = path.read_text(encoding="utf-8")
    if new in s:
        print("Already applied:", label)
        return
    if old not in s:
        raise SystemExit("Patch precondition failed: " + label)
    path.write_text(s.replace(old, new, 1), encoding="utf-8")
    print("Applied:", label)

replace_once(
    service,
    """            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(90 * 60 * 1000L) // Up to 90 min safety cap
            }
""",
    """            if (wakeLock?.isHeld == false) {
                // Held only while this user-visible foreground task is active.
                // No fixed 90-minute expiry: long videos can exceed two hours.
                wakeLock?.acquire()
            }
""",
    "remove 90-minute CPU wake-lock timeout for long videos"
)

replace_once(
    service,
    """            .setOngoing(true)
            .setOnlyAlertOnce(true)
""",
    """            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(0, 0, true)
""",
    "show persistent indeterminate background-work notification"
)

replace_once(
    vm,
    """        viewModelScope.launch(Dispatchers.Default) {
            try {
                val appCtx = getApplication<Application>()
                _uiState.update { it.copy(isBusy = true, statusLog = "Source SHA-256 & Storage preflight စစ်နေပါတယ်...") }
""",
    """        viewModelScope.launch(Dispatchers.Default) {
            val appCtx = getApplication<Application>()
            RecapFlowService.start(appCtx, "RecapFlow MM · Whisper", "Screen ပိတ်ထားလည်း Audio extract / Whisper ဆက်လုပ်နေပါတယ်...")
            try {
                _uiState.update { it.copy(isBusy = true, statusLog = "Source SHA-256 & Storage preflight စစ်နေပါတယ်...") }
""",
    "start foreground service for standalone Whisper processing"
)

replace_once(
    vm,
    """            } catch (e: Exception) {
                _uiState.update { it.copy(isBusy = false, statusLog = "Whisper Error: ${e.message}") }
            }
        }
    }

    fun runAiScript() {
""",
    """            } catch (e: Exception) {
                _uiState.update { it.copy(isBusy = false, statusLog = "Whisper Error: ${e.message}") }
            } finally {
                RecapFlowService.stop(appCtx)
            }
        }
    }

    fun runAiScript() {
""",
    "release foreground service after Whisper completes or fails"
)

print("Recap Flow MM screen-off background execution patch completed.")
