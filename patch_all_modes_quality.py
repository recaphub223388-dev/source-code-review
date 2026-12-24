from pathlib import Path
import sys

root = Path(sys.argv[1]) if len(sys.argv) > 1 else Path("project")
api = root / "app/src/main/java/com/recapflow/mm/ApiClient.kt"
vm = root / "app/src/main/java/com/recapflow/mm/RecapFlowViewModel.kt"

def replace_once(path: Path, old: str, new: str, label: str) -> None:
    data = path.read_text(encoding="utf-8")
    if new in data:
        print("Already applied:", label)
        return
    if old not in data:
        raise SystemExit("Patch precondition failed: " + label)
    path.write_text(data.replace(old, new, 1), encoding="utf-8")
    print("Applied:", label)

old_prompt = '''            append("You are an expert Burmese dubbing script editor (mode=${mode.name}).\\n")
            if (relationshipGlossary.isNotBlank()) {'''
new_prompt = '''            append("You are an expert Burmese localization editor (mode=${mode.name}).\\n")
            when (mode) {
                AppMode.RECAP, AppMode.TRANSLATE_RECAP ->
                    append("STYLE: Natural, engaging THIRD-PERSON Burmese movie-recap narration. Sound like a skilled Burmese storyteller speaking to viewers, not reading a written essay. Use connected spoken transitions and varied sentence rhythm; never turn narration into character dialogue.\\n")
                AppMode.DUBBING ->
                    append("STYLE: Natural Burmese drama dubbing. Preserve each speaker's identity, first-person voice, relationship, emotion and conversational intent. Dialogue must sound like actors talking to each other, not formal narration. Narrator lines remain smooth third-person voice-over.\\n")
                AppMode.VIDEO_TRANSLATE ->
                    append("STYLE: Preserve the original mix of narrator voice-over and character dialogue. Use natural conversational Burmese for dialogue and smooth third-person spoken Burmese for narration. Keep phrasing concise and easy to say at normal pace.\\n")
                AppMode.SUBTITLE ->
                    append("STYLE: Concise modern Burmese subtitles. Keep meaning and speaker intent, use natural everyday Burmese, and prioritize easy reading over spoken-performance embellishment.\\n")
            }
            append("Across every mode: avoid textbook/literary constructions, stiff word-for-word translation, repeated filler, and unnatural formal endings. Keep names and terminology consistent.\\n")
            if (relationshipGlossary.isNotBlank()) {'''
replace_once(api, old_prompt, new_prompt, "give every mode its own natural Burmese style during overflow repair")

old_condition = '''                    (state.exportConfig.mode == AppMode.DUBBING ||
                        state.exportConfig.mode == AppMode.VIDEO_TRANSLATE ||
                        state.exportConfig.mode == AppMode.TRANSLATE_RECAP)
'''
new_condition = '''                    (state.exportConfig.mode == AppMode.RECAP ||
                        state.exportConfig.mode == AppMode.DUBBING ||
                        state.exportConfig.mode == AppMode.VIDEO_TRANSLATE ||
                        state.exportConfig.mode == AppMode.TRANSLATE_RECAP)
'''
replace_once(vm, old_condition, new_condition, "enable safe TTS overflow repair for Movie Recap too")

print("All-mode localization quality patch completed.")
