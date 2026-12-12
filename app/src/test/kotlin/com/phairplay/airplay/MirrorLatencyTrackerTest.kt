package com.phairplay.airplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MirrorLatencyTrackerTest {
    private val ms = 1_000_000L

    @Test fun `pairs a render with the frame that arrived with the same timestamp`() {
        val tracker = MirrorLatencyTracker()
        tracker.noteQueued(presentationTimeUs = 1_000, arrivalNanos = 100 * ms)
        tracker.noteQueued(presentationTimeUs = 17_666, arrivalNanos = 116 * ms)
        assertEquals(12 * ms, tracker.noteRendered(1_000, 112 * ms))
        assertEquals(10 * ms, tracker.noteRendered(17_666, 126 * ms))
        val snapshot = tracker.snapshot()!!
        assertEquals(2, snapshot.samples)
        assertEquals(10.0, snapshot.p50Millis, 0.001)
        assertEquals(12.0, snapshot.maxMillis, 0.001)
    }

    @Test fun `no samples means no snapshot rather than a zero`() {
        assertNull(MirrorLatencyTracker().snapshot())
    }

    @Test fun `frames the decoder skipped are discarded when a later frame renders`() {
        val tracker = MirrorLatencyTracker()
        tracker.noteQueued(1, 10 * ms)
        tracker.noteQueued(2, 20 * ms)
        tracker.noteQueued(3, 30 * ms)
        assertEquals(5 * ms, tracker.noteRendered(3, 35 * ms))
        // Frames 1 and 2 were consumed with frame 3, so a late callback cannot pair with them.
        assertNull(tracker.noteRendered(1, 40 * ms))
        assertEquals(1, tracker.snapshot()!!.samples)
    }

    @Test fun `duplicate timestamps pair in arrival order`() {
        val tracker = MirrorLatencyTracker()
        tracker.noteQueued(5, 10 * ms)
        tracker.noteQueued(5, 20 * ms)
        assertEquals(15 * ms, tracker.noteRendered(5, 25 * ms))
        assertEquals(10 * ms, tracker.noteRendered(5, 30 * ms))
    }

    @Test fun `implausible pairings are rejected`() {
        val tracker = MirrorLatencyTracker()
        tracker.noteQueued(1, 100 * ms)
        assertNull(tracker.noteRendered(1, 50 * ms))
        tracker.noteQueued(2, 100 * ms)
        assertNull(tracker.noteRendered(2, 100 * ms + MirrorLatencyTracker.MAX_PLAUSIBLE_NANOS + 1))
        assertNull(tracker.snapshot())
    }

    @Test fun `pending queue stays bounded`() {
        val tracker = MirrorLatencyTracker(pendingCapacity = 4)
        for (i in 1..10) tracker.noteQueued(i.toLong(), i * ms)
        // Only timestamps 7..10 are still pending.
        assertNull(tracker.noteRendered(3, 20 * ms))
        assertEquals(10 * ms, tracker.noteRendered(7, 17 * ms))
    }

    @Test fun `percentiles use only the most recent samples`() {
        val tracker = MirrorLatencyTracker(sampleCapacity = 4)
        for (i in 1..8) {
            tracker.noteQueued(i.toLong(), 0L + i * 100 * ms)
            tracker.noteRendered(i.toLong(), i * 100 * ms + i * ms)
        }
        val snapshot = tracker.snapshot()!!
        assertEquals(4, snapshot.samples)
        assertEquals(8.0, snapshot.maxMillis, 0.001)
        assertEquals(8L, tracker.matchedCount)
    }
}
