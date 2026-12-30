package com.shushino.serecord

import java.nio.ShortBuffer
import kotlin.math.*

// SE recordings use 48 kHz. Filter before decimation and retain history across codec buffers.
internal class SpeechPcm(private val hz: Int, private val channels: Int) {
    init {
        require(hz == 48000 || hz == 16000) { "Expected 48 or 16 kHz audio." }
        require(channels in 1..2) { "Expected mono or stereo audio." }
    }

    private val history = DoubleArray(taps.size)
    private var cursor = 0
    private var phase = 0
    private val block = ByteArray(8192)

    fun convert(samples: ShortBuffer, emit: (ByteArray, Int) -> Unit) {
        require(samples.remaining() % channels == 0)
        var size = 0
        while (samples.hasRemaining()) {
            var value = samples.get().toDouble()
            if (channels == 2) value = (value + samples.get()) / 2
            if (hz == 48000) {
                history[cursor] = value
                cursor = (cursor + 1) % history.size
                if (++phase < 3) continue
                phase = 0
                value = 0.0
                var pos = cursor
                for (tap in taps) {
                    value += tap * history[pos++]
                    if (pos == history.size) pos = 0
                }
            }
            val v = value.roundToInt().coerceIn(-32768, 32767)
            block[size++] = v.toByte()
            block[size++] = (v shr 8).toByte()
            if (size == block.size) {
                emit(block, size)
                size = 0
            }
        }
        if (size > 0) emit(block, size)
    }

    private companion object {
        val taps = DoubleArray(63) { i ->
            val x = i - 31
            val cutoff = 2.0 * 6800 / 48000
            val sinc = if (x == 0) cutoff else sin(PI * x * cutoff) / (PI * x)
            sinc * (0.54 - 0.46 * cos(2 * PI * i / 62))
        }.apply {
            val gain = sum()
            for (i in indices) this[i] /= gain
        }
    }
}
