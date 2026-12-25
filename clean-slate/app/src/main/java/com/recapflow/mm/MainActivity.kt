package com.recapflow.mm

import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.recapflow.mm.core.*
import com.recapflow.mm.pipeline.BurmeseScriptLine
import kotlinx.coroutines.delay

private val Ink = Color(0xFF0B1020)
private val Panel = Color(0xFF151D32)
private val Violet = Color(0xFF8B5CF6)
private val Cyan = Color(0xFF22D3EE)
private fun elapsedLabel(ms:Long):String {
    val total=(ms/1000L).coerceAtLeast(0L)
    return "%02d:%02d:%02d".format(total/3600L,(total%3600L)/60L,total%60L)
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme(colorScheme = darkColorScheme(primary=Violet, secondary=Cyan, background=Ink, surface=Panel)) { RecapFlowRoot() } }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RecapFlowRoot(vm: StudioViewModel = viewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()
    var tab by remember { mutableStateOf("Studio") }
    var assembly by remember { mutableStateOf("") }
    var gemini by remember { mutableStateOf("") }
    val savedVoices = vm.voiceProfiles()
    val savedTtsConfig = vm.ttsConfig()
    var ttsProvider by remember { mutableStateOf(savedTtsConfig.first) }
    var edgeUrl by remember { mutableStateOf(savedTtsConfig.second) }
    var ttsMenu by remember { mutableStateOf(false) }
    var maleVoice by remember { mutableStateOf(savedVoices.first) }
    var femaleVoice by remember { mutableStateOf(savedVoices.second) }
    var maleVoiceMenu by remember { mutableStateOf(false) }
    var femaleVoiceMenu by remember { mutableStateOf(false) }
    var backgroundVolume by remember { mutableStateOf(vm.backgroundVolume()) }
    var activeScript by remember { mutableStateOf<List<BurmeseScriptLine>?>(null) }
    var activeScriptJobId by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let {
            runCatching { context.contentResolver.takePersistableUriPermission(it, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            val displayName=context.contentResolver.query(it,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use { cursor ->
                if(cursor.moveToFirst()) cursor.getString(0) else null
            } ?: (it.lastPathSegment?.substringAfterLast('/') ?: "Selected video")
            vm.selectVideo(it,displayName)
        }
    }
    Scaffold(containerColor=Ink, bottomBar={
        NavigationBar(containerColor=Panel) {
            listOf("Studio","Projects","Keys").forEach { item ->
                NavigationBarItem(selected=tab==item,onClick={tab=item},icon={
                    Icon(when(item){"Studio"->Icons.Default.Movie; "Projects"->Icons.Default.VideoLibrary;else->Icons.Default.Key},null)
                },label={Text(item)})
            }
        }
    }) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding).padding(horizontal=18.dp), verticalArrangement=Arrangement.spacedBy(14.dp), contentPadding=PaddingValues(top=20.dp,bottom=28.dp)) {
            item {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("RECAP FLOW",color=Cyan,style=MaterialTheme.typography.labelMedium,fontWeight=FontWeight.Bold)
                        Text("MM",color=Color.White,style=MaterialTheme.typography.headlineLarge,fontWeight=FontWeight.Black)
                    }
                    Surface(color=Color(0xFF203047),shape=RoundedCornerShape(50)) { Text("V2 · CLEAN BUILD",Modifier.padding(horizontal=12.dp,vertical=7.dp),color=Cyan,style=MaterialTheme.typography.labelSmall) }
                }
            }
            when(tab) {
                "Studio" -> {
                    item {
                        Column(Modifier.fillMaxWidth().background(Brush.linearGradient(listOf(Color(0xFF242B58),Color(0xFF172B40))),RoundedCornerShape(24.dp)).padding(20.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                            Text("Create a new video project",color=Color.White,style=MaterialTheme.typography.headlineSmall,fontWeight=FontWeight.Bold)
                            Text("A fresh workflow for recap, dubbing and Myanmar subtitles.",color=Color(0xFFCCD6E8))
                            Button(onClick={picker.launch(arrayOf("video/*"))},modifier=Modifier.fillMaxWidth()) { Icon(Icons.Default.VideoFile,null); Spacer(Modifier.width(8.dp)); Text(if(state.selectedVideoName.isBlank()) "Choose video" else state.selectedVideoName,maxLines=1) }
                            ProjectMode.entries.forEach { mode ->
                                Row(Modifier.fillMaxWidth().clickable { vm.selectMode(mode) }.background(if(state.mode==mode) Color(0xFF40346C) else Panel,RoundedCornerShape(12.dp)).padding(12.dp),verticalAlignment=Alignment.CenterVertically) {
                                    RadioButton(selected=state.mode==mode,onClick={vm.selectMode(mode)})
                                    Text(mode.title,color=Color.White,fontWeight=if(state.mode==mode) FontWeight.Bold else FontWeight.Normal)
                                }
                            }
                            Button(onClick={vm.createProject()},modifier=Modifier.fillMaxWidth(),enabled=state.selectedVideoUri!=null) { Text("Create project") }
                        }
                    }
                    item {
                        Column(Modifier.fillMaxWidth().background(Panel,RoundedCornerShape(18.dp)).padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                            Text("Speech engine",color=Cyan,fontWeight=FontWeight.Bold)
                            Box {
                                OutlinedButton(onClick={ttsMenu=true}) { Text(if(ttsProvider=="EDGE") "Edge TTS · No API key" else "Gemini TTS") }
                                DropdownMenu(expanded=ttsMenu,onDismissRequest={ttsMenu=false}) {
                                    DropdownMenuItem(text={Text("Gemini TTS")},onClick={ttsProvider="GEMINI";ttsMenu=false})
                                    DropdownMenuItem(text={Text("Edge TTS · Thiha / Nilar")},onClick={ttsProvider="EDGE";ttsMenu=false})
                                }
                            }
                            OutlinedTextField(edgeUrl,{edgeUrl=it},modifier=Modifier.fillMaxWidth(),label={Text("Edge TTS server URL")},singleLine=true)
                            Button(onClick={vm.saveTtsConfig(ttsProvider,edgeUrl)},modifier=Modifier.fillMaxWidth()) { Text("Save speech engine") }
                            Text("Provider is explicit. No automatic fallback to a different voice engine.",color=Color.LightGray,style=MaterialTheme.typography.bodySmall)
                        }
                    }
                    item {
                        Column(Modifier.fillMaxWidth().background(Panel,RoundedCornerShape(18.dp)).padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                            Text("Speaker voice profiles",color=Cyan,fontWeight=FontWeight.Bold)
                            Text("Speaker A · Male voice",color=Color.LightGray)
                            Box {
                                OutlinedButton(onClick={maleVoiceMenu=true}) { Text(maleVoice) }
                                DropdownMenu(expanded=maleVoiceMenu,onDismissRequest={maleVoiceMenu=false}) {
                                    listOf("Puck","Charon","Fenrir","Orus","Zephyr","Achird","Algieba").forEach { voice ->
                                        DropdownMenuItem(text={Text(voice)},onClick={maleVoice=voice;maleVoiceMenu=false})
                                    }
                                }
                            }
                            Text("Speaker B · Female voice",color=Color.LightGray)
                            Box {
                                OutlinedButton(onClick={femaleVoiceMenu=true}) { Text(femaleVoice) }
                                DropdownMenu(expanded=femaleVoiceMenu,onDismissRequest={femaleVoiceMenu=false}) {
                                    listOf("Kore","Aoede","Leda","Callirrhoe","Autonoe","Despina","Erinome","Laomedeia").forEach { voice ->
                                        DropdownMenuItem(text={Text(voice)},onClick={femaleVoice=voice;femaleVoiceMenu=false})
                                    }
                                }
                            }
                            Button(onClick={vm.saveVoices(maleVoice,femaleVoice)},modifier=Modifier.fillMaxWidth()) { Text("Save voice profiles") }
                        }
                    }
                    item {
                        Column(Modifier.fillMaxWidth().background(Panel,RoundedCornerShape(18.dp)).padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                            Text("Original background audio",color=Cyan,fontWeight=FontWeight.Bold)
                            Text((backgroundVolume*100).toInt().toString()+"% volume",color=Color.LightGray)
                            Slider(value=backgroundVolume,onValueChange={backgroundVolume=it},valueRange=0f..1f)
                            Button(onClick={vm.saveBackgroundVolume(backgroundVolume)},modifier=Modifier.fillMaxWidth()) { Text("Save background volume") }
                        }
                    }
                    item { Text(state.notice,color=Color(0xFFB8C4D9)) }
                }
                "Projects" -> {
                    item { Text("Your projects",color=Color.White,style=MaterialTheme.typography.headlineSmall,fontWeight=FontWeight.Bold) }
                    if(state.projects.isEmpty()) item { Text("No projects yet.",color=Color.LightGray) }
                    items(state.projects,key={it.id}) { job ->
                        var clockNow by remember(job.id) { mutableStateOf(System.currentTimeMillis()) }
                        LaunchedEffect(job.id,job.stage,job.startedAt,job.updatedAt) {
                            while(job.startedAt>0L && job.stage!=JobStage.COMPLETE && job.stage!=JobStage.FAILED) {
                                delay(1000)
                                clockNow=System.currentTimeMillis()
                            }
                        }
                        val liveElapsed=if(job.startedAt>0L && job.stage!=JobStage.COMPLETE && job.stage!=JobStage.FAILED)
                            job.elapsedMs+(clockNow-job.updatedAt).coerceAtLeast(0L) else job.elapsedMs
                        Column(Modifier.fillMaxWidth().background(Panel,RoundedCornerShape(16.dp)).padding(16.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                            Text(job.title,color=Color.White,fontWeight=FontWeight.Bold)
                            Text("${job.mode.title} · ${job.stage.title}",color=Cyan)
                            Text(job.message,color=Color.LightGray,style=MaterialTheme.typography.bodySmall)
                            Text("Elapsed · "+elapsedLabel(liveElapsed),color=Cyan,style=MaterialTheme.typography.labelSmall)
                            LinearProgressIndicator(progress={job.progress/100f},modifier=Modifier.fillMaxWidth())
                            if (job.stage == JobStage.CREATED || job.stage == JobStage.FAILED) {
                                Button(onClick={vm.startJob(job.id)},modifier=Modifier.fillMaxWidth()) { Text(if(job.stage==JobStage.FAILED) "Retry pipeline" else "Start processing") }
                            }
                            if (job.stage == JobStage.REVIEW && job.scriptPath != null) {
                                OutlinedButton(onClick={activeScriptJobId=job.id;activeScript=vm.scriptFor(job.id)},modifier=Modifier.fillMaxWidth()) { Text("Review Burmese script") }
                                OutlinedButton(onClick={vm.regenerateScript(job.id)},modifier=Modifier.fillMaxWidth()) { Text("↻ Regenerate script") }
                                Button(onClick={vm.generateVoices(job.id)},modifier=Modifier.fillMaxWidth()) { Text("Generate voice clips") }
                            }
                            if (job.stage == JobStage.TIMELINE) {
                                Text("Voice generation complete · " + job.progress + "%",color=Cyan,fontWeight=FontWeight.Bold)
                                Button(onClick={vm.exportVideo(job.id)},modifier=Modifier.fillMaxWidth()) { Text("Export MP4") }
                            }
                            if (job.stage == JobStage.COMPLETE) {
                                Text(if(job.mode==ProjectMode.SUBTITLE) "Myanmar subtitle complete" else "Export complete",color=Cyan,fontWeight=FontWeight.Bold)
                                Text(job.exportPath ?: "",color=Color.LightGray,style=MaterialTheme.typography.bodySmall)
                                if(job.mode==ProjectMode.SUBTITLE) {
                                    Button(onClick={vm.openSubtitle(job.exportPath)},modifier=Modifier.fillMaxWidth()) { Text("Open Myanmar SRT") }
                                } else {
                                    Button(onClick={vm.openExport(job.exportPath)},modifier=Modifier.fillMaxWidth()) { Text("Open exported video") }
                                }
                            }
                        }
                    }
                }
                else -> {
                    item { Text("Secure API keys",color=Color.White,style=MaterialTheme.typography.headlineSmall,fontWeight=FontWeight.Bold) }
                    item {
                        Column(Modifier.fillMaxWidth().background(Panel,RoundedCornerShape(18.dp)).padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                            Text("AssemblyAI · Transcription",color=Cyan,fontWeight=FontWeight.Bold)
                            OutlinedTextField(assembly,{assembly=it},modifier=Modifier.fillMaxWidth(),label={Text("AssemblyAI API key")},singleLine=true,visualTransformation=PasswordVisualTransformation())
                            Button(onClick={vm.saveAssemblyKey(assembly);assembly=""},modifier=Modifier.fillMaxWidth()) { Text(if(state.assemblyKeyPresent) "Update AssemblyAI key" else "Save AssemblyAI key") }
                            Text(if(state.assemblyKeyPresent) "Key stored encrypted on device" else "Not configured",color=Color.LightGray,style=MaterialTheme.typography.bodySmall)
                        }
                    }
                    item {
                        Column(Modifier.fillMaxWidth().background(Panel,RoundedCornerShape(18.dp)).padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                            Text("Gemini · Script and voice",color=Cyan,fontWeight=FontWeight.Bold)
                            OutlinedTextField(gemini,{gemini=it},modifier=Modifier.fillMaxWidth(),label={Text("Gemini API key")},singleLine=true,visualTransformation=PasswordVisualTransformation())
                            Button(onClick={vm.saveGeminiKey(gemini);gemini=""},modifier=Modifier.fillMaxWidth()) { Text(if(state.geminiKeyPresent) "Update Gemini key" else "Save Gemini key") }
                            Text(if(state.geminiKeyPresent) "Key stored encrypted on device" else "Not configured",color=Color.LightGray,style=MaterialTheme.typography.bodySmall)
                        }
                    }
                    item { Text(state.notice,color=Color(0xFFB8C4D9)) }
                }
            }
        }
        if (activeScript != null) {
            AlertDialog(
                onDismissRequest={activeScript=null;activeScriptJobId=null},
                title={Text("Burmese script review")},
                text={
                    LazyColumn(verticalArrangement=Arrangement.spacedBy(10.dp),modifier=Modifier.heightIn(max=480.dp)) {
                        items(activeScript!!) { line ->
                            Column(verticalArrangement=Arrangement.spacedBy(3.dp)) {
                                Text("Scene " + (line.index+1),color=Cyan,style=MaterialTheme.typography.labelSmall)
                                OutlinedTextField(
                                    value=line.burmeseText,
                                    onValueChange={ edited -> activeScript=activeScript!!.map { current -> if(current.index==line.index) current.copy(burmeseText=edited) else current } },
                                    modifier=Modifier.fillMaxWidth(),
                                    textStyle=MaterialTheme.typography.bodyMedium
                                )
                            }
                            HorizontalDivider()
                        }
                    }
                },
                confirmButton={
                    TextButton(onClick={
                        activeScriptJobId?.let { id -> vm.saveScript(id,activeScript.orEmpty()) }
                        activeScript=null;activeScriptJobId=null
                    }) { Text("Save script") }
                },
                dismissButton={TextButton(onClick={activeScript=null;activeScriptJobId=null}) { Text("Close") }}
            )
        }
    }
}
