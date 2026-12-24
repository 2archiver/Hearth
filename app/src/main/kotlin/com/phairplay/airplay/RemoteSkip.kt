package com.phairplay.airplay

import java.util.Locale

/** Numbers and formatting for skipping through a cast video with the TV remote (4.1). */
internal object RemoteSkip {
    const val TAP_SECONDS = 10.0

    /** While a direction is held, the target moves this often; key-repeat rates differ per remote. */
    const val HOLD_STEP_INTERVAL_MS = 250L

    /**
     * Skips stop this far before the end. Reaching the end finishes the media, which ends the whole
     * cast, and overshooting while holding right must not do that.
     */
    const val END_MARGIN_SECONDS = 3.0

    /**
     * Seconds to add for one step after holding for [heldMillis]. Steps grow with the hold, but only
     * as far as suits the length of the media: a five-minute clip keeps ten-second steps.
     */
    fun holdStepSeconds(heldMillis: Long, durationSec: Double): Double {
        val step = when {
            heldMillis < 1_500L -> TAP_SECONDS
            heldMillis < 3_500L -> 30.0
            heldMillis < 6_000L -> 60.0
            else -> 120.0
        }
        val largest = if (durationSec > 0.0) durationSec / 40.0 else 30.0
        return step.coerceAtMost(largest.coerceAtLeast(TAP_SECONDS))
    }

    /** Keeps a skip inside the media; an unknown duration (0) has no upper bound. */
    fun clamp(positionSec: Double, durationSec: Double): Double {
        val upper = if (durationSec > 0.0) (durationSec - END_MARGIN_SECONDS).coerceAtLeast(0.0)
        else Int.MAX_VALUE / 1_000.0
        return positionSec.coerceIn(0.0, upper)
    }

    /** `m:ss`, or `h:mm:ss` from one hour. */
    fun clock(seconds: Double): String {
        val total = if (seconds.isFinite()) seconds.coerceAtLeast(0.0).toLong() else 0L
        val hours = total / 3600
        val minutes = total / 60 % 60
        return if (hours > 0) String.format(Locale.US, "%d:%02d:%02d", hours, minutes, total % 60)
        else String.format(Locale.US, "%d:%02d", minutes, total % 60)
    }

    /** `+30s`, `−1:20`. */
    fun signed(deltaSec: Double): String {
        val whole = Math.round(deltaSec)
        val size = Math.abs(whole)
        return (if (whole < 0) "\u2212" else "+") + if (size < 60) "${size}s" else clock(size.toDouble())
    }
}
