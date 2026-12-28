package com.shushino.serecord

import kotlin.math.*

enum class Input(val label:String, val mic:Boolean, val device:Boolean) {
    DEVICE("Device",false,true), MIC("Mic",true,false), MIX("Mix",true,true)
}
enum class Output(val ext:String, val mime:String) {
    WAV("wav","audio/wav"), MP3("mp3","audio/mpeg"), M4A("m4a","audio/mp4")
}
data class Options(val input:Input=Input.DEVICE, val output:Output=Output.WAV, val gain:Int=0,
    val kbps:Int=128, val direct:Boolean=false, val minutes:Int=15) {
    val channels get() = if(input==Input.MIC) 1 else 2
    val compressed get() = output!=Output.WAV
    val encodeLive get() = direct && compressed
    val partFrames get(): Long {
        val ceiling = minOf(Pcm.MAX_DATA/(2*channels), 48000L*3600)
        val limit = if(encodeLive && output==Output.M4A && minutes>0)
            minOf(ceiling,minutes*60L*48000) else ceiling
        return limit / 1024 * 1024
    }
    fun reserve(frames:Long):Long {
        val outputBytes = if(compressed) frames*kbps*125/48000 else frames*channels*2
        return 64L*1024*1024 + outputBytes*12/10 * (if(compressed && !direct) 2 else 1)
    }
}
// A reconnected segment restarts its own part counter but belongs to the original session.
internal fun sessionTitleKey(name:String)=name.substringBefore("_resume").substringBeforeLast("_p")

class MixBus(gain:Int) {
    private val scale=10.0.pow(gain/20.0)/32768.0
    fun sample(sum:Int):Short {
        val x=sum*scale
        val mag=abs(x)
        val limited=if(mag<=0.8) x else sign(x)*(.8+.199*tanh((mag-.8)/.199))
        return (limited*32768).roundToInt().coerceIn(-32768,32767).toShort()
    }
    fun render(device:ShortArray?,mic:ShortArray?,frames:Int,channels:Int,buffer:ByteArray):Int {
        var peak=0
        for(i in 0 until frames*channels) {
            val value=sample((device?.get(i)?.toInt()?:0)+(mic?.get(i/channels)?.toInt()?:0)).toInt()
            peak=max(peak,abs(value))
            buffer[2*i]=value.toByte()
            buffer[2*i+1]=(value shr 8).toByte()
        }
        return peak
    }
}

class FrameQueue(private val channels:Int, capacity:Int=48000) {
    private val ring=ShortArray(capacity*channels)
    private var pos=0
    var size=0
        private set
    val free get()=ring.size/channels-size
    fun add(data:ShortArray,count:Int) {
        require(count%channels==0 && count<=free*channels)
        val start=(pos+size*channels)%ring.size
        val first=min(count,ring.size-start)
        data.copyInto(ring,start,0,first)
        data.copyInto(ring,0,first,count)
        size+=count/channels
    }
    fun pop(out:ShortArray,frames:Int):Int {
        val n=min(size,frames)
        val first=min(n*channels,ring.size-pos)
        ring.copyInto(out,0,pos,pos+first)
        ring.copyInto(out,first,0,n*channels-first)
        out.fill(0,n*channels,frames*channels)
        pos=(pos+n*channels)%ring.size
        size-=n
        return n
    }
    fun clear(){ size=0;pos=0 }
}
