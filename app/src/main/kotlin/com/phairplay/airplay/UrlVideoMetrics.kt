package com.phairplay.airplay

/**
 * Main/application-looper-owned counters for one cast video.
 *
 * Loading has three causes and only one of them is a fault: the video is starting, somebody skipped,
 * or playback ran dry. Only the last is a rebuffer; loading after a skip is reported beside it.
 */
internal class UrlVideoMetrics {
    private enum class Cause { START, SKIP, STALL }

    private var startedNanos = 0L
    private var firstFrameNanos: Long? = null

    /** Why the next loading would happen; back to [Cause.STALL] as soon as the player is ready. */
    private var expected = Cause.START

    /** The loading in progress, or null while the player has what it needs. */
    private var loading: Cause? = null
    private var loadingSince = 0L
    private val loadedNanos = LongArray(Cause.entries.size)
    var sourceType: String = "unknown"
        private set
    var rebufferCount: Int = 0
        private set
    var skipCount: Int = 0
        private set

    fun begin(sourceType: String, nowNanos: Long) {
        this.sourceType = sourceType
        startedNanos = nowNanos
        firstFrameNanos = null
        expected = Cause.START
        loading = null
        loadedNanos.fill(0L)
        rebufferCount = 0
        skipCount = 0
    }

    fun firstFrame(nowNanos: Long) {
        if (firstFrameNanos == null) firstFrameNanos = nowNanos
    }

    /** Call before moving the player to where the cast starts, which is still part of starting. */
    fun startPosition(nowNanos: Long) = seek(Cause.START, nowNanos)

    /** Call before the player seeks, because it can report loading from inside its seek call. */
    fun skip(nowNanos: Long) {
        skipCount++
        seek(Cause.SKIP, nowNanos)
    }

    /** Call after a seek that left the player ready, so that a later stall is not put down to it. */
    fun seekNeededNoLoading() {
        if (loading == null) expected = Cause.STALL
    }

    fun playbackState(buffering: Boolean, isReady: Boolean, nowNanos: Long) {
        if (!buffering) endLoading(nowNanos)
        else if (loading == null) startLoading(expected, nowNanos)
        if (isReady) expected = Cause.STALL
    }

    fun summary(nowNanos: Long): String {
        val firstMs = firstFrameNanos?.let { (it - startedNanos).coerceAtLeast(0L) / 1_000_000L }
        return "URL source=$sourceType; first frame=${firstMs?.let { "${it}ms" } ?: "N/A"}; " +
            "rebuffers=$rebufferCount; buffering=${loadedMillis(Cause.STALL, nowNanos)}ms; " +
            "skips=$skipCount; loading after skips=${loadedMillis(Cause.SKIP, nowNanos)}ms"
    }

    private fun seek(cause: Cause, nowNanos: Long) {
        expected = cause
        // A seek during loading reports no new state: what follows is the seek's, not what came before.
        if (loading != null && loading != cause) {
            endLoading(nowNanos)
            startLoading(cause, nowNanos)
        }
    }

    private fun startLoading(cause: Cause, nowNanos: Long) {
        loading = cause
        loadingSince = nowNanos
        if (cause == Cause.STALL) rebufferCount++
    }

    private fun endLoading(nowNanos: Long) {
        loading?.let { loadedNanos[it.ordinal] += (nowNanos - loadingSince).coerceAtLeast(0L) }
        loading = null
    }

    private fun loadedMillis(cause: Cause, nowNanos: Long): Long {
        val running = if (loading == cause) (nowNanos - loadingSince).coerceAtLeast(0L) else 0L
        return (loadedNanos[cause.ordinal] + running) / 1_000_000L
    }
}
