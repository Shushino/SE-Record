package com.shushino.serecord

import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule

class SpeechBlocksTest {
    @get:Rule val folder = org.junit.rules.TemporaryFolder()

    @Test fun preservesTailAndOnlySplitsAtPauses() {
        val audio = ByteArray(32000 * 20 + 242) { 42 }
        audio.fill(0, 9 * 32000, 10 * 32000)
        audio.fill(0, 17 * 32000, 17 * 32000 + 3200)
        for (parallel in listOf(false, true)) {
            val restored = ByteArrayOutputStream()
            var splits = 0
            val blocks = SpeechBlocks(parallel) { bytes, part, end ->
                assertEquals(splits, part)
                assertTrue(bytes.size in 2..6400)
                restored.write(bytes)
                if (end) {
                    assertEquals(9 * 32000 + 16 * 640, restored.size())
                    splits++
                }
            }
            for (offset in audio.indices step 1282) {
                val chunk = audio.copyOfRange(offset, minOf(audio.size, offset + 1282))
                blocks.add(chunk, chunk.size)
                chunk.fill(0)
            }
            blocks.finish()
            assertEquals(if (parallel) 1 else 0, splits)
            assertArrayEquals(audio, restored.toByteArray())
        }
    }

    @Test fun continuousSpeechDoesNotForceACut() {
        var calls = 0
        val blocks = SpeechBlocks(true) { _, part, end ->
            assertEquals(0, part)
            assertFalse(end)
            calls++
        }
        val frame = ByteArray(640) { if (it % 2 == 0) 0 else -128 }
        repeat(3000) { blocks.add(frame, frame.size) }
        blocks.finish()
        assertEquals(300, calls)
    }

    @Test fun fastSettingsAreReversible() {
        val dir = folder.newFolder()
        val file = dir.resolve("conf/model.conf")
        file.parentFile!!.mkdirs()
        val original = "--min-active=200\n--max-active=3000\n--beam=10.0\n--lattice-beam=2.0\n"
        file.writeText(original)
        SpeechEngine.configure(dir, true)
        assertTrue(file.readText().contains("--beam=8.0\n"))
        SpeechEngine.configure(dir, false)
        assertEquals(original, file.readText())
    }
}
