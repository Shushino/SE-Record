package com.shushino.serecord

import kotlin.math.log10
import kotlin.math.roundToInt

enum class Health { WAITING, AUDIO, QUIET, SILENCE, NO_FRAMES, UNAVAILABLE, RECOVERED }

fun health(now: Long, last: Long, sound: Long, timeout: Long): Health = when {
    last < 0 -> Health.WAITING
    now - last >= 3000 -> Health.NO_FRAMES
    now - sound >= timeout -> Health.SILENCE
    now - sound >= 1500 -> Health.QUIET
    else -> Health.AUDIO
}

fun db(peak: Int) = if (peak == 0) -96 else (20 * log10(peak / 32768.0)).roundToInt()
fun height(peak: Int) = ((db(peak) + 65f) / 65f).coerceIn(0f, 1f)

data class Reading(
    val health: Health = Health.WAITING, val far: Int = 0, val near: Int = 0,
    val route: String = "Checking output", val peaks: List<Float> = emptyList(),
    val quietSeconds: Long = 0
) {
    val warning get() = when (health) {
        Health.SILENCE -> "Remote audio quiet. Check the call."
        Health.NO_FRAMES -> "Audio frames stopped arriving"
        Health.UNAVAILABLE -> "Level monitor unavailable"
        else -> null
    }
    val label get() = when (health) {
        Health.WAITING -> "Waiting for samples"
        Health.AUDIO -> "Remote audio detected"
        Health.RECOVERED -> "Remote audio returned"
        Health.QUIET -> "Quiet"
        Health.SILENCE -> "Remote quiet for $quietSeconds s"
        else -> warning.orEmpty()
    }
}
