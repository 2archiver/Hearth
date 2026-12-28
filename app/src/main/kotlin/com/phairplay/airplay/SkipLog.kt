package com.phairplay.airplay

/** Who asked for a skip, in the words the activity log uses. */
internal enum class SkipSource(val label: String) {
    REMOTE("TV remote"),
    SENDER("sender"),
}

/**
 * Writes the skips made during one cast video to the activity log.
 *
 * WHY GROUPS: scrubbing on the sender can seek many times a second, and the activity log keeps only
 * 300 entries. The first skip is logged at once, so it stands before the loading it causes. Skips
 * that follow within [GROUP_IDLE_MS] of each other are counted and end in one closing line, so a
 * group never takes more than two lines however long it lasts.
 *
 * The caller owns the timing: it calls [finishGroup] once no skip has followed for [GROUP_IDLE_MS],
 * or when the video ends.
 */
internal class SkipLog(private val record: (String) -> Unit) {
    private var originSec = 0L
    private var targetSec = 0L
    private var skips = 0

    fun onSkip(source: SkipSource, fromMs: Int, toMs: Int) {
        targetSec = Math.round(toMs / 1_000.0)
        if (skips++ > 0) return
        originSec = Math.round(fromMs / 1_000.0)
        record("Skip from the ${source.label}: ${time(originSec)} to ${time(targetSec)} (${change()})")
    }

    fun finishGroup() {
        val more = skips - 1
        skips = 0
        if (more <= 0) return
        val noun = if (more == 1) "skip" else "skips"
        record("$more more $noun right after: now at ${time(targetSec)} (${change()} in all)")
    }

    private fun change(): String {
        val delta = targetSec - originSec
        return (if (delta < 0) "-" else "+") + time(Math.abs(delta))
    }

    companion object {
        const val GROUP_IDLE_MS = 2_000L

        /**
         * `45s`, `12m05s` or `1h02m03s`. Not `1:02:03`: the log's privacy filter takes digits between
         * two colons for a network address and would blank the position.
         */
        private fun time(totalSec: Long): String {
            val hours = totalSec / 3_600
            val minutes = totalSec / 60 % 60
            val seconds = totalSec % 60
            fun two(value: Long) = value.toString().padStart(2, '0')
            return when {
                hours > 0 -> "${hours}h${two(minutes)}m${two(seconds)}s"
                minutes > 0 -> "${minutes}m${two(seconds)}s"
                else -> "${seconds}s"
            }
        }
    }
}
