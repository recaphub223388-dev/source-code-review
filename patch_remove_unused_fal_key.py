#!/usr/bin/env python3
"""Remove the unused FAL API-key setting from the Android app."""
from pathlib import Path
import re, sys

root = Path(sys.argv[1] if len(sys.argv) > 1 else "project")
base = root / "app/src/main/java/com/recapflow/mm"
models = base / "Models.kt"
activity = base / "MainActivity.kt"
vm = base / "RecapFlowViewModel.kt"

def replace_once(path, old, new, label):
    s = path.read_text(encoding="utf-8")
    count = s.count(old)
    if count != 1:
        raise SystemExit(f"{label}: expected exactly 1 match in {path}, found {count}")
    path.write_text(s.replace(old, new, 1), encoding="utf-8")

replace_once(models, '    val falKey: String = "",\n', '', "remove ApiKeysState.falKey")

s = activity.read_text(encoding="utf-8")
s2 = s.replace('    var falInput by remember(state.keys.falKey) { mutableStateOf(state.keys.falKey) }\n', '', 1)
if s2 == s:
    raise SystemExit("FAL input state not found")
pattern = r'\n        GlassPanel \{\n            Row\(verticalAlignment = Alignment\.CenterVertically, horizontalArrangement = Arrangement\.SpaceBetween, modifier = Modifier\.fillMaxWidth\(\)\) \{\n                Text\("FAL API Key".*?\n        \}\n\n(?=        GlassPanel \{\n            Text\("Cloud Servers)'
s3, n = re.subn(pattern, '\n', s2, count=1, flags=re.S)
if n != 1:
    raise SystemExit(f"FAL settings panel expected once, found {n}")
activity.write_text(s3, encoding="utf-8")

s = vm.read_text(encoding="utf-8")
s2 = s.replace('                falKey = prefs.getString("fal_key", "") ?: "",\n', '', 1)
if s2 == s:
    raise SystemExit("FAL preference load not found")
old_init = '    init {\n        if (_uiState.value.workflowRunning) startWorkflowTimer()'
new_init = '    init {\n        // Remove the obsolete FAL key saved by older app versions.\n        prefs.edit().remove("fal_key").apply()\n        if (_uiState.value.workflowRunning) startWorkflowTimer()'
if old_init not in s2:
    raise SystemExit("ViewModel init anchor not found")
s2 = s2.replace(old_init, new_init, 1)
method = '''    fun saveFalKey(key: String) {
        val clean = key.trim()
        prefs.edit().putString("fal_key", clean).apply()
        _uiState.update { it.copy(keys = it.keys.copy(falKey = clean), statusLog = "FAL Key Saved!") }
    }

'''
if s2.count(method) != 1:
    raise SystemExit("saveFalKey method not found exactly once")
s2 = s2.replace(method, '', 1)
vm.write_text(s2, encoding="utf-8")

# Assert no functional FAL key references remain in Kotlin sources.
for p in base.glob("*.kt"):
    t = p.read_text(encoding="utf-8")
    if re.search(r'\\bfalKey\\b|\\bsaveFalKey\\b|\\bfal_key\\b|FAL API Key|fal\\.ai/dashboard/keys', t, re.I):
        raise SystemExit(f"Obsolete FAL key reference remains in {p}")
print("FAL API-key UI, state, save/load method and legacy preference removed.")
