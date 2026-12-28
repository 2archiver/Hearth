package com.phairplay.airplay

import com.phairplay.util.Logger

/** A render target whose identity stays stable while its Android wrapper is recreated. */
internal interface UrlVideoSurface {
    val identity: Any
    val isValid: Boolean

    /** The platform surface when this target wraps one; null for test doubles. */
    val platformSurface: android.view.Surface? get() = null
}

/** A typed, sanitized player failure; backend messages may contain signed media URLs. */
internal data class UrlVideoBackendFailure(
    val stage: AirPlayPlaybackFailureStage,
    val detail: String,
)

/** Opaque labels used to attach safe player/network diagnostics to the owning RTSP session. */
internal data class UrlVideoTraceContext(
    val sessionId: String?,
    val connectionId: String?,
    val role: String = AirPlayConnectionRole.DIRECT_VIDEO_CONTROL.name,
)

internal class UrlVideoBackendSetupException(
    val stage: AirPlayPlaybackFailureStage,
    val safeDetail: String,
    cause: Throwable,
) : RuntimeException(safeDetail, cause)

private fun AirPlayPlaybackFailureStage.wireName(): String = name.lowercase().replace('_', '-')

/**
 * Narrow media-player boundary, so session lifecycle can be tested without a native player.
 *
 * [setOnFirstFrameListener] and [hasVideoTrack] exist because "the player is prepared and playing"
 * is not the same claim as "a frame reached the surface": the UI must not say *Playing video* while
 * the first frame has not been rendered yet, and a session whose media has no video track at all is
 * an audio-only session, not a stalled one.
 */
internal interface UrlVideoBackend {
    fun setOnPreparedListener(listener: (() -> Unit)?)
    fun setOnCompletionListener(listener: (() -> Unit)?)
    fun setOnErrorListener(listener: ((failure: UrlVideoBackendFailure) -> Boolean)?)
    fun setDataSource(url: String)
    /** Direct-media request properties; legacy/test backends may safely ignore them. */
    fun setDataSource(url: String, requestHeaders: Map<String, String>) = setDataSource(url)
    fun prepareAsync()
    fun setSurface(surface: UrlVideoSurface?)
    fun seekTo(positionMs: Int)

    /**
     * Seek for TV-remote skips: the backend may settle on a nearby keyframe, which starts sooner
     * than decoding up to the exact millisecond. Sender seeks keep using the exact [seekTo].
     */
    fun seekNear(positionMs: Int) = seekTo(positionMs)

    /** Moves to where the cast begins. Exact like [seekTo], but not a skip somebody made. */
    fun startAt(positionMs: Int) = seekTo(positionMs)
    fun start()
    fun pause()
    val isPlaying: Boolean
    val isBuffering: Boolean get() = false
    val bufferedPositionMs: Int get() = positionMs
    val isSeekable: Boolean get() = true
    val durationMs: Int
    val positionMs: Int
    fun release()

    /** Supplies redacted session labels before the backend opens any media request. */
    fun setTraceContext(context: UrlVideoTraceContext?) {}

    /** Called when the first decoded frame is actually rendered; never called for audio-only media. */
    fun setOnFirstFrameListener(listener: (() -> Unit)?) {}

    /** False once the player knows the media carries no video track (audio-only HLS, audio file). */
    val hasVideoTrack: Boolean get() = true

    /**
     * True/False once the player knows whether the media has its own audio track; null while it is
     * unknown (nothing is loaded yet, or the backend cannot report tracks).
     *
     * This is what decides *who owns the sound*: media with its own audio must not play at the same
     * time as the AirPlay audio stream, and media without it must not silence that stream.
     */
    val hasAudioTrack: Boolean? get() = null

    /**
     * Mutes or unmutes only this player's own output — never the system volume and never the AirPlay
     * audio stream. A video session starts muted so that the moment its audio would begin (which is
     * typically *before* the first video frame), it cannot overlap the AirPlay audio that still owns
     * the output; it is unmuted only when the handover decision says the media owns the audio.
     */
    fun setMuted(muted: Boolean) {}
}

internal fun interface UrlVideoBackendFactory {
    /**
     * @param source media access for a sender-mediated session; null for ordinary network URLs, which
     *   the player fetches itself
     */
    fun create(source: UrlVideoSessionSource?): UrlVideoBackend
}

/** All controller state and backend calls are confined to this dispatcher. */
internal interface UrlVideoScheduler {
    fun dispatch(action: () -> Unit)
    fun postDelayed(task: Runnable, delayMillis: Long)
    fun removeCallbacks(task: Runnable)
}

/**
 * Main-thread URL-video session state machine. It owns one backend at a time; RTSP callers only
 * enqueue controls and read the immutable volatile playback snapshot.
 */
internal class UrlVideoPlaybackController(
    private val surfaceProvider: () -> UrlVideoSurface?,
    private val backendFactory: UrlVideoBackendFactory,
    private val scheduler: UrlVideoScheduler,
    private val clockMillis: () -> Long,
    private val onEnded: () -> Unit,
    private val onStateChanged: (AirPlayPlaybackState, String?) -> Unit = { _, _ -> },
    /**
     * Called exactly once per playback generation, when the first frame has really been rendered.
     * This is the only honest trigger for "video owns the output now" (audio handover).
     */
    private val onFirstFrame: () -> Unit = {},
    /**
     * Called exactly once per playback generation, when it is known whether the media carries its own
     * audio: true means the media now owns the sound (the AirPlay audio stream must be suspended),
     * false means the AirPlay audio stream keeps it (the player's own output stays muted).
     *
     * Never called for a stale generation; never called twice for one generation.
     */
    private val onAudioOwnership: (mediaOwnsAudio: Boolean) -> Unit = {},
    /**
     * Media access for a sender-mediated session (the FCUP bridge). Null for a direct URL, where the
     * player fetches the media itself.
     */
    private val sessionSource: UrlVideoSessionSource? = null,
    private val traceContext: UrlVideoTraceContext? = null,
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MS,
    private val tickMillis: Long = DEFAULT_TICK_MS,
) {
    private var backend: UrlVideoBackend? = null
    private var prepared = false
    private var started = false
    /** Set by the backend's first-frame callback; the only evidence that video really rendered. */
    private var firstFrameRendered = false

    /** When the first frame arrived; the media-audio decision is given a bounded grace from here. */
    private var firstFrameAtMillis: Long? = null

    /** When the player became ready; the decision clock for audio-only media (no frame ever comes). */
    private var preparedAtMillis: Long? = null

    /** The audio-ownership decision for the current generation; null until it is decided. */
    private var mediaOwnsAudio: Boolean? = null
    private var desiredRate = 1f
    private var pendingSeekMs: Int? = null
    private var startPosition = 0.0
    private var startInSeconds = false
    private var attachedSurface: UrlVideoSurface? = null
    private var deadlineMillis = 0L
    private var playbackStartMillis = 0L
    private var bufferingStartedAtMillis: Long? = null
    private var lastReportedState: AirPlayPlaybackState? = null

    @Volatile
    private var playbackSnapshot: PlaybackInfo? = null

    private val skipLog = SkipLog { trace(it) }
    private val finishSkipGroup = Runnable { skipLog.finishGroup() }

    private val tick = object : Runnable {
        override fun run() {
            val current = backend ?: return
            runCatching {
                val surface = surfaceProvider()?.takeIf { it.isValid }
                if (surface?.identity !== attachedSurface?.identity) {
                    current.setSurface(surface)
                    attachedSurface = surface
                }

                val audioOnly = !current.hasVideoTrack
                if (prepared) {
                    if (current.isBuffering && desiredRate > 0f && (firstFrameRendered || audioOnly)) {
                        val since = bufferingStartedAtMillis ?: clockMillis().also { bufferingStartedAtMillis = it }
                        if (clockMillis() - since >= 30_000L) {
                            fail(current, "buffering timeout")
                            return@runCatching
                        }
                    } else bufferingStartedAtMillis = null
                    if ((audioOnly || surface != null) && desiredRate > 0f) {
                        if (!current.isPlaying) current.start()
                        if (!started) trace("URL video: playback started at ${elapsedPlaybackMillis()}ms")
                        started = true
                    } else if (current.isPlaying) {
                        current.pause()
                    }
                    if (firstFrameRendered || audioOnly) decideAudioOwnership(current)
                    reportState(
                        when {
                            desiredRate <= 0f -> AirPlayPlaybackState.PAUSED
                            !audioOnly && surface == null -> AirPlayPlaybackState.LOADING
                            current.isBuffering -> AirPlayPlaybackState.LOADING
                            audioOnly -> AirPlayPlaybackState.AUDIO_ONLY
                            firstFrameRendered -> AirPlayPlaybackState.PLAYING
                            // Started, but nothing has been drawn yet: still loading, and the
                            // deadline below turns "never draws" into a stated failure.
                            else -> AirPlayPlaybackState.LOADING
                        }
                    )
                    publishSnapshot(current)
                }

                val neverPrepared = !prepared
                // Video still needs a surface. Confirmed audio-only media has no render deadline.
                val neverStarted = !started && !audioOnly && surface == null
                val neverRendered = started && surface != null && current.hasVideoTrack &&
                    !firstFrameRendered && desiredRate > 0f
                if ((neverPrepared || neverStarted || neverRendered) && clockMillis() >= deadlineMillis) {
                    fail(
                        current,
                        if (neverRendered) "first frame timeout" else "prepare/surface timeout",
                    )
                }
            }.onFailure { fail(current, "playback state", it) }

            if (backend === current) scheduler.postDelayed(this, tickMillis)
        }
    }

    fun play(
        url: String,
        position: Double,
        seconds: Boolean = false,
        requestHeaders: Map<String, String> = emptyMap(),
    ) = onMain {
        releaseMain()
        startPosition = when {
            !position.isFinite() || position < 0.0 -> 0.0
            seconds -> position
            else -> position.coerceIn(0.0, 1.0)
        }
        startInSeconds = seconds
        desiredRate = 1f
        firstFrameRendered = false
        firstFrameAtMillis = null
        preparedAtMillis = null
        mediaOwnsAudio = null
        playbackStartMillis = clockMillis()
        bufferingStartedAtMillis = null
        deadlineMillis = playbackStartMillis + timeoutMillis
        playbackSnapshot = PlaybackInfo(0.0, 0.0, 0.0, readyToPlay = false)
        reportState(AirPlayPlaybackState.LOADING)

        try {
            val player = backendFactory.create(sessionSource)
            backend = player
            runCatching { player.setTraceContext(traceContext) }
                .onFailure { Logger.w("URL video: backend rejected diagnostic context") }
            trace("URL video: player backend created")
            // Start muted: the player can begin rendering audio before its first video frame, and
            // until the handover decision the AirPlay audio stream (the sound the user already has)
            // must not be doubled. See [decideAudioOwnership].
            runCatching { player.setMuted(true) }
                .onFailure { Logger.w("URL video: could not mute the player before start") }
            player.setOnPreparedListener {
                onMain {
                    if (backend === player) onPrepared(player)
                }
            }
            player.setOnCompletionListener {
                onMain {
                    if (backend === player) finish()
                }
            }
            player.setOnErrorListener { failure ->
                onMain {
                    if (backend === player) fail(player, failure)
                }
                true
            }
            player.setOnFirstFrameListener {
                onMain {
                    if (backend === player && !firstFrameRendered) {
                        firstFrameRendered = true
                        firstFrameAtMillis = clockMillis()
                        trace("URL video: first frame rendered after ${elapsedPlaybackMillis()}ms", AirPlayTrace.Kind.LIFECYCLE)
                        runCatching { onFirstFrame() }
                            .onFailure { Logger.e("URL video first-frame callback failed") }
                        reportState(AirPlayPlaybackState.PLAYING)
                    }
                }
            }
            player.setDataSource(url, requestHeaders.toMap())
            player.prepareAsync()
            scheduler.postDelayed(tick, 0)
        } catch (error: Throwable) {
            val current = backend
            if (current == null) {
                val setupFailure = error as? UrlVideoBackendSetupException
                val stage = setupFailure?.stage ?: AirPlayPlaybackFailureStage.PLAYER_SETUP
                val detail = setupFailure?.safeDetail ?: "video player could not be started"
                val wireReason = "${stage.wireName()}:${detail.take(120)}"
                logFailure(stage.wireName(), error)
                trace("URL video failed at ${stage.wireName()} (${elapsedPlaybackMillis()}ms)", AirPlayTrace.Kind.FAILURE)
                reportState(AirPlayPlaybackState.FAILED, wireReason)
                finish(failed = true)
            } else {
                fail(current, "setup", error)
            }
        }
    }

    fun setRate(rate: Float) = onMain {
        if (!rate.isFinite()) return@onMain
        desiredRate = rate
        val current = backend
        if (rate <= 0f && prepared) {
            if (current?.isPlaying == true) current.pause()
            reportState(AirPlayPlaybackState.PAUSED)
        } else if (!prepared) {
            reportState(AirPlayPlaybackState.LOADING)
        }
        // Act now instead of at the next poll: the sender and the TV overlay both read this state.
        if (current != null && prepared) {
            publishSnapshot(current)
            runTickNow()
        }
    }

    /** OK/play-pause on the TV remote. Follows what was asked for, so it also works mid-buffering. */
    fun togglePause() = onMain { setRate(if (desiredRate <= 0f) 1f else 0f) }

    /**
     * Seek asked for on the TV remote. Unlike [scrub] it never reaches the end of the media, because
     * the end finishes the whole cast, and it may settle on a nearby keyframe.
     */
    fun seekFromRemote(positionSec: Double) = onMain {
        val current = backend ?: return@onMain
        if (!prepared || !current.isSeekable || !positionSec.isFinite()) return@onMain
        val durationSec = current.durationMs.coerceAtLeast(0) / 1000.0
        val targetMs = (RemoteSkip.clamp(positionSec, durationSec) * 1000.0).toInt()
        seekPrepared(current, targetMs, SkipSource.REMOTE)
    }

    fun scrub(positionSec: Double) = onMain {
        if (!positionSec.isFinite() || positionSec < 0.0) return@onMain
        val targetMs = (positionSec * 1000.0)
            .coerceIn(0.0, Int.MAX_VALUE.toDouble())
            .toInt()
        val current = backend ?: return@onMain
        if (!prepared) {
            pendingSeekMs = targetMs
        } else {
            seekPrepared(current, targetMs, SkipSource.SENDER)
        }
    }

    private fun seekPrepared(current: UrlVideoBackend, targetMs: Int, source: SkipSource) {
        runCatching {
            skipLog.onSkip(source, fromMs = current.positionMs, toMs = targetMs)
            scheduler.removeCallbacks(finishSkipGroup)
            scheduler.postDelayed(finishSkipGroup, SkipLog.GROUP_IDLE_MS)
            when (source) {
                SkipSource.REMOTE -> current.seekNear(targetMs)
                SkipSource.SENDER -> current.seekTo(targetMs)
            }
            // Each seek starts its own buffering wait; a run of skips is not one long stall.
            bufferingStartedAtMillis = null
            publishSnapshot(current)
        }.onFailure { fail(current, "seek", it) }
    }

    private fun publishSnapshot(current: UrlVideoBackend) {
        playbackSnapshot = PlaybackInfo(
            durationSec = current.durationMs.coerceAtLeast(0) / 1000.0,
            positionSec = current.positionMs.coerceAtLeast(0) / 1000.0,
            rate = if (current.isPlaying) 1.0 else 0.0,
            readyToPlay = !current.hasVideoTrack || attachedSurface != null,
            buffering = current.isBuffering,
            bufferedPositionSec = current.bufferedPositionMs.coerceAtLeast(0) / 1000.0,
            seekable = current.isSeekable,
            paused = desiredRate <= 0f,
        )
    }

    private fun runTickNow() {
        scheduler.removeCallbacks(tick)
        scheduler.postDelayed(tick, 0)
    }

    fun info(): PlaybackInfo? = playbackSnapshot

    fun attachSurface() = onMain {
        scheduler.removeCallbacks(tick)
        if (backend != null) scheduler.postDelayed(tick, 0)
    }

    fun release() = onMain { releaseMain() }

    private fun onPrepared(player: UrlVideoBackend) {
        prepared = true
        preparedAtMillis = clockMillis()
        trace(
            "URL video: player prepared after ${elapsedPlaybackMillis()}ms" +
                if (firstFrameRendered) "; first frame already rendered" else "; waiting for a valid surface and first rendered frame",
            AirPlayTrace.Kind.LIFECYCLE,
        )
        // Media3 may deliver the first-frame callback before STATE_READY. Do not regress a
        // confirmed playing timeline to loading just because preparation was reported later.
        if (!firstFrameRendered) reportState(AirPlayPlaybackState.LOADING)
        runCatching {
            val initialMs = if (startInSeconds) {
                (startPosition * 1000.0).coerceAtMost(Int.MAX_VALUE.toDouble())
            } else {
                startPosition * player.durationMs.coerceAtLeast(0)
            }
            val seekMs = pendingSeekMs ?: initialMs.toInt()
            if (seekMs > 0) player.startAt(seekMs)
            pendingSeekMs = null
        }.onFailure { fail(player, "initial seek", it) }
    }

    /**
     * Decides, once per generation, whether the media or the AirPlay audio stream owns the sound.
     *
     * The three answers are all evidence-based:
     *  - media reports an audio track → take over: unmute the player, tell the receiver to suspend
     *    the AirPlay audio output (one timeline owner, no echo);
     *  - media reports no audio track (or is audio-only with none) → the AirPlay audio stream keeps
     *    the output; the player stays muted, which is inaudible because it has nothing to play;
     *  - the backend cannot tell within [AUDIO_DECISION_GRACE_MS] → keep the AirPlay audio and leave
     *    the player muted. That is stated in the trace rather than guessed: a guessed takeover that
     *    silenced an audio-only stream would be worse than an extra muted track.
     */
    private fun decideAudioOwnership(current: UrlVideoBackend) {
        if (mediaOwnsAudio != null) return
        if (backend !== current) return
        when (current.hasAudioTrack) {
            true -> {
                mediaOwnsAudio = true
                runCatching { current.setMuted(false) }
                    .onFailure { Logger.w("URL video: could not unmute the player after takeover") }
                trace("URL video: media carries audio — the player owns the soundtrack", AirPlayTrace.Kind.LIFECYCLE)
                notifyAudioOwnership(true)
            }
            false -> {
                mediaOwnsAudio = false
                trace(
                    "URL video: media has no audio track — the AirPlay audio stream keeps the sound",
                    AirPlayTrace.Kind.LIFECYCLE,
                )
                notifyAudioOwnership(false)
            }
            null -> {
                // Audio-only media never renders a first frame, so its decision clock starts when
                // the player became ready instead.
                val decidedFrom = firstFrameAtMillis ?: preparedAtMillis ?: return
                if (clockMillis() - decidedFrom < AUDIO_DECISION_GRACE_MS) return
                mediaOwnsAudio = false
                trace(
                    "URL video: could not tell whether the media carries audio within " +
                        "${AUDIO_DECISION_GRACE_MS / 1000}s — keeping the AirPlay audio stream and " +
                        "the player muted",
                    AirPlayTrace.Kind.LIFECYCLE,
                )
                notifyAudioOwnership(false)
            }
        }
    }

    private fun notifyAudioOwnership(owns: Boolean) {
        runCatching { onAudioOwnership(owns) }
            .onFailure { Logger.e("URL video audio-ownership callback failed (${it.javaClass.simpleName})") }
    }

    private fun fail(player: UrlVideoBackend, failure: UrlVideoBackendFailure) {
        if (backend !== player) return
        val stage = failure.stage.wireName()
        logFailure(stage)
        val sourceReason = runCatching { sessionSource?.failureReason() }.getOrNull()
        trace(
            "URL video failed at $stage after ${elapsedPlaybackMillis()}ms: ${failure.detail}" +
                (sourceReason?.let { " ($it)" } ?: ""),
            AirPlayTrace.Kind.FAILURE,
        )
        val wireReason = if (failure.stage == AirPlayPlaybackFailureStage.PLAYBACK) {
            "media playback error"
        } else {
            "$stage:${failure.detail}"
        }
        reportState(AirPlayPlaybackState.FAILED, wireReason)
        finish(failed = true)
    }

    private fun fail(player: UrlVideoBackend, reason: String, error: Throwable? = null) {
        if (backend !== player) return
        logFailure(reason, error)
        // The bridge knows *why* the sender could not serve media (no reverse channel, protected
        // stream, a playlist the sender refused). That reason is URL-free and belongs in the trace:
        // otherwise a failed sender-mediated session and a dead network look identical.
        val sourceReason = runCatching { sessionSource?.failureReason() }.getOrNull()
        trace(
            "URL video failed at $reason after ${elapsedPlaybackMillis()}ms" +
                (sourceReason?.let { " ($it)" } ?: ""),
            AirPlayTrace.Kind.FAILURE,
        )
        reportState(AirPlayPlaybackState.FAILED, safeFailure(reason))
        finish(failed = true)
    }

    private fun safeFailure(reason: String): String = when (reason) {
        "prepare/surface timeout" ->
            "player-preparation:player did not become ready or acquire a valid surface"
        "first frame timeout" ->
            "first-frame:player was prepared, but no video frame reached the display"
        "buffering timeout" -> "network:media remained stalled for 30 seconds"
        "setup" -> "player-setup:video player could not be started"
        "playback state" -> "playback:media playback failed"
        "seek", "initial seek" -> "seek:seek failed"
        else -> "playback:media playback failed"
    }

    private fun reportState(state: AirPlayPlaybackState, failureReason: String? = null) {
        if (lastReportedState == state && failureReason == null) return
        lastReportedState = state
        runCatching { onStateChanged(state, failureReason) }
            .onFailure { Logger.e("AirPlay URL video state callback failed (${it.javaClass.simpleName})") }
    }

    private fun logFailure(reason: String, error: Throwable? = null) {
        // MediaPlayer exceptions can include the data-source string. Keep the stack frames and type,
        // but omit its message/cause so signed URLs and query tokens cannot leak into logs.
        val safeThrowable = error?.let { source ->
            RuntimeException(source.javaClass.name).apply { stackTrace = source.stackTrace }
        }
        val type = error?.let { " (${it.javaClass.simpleName})" }.orEmpty()
        Logger.e("AirPlay URL video: $reason$type", safeThrowable)
    }

    private fun finish(failed: Boolean = false) {
        if (!failed) reportState(AirPlayPlaybackState.DISCONNECTED)
        releaseMain()
        runCatching { onEnded() }
            .onFailure { Logger.e("AirPlay URL video end callback failed (${it.javaClass.simpleName})") }
    }

    private fun releaseMain() {
        scheduler.removeCallbacks(tick)
        scheduler.removeCallbacks(finishSkipGroup)
        skipLog.finishGroup()
        val old = backend
        backend = null // Invalidate callback closures before touching native resources.
        prepared = false
        started = false
        firstFrameRendered = false
        firstFrameAtMillis = null
        preparedAtMillis = null
        mediaOwnsAudio = null
        desiredRate = 1f
        pendingSeekMs = null
        attachedSurface = null
        playbackSnapshot = null
        lastReportedState = null
        if (old != null) {
            runCatching { old.setOnPreparedListener(null) }
            runCatching { old.setOnCompletionListener(null) }
            runCatching { old.setOnErrorListener(null) }
            runCatching { old.setOnFirstFrameListener(null) }
            runCatching { old.release() }
        }
    }

    private fun elapsedPlaybackMillis(): Long = (clockMillis() - playbackStartMillis).coerceAtLeast(0L)

    private fun trace(
        message: String,
        kind: AirPlayTrace.Kind = AirPlayTrace.Kind.INFO,
    ) = AirPlayTrace.record(
        message = message,
        sessionId = traceContext?.sessionId,
        connectionId = traceContext?.connectionId,
        role = traceContext?.role,
        kind = kind,
        severity = if (kind == AirPlayTrace.Kind.FAILURE) com.phairplay.diagnostics.Severity.ERROR else null,
    )

    private fun onMain(action: () -> Unit) = scheduler.dispatch(action)

    companion object {
        const val DEFAULT_TIMEOUT_MS = 30_000L
        const val DEFAULT_TICK_MS = 250L

        /**
         * How long "does the media carry audio?" may stay unknown after the first frame before the
         * AirPlay audio stream is kept (and the player left muted).
         */
        const val AUDIO_DECISION_GRACE_MS = 5_000L
    }
}
