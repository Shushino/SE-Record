package com.jemcik.jemrec.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

internal data class MeetWavExportResult(val fileName: String, val remoteSignal: Boolean)

internal object MeetPcmWav {
    const val RATE = 48_000
    const val STEREO_FRAME_BYTES = 4
    private const val MAX_DATA_BYTES = 0xffff_ffffL - 36

    fun header(dataBytes: Long, channels: Int): ByteArray {
        require(channels in 1..2)
        val frameBytes = channels * 2
        require(dataBytes in 0..MAX_DATA_BYTES && dataBytes % frameBytes == 0L)
        return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt((36 + dataBytes).toInt())
            put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1)
            putShort(channels.toShort())
            putInt(RATE)
            putInt(RATE * frameBytes)
            putShort(frameBytes.toShort())
            putShort(16)
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataBytes.toInt())
        }.array()
    }
}

enum class MeetChannels { RIGHT, LEFT, BOTH }

/** Retain pauses and the original channel order for stereo. */
internal class MeetWavWriter(
    private val file: FileChannel,
    private val selection: MeetChannels,
    private val inputChannels: Int = 2,
) {
    private val channels = if (selection == MeetChannels.BOTH) 2 else 1
    private val scratch = ByteBuffer.allocate(32_768).order(ByteOrder.LITTLE_ENDIAN)
    private var dataBytes = 0L
    var remoteSignal = false
        private set

    init {
        require(inputChannels == 2 || (inputChannels == 1 && selection != MeetChannels.BOTH))
        writeFully(ByteBuffer.wrap(MeetPcmWav.header(0, channels)))
    }

    private fun writeFully(buffer: ByteBuffer) {
        while (buffer.hasRemaining()) check(file.write(buffer) > 0) { "Could not write the WAV file." }
    }

    fun append(stereoPcm: ByteBuffer) {
        require(stereoPcm.remaining() % (inputChannels * 2) == 0) {
            "Decoded audio ended in a partial PCM frame."
        }
        val frames = stereoPcm.remaining().toLong() / (inputChannels * 2)
        val addedBytes = frames * channels * 2
        require(dataBytes <= 0xffff_ffffL - 36 - addedBytes) { "Recording exceeds the WAV size limit." }
        stereoPcm.order(ByteOrder.LITTLE_ENDIAN)
        while (stereoPcm.hasRemaining()) {
            scratch.clear()
            while (stereoPcm.hasRemaining() && scratch.remaining() >= channels * 2) {
                val left = stereoPcm.short
                val right = if (inputChannels == 1) left else stereoPcm.short
                val selected = if (selection == MeetChannels.LEFT) left else right
                if (selected.toInt() != 0) remoteSignal = true
                if (selection == MeetChannels.BOTH) scratch.putShort(left)
                scratch.putShort(selected)
            }
            scratch.flip()
            writeFully(scratch)
        }
        dataBytes += addedBytes
    }

    fun finish(): Long {
        check(dataBytes > 0) { "The recording contained no decoded audio frames." }
        file.position(0)
        writeFully(ByteBuffer.wrap(MeetPcmWav.header(dataBytes, channels)))
        file.force(true)
        check(file.size() == dataBytes + 44) { "The WAV file size does not match its header." }
        return dataBytes
    }
}
