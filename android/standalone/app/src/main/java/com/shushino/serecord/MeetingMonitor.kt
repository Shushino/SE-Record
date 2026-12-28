package com.shushino.serecord

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.SystemClock
import com.jemcik.jemrec.recorder.DaemonClient
import kotlinx.coroutines.delay

fun warningSeconds(context: Context) = context.getSharedPreferences("studio", 0)
    .getInt("quietSeconds", 10).coerceIn(5, 60)

private fun output(context: Context): String = runCatching {
    when (context.getSystemService(AudioManager::class.java)?.communicationDevice?.type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Phone speaker"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Earpiece"
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Headphones"
        else -> "Output changing"
    }
}.getOrDefault("Output unknown")

// Runs on the service IO scope. Nothing in this loop holds up a capture read.
internal suspend fun monitor(context: Context, session: LiveMeeting, notify: () -> Unit) {
    var lastReply = session.since
    var recoveredUntil = 0L
    var nextRoute = 0L
    var route = "Checking output"
    while (liveMeeting.value === session) {
        val previous = session.reading.value
        val values = DaemonClient.readLevels(context)?.split(' ')?.mapNotNull { it.toLongOrNull() }
        val now = SystemClock.elapsedRealtime()
        if (now >= nextRoute) {
            route = output(context)
            nextRoute = now + 1000
        }
        if (liveMeeting.value !== session) return
        val reading = if (values != null && values.size in 4..5) {
            if(values.size==5 && !session.busy) session.setPaused(values[4]==1L)
            lastReply = now
            val (last, sound, far, near) = values
            val base = if (last < 0 && now - session.since >= 3000) Health.NO_FRAMES
                else health(now,last,sound,warningSeconds(context)*1000L)
            if (base == Health.AUDIO && previous.warning != null) recoveredUntil = now + 2000
            val state = if (base == Health.AUDIO && now < recoveredUntil) Health.RECOVERED else base
            Reading(state,far.toInt(),near.toInt(),route,previous.peaks.takeLast(71) + height(far.toInt()),
                (now-sound).coerceAtLeast(0)/1000)
        } else if (now - lastReply >= 3500) Reading(Health.UNAVAILABLE, route = route) else previous
        session.reading.value = if(session.paused.value) Reading(route=route) else reading
        if (previous.warning != reading.warning && liveMeeting.value === session) notify()
        delay(if (session.reading.subscriptionCount.value > 0) 250 else 1000)
    }
}
