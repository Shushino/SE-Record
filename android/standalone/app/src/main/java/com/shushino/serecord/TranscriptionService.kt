package com.shushino.serecord

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.util.AtomicFile
import com.jemcik.jemrec.MainActivity
import com.jemcik.jemrec.R
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.File
import java.security.MessageDigest
import java.util.UUID

internal data class SpeechState(
    val uri: Uri, val duration: Long, val running: Boolean = true,
    val progress: SpeechProgress = SpeechProgress(), val id: String = UUID.randomUUID().toString()
)

internal object SpeechJobs {
    const val OPEN = "com.shushino.serecord.OPEN_TRANSCRIPT"
    val state = MutableStateFlow<SpeechState?>(null)
    val link = MutableStateFlow<Uri?>(null)

    // An exported activity never accepts an external recording URI from an intent.
    fun openNotification(ctx: Context, intent: Intent?) {
        if (intent?.action != OPEN) return
        link.value = state.value?.uri ?: ctx.getSharedPreferences("speech", 0)
            .getString("last", null)?.let(Uri::parse)
    }

    fun file(ctx: Context, uri: Uri): AtomicFile {
        val key = MessageDigest.getInstance("SHA-256").digest(uri.toString().toByteArray())
            .joinToString("") { "%02x".format(it) }
        return AtomicFile(File(ctx.noBackupFilesDir, "transcripts/$key.txt"))
    }

    fun forget(ctx: Context, uri: Uri) {
        file(ctx, uri).delete()
        val prefs = ctx.getSharedPreferences("speech", 0)
        if (prefs.getString("last", null) == uri.toString()) {
            prefs.edit().remove("last").apply()
            ctx.getSystemService(NotificationManager::class.java).cancel(RESULT)
        }
        state.value?.let { if (!it.running && it.uri == uri) state.compareAndSet(it, null) }
    }

    fun start(ctx: Context, uri: Uri, duration: Long, fast: Boolean) {
        if (state.value?.running == true || capturing()) return
        val task = SpeechState(uri, duration)
        state.value = task
        try {
            ctx.startForegroundService(Intent(ctx, TranscriptionService::class.java)
                .putExtra("id", task.id).putExtra("fast", fast))
        } catch (e: Exception) {
            state.value = task.copy(running = false, progress = SpeechProgress(null, "Could not start. Retry with SE Record open."))
        }
    }

    fun cancel(ctx: Context, task: SpeechState) {
        if (task.running) ctx.startService(cancelIntent(ctx, task))
    }

    fun cancelIntent(ctx: Context, task: SpeechState) =
        Intent(ctx, TranscriptionService::class.java).setAction("cancel").putExtra("id", task.id)
}

private const val CHANNEL = "offline_transcription"
private const val ACTIVE = 65120
private const val RESULT = 65121

class TranscriptionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private var job: Job? = null
    private var reason = "Transcription cancelled."
    private var lastPosted = 0L
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?) = null

    private fun notification(task: SpeechState): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, ACTIVE,
            Intent(this, MainActivity::class.java).setAction(SpeechJobs.OPEN)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), flags)
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.se_status).setContentIntent(open)
            .setContentTitle(if (task.running) "Transcribing offline" else "SE Record")
            .setContentText(task.progress.text).setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setOngoing(task.running)
            .setAutoCancel(!task.running).setShowWhen(false)
        if (task.running) {
            val cancel = PendingIntent.getService(this, task.id.hashCode(), SpeechJobs.cancelIntent(this, task), flags)
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                .setProgress(100, task.progress.percent ?: 0, task.progress.percent == null)
                .addAction(Notification.Action.Builder(null, "Cancel", cancel).build())
        }
        return builder.build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val task = SpeechJobs.state.value
        if (task == null || !task.running || intent == null || intent.getStringExtra("id") != task.id) {
            if (job == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent.action == "cancel") {
            job?.cancel()
            return START_NOT_STICKY
        }
        if (job != null) return START_NOT_STICKY
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "Offline transcription", NotificationManager.IMPORTANCE_LOW))
        notifications.cancel(RESULT)
        val type = if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
                   else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        try {
            startForeground(ACTIVE, notification(task), type)
        } catch (e: Exception) {
            finishJob(task, "Background processing unavailable. Try again later.")
            return START_NOT_STICKY
        }
        reason = "Transcription cancelled."
        job = scope.launch(start = CoroutineStart.LAZY) {
            var message = "Could not process the audio. Check storage and file access."
            val monitor = launch {
                combine(probe, liveMeeting) { audio, meeting -> audio.phase != Phase.IDLE || meeting != null }
                    .first { it }
                reason = "Transcription stopped for recording. Start again when finished."
                job?.cancel()
            }
            try {
                wake = getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SERecord:Transcription")
                    .apply { acquire(6 * 60 * 60 * 1000L) }
                val result = LocalSpeech.transcribe(applicationContext, task.uri, task.duration,
                    intent.getBooleanExtra("fast", true)) { progress ->
                    val current = task.copy(progress = progress)
                    SpeechJobs.state.value = current
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastPosted >= 1000) {
                        notifications.notify(ACTIVE, notification(current))
                        lastPosted = now
                    }
                }
                ensureActive()
                withContext(Dispatchers.IO) {
                    val file = SpeechJobs.file(applicationContext, task.uri)
                    val stream = file.startWrite()
                    try {
                        stream.write(result.toByteArray())
                        ensureActive()
                        file.finishWrite(stream)
                    } catch (e: Throwable) {
                        file.failWrite(stream)
                        throw e
                    }
                    getSharedPreferences("speech", 0).edit().putString("last", task.uri.toString()).commit()
                }
                message = "Transcript ready. Tap to read or export."
            } catch (e: CancellationException) {
                message = reason
            } catch (e: LinkageError) {
                message = "Offline recognition unavailable on this phone."
            } catch (e: IllegalStateException) {
                message = e.message ?: "Speech recognition unavailable."
            } catch (_: Exception) {
                // Keep the generic message. Never include a recording URI in notifications.
            } finally {
                monitor.cancel()
                if (scope.isActive) finishJob(task, message)
            }
        }
        job?.start()
        return START_NOT_STICKY
    }

    private fun releaseWake() {
        wake?.let { if (it.isHeld) it.release() }
        wake = null
    }

    private fun finishJob(task: SpeechState, message: String) {
        releaseWake()
        job = null
        val final = task.copy(running = false, progress = SpeechProgress(null, message))
        SpeechJobs.state.value = final
        stopForeground(STOP_FOREGROUND_REMOVE)
        notifications.notify(RESULT, notification(final))
        stopSelf()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        reason = "Android stopped background processing. Try again later."
        job?.cancel()
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        releaseWake()
        SpeechJobs.state.value?.let {
            if (it.running && job != null) SpeechJobs.state.value = it.copy(running = false, progress = SpeechProgress(null, reason))
        }
        super.onDestroy()
    }
}
