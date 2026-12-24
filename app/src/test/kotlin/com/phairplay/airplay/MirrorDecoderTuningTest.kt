package com.phairplay.airplay

import com.phairplay.airplay.MirrorDecoderTuning.ConfigStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MirrorDecoderTuningTest {
    @Test fun `legacy video path keeps one plain configure attempt`() {
        assertEquals(listOf(ConfigStep.ORIGINAL),
            MirrorDecoderTuning.configSteps(enabled = false, apiLevel = 34, supportsLowLatency = true))
    }

    @Test fun `mirroring ladder always ends on the plain configure`() {
        assertEquals(listOf(ConfigStep.LOW_LATENCY_REALTIME_FAST, ConfigStep.LOW_LATENCY_REALTIME,
            ConfigStep.REALTIME_FAST, ConfigStep.REALTIME, ConfigStep.ORIGINAL),
            MirrorDecoderTuning.configSteps(enabled = true, apiLevel = 30, supportsLowLatency = true))
        assertEquals(listOf(ConfigStep.REALTIME_FAST, ConfigStep.REALTIME, ConfigStep.ORIGINAL),
            MirrorDecoderTuning.configSteps(enabled = true, apiLevel = 29, supportsLowLatency = true))
        assertEquals(listOf(ConfigStep.REALTIME_FAST, ConfigStep.REALTIME, ConfigStep.ORIGINAL),
            MirrorDecoderTuning.configSteps(enabled = true, apiLevel = 34, supportsLowLatency = false))
        val original = ConfigStep.ORIGINAL
        assertTrue(!original.lowLatency && !original.realtimePriority && !original.raisedOperatingRate)
    }

    @Test fun `ladder never adds keys as it falls back`() {
        val steps = MirrorDecoderTuning.configSteps(enabled = true, apiLevel = 34, supportsLowLatency = true)
        fun keys(step: ConfigStep) = listOf(step.lowLatency, step.realtimePriority, step.raisedOperatingRate).count { it }
        for (i in 1 until steps.size) assertTrue(keys(steps[i]) <= keys(steps[i - 1]))
        assertEquals(steps.size, steps.toSet().size)
        assertTrue(MirrorDecoderTuning.OPERATING_RATE_FPS in 61..240)
    }

    @Test fun `input buffer is picture sized and bounded`() {
        val mib = 1024 * 1024
        assertEquals(8 * mib, MirrorDecoderTuning.maxInputSizeBytes(0, 0))
        assertEquals(2 * mib, MirrorDecoderTuning.maxInputSizeBytes(640, 360))
        assertEquals(1920 * 1080 * 3 / 2, MirrorDecoderTuning.maxInputSizeBytes(1920, 1080))
        assertEquals(8 * mib, MirrorDecoderTuning.maxInputSizeBytes(3840, 2160))
    }

    @Test fun `decoder waits briefly only while output is pending`() {
        assertEquals(2L, MirrorDecoderTuning.queueWaitMillis(outputPending = true))
        assertEquals(10L, MirrorDecoderTuning.queueWaitMillis(outputPending = false))
    }

    @Test fun `url playback tuning keeps stock start thresholds`() {
        assertEquals(1_000, UrlPlaybackTuning.BUFFER_FOR_PLAYBACK_MS)
        assertEquals(2_000, UrlPlaybackTuning.BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS)
        assertTrue(UrlPlaybackTuning.MIN_BUFFER_MS < UrlPlaybackTuning.MAX_BUFFER_MS)
        assertTrue(UrlPlaybackTuning.BACK_BUFFER_MS >= 2 * RemoteSkip.TAP_SECONDS * 1_000)
    }
}
