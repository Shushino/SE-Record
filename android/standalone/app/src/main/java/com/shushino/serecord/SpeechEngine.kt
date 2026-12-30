package com.shushino.serecord

import android.media.MediaExtractor
import com.jemcik.jemrec.audio.PcmDecoder
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal object SpeechEngine {
    private data class Work(val pcm: ByteArray, val part: Int, val split: Boolean)
    private val end = Work(byteArrayOf(), -1, false)

    // Only the build-time model copy in private storage is tuned. Standard
    // restores the original parameters. LocalSpeech serializes model access.
    fun configure(dir: File, fast: Boolean) {
        val conf = File(dir, "conf/model.conf")
        val original = conf.readText()
        val next = original.lineSequence().joinToString("\n") {
            when (it.substringBefore('=')) {
                "--min-active" -> "--min-active=" + if (fast) 100 else 200
                "--max-active" -> "--max-active=" + if (fast) 1500 else 3000
                "--beam" -> "--beam=" + if (fast) "8.0" else "10.0"
                else -> it
            }
        }
        if (next != original) {
            val tmp = File(conf.parentFile, "model.conf.tmp")
            tmp.writeText(next)
            Files.move(tmp.toPath(), conf.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
    }

    fun run(dir: File, fast: Boolean, parallel: Boolean, from: (MediaExtractor) -> Unit,
            active: () -> Boolean, progress: (Long) -> Unit): String {
        configure(dir, fast)
        val lanes = if (fast && parallel) 2 else 1
        val queues = List(lanes) { ArrayBlockingQueue<Work>(60) }
        val failure = AtomicReference<Throwable?>()
        val processed = AtomicLong()
        val lines = ConcurrentSkipListMap<Int, StringBuilder>()
        fun checkRunning() {
            failure.get()?.let { throw it }
            if (!active() || Thread.currentThread().isInterrupted) throw CancellationException()
        }
        fun submit(work: Work, lane: Int) {
            do { checkRunning() } while (!queues[lane].offer(work, 100, TimeUnit.MILLISECONDS))
        }
        Model(dir.absolutePath).use { model ->
            val pool = Executors.newFixedThreadPool(lanes)
            try {
                val workers = queues.map { queue ->
                    pool.submit {
                        try {
                            var last = -1
                            fun append(json: String) {
                                val line = JSONObject(json).optString("text").trim()
                                if (line.isNotEmpty()) lines.getOrPut(last) { StringBuilder() }.appendLine(line)
                            }
                            var engine: Recognizer? = null
                            try {
                                while (true) {
                                    checkRunning()
                                    val work = queue.take()
                                    if (work === end) break
                                    last = work.part
                                    val r = engine ?: Recognizer(model, 16000f).also { engine = it }
                                    if (r.acceptWaveForm(work.pcm, work.pcm.size)) append(r.result)
                                    if (work.split) {
                                        append(r.finalResult)
                                        engine = null
                                        r.close()
                                    }
                                    val n = processed.addAndGet(work.pcm.size.toLong())
                                    if (n / 32000 != (n - work.pcm.size) / 32000) progress(n / 32)
                                }
                                engine?.let { append(it.finalResult) }
                            } finally { engine?.close() }
                        } catch (t: Throwable) { failure.compareAndSet(null, t) }
                    }
                }
                val blocks = SpeechBlocks(lanes == 2) { pcm, part, split ->
                    submit(Work(pcm, part, split), part % lanes)
                }
                var converter: SpeechPcm? = null
                val decoded = PcmDecoder.decode(from,
                    { hz, channels -> converter = SpeechPcm(hz, channels) },
                    { samples, _ ->
                        checkRunning()
                        requireNotNull(converter).convert(samples, blocks::add)
                        true
                    }, join = true, goOn = { active() && failure.get() == null })
                checkRunning()
                check(decoded) { "Could not decode the full recording." }
                blocks.finish()
                queues.indices.forEach { submit(end, it) }
                workers.forEach { it.get() }
                checkRunning()
                check(processed.get() > 0) { "No audio decoded." }
            } finally {
                pool.shutdownNow()
                // The native model must outlive every recognizer, even on cancellation.
                while (!pool.awaitTermination(200, TimeUnit.MILLISECONDS)) { }
            }
        }
        val result = lines.values.joinToString("") { it.toString() }.trim()
        check(result.isNotEmpty()) { "No English speech detected in this recording." }
        return result
    }
}
