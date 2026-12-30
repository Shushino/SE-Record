package com.shushino.serecord

import org.junit.Assert.*
import org.junit.Test

class SpeechProgressTest {
    @Test fun unknownDurationStaysIndeterminate() {
        assertNull(speechProgress(20000, 0, 2000).percent)
    }
    @Test fun estimateWaitsForSamples() {
        assertTrue(speechProgress(1000, 200000, 1200).text.contains("Estimating"))
    }
    @Test fun estimateUsesProcessedAudio() {
        val value = speechProgress(30000, 120000, 10000)
        assertEquals(25, value.percent)
        assertTrue(value.text.contains(clock(30)))
    }
    @Test fun finishingWaitsForFileCommit() {
        assertEquals(99, speechProgress(13000, 12000, 6000).percent)
    }
}
