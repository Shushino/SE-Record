package com.shushino.serecord

// One frame is 20 ms of 16 kHz mono PCM16. Batch at most ten frames per native
// call, independently of codec packet size. Only hand over at sustained quiet.
internal class SpeechBlocks(private val parallel: Boolean, private val emit: (ByteArray, Int, Boolean) -> Unit) {
    private val buffer = ByteArray(6400)
    private var used = 0
    private var quietFrames = 0
    private var frames = 0
    private var part = 0

    fun add(src: ByteArray, size: Int) {
        require(size in 0..src.size && size % 2 == 0)
        var offset = 0
        while (offset < size) {
            val n = minOf(size - offset, 640 - used % 640)
            src.copyInto(buffer, used, offset, offset + n)
            used += n
            offset += n
            if (used % 640 != 0) continue
            frames++
            if (parallel) {
                var energy = 0L
                for (i in used - 640 until used step 2) {
                    val v = (buffer[i].toInt() and 255) or (buffer[i + 1].toInt() shl 8)
                    energy += v * v
                }
                quietFrames = if (energy < 320L * 160 * 160) quietFrames + 1 else 0
            }
            val split = parallel && frames >= 400 && quietFrames >= 16
            if (split || used == buffer.size) flush(split)
        }
    }

    private fun flush(split: Boolean) {
        if (used > 0) emit(buffer.copyOf(used), part, split)
        used = 0
        if (split) {
            part++
            frames = 0
            quietFrames = 0
        }
    }

    fun finish() = flush(false)
}
