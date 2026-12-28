package com.shushino.serecord

import java.nio.ByteBuffer
import java.nio.ByteOrder

object Pcm {
    const val RATE = 48000
    const val FRAME = 4
    const val MAX_DATA = (0xffffffffL - 36) / FRAME * FRAME

    fun header(bytes: Long, channels: Int = 2): ByteArray {
        require(channels in 1..2)
        val frameSize = channels * 2
        require(bytes in 0..MAX_DATA && bytes % frameSize == 0L)
        return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt((36 + bytes).toInt())
            put("WAVEfmt ".toByteArray())
            putInt(16)
            putShort(1)
            putShort(channels.toShort())
            putInt(RATE)
            putInt(RATE * frameSize)
            putShort(frameSize.toShort())
            putShort(16)
            put("data".toByteArray())
            putInt(bytes.toInt())
        }.array()
    }
}
