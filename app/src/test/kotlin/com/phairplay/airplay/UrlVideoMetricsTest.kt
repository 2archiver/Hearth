package com.phairplay.airplay

import org.junit.Assert.*
import org.junit.Test

class UrlVideoMetricsTest {
    @Test fun `initial buffering is excluded and first actual frame is recorded once`() {
        val metrics = UrlVideoMetrics()
        metrics.begin("direct HLS", 1_000_000)
        metrics.playbackState(true, false, 2_000_000)
        assertTrue(metrics.summary(3_000_000).contains("first frame=N/A"))
        assertEquals(0, metrics.rebufferCount)
        metrics.playbackState(false, true, 4_000_000)
        metrics.firstFrame(5_000_000)
        metrics.firstFrame(8_000_000)
        assertTrue(metrics.summary(9_000_000).contains("first frame=4ms"))
        metrics.playbackState(true, false, 10_000_000)
        metrics.playbackState(true, false, 11_000_000)
        assertEquals(1, metrics.rebufferCount)
        assertTrue(metrics.summary(12_000_000).contains("buffering=2ms"))
        metrics.playbackState(false, true, 13_000_000)
        assertTrue(metrics.summary(15_000_000).contains("buffering=3ms"))
        metrics.begin("sender HLS", 20_000_000)
        assertEquals(0, metrics.rebufferCount)
        assertTrue(metrics.summary(21_000_000).contains("first frame=N/A"))
    }

    private val ms = 1_000_000L

    /** Started, ready and playing at 10 ms; nothing counted yet. */
    private fun playing() = UrlVideoMetrics().apply {
        begin("direct HLS", 0)
        playbackState(true, false, 1 * ms)
        playbackState(false, true, 10 * ms)
    }

    private fun UrlVideoMetrics.counts(atMs: Long) = summary(atMs * ms).substringAfter("N/A; ")

    @Test fun `loading after a skip is reported apart from a real stall`() {
        val metrics = playing()
        metrics.skip(100 * ms)
        metrics.playbackState(true, false, 100 * ms)
        assertEquals("rebuffers=0; buffering=0ms; skips=1; loading after skips=50ms", metrics.counts(150))
        metrics.playbackState(false, true, 400 * ms)
        assertEquals("rebuffers=0; buffering=0ms; skips=1; loading after skips=300ms", metrics.counts(500))

        metrics.playbackState(true, false, 600 * ms)
        metrics.playbackState(false, true, 625 * ms)
        assertEquals("rebuffers=1; buffering=25ms; skips=1; loading after skips=300ms", metrics.counts(700))
    }

    @Test fun `skipping again while the first skip loads stays one stretch of loading`() {
        val metrics = playing()
        metrics.skip(100 * ms)
        metrics.playbackState(true, false, 100 * ms)
        metrics.skip(150 * ms)
        metrics.skip(180 * ms)
        metrics.playbackState(false, true, 200 * ms)
        assertEquals("rebuffers=0; buffering=0ms; skips=3; loading after skips=100ms", metrics.counts(300))
    }

    @Test fun `a skip out of a stall keeps the stall and takes over the rest of the loading`() {
        val metrics = playing()
        metrics.playbackState(true, false, 100 * ms)
        metrics.skip(140 * ms)
        metrics.playbackState(false, true, 200 * ms)
        assertEquals("rebuffers=1; buffering=40ms; skips=1; loading after skips=60ms", metrics.counts(300))
    }

    @Test fun `a stall after a skip that needed no loading still counts`() {
        val metrics = playing()
        metrics.skip(100 * ms)
        metrics.seekNeededNoLoading()
        metrics.playbackState(true, false, 5_000 * ms)
        metrics.playbackState(false, true, 5_030 * ms)
        assertEquals("rebuffers=1; buffering=30ms; skips=1; loading after skips=0ms", metrics.counts(6_000))
    }

    @Test fun `moving to the start position is neither a stall nor a skip`() {
        val metrics = playing()
        metrics.startPosition(10 * ms)
        metrics.playbackState(true, false, 10 * ms)
        metrics.playbackState(false, true, 90 * ms)
        assertEquals("rebuffers=0; buffering=0ms; skips=0; loading after skips=0ms", metrics.counts(100))
        metrics.playbackState(true, false, 200 * ms)
        assertEquals(1, metrics.rebufferCount)
    }

    @Test fun `a new video starts from zero`() {
        val metrics = playing()
        metrics.skip(100 * ms)
        metrics.playbackState(true, false, 100 * ms)
        metrics.begin("direct HLS", 200 * ms)
        assertEquals("rebuffers=0; buffering=0ms; skips=0; loading after skips=0ms", metrics.counts(300))
    }
}
