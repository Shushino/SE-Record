package com.shushino.serecord

import android.media.*
import android.os.SystemClock
import java.io.*

internal interface AudioSink:Closeable {
    fun write(pcm:ByteArray,size:Int)
}

internal fun sink(file:File,type:Output,channels:Int,kbps:Int):AudioSink = when(type) {
    Output.WAV -> object:AudioSink {
        val stream=FileOutputStream(file).apply { write(Pcm.header(0,channels)) }
        override fun write(pcm:ByteArray,size:Int) = stream.write(pcm,0,size)
        override fun close() { stream.use { it.fd.sync() }; repairWave(file,channels) }
    }
    Output.MP3 -> object:AudioSink {
        val mp3=Mp3Stream(file,channels,kbps)
        override fun write(pcm:ByteArray,size:Int) = mp3.write(pcm,size)
        override fun close() = mp3.close()
    }
    Output.M4A -> AacSink(file,channels,kbps)
}

internal fun repairWave(file:File,channels:Int):Long = RandomAccessFile(file,"rw").use {
    val bytes=(it.length()-44).coerceAtLeast(0)/(2*channels)*(2*channels)
    check(bytes<=Pcm.MAX_DATA)
    it.setLength(bytes+44)
    it.seek(0)
    it.write(Pcm.header(bytes,channels))
    it.fd.sync()
    bytes/(2*channels)
}

private class AacSink(file:File,channels:Int,kbps:Int):AudioSink {
    private val encoder=MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
    private val mux:MediaMuxer
    private val frame=2*channels
    private val info=MediaCodec.BufferInfo()
    private var track=-1
    private var frames=0L
    init {
        try {
            val fmt=MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC,48000,channels)
            fmt.setInteger(MediaFormat.KEY_AAC_PROFILE,MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            fmt.setInteger(MediaFormat.KEY_BIT_RATE,kbps*1000)
            encoder.configure(fmt,null,null,MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            mux=MediaMuxer(file.path,MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } catch(e:Exception) { encoder.release();throw e }
    }
    private fun drain(timeout:Long):Boolean {
        val index=encoder.dequeueOutputBuffer(info,timeout)
        if(index==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED){
            check(track<0)
            track=mux.addTrack(encoder.outputFormat)
            mux.start()
        } else if(index>=0){
            try {
                if(info.size>0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG==0)
                    mux.writeSampleData(track,requireNotNull(encoder.getOutputBuffer(index)),info)
            } finally { encoder.releaseOutputBuffer(index,false) }
            return info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
        }
        return false
    }
    private fun input():Int {
        val deadline=SystemClock.elapsedRealtime()+5000
        while(SystemClock.elapsedRealtime()<deadline) {
            val ix=encoder.dequeueInputBuffer(2000)
            if(ix>=0)return ix
            drain(1000)
        }
        error("AAC input stalled")
    }
    override fun write(pcm:ByteArray,size:Int){
        var offset=0
        while(offset<size){
            val ix=input()
            val b=requireNotNull(encoder.getInputBuffer(ix))
            b.clear()
            val n=minOf(size-offset,b.remaining()/frame*frame)
            check(n>0)
            b.put(pcm,offset,n)
            encoder.queueInputBuffer(ix,0,n,frames*1000000/48000,0)
            frames+=n/frame
            offset+=n
            drain(0)
        }
    }
    override fun close(){
        try {
            encoder.queueInputBuffer(input(),0,0,frames*1000000/48000,MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            val until=SystemClock.elapsedRealtime()+8000
            while(!drain(10000)) check(SystemClock.elapsedRealtime()<until){"AAC finalisation timed out"}
            if(track>=0)mux.stop()
        } finally {
            try { encoder.release() } finally { mux.release() }
        }
    }
}
