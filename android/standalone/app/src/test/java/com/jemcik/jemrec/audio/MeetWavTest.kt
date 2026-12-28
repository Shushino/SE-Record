package com.jemcik.jemrec.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MeetWavTest {
    @Test fun monoRemotePreservesTimingGainAndChannelCount() {
        val file = File.createTempFile("mono-wav", ".wav")
        try {
            val pcm = ByteBuffer.allocate(40000).order(ByteOrder.LITTLE_ENDIAN)
            repeat(20000) { pcm.putShort(if (it%3 == 0) 0 else (it-10000).toShort()) }
            file.outputStream().use {
                val writer = MeetWavWriter(it.channel, MeetChannels.RIGHT, 1)
                pcm.flip()
                writer.append(pcm)
                assertEquals(40000L, writer.finish())
                assertTrue(writer.remoteSignal)
            }
            val bytes = file.readBytes()
            assertArrayEquals(MeetPcmWav.header(40000,1),bytes.copyOfRange(0,44))
            assertArrayEquals(pcm.array(),bytes.copyOfRange(44,bytes.size))
        } finally { file.delete() }
    }
    @Test fun monoCannotInventSecondChannel() {
        val file = File.createTempFile("mono-invalid", ".wav")
        try {
            file.outputStream().use {
                assertThrows(IllegalArgumentException::class.java) {
                    MeetWavWriter(it.channel,MeetChannels.BOTH,1)
                }
            }
        } finally { file.delete() }
    }

    @Test
    fun remoteOnlyWritesTheRightChannelAndKeepsSilentFrames() {
        val file = File.createTempFile("meet-remote", ".wav")
        try {
            file.outputStream().use { stream ->
                val writer = MeetWavWriter(stream.channel, MeetChannels.RIGHT)
                val input = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                    .putShort(101).putShort(0)
                    .putShort(202).putShort(-303)
                    .putShort(404).putShort(0)
                input.flip()
                writer.append(input)
                assertTrue(writer.remoteSignal)
                assertEquals(6L, writer.finish())
            }
            val wav = file.readBytes()
            assertArrayEquals(MeetPcmWav.header(6, 1), wav.copyOfRange(0, 44))
            assertArrayEquals(
                byteArrayOf(0, 0, -47, -2, 0, 0),
                wav.copyOfRange(44, wav.size),
            )
        } finally {
            file.delete()
        }
    }

    @Test
    fun bothSidesPreserveTheOriginalStereoSamples() {
        val samples = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(101).putShort(-202)
            .putShort(303).putShort(-404)
            .array()
        val file = File.createTempFile("meet-both", ".wav")
        try {
            file.outputStream().use { stream ->
                val writer = MeetWavWriter(stream.channel, MeetChannels.BOTH)
                writer.append(ByteBuffer.wrap(samples))
                writer.finish()
            }
            val wav = file.readBytes()
            assertArrayEquals(MeetPcmWav.header(samples.size.toLong(), 2), wav.copyOfRange(0, 44))
            assertArrayEquals(samples, wav.copyOfRange(44, wav.size))
        } finally {
            file.delete()
        }
    }

    @Test
    fun rejectsPartialFramesAndEmptyOutput() {
        val file = File.createTempFile("meet-invalid", ".wav")
        try {
            file.outputStream().use { stream ->
                val writer = MeetWavWriter(stream.channel, MeetChannels.RIGHT)
                assertThrows(IllegalArgumentException::class.java) {
                    writer.append(ByteBuffer.allocate(3))
                }
                assertThrows(IllegalStateException::class.java) { writer.finish() }
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun zeroRightChannelDoesNotClaimRemoteSignal() {
        val file = File.createTempFile("meet-silent", ".wav")
        try {
            file.outputStream().use { stream ->
                val writer = MeetWavWriter(stream.channel, MeetChannels.RIGHT)
                writer.append(ByteBuffer.wrap(byteArrayOf(1, 0, 0, 0)))
                assertFalse(writer.remoteSignal)
                writer.finish()
            }
        } finally {
            file.delete()
        }
    }

    @Test fun legacyLeftKeepsSilenceAndExcludesLocalRight() {
        val file = File.createTempFile("legacy", ".wav")
        try {
            file.outputStream().use {
                val writer = MeetWavWriter(it.channel, MeetChannels.LEFT)
                writer.append(ByteBuffer.wrap(byteArrayOf(0, 0, 12, 8)))
                assertFalse(writer.remoteSignal)
                writer.append(ByteBuffer.wrap(byteArrayOf(23, 9, 0, 0)))
                assertTrue(writer.remoteSignal)
                assertEquals(4L, writer.finish())
            }
            assertArrayEquals(byteArrayOf(0, 0, 23, 9), file.readBytes().drop(44).toByteArray())
        } finally {
            file.delete()
        }
    }
}
