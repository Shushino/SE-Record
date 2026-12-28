package com.shushino.serecord

import kotlinx.coroutines.flow.update

import android.Manifest
import android.app.*
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.*
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.IntentCompat
import androidx.core.content.edit
import java.io.DataInputStream
import kotlin.concurrent.thread

@RequiresApi(29)
class PlaybackService : Service() {
    @Volatile private var paused=false
    @Volatile private var reason:String?=null
    private val main=Handler(Looper.getMainLooper())
    private var projection:MediaProjection?=null
    private lateinit var cfg:Options
    private lateinit var group:String
    private var running=false
    private var frames=0L
    private var previous=0L
    private val report=AudioEvents()
    private var alert=""
    private val callback=object:MediaProjection.Callback(){
        override fun onStop(){ stop("Sharing ended") }
    }
    override fun onBind(intent:Intent?)=null
    private fun notice():Notification {
        val open=PendingIntent.getActivity(this,0,Intent(this,com.jemcik.jemrec.MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),PendingIntent.FLAG_IMMUTABLE)
        fun action(code:Int,label:String,command:String)=Notification.Action.Builder(null,label,
            PendingIntent.getService(this,code,Intent(this,PlaybackService::class.java)
                .setAction(command),PendingIntent.FLAG_IMMUTABLE)).build()
        val what=when(cfg.input){Input.DEVICE->"Device audio";Input.MIC->"Microphone";Input.MIX->"Device + microphone"}
        return Notification.Builder(this,"audio").setSmallIcon(com.jemcik.jemrec.R.drawable.se_status)
            .setContentTitle(if(paused) "SE Record • Paused" else "SE Record • "+what)
            .setContentText(if(paused) "Paused time is excluded" else alert.ifEmpty {cfg.output.name+" • "+what})
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(if(paused) action(2,"Resume","resume") else action(3,"Pause","pause"))
            .addAction(action(1,"Stop and save","stop")).build()
    }
    private fun refresh(){
        if(running && reason==null) runCatching { getSystemService(NotificationManager::class.java).notify(10,notice()) }
    }
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        if(intent==null || intent.action!=null) {
            if(!running)stopSelf()
            else if(intent?.action=="stop")stop("Stopped")
            else if(reason==null && intent?.action in listOf("pause","resume")){
                paused=intent?.action=="pause"
                alert=""
                probe.value=probe.value.copy(phase=if(paused) Phase.PAUSED else Phase.ACTIVE,
                    message=if(paused) "Paused" else "Listening",peaks=emptyList())
                refresh()
            }
            return START_NOT_STICKY
        }
        if(running)return START_NOT_STICKY
        running=true
        try {
            cfg=options().copy(input=Input.valueOf(requireNotNull(intent.getStringExtra("input"))))
            group=requireNotNull(intent.getStringExtra("group"))
            require(group.matches(Regex("[A-Za-z0-9_]+")))
            previous=intent.getLongExtra("previous",0)
            check(liveMeeting.value==null){"A meeting is recording"}
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel("audio","Recording controls",NotificationManager.IMPORTANCE_LOW))
            var type=if(cfg.input.mic) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
            if(cfg.input.device)type=type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            startForeground(10,notice(),type)
            if(cfg.input.device){
                val grant=requireNotNull(IntentCompat.getParcelableExtra(intent,"grant",Intent::class.java))
                projection=requireNotNull(getSystemService(MediaProjectionManager::class.java)
                    .getMediaProjection(Activity.RESULT_OK,grant))
                projection!!.registerCallback(callback,main)
            }
            thread(name="RecorderPCM") {
                val result=try { record();reason?:"Stopped" }
                catch(e:Exception){Log.e("SERecord","Capture stopped",e);e.message?:"Audio input unavailable"}
                main.post { finish(result) }
            }
        } catch(e:Exception) { finish("Cannot start. Check microphone and sharing access.") }
        return START_NOT_STICKY
    }
    private fun stop(message:String){
        if(reason!=null || !running)return
        reason=message
        probe.value=probe.value.copy(phase=Phase.SAVING,message="Finishing…")
    }
    private fun finish(result:String){
        running=false
        projection?.unregisterCallback(callback)
        projection?.stop()
        projection=null
        stopForeground(STOP_FOREGROUND_REMOVE)
        val duration=previous+frames*4
        val interrupted=reason=="Sharing ended"
        probe.value=Probe(if(frames>0) "$result • Check Library for saved parts" else result,
            bytes=duration,interrupted=interrupted,group=groupOrNull(),input=if(::cfg.isInitialized)cfg.input else Input.DEVICE)
        queue(this)
        stopSelf()
    }
    private fun groupOrNull()=if(::group.isInitialized)group else ""
    override fun onDestroy(){ if(running) stop("Service ended");super.onDestroy() }

    @android.annotation.SuppressLint("MissingPermission")
    private fun open(device:Boolean):AudioRecord {
        check(checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED)
        val mask=if(device)AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
        val min=AudioRecord.getMinBufferSize(Pcm.RATE,mask,AudioFormat.ENCODING_PCM_16BIT)
        check(min>0){"48 kHz input unavailable"}
        val builder=AudioRecord.Builder().setAudioFormat(AudioFormat.Builder().setSampleRate(Pcm.RATE)
            .setChannelMask(mask).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(min*2,96000))
        if(device)builder.setAudioPlaybackCaptureConfig(AudioPlaybackCaptureConfiguration.Builder(requireNotNull(projection))
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA).addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build())
        else builder.setAudioSource(MediaRecorder.AudioSource.MIC)
        val record=builder.build()
        try {
            record.startRecording()
            check(record.recordingState==AudioRecord.RECORDSTATE_RECORDING)
            return record
        }catch(e:Exception){record.release();throw e}
    }
    private inner class Feed(val device:Boolean):java.io.Closeable {
        val channels=if(device)2 else 1
        val fifo=FrameQueue(channels)
        val buffer=ShortArray(3840*channels)
        val block=ShortArray(960*channels)
        var reader=open(device)
        var retries=0
        var missing=0L
        var last=SystemClock.elapsedRealtime()
        fun poll(now:Long){
            val n=reader.read(buffer,0,minOf(buffer.size,fifo.free*channels),AudioRecord.READ_NON_BLOCKING)
            if(n==AudioRecord.ERROR_DEAD_OBJECT && retries++<2 && reason==null){
                close()
                reader=open(device)
                fifo.clear()
                last=now
                return
            }
            check(n>=0 && n%channels==0){"Audio read failed ($n)"}
            if(n>0){fifo.add(buffer,n);last=now}
            check(now-last<5000){"No input frames for five seconds"}
        }
        override fun close(){ runCatching {reader.stop()};reader.release() }
    }
    private fun record(){
        (if(cfg.input.device) Feed(true) else null).use { device->
            (if(cfg.input.mic) Feed(false) else null).use { mic->
                val files=RecorderFiles(this,cfg,group)
                WriterQueue(960*2*cfg.channels,files){files.write(it,it.size)}.use { writer->
                    pump(device,mic,files,writer)
                }
            }
        }
    }
    private fun pump(device:Feed?,mic:Feed?,files:RecorderFiles,writer:WriterQueue){
        val feeds=listOfNotNull(device,mic)
        val mix=MixBus(cfg.gain)
        val data=ByteArray(960*2*cfg.channels)
        val peaks=ArrayDeque<Float>()
        var lastSound=SystemClock.elapsedRealtime()
        var next=0L
        var peak=0
        var wasPaused=false
        var high=0
        var lastWarning=""
        val threshold=warningSeconds(this)
        while(reason==null){
            writer.checkWriter()
            if(liveMeeting.value!=null){reason="Meeting started";break}
            val now=SystemClock.elapsedRealtime()
            for(feed in feeds)feed.poll(now)
            if(paused || wasPaused){
                feeds.forEach { it.fifo.clear() }
                lastSound=now
                wasPaused=paused
                peak=0;peaks.clear()
                Thread.sleep(8)
                continue
            }
            val ahead=feeds.maxOf { it.fifo.size }
            high=maxOf(high,ahead)
            check(ahead<47040){"Audio processing fell behind"}
            if(ahead<960 || (feeds.any { it.fifo.size<960 } && ahead<5760)){
                Thread.sleep(4)
                continue
            }
            for(feed in feeds) feed.missing+=960-feed.fifo.pop(feed.block,960)
            peak=maxOf(peak,mix.render(device?.block,mic?.block,960,cfg.channels,data))
            if(reason!=null || paused)continue
            writer.send(data)
            frames+=960
            if(peak>=32)lastSound=now
            if(now>=next){
                next=now+40
                if(peaks.size>=72) peaks.removeFirst()
                peaks.addLast(height(peak))
                peak=0
                val warning=when {
                    now-lastSound>=threshold*1000L -> "Quiet for $threshold seconds"
                    files.remaining<48000L*300 && files.number>0 -> "Next part in under five minutes"
                    else -> ""
                }
                val message=warning.ifEmpty { if(now-lastSound>=1500)"Quiet" else "Audio detected" }
                val state=Probe(message,Phase.ACTIVE,previous+frames*4,peaks.toList(),group=group,input=cfg.input)
                probe.update { if(reason==null && !paused && (it.phase==Phase.ACTIVE || it.phase==Phase.STARTING)) state else it }
                if(warning!=lastWarning){
                    lastWarning=warning
                    main.post {alert=warning;refresh()}
                }
            }
        }
        report.event("frames=$frames maxQueue=$high padded="+feeds.map{it.missing}+" retries="+feeds.map{it.retries})
    }
}

private class AudioEvents {
    fun event(message:String){ Log.i("SERecord",message) }
}
