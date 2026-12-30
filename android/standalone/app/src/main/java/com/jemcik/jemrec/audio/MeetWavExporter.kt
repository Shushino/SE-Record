package com.jemcik.jemrec.audio

import android.content.ContentValues
import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import java.io.DataInputStream
import java.io.IOException
import java.util.concurrent.CancellationException

/** Exports only the tagged Meet originals, whose channel layout was verified on-device. */
internal class MeetWavExporter(private val context: Context) {
    private val resolver = context.contentResolver

    fun save(
        source: Uri,
        selection: MeetChannels,
        cancelled: () -> Boolean,
    ): MeetWavExportResult {
        require(source.scheme == "content") { "Choose an original JemRec recording." }
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, source, null)
            require(extractor.trackCount == 1) { "Choose a single-track Meet recording." }
            val format = extractor.getTrackFormat(0)
            require(format.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_OPUS) {
                "Choose the original Opus recording."
            }
            validateLayout(format)
            val inputChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            require(inputChannels == 2 || selection != MeetChannels.BOTH) { "This recording contains only remote audio." }
            extractor.selectTrack(0)
            val remoteOnly = selection != MeetChannels.BOTH
            val side = if (remoteOnly) "Remote" else "Both"
            val fileName = "${side}_${System.currentTimeMillis()}.wav"
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
                put(MediaStore.Audio.Media.RELATIVE_PATH, "Music/SE Record/Meet/")
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            val output = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Android did not create the WAV output.")
            var published = false
            try {
                val descriptor = resolver.openFileDescriptor(output, "rw")
                    ?: throw IOException("Android did not open the WAV output.")
                var remoteSignal = false
                val dataBytes = ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { stream ->
                    stream.channel.truncate(0)
                    val writer = MeetWavWriter(stream.channel, selection, inputChannels)
                    decode(extractor, format, writer, cancelled)
                    remoteSignal = writer.remoteSignal
                    writer.finish()
                }
                verifyOutput(output, dataBytes, if (remoteOnly) 1 else 2)
                if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    val expectedUs = format.getLong(MediaFormat.KEY_DURATION)
                    val frameBytes = (if (remoteOnly) 1 else 2) * 2
                    val actualUs = dataBytes * 1_000_000L / (frameBytes * MeetPcmWav.RATE)
                    check(expectedUs <= 0 || kotlin.math.abs(expectedUs - actualUs) <= 500_000) {
                        "The decoded duration differs from the source."
                    }
                }
                if (cancelled()) throw CancellationException("WAV export cancelled.")
                values.clear()
                values.put(MediaStore.Audio.Media.IS_PENDING, 0)
                check(resolver.update(output, values, null, null) == 1) {
                    "Android could not publish the WAV file."
                }
                published = true
                runCatching { com.shushino.serecord.queueDestination(context,output) }.onFailure { com.shushino.serecord.folderNotice.value="WAV saved in the default phone folder." }
                return MeetWavExportResult(fileName, remoteSignal)
            } catch (failure: Throwable) {
                if (!published) {
                    try {
                        check(resolver.delete(output, null, null) > 0) {
                            "Android did not remove the incomplete WAV file."
                        }
                    } catch (cleanupFailure: Throwable) {
                        failure.addSuppressed(cleanupFailure)
                    }
                }
                throw failure
            }
        } finally {
            extractor.release()
        }
    }

    private fun validateLayout(format: MediaFormat) {
        require(
            format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) in 1..2 &&
                format.getInteger(MediaFormat.KEY_SAMPLE_RATE) == MeetPcmWav.RATE,
        ) {
            "This export requires the verified 48 kHz mono or stereo Meet recording."
        }
    }

    private fun verifyOutput(output: Uri, dataBytes: Long, channels: Int) {
        val descriptor = resolver.openAssetFileDescriptor(output, "r")
            ?: throw IOException("Android could not reopen the WAV file.")
        descriptor.use { saved ->
            check(saved.length == dataBytes + 44) { "The saved WAV length is invalid." }
            val header = ByteArray(44)
            DataInputStream(saved.createInputStream()).use { it.readFully(header) }
            check(header.contentEquals(MeetPcmWav.header(dataBytes, channels))) {
                "The saved WAV header is invalid."
            }
        }
    }

    private fun decode(
        extractor: MediaExtractor,
        inputFormat: MediaFormat,
        writer: MeetWavWriter,
        cancelled: () -> Boolean,
    ) {
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        var started = false
        try {
            inputFormat.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            codec.configure(inputFormat, null, null, 0)
            codec.start()
            started = true
            val info = MediaCodec.BufferInfo()
            var inputEnded = false
            var lastProgress = SystemClock.elapsedRealtime()
            while (true) {
                if (cancelled()) throw CancellationException("WAV export cancelled.")
                check(SystemClock.elapsedRealtime() - lastProgress < 15_000) {
                    "The audio decoder stopped producing output."
                }
                val inputIndex = if (inputEnded) MediaCodec.INFO_TRY_AGAIN_LATER
                    else codec.dequeueInputBuffer(10_000)
                if (inputIndex >= 0) {
                    val buffer = checkNotNull(codec.getInputBuffer(inputIndex))
                    val size = extractor.readSampleData(buffer, 0)
                    if (size < 0) {
                        codec.queueInputBuffer(
                            inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                        )
                        inputEnded = true
                    } else {
                        codec.queueInputBuffer(inputIndex, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
                val outputIndex = codec.dequeueOutputBuffer(info, 10_000)
                if (outputIndex < 0) continue
                lastProgress = SystemClock.elapsedRealtime()
                try {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val decodedFormat = codec.getOutputFormat(outputIndex)
                        validateLayout(decodedFormat)
                        require(decodedFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT) ==
                            inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)) { "Unexpected decoder channel layout." }
                        require(
                            decodedFormat.getInteger(
                                MediaFormat.KEY_PCM_ENCODING,
                                AudioFormat.ENCODING_PCM_16BIT,
                            ) == AudioFormat.ENCODING_PCM_16BIT,
                        ) { "Android did not decode the audio as 16-bit PCM." }
                        val samples = checkNotNull(codec.getOutputBuffer(outputIndex))
                        samples.position(info.offset)
                        samples.limit(info.offset + info.size)
                        writer.append(samples)
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                } finally {
                    codec.releaseOutputBuffer(outputIndex, false)
                }
            }
        } finally {
            if (started) runCatching { codec.stop() }
            runCatching { codec.release() }
        }
    }
}
