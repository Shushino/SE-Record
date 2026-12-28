package com.shushino.serecord

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import java.text.SimpleDateFormat
import java.util.*
import kotlinx.coroutines.*

@Composable internal fun Choices(options:List<String>, selected:Int, enabled:Boolean=true, choose:(Int)->Unit){
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(7.dp)) {
        options.forEachIndexed { index,title->
            FilterChip(selected==index,{choose(index)},{Text(title)},enabled=enabled)
        }
    }
}

@Composable internal fun CapturePanel(media:Probe,available:Boolean,config:Options,save:(Options)->Unit) {
    val ctx=LocalContext.current
    val active=media.phase==Phase.ACTIVE
    val paused=media.phase==Phase.PAUSED
    val idle=media.phase==Phase.IDLE
    var group by rememberSaveable { mutableStateOf("") }
    var input by rememberSaveable { mutableStateOf(config.input) }
    var elapsed by rememberSaveable { mutableLongStateOf(0L) }
    var oldGroup by rememberSaveable { mutableStateOf("") }
    val usable by produceState(0L,media.phase) {
        do {
            value=withContext(Dispatchers.IO){ctx.noBackupFilesDir.usableSpace}
            delay(10000)
        }while(true)
    }
    val enough=usable>config.reserve(48000)+48000L*2*config.channels
    fun cancel(text:String){
        probe.value=Probe(text,bytes=elapsed,interrupted=oldGroup.isNotEmpty(),group=oldGroup,input=config.input)
    }
    fun start(data:Intent?){
        if(liveMeeting.value!=null){cancel("A meeting is recording");return}
        probe.value=Probe("Starting…",Phase.STARTING,elapsed,input=input)
        val intent=Intent(ctx,PlaybackService::class.java).putExtra("input",input.name)
            .putExtra("previous",elapsed).putExtra("group",group).putExtra("grant",data)
        runCatching { ContextCompat.startForegroundService(ctx,intent) }
            .onFailure {cancel("Could not start recording")}
    }
    val grant=rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()){
        if(it.resultCode==Activity.RESULT_OK && it.data!=null)start(it.data) else cancel("Sharing cancelled")
    }
    val permissions=rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()){
        if(it[Manifest.permission.RECORD_AUDIO]!=true) cancel("Audio permission required")
        else if(input.device)runCatching {
            grant.launch(requireNotNull(ctx.getSystemService(MediaProjectionManager::class.java)).createScreenCaptureIntent())
        }.onFailure {cancel("Playback sharing unavailable")}
        else start(null)
    }
    fun ask(mode:Input){
        oldGroup=if(media.interrupted)media.group else ""
        elapsed=if(media.interrupted)media.bytes else 0
        group=if(oldGroup.isEmpty()) mode.label+"_"+SimpleDateFormat("yyyyMMdd_HHmmss_SSS",Locale.US).format(Date())
            else oldGroup.substringBefore("_resume")+"_resume"+System.currentTimeMillis()
        input=mode
        probe.value=Probe("Waiting for Android…",Phase.CONSENT,elapsed,input=mode)
        permissions.launch(if(Build.VERSION.SDK_INT>=33)arrayOf(Manifest.permission.RECORD_AUDIO,Manifest.permission.POST_NOTIFICATIONS)
            else arrayOf(Manifest.permission.RECORD_AUDIO))
    }
    if(idle && !media.interrupted) {
        Choices(Input.entries.map{it.label},config.input.ordinal){save(config.copy(input=Input.entries[it]))}
    }
    val visible=if(idle && !media.interrupted)config.input else media.input
    CardBody {
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween){
            Text(visible.label.uppercase()+"  /  "+config.output.name, color=mint,letterSpacing=1.sp)
            Text(if(visible.mic)"Mic input" else "Mic off",color=if(visible.mic)coral else soft)
        }
        Text(clock(media.bytes/192000),fontSize=44.sp)
        Meter(media.peaks)
        Text(media.message,color=if(media.interrupted || media.message.contains("Quiet for"))coral else mint)
        if(active || paused) {
            Row(horizontalArrangement=Arrangement.spacedBy(10.dp)){
                OutlinedButton({command(ctx,if(paused)"resume" else "pause")},Modifier.weight(1f)){
                    Text(if(paused)"Resume" else "Pause")
                }
                Button({command(ctx,"stop")}, Modifier.weight(1f),colors=ButtonDefaults.buttonColors(containerColor=coral)){
                    Text("Stop & save")
                }
            }
        }else if(media.interrupted){
            Text("Sharing ended. Recording is stopped. Reconnect to start a new part.",color=soft)
            Button({ask(media.input)},enabled=available && enough){Text("Reconnect")}
            if(media.input==Input.MIX) OutlinedButton({ask(Input.MIC)},enabled=available && enough){Text("Continue with mic only")}
            TextButton({probe.value=Probe("Finished",bytes=media.bytes)}){Text("Finish")}
        }else if(idle){
            Text(when(config.input){
                Input.MIC->"Uses your microphone. Records your surroundings in mono."
                Input.DEVICE->"Records eligible media and games in stereo. Use Meetings for calls."
                Input.MIX->"Adds your microphone to eligible device audio. Use headphones to avoid echoes."
            },color=soft)
            Button({ask(config.input)},Modifier.fillMaxWidth().heightIn(min=56.dp),
                enabled=available && enough,colors=ButtonDefaults.buttonColors(containerColor=coral)){
                Text(if(!available)"Meeting active" else if(!enough)"Check free space" else "●   Start recording")
            }
        }
        val bytesSec=if(config.encodeLive)config.kbps*125 else 96000*config.channels
        Text("%.1f GB free   /   ~%d MB per hour".format(usable/1e9,bytesSec*36/10000),color=soft,fontSize=13.sp)
    }
    if(idle && !media.interrupted)FormatControls(config,save)
}

@Composable internal fun FormatControls(cfg:Options,save:(Options)->Unit) {
    CardBody {
        Text("Recorder output", style=MaterialTheme.typography.titleLarge)
        Choices(Output.entries.map{it.name},cfg.output.ordinal){save(cfg.copy(output=Output.entries[it]))}
        if(cfg.compressed){
            val rates=listOf(96,128,160,192,256,320)
            Text("Bitrate in kbps", color=soft)
            Choices(rates.map{it.toString()},rates.indexOf(cfg.kbps)){save(cfg.copy(kbps=rates[it]))}
            Choices(listOf("WAV first","Direct"),if(cfg.direct)1 else 0){save(cfg.copy(direct=it==1))}
            Text(if(cfg.direct)"Encodes while recording. A crash may lose the open part. Test speed before long sessions."
                else "Uses temporary WAV storage. Conversion starts after Stop. Each part is kept until its saved copy is verified.",color=soft)
            if(cfg.direct && cfg.output==Output.M4A) {
                Text("M4A safety splits",color=mint)
                val intervals=listOf(0,15,30,60)
                Choices(listOf("Off","15m","30m","60m"),intervals.indexOf(cfg.minutes)){save(cfg.copy(minutes=intervals[it]))}
            }
        }
        Text("Gain   "+(if(cfg.gain>0)"+" else "")+cfg.gain+" dB", color=mint)
        Slider(cfg.gain.toFloat(),{save(cfg.copy(gain=kotlin.math.round(it/3).toInt()*3))},
            valueRange=-6f..12f,steps=5)
        Text("Soft limiting is on. Applies to Device, Mic and Mix. Meetings keep the original Opus recording.",color=soft,fontSize=13.sp)
    }
}

@Composable internal fun OverlayOptions(){
    val ctx=LocalContext.current
    val mode by FloatingControl.mode.collectAsState()
    var allowed by remember { mutableStateOf(Settings.canDrawOverlays(ctx)) }
    var error by remember {mutableStateOf(false)}
    LifecycleResumeEffect(Unit){
        allowed=Settings.canDrawOverlays(ctx)
        FloatingControl.refresh(ctx.applicationContext)
        onPauseOrDispose {}
    }
    CardBody {
        Text("Floating controls",style=MaterialTheme.typography.titleLarge)
        listOf("Off","Only while recording","When I open SE Record").forEachIndexed { i,title->
            TextButton({
                ctx.getSharedPreferences("studio",0).edit().putInt("overlay",i).apply()
                FloatingControl.opened(ctx)
            },Modifier.fillMaxWidth()) {
                Text(if(mode==i)"●   " else "○   ")
                Text(title,Modifier.weight(1f))
            }
        }
        if(mode>0){
            Text("Tap to expand. Pause or resume, stop and save, or minimize. Drag to move. Minimizing keeps recording.",color=soft)
            if(!allowed)OutlinedButton({
                runCatching {ctx.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:"+ctx.packageName)))}
                    .onFailure {error=true}
            }) {Text("Allow display over apps")}
            if(error)Text("Floating controls are unavailable on this device.",color=coral)
        }
    }
}
