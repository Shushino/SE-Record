package com.shushino.serecord

import android.content.*
import android.net.Uri
import android.provider.MediaStore.Audio.Media as Media
import androidx.work.*
import com.jemcik.jemrec.audio.PcmDecoder
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.*
import java.util.UUID
import kotlin.math.abs

const val AUDIO_PATH="Music/Recordings/SE Record/"
val saveStatus=MutableStateFlow("")
val libraryVersion=MutableStateFlow(0)
internal fun capturing() = liveMeeting.value!=null || probe.value.phase!=Phase.IDLE

internal fun Context.options():Options = getSharedPreferences("studio",0).let {
    Options(Input.valueOf(it.getString("input","DEVICE")!!),Output.valueOf(it.getString("format","WAV")!!),
        it.getInt("gain",0),it.getInt("kbps",128),it.getBoolean("direct",false),it.getInt("minutes",15))
}
internal fun Context.store(o:Options){
    getSharedPreferences("studio",0).edit().putString("input",o.input.name).putString("format",o.output.name)
        .putInt("gain",o.gain).putInt("kbps",o.kbps).putBoolean("direct",o.direct).putInt("minutes",o.minutes).apply()
}
internal fun queue(ctx:Context){
    WorkManager.getInstance(ctx).enqueueUniqueWork("audio-files",ExistingWorkPolicy.APPEND_OR_REPLACE,
        OneTimeWorkRequestBuilder<SaveWorker>().build())
}
internal fun jobRoot(ctx:Context)=File(ctx.noBackupFilesDir,"audio-parts")
internal fun jobs(ctx:Context)=jobRoot(ctx).listFiles()?.filter { it.isDirectory && File(it,"config").isFile }?.sortedBy { it.name }.orEmpty()

// The app owns this directory. Original MediaStore recordings are always read-only inputs.
internal class Part(val dir:File) {
    private val fields=File(dir,"config").readLines()
    val name=fields[0]
    val channels=fields[1].toInt()
    val type=Output.valueOf(fields[2])
    val rate=fields[3].toInt()
    val direct=fields[4].toBoolean()
    val original=fields.getOrNull(5)?.let(Uri::parse)
    val wav=File(dir,"source.wav")
    val encoded=File(dir,"encoded."+type.ext)
    val source get()=if(direct) encoded else wav
    val errorFile=File(dir,"failure")
    val framesFile=File(dir,"frames")
    val location=File(dir,"uri")
    fun mark(file:File,text:String) {
        val tmp=File(dir,file.name+".tmp")
        tmp.outputStream().use { it.write(text.toByteArray());it.fd.sync() }
        check(tmp.renameTo(file))
    }
    companion object {
        fun create(ctx:Context,title:String,channels:Int,format:Output,rate:Int,direct:Boolean,uri:Uri?=null):Part {
            return createIn(jobRoot(ctx),title,channels,format,rate,direct,uri)
        }
        fun createIn(root:File,title:String,channels:Int,format:Output,rate:Int,direct:Boolean,uri:Uri?=null):Part {
            val dir=File(root,System.currentTimeMillis().toString()+"-"+UUID.randomUUID())
            check(dir.mkdirs())
            val data=listOfNotNull(title,channels.toString(),format.name,rate.toString(),direct.toString(),uri?.toString())
            val tmp=File(dir,"config.tmp")
            tmp.writeText(data.joinToString("\n"))
            check(tmp.renameTo(File(dir,"config")))
            return Part(dir)
        }
    }
}

internal class RecorderFiles(private val root:File,private val cfg:Options,private val group:String,
    private val limit:Long=cfg.partFrames, private val available:()->Long={root.usableSpace}):Closeable {
    constructor(ctx:Context,cfg:Options,group:String):this(jobRoot(ctx),cfg,group,cfg.partFrames,{ctx.noBackupFilesDir.usableSpace})
    init { require(limit>0) }
    @Volatile private var index=0
    private var part:Part?=null
    private var writer:AudioSink?=null
    @Volatile private var frames=0L
    private var nextCheck=0L
    private var largestClosed=0L
    val number get()=index
    val remaining get()=limit-frames
    fun write(block:ByteArray,count:Int) {
        val frame=2*cfg.channels
        require(count%frame==0)
        if(frames>=nextCheck) {
            check(available()>cfg.reserve(maxOf(largestClosed,minOf(limit,frames+48000))) + 48000L*frame){"Low storage. Recording stopped safely."}
            nextCheck=frames+48000
        }
        if(writer==null) {
            val name=group+"_p"+(++index).toString().padStart(3,'0')
            val job=Part.createIn(root,name,cfg.channels,cfg.output,cfg.kbps,cfg.encodeLive)
            part=job
            writer=sink(job.source,if(cfg.encodeLive) cfg.output else Output.WAV,cfg.channels,cfg.kbps)
        }
        val n=minOf(count.toLong(),remaining*frame).toInt()
        writer!!.write(block,n)
        frames+=n/frame
        if(remaining==0L){
            close()
            if(n<count){
                block.copyInto(block,0,n,count)
                write(block,count-n)
            }
        }
    }
    override fun close() {
        val active=writer ?: return
        writer=null
        try {
            active.close()
            largestClosed=maxOf(largestClosed,frames)
            part?.let { it.mark(it.framesFile,frames.toString()) }
        } finally { frames=0;nextCheck=0;part=null }
    }
}

private class YieldSave:Exception()
class SaveWorker(context:Context,params:WorkerParameters):Worker(context,params) {
    private val ctx=applicationContext
    private val resolver=ctx.contentResolver
    private fun yieldToRecorder(){
        if(isStopped || capturing()) throw YieldSave()
    }
    override fun doWork():Result {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
        if(capturing()) return Result.retry()
        var failed=false
        for(dir in jobs(ctx)) {
            try {
                val part=Part(dir)
                if(part.errorFile.exists()){failed=true;continue}
                yieldToRecorder()
                saveStatus.value="Saving "+part.name
                publish(part)
                libraryVersion.value++
            } catch(_:YieldSave) {
                saveStatus.value="Save queued until recording ends"
                return Result.retry()
            } catch(e:Exception){
                failed=true
                runCatching { File(dir,"failure").writeText(e.message?.take(120) ?: "Could not finish saving") }
            }
        }
        saveStatus.value=if(failed) "Check unfinished saves in Library" else ""
        libraryVersion.value++
        return Result.success()
    }

    private fun decode(uri:Uri,channels:Int,write:((ByteArray,Int)->Unit)?=null):Long {
        var frames=0L
        val block=ByteArray(16384)
        check(PcmDecoder.decode({ it.setDataSource(ctx,uri,null) },
            {hz,n->check(hz==48000 && n==channels){"Unexpected sample rate or channel count"}},
            { samples,_ ->
                yieldToRecorder()
                check(samples.remaining()%channels==0)
                frames+=samples.remaining()/channels
                if(write!=null) while(samples.hasRemaining()){
                    val n=minOf(samples.remaining(),block.size/2)
                    for(i in 0 until n){
                        val x=samples.get().toInt()
                        block[2*i]=x.toByte()
                        block[2*i+1]=(x shr 8).toByte()
                    }
                    write(block,n*2)
                }
                true
            },goOn={yieldToRecorder();true}
        )){"Incomplete decode"}
        return frames
    }

    private fun publish(part:Part) {
        val src=part.original
        val file=if(part.type==Output.WAV) part.wav else part.encoded
        val channels=part.channels
        var frames=part.framesFile.takeIf(File::exists)?.readText()?.toLongOrNull()?:0L
        if(src==null && !part.direct) {
            check(part.wav.length()>=44+2*channels){"No complete samples"}
            frames=repairWave(part.wav,channels)
        }
        if(src!=null || (!part.direct && part.type!=Output.WAV)) {
            if(src==null) check(frames>0){"No complete samples"}
            if(!part.location.exists() || !file.exists()){
                sink(file,part.type,channels,part.rate).use { out->
                    if(src!=null) frames=decode(src,channels,out::write)
                    else part.wav.inputStream().use { raw->
                        check(raw.skip(44)==44L)
                        val buffer=ByteArray(16384)
                        while(true){
                            yieldToRecorder()
                            val n=raw.read(buffer)
                            if(n<0)break
                            out.write(buffer,n)
                        }
                    }
                }
                part.mark(part.framesFile,frames.toString())
            }
        }
        check(file.length()>0){"No audio written"}
        if(part.direct && frames==0L) frames=decode(Uri.fromFile(file),channels)
        check(frames>0){"No audio frames"}
        yieldToRecorder()
        val name=part.name+"."+part.type.ext
        val values=ContentValues().apply{
            put(Media.RELATIVE_PATH,AUDIO_PATH)
            put(Media.DISPLAY_NAME,name)
            put(Media.MIME_TYPE,part.type.mime)
            put(Media.IS_PENDING,1)
        }
        var uri=if(part.location.exists()) Uri.parse(part.location.readText()) else null
        var pending=true
        if(uri!=null) {
            resolver.query(uri,arrayOf(Media.IS_PENDING,Media.OWNER_PACKAGE_NAME),null,null,null)!!.use{
                if(it.moveToFirst()){
                    check(it.getString(1)==ctx.packageName){"Destination is no longer owned by SE Record"}
                    pending=it.getInt(0)==1
                }else uri=null
            }
        }
        val target=uri ?: requireNotNull(resolver.insert(Media.EXTERNAL_CONTENT_URI,values)).also {
            part.mark(part.location,it.toString())
        }
        if(pending){
            check(ctx.noBackupFilesDir.usableSpace>file.length()+8_000_000L){"Free more storage and retry"}
            requireNotNull(resolver.openOutputStream(target,"wt")).use { output->
                file.inputStream().use { input->
                    val block=ByteArray(65536)
                    while(true){
                        yieldToRecorder()
                        val n=input.read(block)
                        if(n<0)break
                        output.write(block,0,n)
                    }
                }
            }
            values.clear()
            values.put(Media.IS_PENDING,0)
            check(resolver.update(target,values,null,null)==1)
        }
        saveStatus.value="Verifying "+name
        requireNotNull(resolver.openFileDescriptor(target,"r")).use { check(it.statSize==file.length()){"Size mismatch"} }
        if(part.type==Output.WAV){
            DataInputStream(resolver.openInputStream(target)).use {
                val header=ByteArray(44)
                it.readFully(header)
                check(header.contentEquals(Pcm.header(frames*channels*2,channels)))
            }
        } else {
            val got=decode(target,channels)
            check(got>0 && abs(got-frames)<=4096){"Decoded length mismatch. Source retained."}
        }
        if(src==null){
            val savedName=resolver.query(target,arrayOf(Media.DISPLAY_NAME),null,null,null)?.use {
                if(it.moveToFirst()) it.getString(0) else null
            } ?: error("Published part unavailable")
            val index=ctx.getSharedPreferences("sessionParts",0)
            val key=sessionTitleKey(savedName)
            val names=index.getStringSet(key,emptySet()).orEmpty()+savedName
            check(index.edit().putStringSet(key,names).commit()){"Could not index saved part"}
        }
        if(part.type==Output.WAV && src==null)
            ctx.getSharedPreferences("last",0).edit().putString("uri",target.toString()).apply()
        // Only this app's own temporary files are disposable. Never touch the source URI.
        check(part.dir.parentFile==jobRoot(ctx))
        part.dir.deleteRecursively()
        runCatching { queueDestination(ctx,target) }.onFailure { folderNotice.value="Saved in the default phone folder." }
    }
}

internal fun meetingPublished(context:Context,uri:Uri){
    try { queueMeetingCopy(context,uri) } finally { queueDestination(context,uri) }
}

private fun queueMeetingCopy(context:Context,uri:Uri){
    libraryVersion.value++
    val prefs=context.getSharedPreferences("studio",0)
    val format=Output.entries.firstOrNull { it.name==prefs.getString("meetingCopy","") } ?:return
    val channels=PcmDecoder.probe(context,uri)?.channels ?:return
    if(channels !in 1..2)return
    Part.create(context,"Export_"+System.currentTimeMillis()+"_"+uri.lastPathSegment,channels,format,context.options().kbps,false,uri)
    queue(context)
}
