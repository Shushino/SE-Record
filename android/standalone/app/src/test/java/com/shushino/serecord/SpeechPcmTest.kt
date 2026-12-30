package com.shushino.serecord

import java.io.ByteArrayOutputStream
import java.nio.ShortBuffer
import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

class SpeechPcmTest {
    private fun render(pcm: ShortArray, chunk: Int, rate: Int = 48000, channels: Int = 1): ByteArray {
        val out = ByteArrayOutputStream()
        val convert = SpeechPcm(rate, channels)
        for (i in pcm.indices step chunk) {
            convert.convert(ShortBuffer.wrap(pcm, i, min(chunk,pcm.size-i))) { b,n -> out.write(b,0,n) }
        }
        return out.toByteArray()
    }

    @Test fun monoIsLittleEndian() {
        assertArrayEquals(byteArrayOf(1,2,-1,-1),render(shortArrayOf(513,-1),2,16000))
    }

    @Test fun stereoMixDoesNotOverflow() {
        assertArrayEquals(byteArrayOf(-1,127,0,0),render(shortArrayOf(32767,32767,111,-111),2,16000,2))
    }

    @Test fun oddDecoderBoundariesDoNotChangeOutput() {
        val input=ShortArray(96000){(it*13).toShort()}
        val single=render(input,input.size,channels=2)
        assertEquals(32000,single.size)
        assertArrayEquals(single,render(input,514,channels=2))
    }

    @Test fun suppressesAliases() {
        fun energy(hz:Int):Double {
            val bytes=render(ShortArray(48000){(15000*sin(2*PI*it*hz/48000)).toInt().toShort()},997)
            return (200 until bytes.size step 2).sumOf {
                ((bytes[it].toInt() and 255) + (bytes[it+1].toInt() shl 8)).toDouble().pow(2)
            }
        }
        assertTrue(energy(1000)>1e11)
        assertTrue(energy(12000)<energy(1000)*0.001)
    }

    @Test fun hourOfAudioBoundedBlocks() {
        val converter=SpeechPcm(16000,1)
        val samples=ShortBuffer.allocate(16000)
        var total=0L
        repeat(3600){
            samples.rewind()
            converter.convert(samples){_,size->assertTrue(size<=8192);total+=size}
        }
        assertEquals(115200000L,total)
    }

    private fun archive(names: List<String>): java.io.InputStream {
        val bytes = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(bytes).use { zip ->
            for (name in names) {
                zip.putNextEntry(java.util.zip.ZipEntry("$MODEL_DIR/$name"))
                zip.write(42)
                zip.closeEntry()
            }
        }
        return bytes.toByteArray().inputStream()
    }

    @get:org.junit.Rule val temp = org.junit.rules.TemporaryFolder()
    private val files = listOf("am/final.mdl", "conf/model.conf", "graph/HCLr.fst", "graph/Gr.fst")

    @Test fun publishesCompleteModel() {
        val target = temp.root.resolve(MODEL_DIR)
        unpackSpeechModel(archive(files), target) {}
        assertTrue(files.all { target.resolve(it).length() == 1L })
    }

    @Test fun incompleteOrUnsafeModelIsDiscarded() {
        for (names in listOf(files.take(1), files + "../outside")) {
            assertTrue(runCatching { unpackSpeechModel(archive(names), temp.root.resolve(MODEL_DIR)) {} }.isFailure)
            assertTrue(temp.root.listFiles()!!.isEmpty())
        }
    }

    @Test fun cancelledUnpackCanRetry() {
        val target = temp.root.resolve(MODEL_DIR)
        assertTrue(runCatching { unpackSpeechModel(archive(files), target) { error("cancel") } }.isFailure)
        assertTrue(temp.root.listFiles()!!.isEmpty())
        unpackSpeechModel(archive(files), target) {}
        assertTrue(target.isDirectory)
    }
}
