package com.phairplay.ui

import android.app.Activity
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import com.phairplay.airplay.AirPlayTrace
import com.phairplay.airplay.DisplayRate
import com.phairplay.airplay.DisplayRateChooser

/**
 * Switches the TV to a refresh rate that fits the cast video, for as long as it plays (4.1).
 *
 * It only acts when the TV's own "match content frame rate" setting is on Always. A switch can blank
 * the screen for a moment, so that is the owner's choice, and Android has a setting for exactly that.
 * Mirroring is never affected.
 */
internal class ContentFrameRateMatcher(private val activity: Activity) {
    private var switched = false

    /** [fps] is 0 when no cast video is playing or its frame rate is not known yet. */
    fun onContentFrameRate(fps: Float) {
        if (fps <= 0f) return reset()
        val display = activity.window.decorView.display ?: return
        val target = DisplayRateChooser.choose(fps, display.mode.toRate(), display.supportedModes.map { it.toRate() })
        if (target == null) {
            AirPlayTrace.record("Video is $fps fps; staying at ${display.mode.refreshRate} Hz", subsystem = "display")
            return
        }
        if (!ownerAllowsSwitching()) {
            AirPlayTrace.record(
                "Video is $fps fps and this TV has a ${target.hz} Hz mode; not switching because the TV's " +
                    "match content frame rate setting is not on Always",
                subsystem = "display",
            )
            return
        }
        AirPlayTrace.record(
            "Video is $fps fps; switching the TV from ${display.mode.refreshRate} to ${target.hz} Hz",
            subsystem = "display",
        )
        prefer(target.modeId)
        switched = true
    }

    private fun reset() {
        if (!switched) return
        switched = false
        prefer(NO_PREFERENCE)
    }

    private fun prefer(modeId: Int) {
        val window = activity.window
        window.attributes = window.attributes.apply { preferredDisplayModeId = modeId }
    }

    private fun ownerAllowsSwitching(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            activity.getSystemService(DisplayManager::class.java)?.matchContentFrameRateUserPreference ==
            DisplayManager.MATCH_CONTENT_FRAMERATE_ALWAYS

    private fun Display.Mode.toRate() = DisplayRate(modeId, physicalWidth, physicalHeight, refreshRate)

    private companion object {
        const val NO_PREFERENCE = 0
    }
}
