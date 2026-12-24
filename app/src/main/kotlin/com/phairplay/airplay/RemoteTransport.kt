package com.phairplay.airplay

/** What the TV remote can act on; implemented by the Activity on top of the bound service. */
internal interface RemoteTransportTarget {
    /** The cast video playing in this TV's own player, or null (mirroring, audio, photos). */
    fun videoInfo(): PlaybackInfo?

    /** Pauses or resumes the cast video; null toggles. */
    fun setVideoPaused(paused: Boolean?)
    fun seekVideo(positionSec: Double)

    /** Sends a [DacpClient] command to the iPhone, iPad or Mac that is casting. */
    fun sendToSender(command: String)

    /** Shows the on-screen playback bar; [skip] is the skip being made, if any. */
    fun showControls(skip: SkipPreview?)
}

/** [committed] turns true once the player has been told to seek to [targetSec]. */
internal data class SkipPreview(val targetSec: Double, val deltaSec: Double, val committed: Boolean)

/**
 * Turns TV-remote keys into playback actions while something is cast (4.1).
 *
 * WHY TWO ROUTES: a cast video (Safari, YouTube, Rumble, mirror-to-video handoff) plays in this TV's
 * own player, so the remote controls that player directly. Mirroring and audio casts play on the
 * sender, so the remote can only ask the sender, and the sender's app decides what it supports.
 *
 * SKIPPING A CAST VIDEO: a tap moves ten seconds. Holding moves a target along the bar in growing
 * steps while the video keeps playing, and the player seeks once on release. Seeking on every step
 * would make the TV start and drop a download for each one, which is what made skipping feel slow.
 *
 * All calls and callbacks stay on one thread (the main thread in the app).
 */
internal class RemoteTransport(
    private val target: RemoteTransportTarget,
    private val scheduler: UrlVideoScheduler,
    private val clockMillis: () -> Long,
) {
    /** One run of skips: from the first press until [BURST_IDLE_MS] after the last seek. */
    private class Skip(val originSec: Double, var targetSec: Double) {
        var committed = false
    }

    private var skip: Skip? = null
    private var skipKey: Int? = null
    private var skipKeyDownAt = 0L
    private var lastStepAt = 0L
    private var lastCommitAt: Long? = null

    /** A sender-side fast-forward or rewind waiting for key-up, and whether it has started. */
    private var senderKey: Int? = null
    private var senderHolding = false

    private val commitTask = Runnable { commit() }

    /** Returns true when the key belongs to playback and must not reach the views behind it. */
    fun onKey(keyCode: Int, isDown: Boolean, repeatCount: Int): Boolean {
        val command = AirPlayRemoteKeys.command(keyCode)
        if (!isDown && senderKey == keyCode) {
            finishSenderKey(command)
            return true
        }
        val video = target.videoInfo()
        if (video == null) {
            dropSkip()
            return command != null && onSenderKey(keyCode, command, isDown, repeatCount)
        }
        if (command == null) {
            if (!AirPlayRemoteKeys.showsControls(keyCode)) return false
            if (isDown && repeatCount == 0) target.showControls(preview()?.takeUnless { it.committed })
            return true
        }
        val direction = AirPlayRemoteKeys.direction(command)
        when {
            direction != 0 && isDown -> onSkipDown(keyCode, direction, repeatCount, video)
            direction != 0 -> onSkipUp(keyCode)
            isDown && repeatCount == 0 -> {
                commit()
                target.setVideoPaused(
                    when (command) {
                        DacpClient.CMD_PLAY -> false
                        DacpClient.CMD_PAUSE -> true
                        else -> null
                    },
                )
                target.showControls(null)
            }
        }
        return true
    }

    /** Leaves nothing half-done when the Activity stops receiving keys. */
    fun cancel() {
        dropSkip()
        if (senderHolding) target.sendToSender(DacpClient.CMD_PLAY_RESUME)
        senderKey = null
        senderHolding = false
    }

    // ─── Cast video: this TV's own player ────────────────────────────────────

    private fun onSkipDown(keyCode: Int, direction: Int, repeatCount: Int, video: PlaybackInfo) {
        if (!video.readyToPlay || !video.seekable) {
            if (repeatCount == 0) target.showControls(null)
            return
        }
        val now = clockMillis()
        val step = if (repeatCount == 0 || skipKey != keyCode) {
            skipKey = keyCode
            skipKeyDownAt = now
            RemoteSkip.TAP_SECONDS
        } else {
            if (now - lastStepAt < RemoteSkip.HOLD_STEP_INTERVAL_MS) {
                scheduleCommit(KEY_UP_TIMEOUT_MS)
                return
            }
            RemoteSkip.holdStepSeconds(now - skipKeyDownAt, video.durationSec)
        }
        lastStepAt = now
        val current = currentSkip(now, video)
        current.targetSec = RemoteSkip.clamp(current.targetSec + direction * step, video.durationSec)
        current.committed = false
        target.showControls(preview())
        // Normally key-up commits. The timeout covers a remote that never reports key-up.
        scheduleCommit(KEY_UP_TIMEOUT_MS)
    }

    private fun currentSkip(now: Long, video: PlaybackInfo): Skip {
        val existing = skip
        val committedAt = lastCommitAt
        if (existing != null &&
            (!existing.committed || committedAt != null && now - committedAt < BURST_IDLE_MS)
        ) {
            // After a seek the video has moved on a little; continue from where it really is.
            if (existing.committed) existing.targetSec = video.positionSec
            return existing
        }
        return Skip(video.positionSec, video.positionSec).also { skip = it }
    }

    private fun onSkipUp(keyCode: Int) {
        if (skipKey != keyCode) return
        skipKey = null
        if (skip?.committed != false) return
        // The first tap seeks at once. Quick taps after it are gathered into one seek.
        val sinceCommit = lastCommitAt?.let { clockMillis() - it }
        scheduleCommit(if (sinceCommit != null && sinceCommit < BURST_IDLE_MS) TAP_GATHER_MS else 0L)
    }

    private fun scheduleCommit(delayMillis: Long) {
        scheduler.removeCallbacks(commitTask)
        if (delayMillis <= 0L) commit() else scheduler.postDelayed(commitTask, delayMillis)
    }

    private fun commit() {
        scheduler.removeCallbacks(commitTask)
        val current = skip?.takeUnless { it.committed } ?: return
        if (target.videoInfo() == null) return dropSkip()
        current.committed = true
        lastCommitAt = clockMillis()
        target.seekVideo(current.targetSec)
        target.showControls(preview())
    }

    private fun preview(): SkipPreview? = skip?.let {
        SkipPreview(it.targetSec, it.targetSec - it.originSec, it.committed)
    }

    private fun dropSkip() {
        scheduler.removeCallbacks(commitTask)
        skip = null
        skipKey = null
        lastCommitAt = null
    }

    // ─── Mirroring and audio: ask the sender ─────────────────────────────────

    private fun onSenderKey(keyCode: Int, command: String, isDown: Boolean, repeatCount: Int): Boolean {
        if (!isDown) return true
        if (!AirPlayRemoteKeys.canHold(keyCode)) {
            // One command per press, including on remotes that repeat key-down.
            if (repeatCount == 0) target.sendToSender(command)
            return true
        }
        if (repeatCount == 0 || senderKey != keyCode) {
            if (senderHolding) target.sendToSender(DacpClient.CMD_PLAY_RESUME)
            senderKey = keyCode
            senderHolding = false
        }
        // Left/right decide on key-up between a tap (track change) and a hold (move through it).
        // Dedicated fast-forward and rewind keys have only the second meaning, so they start now.
        val startsNow = repeatCount > 0 || command == DacpClient.CMD_FF || command == DacpClient.CMD_REW
        if (!senderHolding && startsNow) {
            senderHolding = true
            target.sendToSender(
                if (AirPlayRemoteKeys.direction(command) > 0) DacpClient.CMD_FF else DacpClient.CMD_REW,
            )
        }
        return true
    }

    private fun finishSenderKey(command: String?) {
        val holding = senderHolding
        senderKey = null
        senderHolding = false
        if (holding) target.sendToSender(DacpClient.CMD_PLAY_RESUME)
        // A cast video may have taken over between key-down and key-up; it is not a track change.
        else if (command != null && target.videoInfo() == null) target.sendToSender(command)
    }

    internal companion object {
        const val TAP_GATHER_MS = 300L
        const val BURST_IDLE_MS = 1_200L

        /** Longer than Android's delay before the first key repeat (500 ms at most by default). */
        const val KEY_UP_TIMEOUT_MS = 1_000L
    }
}
