package com.phairplay.airplay

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Measures the frame rate of a cast video from its own timestamps (4.1).
 *
 * WHY MEASURE: HLS playlists and many MP4 files do not state a frame rate, so the player often does
 * not know it. A short run of evenly spaced frames settles it. Fed from one thread.
 */
internal class ContentFrameRateEstimator {
    private var firstUs = 0L
    private var previousUs = 0L
    private var intervals = 0
    private var shortestUs = 0L
    private var longestUs = 0L

    /** Returns the frame rate once [INTERVALS] steady intervals were seen in a row, else null. */
    fun onFrame(presentationTimeUs: Long): Float? {
        val interval = presentationTimeUs - previousUs
        if (intervals == 0 && firstUs == 0L || interval !in 1L..MAX_INTERVAL_US) {
            restart(presentationTimeUs)
            return null
        }
        previousUs = presentationTimeUs
        shortestUs = if (intervals == 0) interval else minOf(shortestUs, interval)
        longestUs = maxOf(longestUs, interval)
        if (++intervals < INTERVALS) return null
        val averageUs = (presentationTimeUs - firstUs).toDouble() / intervals
        val steady = longestUs - shortestUs <= averageUs * MAX_JITTER
        restart(presentationTimeUs)
        if (!steady) return null
        val measured = 1_000_000.0 / averageUs
        val standard = STANDARD_RATES.minBy { abs(it - measured) }
        return if (abs(standard / measured - 1.0) <= SNAP) standard else measured.toFloat()
    }

    private fun restart(atUs: Long) {
        firstUs = atUs
        previousUs = atUs
        intervals = 0
        longestUs = 0L
    }

    private companion object {
        const val INTERVALS = 48
        const val MAX_INTERVAL_US = 200_000L
        const val MAX_JITTER = 0.25
        const val SNAP = 0.0004
        val STANDARD_RATES = listOf(23.976f, 24f, 25f, 29.97f, 30f, 50f, 59.94f, 60f)
    }
}

/** One of the TV's output modes. */
internal data class DisplayRate(val modeId: Int, val width: Int, val height: Int, val hz: Float)

/** Picks a TV refresh rate that shows every frame of a video for the same length of time (4.1). */
internal object DisplayRateChooser {
    /** 23.976 on a 24 Hz mode repeats one frame every 41 s, which nobody sees; 24 on 60 Hz judders. */
    private const val MAX_ERROR = 0.0015f

    /** The mode to switch to, or null when the current one already fits or none does. */
    fun choose(fps: Float, current: DisplayRate, supported: List<DisplayRate>): DisplayRate? {
        if (!fps.isFinite() || fps < 10f || error(fps, current.hz) <= MAX_ERROR) return null
        // Never change the resolution: that would rebuild the picture chain, not only its timing.
        return supported
            .filter { it.width == current.width && it.height == current.height && error(fps, it.hz) <= MAX_ERROR }
            .maxByOrNull { it.hz }
    }

    private fun error(fps: Float, hz: Float): Float {
        val repeats = (hz / fps).roundToInt()
        return if (repeats < 1) Float.MAX_VALUE else abs(hz / (repeats * fps) - 1f)
    }
}
