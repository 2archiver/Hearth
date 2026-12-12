package com.phairplay.airplay

/**
 * MirrorLatencyTracker — measures how long Hearth itself holds a mirrored frame (4.0).
 *
 * WHY: 3.9 could only say that a low-latency path was used, not what it achieved. This tracker
 * pairs the moment a complete encoded frame arrived from the network with the moment MediaCodec
 * reports that same frame rendered to the Surface. The difference is the receiver's own share of
 * the delay (queue + decode + hand-off to the display pipeline). It does NOT include the phone's
 * encoder, Wi-Fi transit, or the TV panel's own processing, so it must always be labelled
 * "frame arrival → display", never as end-to-end latency.
 *
 * HOW:
 *   tracker.noteQueued(ptsUs, arrivalNanos)      // decoder thread, when the frame is queued
 *   tracker.noteRendered(ptsUs, renderNanos)     // OnFrameRenderedListener thread
 *   tracker.snapshot()                           // p50/p95 over the most recent samples
 *
 * Pending frames form a small FIFO. A render consumes the oldest pending entry with the same
 * timestamp and discards older entries (the decoder dropped or skipped them), so duplicate
 * timestamps and dropped frames cannot pair a render with the wrong arrival. Thread-safe.
 */
internal class MirrorLatencyTracker(
    private val pendingCapacity: Int = 64,
    private val sampleCapacity: Int = 240,
) {
    data class Snapshot(val samples: Int, val p50Millis: Double, val p95Millis: Double, val maxMillis: Double)

    private val pendingPts = LongArray(pendingCapacity)
    private val pendingArrival = LongArray(pendingCapacity)
    private var pendingStart = 0
    private var pendingCount = 0

    private val samples = LongArray(sampleCapacity)
    private var sampleNext = 0
    private var sampleCount = 0
    private var totalSamples = 0L

    @Synchronized
    fun noteQueued(presentationTimeUs: Long, arrivalNanos: Long) {
        if (arrivalNanos <= 0L) return
        if (pendingCount == pendingCapacity) {
            // Oldest entry can no longer be matched usefully; overwrite it.
            pendingStart = (pendingStart + 1) % pendingCapacity
            pendingCount--
        }
        val slot = (pendingStart + pendingCount) % pendingCapacity
        pendingPts[slot] = presentationTimeUs
        pendingArrival[slot] = arrivalNanos
        pendingCount++
    }

    /** Returns the measured latency in nanoseconds, or null if no queued frame matched. */
    @Synchronized
    fun noteRendered(presentationTimeUs: Long, renderNanos: Long): Long? {
        for (offset in 0 until pendingCount) {
            val slot = (pendingStart + offset) % pendingCapacity
            if (pendingPts[slot] != presentationTimeUs) continue
            val latency = renderNanos - pendingArrival[slot]
            // Consume this entry and everything queued before it.
            pendingStart = (slot + 1) % pendingCapacity
            pendingCount -= offset + 1
            // A render reported before arrival, or seconds later, is a clock or matching error.
            if (latency < 0L || latency > MAX_PLAUSIBLE_NANOS) return null
            samples[sampleNext] = latency
            sampleNext = (sampleNext + 1) % sampleCapacity
            if (sampleCount < sampleCapacity) sampleCount++
            totalSamples++
            return latency
        }
        return null
    }

    @Synchronized
    fun snapshot(): Snapshot? {
        if (sampleCount == 0) return null
        val sorted = samples.copyOf(sampleCount).also { it.sort() }
        return Snapshot(
            samples = sampleCount,
            p50Millis = sorted[(sampleCount - 1) * 50 / 100] / 1_000_000.0,
            p95Millis = sorted[(sampleCount - 1) * 95 / 100] / 1_000_000.0,
            maxMillis = sorted[sampleCount - 1] / 1_000_000.0,
        )
    }

    /** Total matched renders since creation; used to throttle publishing. */
    val matchedCount: Long
        @Synchronized get() = totalSamples

    @Synchronized
    fun clear() {
        pendingStart = 0
        pendingCount = 0
        sampleNext = 0
        sampleCount = 0
    }

    companion object {
        /** Anything above two seconds is not a frame Hearth held; it is a mismatch. */
        const val MAX_PLAUSIBLE_NANOS = 2_000_000_000L
    }
}
