package com.shushino.serecord

internal data class SpeechProgress(val percent: Int? = null, val text: String = "Preparing offline speech recognition...")

internal fun speechProgress(processed: Long, duration: Long, elapsed: Long): SpeechProgress {
    if (processed <= 0) return SpeechProgress()
    if (duration <= 0) return SpeechProgress(null, "Processed " + clock(processed / 1000))
    val percent = (processed.toDouble() * 100 / duration).toInt().coerceIn(0, 99)
    if (processed >= duration) return SpeechProgress(99, "99% - Finishing transcript")
    val left = ((duration - processed) * elapsed.toDouble() / processed / 1000).toLong().coerceAtLeast(1)
    val eta = if (processed < 5000 || elapsed < 1000) "Estimating time left..." else "About " + clock(left) + " left"
    return SpeechProgress(percent, "$percent% - $eta")
}
