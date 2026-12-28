package com.shushino.serecord

import java.io.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecorderEngineTest {
    @get:Rule val tmp=TemporaryFolder()

    @Test fun resumedPartsKeepTheirSession() {
        assertEquals("Mix_20261228_0900",sessionTitleKey("Mix_20261228_0900_resume123_p001.m4a"))
        assertEquals("Mix_20261228_0900",sessionTitleKey("Mix_20261228_0900_p002.wav"))
    }

    @Test fun defaultsAndRotation() {
        val compressed=Options(output=Output.M4A)
        assertFalse(compressed.encodeLive)
        val live=compressed.copy(direct=true)
        assertEquals(15*60*48000L/1024*1024,live.partFrames)
        assertTrue(live.copy(minutes=0).partFrames>live.partFrames)
        assertTrue(compressed.reserve(480000)>live.reserve(480000))
        assertFalse(Options(direct=true).encodeLive)
    }

    @Test fun mixLeavesStereoIntactAndDuplicatesMic() {
        val bus=MixBus(0)
        val bytes=ByteArray(4)
        assertEquals(257,bus.render(shortArrayOf(256,-2),shortArrayOf(1),1,2,bytes))
        assertArrayEquals(byteArrayOf(1,1,-1,-1),bytes)
        assertTrue(bus.sample(65534)>32000)
        assertEquals(-bus.sample(65534).toInt(),bus.sample(-65534).toInt())
    }

    @Test fun ringWrapsInFramesAndPadsSilence() {
        val q=FrameQueue(2,3)
        val block=ShortArray(6)
        q.add(shortArrayOf(1,2,3,4),4)
        q.pop(block,1)
        q.add(shortArrayOf(5,6,7,8),4)
        assertEquals(0,q.free)
        assertEquals(3,q.pop(block,3))
        assertArrayEquals(shortArrayOf(3,4,5,6,7,8),block)
        q.add(shortArrayOf(9,10),2)
        q.clear()
        assertEquals(0,q.pop(block,3))
        assertArrayEquals(ShortArray(6),block)
    }

    @Test fun repairDropsOnlyIncompleteFrame() {
        val f=tmp.newFile()
        f.writeBytes(ByteArray(44)+byteArrayOf(1,2,3,4,5,6,7))
        assertEquals(1L,repairWave(f,2))
        assertArrayEquals(Pcm.header(4,2)+byteArrayOf(1,2,3,4),f.readBytes())
    }

    @Test fun splitWavFirstKeepsAllFramesAndOrder() {
        val root=tmp.newFolder()
        val source=ByteArray(40){it.toByte()}
        RecorderFiles(root,Options(output=Output.MP3),"test",3,{Long.MAX_VALUE}).use {
            it.write(source.copyOf(),source.size)
        }
        val parts=root.listFiles()!!.map(::Part).sortedBy { it.name }
        assertEquals(listOf("3","3","3","1"),parts.map { it.framesFile.readText() })
        assertTrue(parts.all { it.type==Output.MP3 && it.source==it.wav })
        assertArrayEquals(source,parts.flatMap { it.wav.readBytes().drop(44) }.toByteArray())
    }

    @Test fun lowSpaceKeepsEarlierPart() {
        val root=tmp.newFolder()
        var space=Long.MAX_VALUE
        RecorderFiles(root,Options(),"test",2,{space}).use {
            it.write(ByteArray(8),8)
            space=1
            assertTrue(runCatching { it.write(ByteArray(8),8) }.isFailure)
        }
        assertEquals(52L,Part(root.listFiles()!!.single()).wav.length())
    }

    @Test fun queueCopiesInputAndDrainsBeforeClose() {
        val out=ByteArrayOutputStream()
        val data=ByteArray(1)
        WriterQueue(1,out){out.write(it)}.use { q ->
            repeat(300){data[0]=it.toByte();q.send(data)}
        }
        assertArrayEquals(ByteArray(300){it.toByte()},out.toByteArray())
    }

    @Test fun encoderFailureReachesCaller() {
        val result=runCatching {
            WriterQueue(1,ByteArrayOutputStream()){throw IOException("test failure")}.use { it.send(byteArrayOf(1)) }
        }
        assertEquals("test failure",result.exceptionOrNull()?.message)
    }

    @Test fun mp3FlushesMonoAndStereo() {
        for (channels in 1..2) {
            val f=tmp.newFile()
            sink(f,Output.MP3,channels,128).use { enc ->
                val block=ByteArray(960*2*channels){(it%77).toByte()}
                repeat(50){enc.write(block,block.size)}
            }
            assertTrue(f.length() in 15500L..18000L)
            assertEquals(255,f.inputStream().use { it.read() })
        }
    }
}
