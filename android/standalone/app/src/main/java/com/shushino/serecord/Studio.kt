package com.shushino.serecord

import android.Manifest
import com.jemcik.jemrec.recordings.RecordingQuality
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.jemcik.jemrec.setup.SetupStep
import com.jemcik.jemrec.ui.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow

enum class Phase { IDLE, CONSENT, STARTING, ACTIVE, PAUSED, SAVING }
data class Probe(val message: String = "Ready", val phase: Phase = Phase.IDLE,
    val bytes: Long = 0, val peaks: List<Float> = emptyList(), val interrupted:Boolean=false, val group:String="", val input:Input=Input.DEVICE)
val probe = MutableStateFlow(Probe())
data class LiveMeeting(val both: Boolean, val fileName:String, val since: Long = SystemClock.elapsedRealtime()) {
    val paused = MutableStateFlow(false)
    var busy = false
    private var pausedAt = 0L
    private var excluded = 0L
    @Synchronized fun setPaused(value:Boolean) {
        if(value==paused.value)return
        val now=SystemClock.elapsedRealtime()
        if(value)pausedAt=now else excluded+=now-pausedAt
        paused.value=value
    }
    @Synchronized fun elapsed()=(if(paused.value)pausedAt else SystemClock.elapsedRealtime())-since-excluded
    val reading = MutableStateFlow(Reading())
}
val liveMeeting = MutableStateFlow<LiveMeeting?>(null)

internal val ink = Color(0xff100f20)
internal val panel = Color(0xff211f36)
internal val mint = Color(0xffc8baff)
internal val soft = Color(0xffc2bfd5)
internal val coral = Color(0xffff997f)
internal fun clock(seconds: Long) = "%02d:%02d:%02d".format(seconds/3600, seconds/60%60, seconds%60)

@Composable internal fun CardBody(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp), color = panel) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}

@Composable internal fun Meter(peaks: List<Float>) {
    Canvas(Modifier.fillMaxWidth().height(72.dp)) {
        val mid = size.height/2
        val step = size.width/72
        repeat(72) { i ->
            val x = step*(i+0.5f)
            val a = peaks.getOrNull(i+peaks.size-72) ?: 0f
            val h = (mid*a).coerceIn(1f, mid)
            drawLine(if (a > 0) mint else soft.copy(alpha=.38f), Offset(x,mid-h),
                Offset(x,mid+h), step*.58f, StrokeCap.Round)
        }
    }
}

@Composable internal fun Studio(state: UiState, vm: MainViewModel) {
    val ctx=LocalContext.current
    var cfg by remember {mutableStateOf(ctx.options())}
    val save:(Options)->Unit={cfg=it;ctx.store(it)}
    val saving by saveStatus.collectAsState()
    LaunchedEffect(Unit){
        FloatingControl.opened(ctx)
        if(kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO){jobs(ctx).isNotEmpty()} && !capturing())queue(ctx)
    }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val transcriptLink by SpeechJobs.link.collectAsState()
    LaunchedEffect(transcriptLink) { if (transcriptLink != null) tab = 1 }
    var source by rememberSaveable { mutableIntStateOf(0) }
    var setup by rememberSaveable { mutableStateOf(false) }
    val media by probe.collectAsState()
    val live by liveMeeting.collectAsState()
    val ready = state.step == SetupStep.READY
    val snacks = remember { SnackbarHostState() }
    LaunchedEffect(vm) { vm.notices.collect { snacks.showSnackbar(it) } }
    LaunchedEffect(ready) { if (ready) setup = false }
    LaunchedEffect(tab) { if (tab == 1) vm.refresh() else vm.stopPlaying() }
    LaunchedEffect(live) { if (live != null) { source = 0; tab = 0 } }
    LaunchedEffect(media.phase){
        if(media.phase==Phase.CONSENT) FloatingControl.refresh(ctx.applicationContext)
        if(media.interrupted || media.phase==Phase.STARTING || media.phase==Phase.ACTIVE || media.phase==Phase.PAUSED) {
            source=1
            if(media.interrupted || media.phase==Phase.STARTING) tab=0
        }
    }
    BackHandler(tab != 0 || setup) { tab = 0; setup = false }
    MaterialTheme(colorScheme = darkColorScheme(primary = mint, onPrimary = ink,
        secondary = mint, surface = panel, background = ink, onSurface = Color.White,
        onBackground = Color.White, onSurfaceVariant = soft, error = coral)) {
        Scaffold(snackbarHost = { SnackbarHost(snacks) }, bottomBar = {
            Surface(color = panel) {
                Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(8.dp)) {
                    listOf("Record", "Library", "Settings").forEachIndexed { i, title ->
                        TextButton({ tab = i; setup = false }, Modifier.weight(1f).heightIn(min = 48.dp).semantics { selected = tab == i },
                            colors = ButtonDefaults.textButtonColors(
                                containerColor = if (tab == i) mint else Color.Transparent,
                                contentColor = if (tab == i) ink else soft)) { Text(title) }
                    }
                }
            }
        }) { inset ->
            Column(Modifier.padding(inset).fillMaxSize().padding(horizontal = 18.dp)) {
                Row(Modifier.fillMaxWidth().padding(vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    androidx.compose.foundation.Image(
                        androidx.compose.ui.res.painterResource(com.jemcik.jemrec.R.drawable.se_mark),
                        contentDescription=null,modifier=Modifier.size(36.dp))
                    Spacer(Modifier.width(10.dp))
                    Text("SE Record", fontSize = 23.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.weight(1f))
                    if (media.phase==Phase.PAUSED) Text("PAUSED",color=mint) else if (live != null || media.phase == Phase.ACTIVE) Text("●  REC", color = coral)
                }
                if (tab == 1) Library(state,vm) else Column(
                    Modifier.fillMaxWidth().verticalScroll(key(tab,setup,source) { rememberScrollState() }),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    if (tab == 2) {
                        Text("Settings", style = MaterialTheme.typography.headlineMedium)
                        RecordingSettings(state,vm,ready)
                        FolderSettings()
                        if(media.phase==Phase.IDLE) FormatControls(cfg,save)
                        OverlayOptions()
                        if (ready && live == null) MeetingOptions(state,vm,true) {}
                        CardBody {
                            Text("Privacy & storage", color = mint)
                            Text("Remote only leaves the recorder microphone off. Both sides records your surroundings even if you mute yourself in Meet.")
                            Text("Save location applies to new recordings and audio exports. Temporary files use phone storage. Transcripts have their own file picker.", color = soft)
                            Text("You control Wireless debugging in Android settings. Turn it off after use.", color = soft)
                        }
                        CardBody {
                            Text("SE Record  /  1.1.1", color = mint)
                            Text("Meeting engine and export tools adapted from JemRec under Apache 2.0. Includes scrcpy-derived components.", color = soft)
                            Credits()
                        }
                    } else if (setup && !ready) {
                        TextButton({ setup = false }) { Text("‹  Back to recorder") }
                        SetupScreen(state,vm)
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("Meetings","Recorder").forEachIndexed { i, label ->
                                FilterChip(source == i, { source = i }, { Text(label) })
                            }
                        }
                        if(saving.isNotBlank())Text(saving,color=mint)
                        if (source == 1) CapturePanel(media,live == null,cfg,save)
                        else if (live != null) ActiveMeeting(requireNotNull(live))
                        else if (!ready) CardBody {
                            Text("Meeting recorder", style = MaterialTheme.typography.headlineSmall)
                            Text("Pair over Wireless debugging to run the local recording helper with Android shell access. Choose whether to record each call. You control debugging in Settings.",color = soft)
                            Button({ setup = true; vm.refreshSetup() },Modifier.fillMaxWidth()) { Text("Set up meetings") }
                        } else MeetingOptions(state,vm,false) { tab = 2 }
                        Text("Get permission before recording others.", color = soft, fontSize = 13.sp)
                    }
                    Spacer(Modifier.height(12.dp))
                }
            }
        }
        if (state.askingToTurnOff) TurnOffAwayFromWifiDialog(
            onTurnOff = { vm.answerTurnOff(true) }, onCancel = { vm.answerTurnOff(false) })
        ShareSheets(state,vm)
    }
}

@Composable private fun ActiveMeeting(session: LiveMeeting) {
    val reading by session.reading.collectAsState()
    var seconds by remember(session) { mutableLongStateOf(0) }
    LaunchedEffect(session) {
        while (true) { seconds = session.elapsed()/1000; delay(500) }
    }
    CardBody {
        val paused by session.paused.collectAsState()
        Text(if(paused)"MEETING PAUSED" else "MEETING IN PROGRESS", letterSpacing = 2.sp, color = mint)
        Text(clock(seconds), fontSize = 42.sp)
        Text(if (session.both) "Both sides  •  Mic requested" else "Remote only  •  Recorder mic off",
            color = if (session.both) coral else mint)
        Text(reading.route, color = soft)
        Meter(reading.peaks)
        LevelBar("Remote",reading.far,mint)
        if (session.both) LevelBar("Mic",reading.near,coral)
        Surface(color = (if (reading.warning != null) coral else mint).copy(alpha=.1f),
            shape = RoundedCornerShape(14.dp)) {
            Text(reading.label, Modifier.fillMaxWidth().padding(14.dp),
                color = if (reading.warning != null) coral else mint)
        }
        Text(if(paused)"Paused audio is discarded. Inputs remain active." else "Stop from floating controls or end the call to save.", color = soft)
    }
}

@Composable private fun MeetingOptions(state: UiState, vm: MainViewModel, settings: Boolean, configure: () -> Unit) {
    val ctx = LocalContext.current
    CardBody {
        Text(when {
            !state.voipSupported -> "Meeting capture unavailable"
            !state.enabled -> "Meeting prompts off"
            !state.daemonRunning -> "Reconnect to record"
            state.voipEnabled.isEmpty() -> "Choose a meeting app"
            else -> "Ready for your next call"
        }, style = MaterialTheme.typography.headlineSmall)
        if (!state.enabled) Button({ vm.setEnabled(true) }) { Text("Enable meeting prompts") }
        else if (!state.daemonRunning) Button({ vm.reconnect() }) { Text("Reconnect") }
        if (state.voipSupported) {
            Text("Choose Remote only or Both sides when prompted. Both sides can record room sound even on mute.", color = soft)
            if (state.voipInstalled.isEmpty()) Text("No supported calling apps found.")
            if (!settings) {
                val enabled = state.voipInstalled.filter { it.pkg in state.voipEnabled }
                if (enabled.isNotEmpty()) Text(enabled.joinToString("  /  ") { it.label }, color = mint)
                OutlinedButton(configure,Modifier.fillMaxWidth()) { Text("Manage meeting apps") }
            }
            if (settings) state.voipInstalled.forEach { app ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(app.label,Modifier.weight(1f))
                    Switch(app.pkg in state.voipEnabled, { vm.setVoipApp(app.pkg,it) })
                }
            }
            if (!settings && "com.google.android.apps.tachyon" in state.voipEnabled && state.daemonRunning && state.enabled)
                Button({
                    runCatching { ctx.startActivity(requireNotNull(ctx.packageManager.getLaunchIntentForPackage("com.google.android.apps.tachyon"))) }
                        .onFailure { Toast.makeText(ctx,"Open Meet from your launcher",Toast.LENGTH_SHORT).show() }
                },Modifier.fillMaxWidth()) { Text("Open Google Meet") }
        }
        if (settings && state.enabled) TextButton({ vm.setEnabled(false) }) { Text("Turn off meeting prompts") }
    }
}

@Composable private fun Credits() {
    val ctx = LocalContext.current
    var open by remember { mutableStateOf(false) }
    TextButton({ open = true }) { Text("Open source notices") }
    if (open) AlertDialog(onDismissRequest = { open = false }, title = { Text("Credits") },
        text = { Text(remember { listOf("credits.txt","licenses/LGPL-2.1.txt").joinToString("\n") { path -> ctx.assets.open(path).bufferedReader().use { it.readText() } } },
            Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { TextButton({ open = false }) { Text("Close") } })
}

@Composable private fun LevelBar(name: String, peak: Int, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(name,Modifier.width(68.dp),fontSize = 14.sp)
        Box(Modifier.weight(1f).height(8.dp).clip(RoundedCornerShape(6.dp)).background(ink)) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(height(peak)).background(if (peak>31000) coral else color))
        }
        Text(if (peak <= 0) "   -- dB" else "   "+db(peak)+" dB",color = soft,fontSize = 13.sp)
    }
}

@Composable private fun RecordingSettings(state: UiState, vm: MainViewModel, ready: Boolean) {
    val ctx = LocalContext.current
    var threshold by remember { mutableIntStateOf(warningSeconds(ctx)) }
    CardBody {
        Text("Silence warning",style = MaterialTheme.typography.titleLarge)
        Text("Warn after this much quiet audio. In meetings only the remote side counts.",color = soft)
        Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.SpaceBetween) {
            listOf(5,10,30,60).forEach { n ->
                FilterChip(n == threshold,{
                    threshold = n
                    ctx.getSharedPreferences("studio",0).edit().putInt("quietSeconds",n).apply()
                },{ Text("${n}s") })
            }
        }
        Text("Visual warning in the app and recording notification. No beep or automatic stop.",color = soft,fontSize = 13.sp)
    }
    if (ready) CardBody {
        Text("Meeting quality",style = MaterialTheme.typography.titleLarge)
        Text("Remote only saves mono. Both sides saves stereo. Quality applies to the next call.",color=soft)
        RecordingQuality.entries.chunked(2).forEach { options ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                options.forEach { q ->
                    FilterChip(q==state.quality, { vm.setQuality(q) },
                        { Text("${q.bitRate/1000} kbps") }, Modifier.weight(1f))
                }
            }
        }
        val prefs=remember {ctx.getSharedPreferences("studio",0)}
        var copy by remember {mutableStateOf(prefs.getString("meetingCopy","").orEmpty())}
        Text("Save an extra copy after calls",color=mint)
        val formats=listOf("")+Output.entries.map{it.name}
        Choices(listOf("Off","WAV","MP3","M4A"),formats.indexOf(copy)){ i->
            copy=formats[i]
            prefs.edit().putString("meetingCopy",copy).apply()
        }
        Text("Original Opus files are kept. Compressed copies use the recorder bitrate.",color=soft)
        Text("About ${state.quality.mbPerHour} MB per hour in Opus. WAV exports need more space.", color=soft)
    }
}
