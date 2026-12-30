package com.shushino.serecord

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Looper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
@Config(sdk = [33], application = Application::class)
class TranscriptionServiceTest {
    @Test fun leavingTaskDoesNotCancelAndCancelKeepsPreviousResult() {
        val controller = Robolectric.buildService(TranscriptionService::class.java).create()
        val service = controller.get()
        val uri = Uri.parse("content://media/external/audio/media/967")
        val saved = SpeechJobs.file(service, uri)
        val stream = saved.startWrite()
        stream.write("previous".toByteArray())
        saved.finishWrite(stream)
        try {
            val state = SpeechState(uri, 50000)
            SpeechJobs.state.value = state
            val start = Intent(service, TranscriptionService::class.java).putExtra("id", state.id)
            service.onStartCommand(start, 0, 1)
            service.onTaskRemoved(Intent())
            assertTrue(SpeechJobs.state.value!!.running)
            val foreground = shadowOf(service).lastForegroundNotification
            assertNotNull(foreground.contentIntent)
            assertEquals("Cancel", foreground.actions.single().title.toString())
            service.onStartCommand(SpeechJobs.cancelIntent(service, state), 0, 2)
            for (i in 1..100) {
                shadowOf(Looper.getMainLooper()).idle()
                if (SpeechJobs.state.value?.running == false) break
                Thread.sleep(20)
            }
            assertFalse(SpeechJobs.state.value!!.running)
            assertEquals("previous", String(saved.readFully()))
        } finally {
            controller.destroy()
            SpeechJobs.forget(service, uri)
            SpeechJobs.state.value = null
        }
    }
}
