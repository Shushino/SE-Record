package com.shushino.serecord
import org.junit.Assert.*
import org.junit.Test

class SignalTest {
    @Test fun afterSoundQuietWarnsAndResumes() {
        assertEquals(Health.AUDIO,health(1000,1000,1000,10000))
        assertEquals(Health.QUIET,health(2500,2500,1000,10000))
        assertEquals(Health.SILENCE,health(11000,11000,1000,10000))
        assertEquals(Health.AUDIO,health(11010,11010,11010,10000))
    }
    @Test fun stalledFramesOverrideSilence() {
        assertEquals(Health.NO_FRAMES,health(25000,22000,0,10000))
        assertEquals(Health.WAITING,health(100,-1,-1,10000))
    }
    @Test fun configurableThreshold() {
        for (t in listOf(5000L,10000L,30000L,60000L)) {
            assertEquals(Health.QUIET,health(t-1,t-1,0,t))
            assertEquals(Health.SILENCE,health(t,t,0,t))
        }
    }
    @Test fun peaksHaveFiniteScale() {
        assertEquals(0f,height(0),0f)
        assertEquals(1f,height(32768),0f)
        assertEquals(-6,db(16384))
    }
}
