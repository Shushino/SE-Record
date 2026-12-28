package com.shushino.serecord

import java.io.Closeable
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** One writer owns encoding, file splits and close. At most two seconds of 20 ms blocks. */
internal class WriterQueue(
    private val blockSize:Int, private val target:Closeable, private val writeBlock:(ByteArray)->Unit
):Closeable {
    private val free=ArrayBlockingQueue<ByteArray>(100)
    private val ready=ArrayBlockingQueue<ByteArray>(100)
    @Volatile private var stopping=false
    @Volatile private var failure:Throwable?=null
    private val worker:Thread
    init {
        repeat(100){free.add(ByteArray(blockSize))}
        worker=thread(name="SE-Writer"){
            try{
                target.use {
                    while(!stopping || ready.isNotEmpty()){
                        val chunk=ready.poll(50,TimeUnit.MILLISECONDS)?:continue
                        writeBlock(chunk)
                        free.add(chunk)
                    }
                }
            }catch(e:Throwable){failure=e}
        }
    }
    fun send(data:ByteArray){
        require(data.size==blockSize)
        check(!stopping)
        failure?.let{throw java.io.IOException(it.message,it)}
        val chunk=free.poll(100,TimeUnit.MILLISECONDS)?:error("Storage or encoder too slow. Earlier audio retained.")
        data.copyInto(chunk)
        ready.add(chunk)
    }
    fun checkWriter(){failure?.let{throw java.io.IOException(it.message,it)}}
    override fun close(){
        stopping=true
        worker.join()
        failure?.let{throw java.io.IOException(it.message,it)}
    }
}
