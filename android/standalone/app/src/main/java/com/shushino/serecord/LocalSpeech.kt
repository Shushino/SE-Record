package com.shushino.serecord

import android.content.Context
import android.net.Uri
import android.app.ActivityManager
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

internal object LocalSpeech {
    private val lock = Mutex()

    suspend fun transcribe(ctx: Context, uri: Uri, durationMs: Long, fast: Boolean,
                           report: (SpeechProgress) -> Unit): String = lock.withLock {
        report(SpeechProgress())
        withContext(Dispatchers.IO) {
            val dir = File(ctx.noBackupFilesDir, MODEL_DIR)
            if (!dir.isDirectory) {
                check(dir.parentFile!!.usableSpace > 96L * 1024 * 1024) {
                    "Free 96 MB of phone storage to prepare English recognition."
                }
                ctx.assets.open("$MODEL_DIR.zip").use { input ->
                    unpackSpeechModel(input, dir) { ensureActive() }
                }
            }
            ensureActive()
            val memory = ctx.getSystemService(ActivityManager::class.java)
            val info = ActivityManager.MemoryInfo().also { memory.getMemoryInfo(it) }
            val parallel = !memory.isLowRamDevice && !info.lowMemory &&
                info.availMem > 650L * 1024 * 1024 && Runtime.getRuntime().availableProcessors() >= 4
            val start = android.os.SystemClock.elapsedRealtime()
            var shown = 0L
            SpeechEngine.run(dir, fast, parallel, { it.setDataSource(ctx, uri, null) }, { isActive }) { ms ->
                launch(Dispatchers.Main) {
                    if (ms <= shown) return@launch
                    shown = ms
                    val elapsed = android.os.SystemClock.elapsedRealtime() - start
                    report(speechProgress(ms, durationMs, elapsed))
                }
            }
        }
    }
}
