package com.shushino.serecord

import android.content.*
import android.media.MediaPlayer
import android.net.Uri
import android.provider.MediaStore.Audio.Media as Media
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.jemcik.jemrec.audio.PcmDecoder
import com.jemcik.jemrec.ui.MainViewModel
import com.jemcik.jemrec.ui.UiState
import kotlinx.coroutines.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal data class Entry(val uri:Uri,val name:String,val ms:Long,val bytes:Long,val date:Long,val folder:String){
    val ext=name.substringAfterLast('.').lowercase()
    val meeting=ext=="ogg"
    val part=name.substringBeforeLast('.').substringAfterLast("_p","").toIntOrNull()
    val group=if(part!=null) sessionTitleKey(name) else uri.toString()
    val category=when {
        meeting->1
        folder.contains("/Meet/") || name.startsWith("Export_")->3
        else->2
    }
    val label=when {
        meeting && name.contains("_meet")->"Google Meet"
        meeting->"Meeting"
        name.startsWith("Device_") || name.startsWith("Internal_")->"Device audio"
        name.startsWith("Mic_")->"Microphone"
        name.startsWith("Mix_")->"Device + mic"
        else->name.substringBeforeLast('.')
    }
}
private fun library(ctx:Context):List<Entry> {
    val result=mutableListOf<Entry>()
    val root=Media.EXTERNAL_CONTENT_URI
    ctx.contentResolver.query(root,arrayOf(Media._ID,Media.DISPLAY_NAME,Media.DURATION,Media.SIZE,
        Media.DATE_ADDED,Media.RELATIVE_PATH,Media.OWNER_PACKAGE_NAME),
        "${Media.IS_PENDING}=0 AND ${Media.RELATIVE_PATH} IN (?,?,?)",
        arrayOf(AUDIO_PATH,"Music/SE Record/Meet/","Recordings/SE Record/"),
        "${Media.DATE_ADDED} DESC")?.use { c->
        while(c.moveToNext()){
            if(c.getString(6)!=ctx.packageName) continue
            val item=Entry(ContentUris.withAppendedId(root,c.getLong(0)),c.getString(1),c.getLong(2),c.getLong(3),
                c.getLong(4)*1000,c.getString(5))
            if(item.ext in listOf("ogg","wav","mp3","m4a"))result.add(item)
        }
    }
    return (result + folderEntries(ctx)).sortedByDescending { it.date }
}
internal fun owned(ctx:Context,item:Entry):Boolean = if(android.provider.DocumentsContract.isDocumentUri(ctx,item.uri)) folderOwned(ctx,item) else ctx.contentResolver.query(item.uri,
    arrayOf(Media.DISPLAY_NAME,Media.OWNER_PACKAGE_NAME,Media.SIZE),null,null,null)?.use {
    it.moveToFirst() && it.getString(0)==item.name && it.getString(1)==ctx.packageName && it.getLong(2)==item.bytes
}==true

private class Deck:AutoCloseable {
    private var player:MediaPlayer?=null
    var selected by mutableStateOf<Uri?>(null)
    var duration by mutableIntStateOf(0)
    var position by mutableIntStateOf(0)
    var playing by mutableStateOf(false)
    fun play(ctx:Context,uri:Uri,following:List<Uri> = emptyList()){
        if(selected==uri && duration>0){
            if(playing)player?.pause() else player?.start()
            playing=!playing
            return
        }
        close()
        selected=uri
        val current=MediaPlayer()
        player=current
        try{
            current.setOnErrorListener { _,_,_->
                if(player===current)close()
                Toast.makeText(ctx,"Could not play this file",Toast.LENGTH_SHORT).show()
                true
            }
            current.setOnPreparedListener {
                if(player===it && !capturing()){duration=it.duration;it.start();playing=true}
                else if(player===it)close()
            }
            current.setOnCompletionListener {
                if(player===it){
                    close()
                    if(following.isNotEmpty() && !capturing()){
                        runCatching { play(ctx,following.first(),following.drop(1)) }
                            .onFailure { Toast.makeText(ctx,"Next part unavailable",Toast.LENGTH_SHORT).show() }
                    }
                }
            }
            current.setDataSource(ctx,uri)
            current.prepareAsync()
        }catch(e:Exception){close();throw e}
    }
    fun tick(){ if(playing)position=player?.currentPosition?:0 }
    fun seek(ms:Int){position=ms;player?.seekTo(ms)}
    override fun close(){player?.release();player=null;selected=null;playing=false;position=0;duration=0}
}

@Composable internal fun Library(state:UiState,vm:MainViewModel){
    val ctx=LocalContext.current
    val prefs=remember {ctx.getSharedPreferences("titles",0)}
    var filter by rememberSaveable { mutableIntStateOf(0) }
    var query by rememberSaveable { mutableStateOf("") }
    var reload by remember { mutableIntStateOf(0) }
    val version by libraryVersion.collectAsState()
    val status by saveStatus.collectAsState()
    val folderMessage by folderNotice.collectAsState()
    val deck=remember { Deck() }
    val scope=rememberCoroutineScope()
    var issue by remember {mutableStateOf("")}
    val files by produceState<List<Entry>?>(null,version,reload,state.recordings.size){
        runCatching {withContext(Dispatchers.IO){library(ctx)}}
            .onSuccess {value=it;issue=""}.onFailure { if(it !is CancellationException)issue="Library unavailable. Try Refresh." }
    }
    val phase by probe.collectAsState()
    val live by liveMeeting.collectAsState()
    val busy=phase.phase!=Phase.IDLE || live!=null
    val parts by produceState<List<Part>>(emptyList(),version,reload,busy) {
        value=withContext(Dispatchers.IO){
            jobs(ctx).mapNotNull {runCatching{Part(it)}.getOrNull()}.filter {it.errorFile.exists()}
        }
    }
    DisposableEffect(Unit){onDispose {deck.close()}}
    LifecycleResumeEffect(Unit){reload++;onPauseOrDispose {deck.close()}}
    LaunchedEffect(busy){if(busy)deck.close()}
    LaunchedEffect(deck.playing){while(deck.playing){deck.tick();delay(300)}}
    fun title(item:Entry)=prefs.getString(item.group,null)?:item.label
    val groups=remember(files,filter,query,reload){
        files.orEmpty().filter { filter==0 || it.category==filter }.groupBy {it.group}
            .filterValues { items -> items.any { title(it).contains(query,true) || it.name.contains(query,true) } }
    }
    var action by remember{mutableStateOf("")}
    val task by SpeechJobs.state.collectAsState()
    val link by SpeechJobs.link.collectAsState()
    var speech by remember { mutableStateOf<Pair<android.net.Uri, Long>?>(null) }
    LaunchedEffect(link) {
        link?.let { uri ->
            speech = uri to (task?.takeIf { it.uri == uri }?.duration ?: files?.find { it.uri == uri }?.ms ?: 0L)
            SpeechJobs.link.value = null
        }
    }
    speech?.let { (uri, ms) -> key(uri) { TranscriptDialog(uri,ms,busy) { speech=null } } }
    var edit by remember{mutableStateOf<Entry?>(null)}
    var name by remember{mutableStateOf("")}
    fun toast(msg:String)=Toast.makeText(ctx,msg,Toast.LENGTH_LONG).show()
    fun open(entry:Entry,kind:String){action=kind;edit=entry;name=title(entry)}
    LazyColumn(verticalArrangement=Arrangement.spacedBy(12.dp)){
        item{
            Row(verticalAlignment=Alignment.CenterVertically){
                Text("Library",style=MaterialTheme.typography.headlineMedium,modifier=Modifier.weight(1f))
                TextButton({reload++;vm.refresh()}){Text("Refresh")}
            }
            task?.takeIf { it.running }?.let { active ->
                OutlinedButton({ speech = active.uri to active.duration }) {
                    Text("Transcribing: " + active.progress.text)
                }
            }
            OutlinedTextField(query,{query=it},Modifier.fillMaxWidth(),singleLine=true,placeholder={Text("Search titles and files")})
            Choices(listOf("All","Meetings","Recorder","Exports"),filter){filter=it}
            if(status.isNotBlank())Text(status,color=mint)
            if(folderMessage.isNotBlank())Text(folderMessage,color=coral)
            if(issue.isNotEmpty())Text(issue,color=coral)
        }
        items(parts,key={it.dir.name}) { part->
            CardBody {
                Text("Unfinished save",color=coral)
                Text(part.name)
                Text(remember(part){runCatching{part.errorFile.readText()}.getOrDefault("Retry saving")},color=soft)
                Button({part.errorFile.delete();queue(ctx);reload++},enabled=!busy){Text("Retry")}
            }
        }
        if(groups.isEmpty())item{
            CardBody{Text(if(files==null)"Loading…" else if(query.isEmpty())"No recordings here yet" else "No matching titles")
                Text("Files created by SE Record appear here after saving.",color=soft)}
        }
        items(groups.keys.toList(),key={it}){key->
            val entries=groups.getValue(key).sortedBy { it.name }
            val top=entries.first()
            val missing=remember(entries,version,reload) {
                val expected=ctx.getSharedPreferences("sessionParts",0).getStringSet(key,emptySet()).orEmpty()
                expected.minus(entries.map { it.name }.toSet()).size
            }
            var expanded by rememberSaveable(key){mutableStateOf(false)}
            CardBody {
                Row(verticalAlignment=Alignment.CenterVertically){
                    Text(title(top),Modifier.weight(1f),style=MaterialTheme.typography.titleLarge,maxLines=2,overflow=TextOverflow.Ellipsis)
                    Text(top.ext.uppercase(),color=mint,letterSpacing=1.sp)
                }
                Text(SimpleDateFormat("d MMM yyyy  ·  HH:mm",Locale.getDefault()).format(Date(top.date))+
                    "   /   "+clock(entries.sumOf{it.ms}/1000),color=soft)
                if(missing>0)Text("$missing saved part(s) unavailable. Check moved or deleted files.",color=coral)
                if(entries.size>1)TextButton({expanded=!expanded}){Text(if(expanded)"Collapse" else "Show all "+entries.size+" parts")}
                for(entry in if(expanded)entries else listOf(entries.find { it.uri==deck.selected } ?: top)){
                    Text(entry.name+"  ·  %.2f MB".format(entry.bytes/1e6),color=soft,fontSize=12.sp)
                    if(deck.selected==entry.uri && deck.duration>0){
                        Slider(deck.position.toFloat(),{deck.seek(it.toInt())},valueRange=0f..deck.duration.toFloat())
                        Text(clock(deck.position/1000L)+" / "+clock(deck.duration/1000L))
                    }
                    Row(horizontalArrangement=Arrangement.spacedBy(6.dp)){
                        Button({runCatching { deck.play(ctx,entry.uri,entries.dropWhile { it.uri!=entry.uri }.drop(1).map {it.uri}) }.onFailure{toast("Could not play this file")}},enabled=!busy){
                            Text(if(deck.selected==entry.uri && deck.playing)"Pause" else if(entries.size>1 && entry==entries.first()) "Play all" else "Play")
                        }
                        OutlinedButton({open(entry,"Export")},enabled=!busy){Text("Export")}
                        TextButton({open(entry,"Options")}){Text("More")}
                    }
                    TextButton({deck.close();speech=entry.uri to entry.ms},enabled=!busy){Text("Transcribe")}
                }
            }
        }
        item{Spacer(Modifier.height(16.dp))}
    }
    edit?.let {item->
        AlertDialog(onDismissRequest={edit=null},title={Text(action)},text={
            Column{
                Text(item.name,color=soft)
                when(action){
                    "Rename"->{
                        OutlinedTextField(name,{name=it.take(80)},singleLine=true,label={Text("Session title")})
                        Text("Updates the library title for all parts. Filenames stay unchanged.")
                    }
                    "Delete"->Text("Permanently delete this file only? Other parts stay on your phone.")
                    "Export"->{
                        Text("Save a separate copy. The original stays in place.")
                        Output.entries.filter {it.ext!=item.ext}.forEach { format->
                            TextButton({
                                edit=null
                                val app=ctx.applicationContext
                                scope.launch {
                                    val result=withContext(Dispatchers.IO){runCatching {
                                        check(owned(app,item))
                                        val info=requireNotNull(PcmDecoder.probe(app,item.uri))
                                        require(info.channels in 1..2)
                                        Part.create(app,"Export_"+System.currentTimeMillis(),info.channels,format,app.options().kbps,false,item.uri)
                                        queue(app)
                                    }}
                                    toast(if(result.isSuccess)"Export queued" else "Unable to export this file")
                                }
                            }){Text("Save "+format.name)}
                        }
                        val rec=state.recordings.find { it.uri==item.uri }
                            ?: com.jemcik.jemrec.recordings.Recording(item.name,item.uri,"",false,"","")
                        if(rec.isGoogleMeet){
                            TextButton({edit=null;vm.share(rec)}){Text("Meet channel options")}
                        }
                    }
                    else->{
                        TextButton({edit=null;runCatching {
                            val send=Intent(Intent.ACTION_SEND).setType(ctx.contentResolver.getType(item.uri)?:"audio/*")
                                .putExtra(Intent.EXTRA_STREAM,item.uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            ctx.startActivity(Intent.createChooser(send,"Share recording"))
                        }.onFailure{toast("Sharing unavailable")}}){Text("Share original")}
                        TextButton({action="Rename"}){Text("Rename session")}
                        TextButton({action="Delete"},enabled=!busy){Text("Delete file",color=coral)}
                    }
                }
            }
        },confirmButton={
            when(action){
                "Rename"->TextButton({prefs.edit().putString(item.group,name.trim()).apply();edit=null;reload++},enabled=name.isNotBlank()){Text("Save")}
                "Delete"->TextButton({
                    edit=null;deck.close()
                    scope.launch {
                        val ok=withContext(Dispatchers.IO){runCatching {deleteEntry(ctx,item)}.getOrDefault(false)}
                        if(ok) SpeechJobs.forget(ctx,item.uri) else toast("File changed or unavailable")
                        reload++;vm.refresh()
                    }
                },enabled=!busy && !(task?.running == true && task?.uri == item.uri)){Text("Delete",color=coral)}
                else->TextButton({edit=null}){Text("Close")}
            }
        },dismissButton={if(action=="Delete" || action=="Rename")TextButton({edit=null}){Text("Cancel")}})
    }
}
