package com.phairplay.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.phairplay.R
import com.phairplay.airplay.PlaybackInfo
import com.phairplay.airplay.RemoteSkip
import com.phairplay.airplay.SkipPreview

/**
 * PlaybackControlsView — the playback bar shown over a cast video (4.1): state, position, buffered
 * part, duration and the skip in progress.
 *
 * It is a readout. The TV remote is handled by [com.phairplay.airplay.RemoteTransport], so nothing
 * here takes D-pad focus. It reads the player's cached snapshot four times a second, and only while
 * it is on screen.
 */
internal class PlaybackControlsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    /** The cast video's current state, or null when there is none. */
    var infoProvider: () -> PlaybackInfo? = { null }

    private val handler = Handler(Looper.getMainLooper())
    private val panel: LinearLayout
    private val stateIcon: ImageView
    private val stateView: TextView
    private val skipView: TextView
    private val positionView: TextView
    private val durationView: TextView
    private val hintView: TextView
    private val timeline = TimelineView(context)
    private val noticeView: TextView

    private var skip: SkipPreview? = null
    private var skipShownAt = 0L
    private var hideAt = 0L

    private val refresh = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            if (skip?.committed == true && now - skipShownAt >= SKIP_LABEL_MS) skip = null
            val info = infoProvider()
            val busy = info != null && (info.buffering || skip?.committed == false)
            if (info == null || !busy && now >= hideAt) {
                hideControls()
                return
            }
            // Loading holds the bar; count the visible time from when the picture is back.
            if (busy) hideAt = maxOf(hideAt, now + VISIBLE_MS)
            bind(info)
            handler.postDelayed(this, REFRESH_MS)
        }
    }
    private val noticeTimeout = Runnable { hideNotice() }

    init {
        isFocusable = false
        descendantFocusability = FOCUS_BLOCK_DESCENDANTS

        stateIcon = ImageView(context).apply {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        stateView = text(18f, R.color.text_primary, bold = true)
        skipView = text(22f, R.color.accent_blue, bold = true).apply { gravity = Gravity.END }
        positionView = text(16f, R.color.text_primary)
        durationView = text(16f, R.color.text_primary)
        hintView = text(13f, R.color.text_secondary)

        val top = row().apply {
            addView(stateIcon, LinearLayout.LayoutParams(dp(26), dp(26)).apply {
                // The glyph has its own empty border; line the visible part up with the text below.
                marginStart = -dp(6)
                marginEnd = dp(8)
            })
            addView(stateView, wrap())
            addView(skipView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        val bar = row().apply {
            setPadding(0, dp(10), 0, dp(8))
            addView(positionView, wrap())
            addView(timeline, LinearLayout.LayoutParams(0, dp(20), 1f).apply {
                marginStart = dp(16)
                marginEnd = dp(16)
            })
            addView(durationView, wrap())
        }
        panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.playback_controls_background)
            // Side and bottom padding keep the text inside the TV safe area.
            setPadding(dp(48), dp(56), dp(48), dp(30))
            addView(top)
            addView(bar)
            addView(hintView)
            visibility = GONE
        }
        addView(panel, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        noticeView = text(16f, R.color.text_primary).apply {
            setBackgroundResource(R.drawable.playback_notice_background)
            setPadding(dp(20), dp(12), dp(20), dp(12))
            maxLines = 2
            visibility = GONE
        }
        addView(noticeView, LayoutParams(
            LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL,
        ).apply { topMargin = dp(36) })
    }

    /** Shows the bar, or keeps it up. [preview] is the skip being made with the remote, if any. */
    fun showControls(preview: SkipPreview? = null) {
        val info = infoProvider() ?: return hideControls()
        val now = SystemClock.uptimeMillis()
        skip = preview
        skipShownAt = now
        hideAt = now + if (info.paused) PAUSED_VISIBLE_MS else VISIBLE_MS
        panel.visibility = VISIBLE
        bind(info)
        handler.removeCallbacks(refresh)
        handler.postDelayed(refresh, REFRESH_MS)
    }

    /** Brings the bar up for a change that did not come from the remote; a skip in progress stays. */
    fun reveal() {
        val shownAt = skipShownAt
        showControls(skip)
        skipShownAt = shownAt
    }

    fun hideControls() {
        handler.removeCallbacks(refresh)
        skip = null
        panel.visibility = GONE
    }

    /** A TV-remote command that the casting device refused or never received. */
    fun showSenderControlFailed() {
        noticeView.setText(R.string.playback_sender_control_failed)
        noticeView.visibility = VISIBLE
        handler.removeCallbacks(noticeTimeout)
        handler.postDelayed(noticeTimeout, NOTICE_MS)
    }

    private fun hideNotice() {
        handler.removeCallbacks(noticeTimeout)
        noticeView.visibility = GONE
    }

    fun hideAll() {
        hideControls()
        hideNotice()
    }

    override fun onDetachedFromWindow() {
        hideAll()
        super.onDetachedFromWindow()
    }

    private fun bind(info: PlaybackInfo) {
        val preview = skip
        // Until the player has been told to seek, show where the skip is going, not where it is.
        val position = if (preview != null && !preview.committed) preview.targetSec else info.positionSec
        val known = info.durationSec > 0.0

        stateIcon.setImageResource(if (info.paused) R.drawable.ic_playback_pause else R.drawable.ic_playback_play)
        stateView.setText(
            when {
                info.paused -> R.string.playback_paused
                info.buffering || !info.readyToPlay -> R.string.playback_loading
                else -> R.string.playback_playing
            },
        )
        skipView.text = preview?.let {
            context.getString(
                R.string.playback_skip_to, RemoteSkip.signed(it.deltaSec), RemoteSkip.clock(it.targetSec),
            )
        }.orEmpty()
        positionView.text = RemoteSkip.clock(position)
        durationView.text = if (known) RemoteSkip.clock(info.durationSec) else ""
        timeline.visibility = if (known) VISIBLE else INVISIBLE
        if (known) {
            timeline.set(
                played = (position / info.durationSec).toFloat(),
                buffered = (info.bufferedPositionSec / info.durationSec).toFloat(),
            )
        }
        hintView.setText(
            if (info.readyToPlay && !info.seekable) R.string.playback_hint_no_seek else R.string.playback_hint,
        )
    }

    private fun row() = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun wrap() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
    )

    private fun text(sizeSp: Float, colorRes: Int, bold: Boolean = false) = TextView(context).apply {
        setTextColor(context.getColor(colorRes))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        maxLines = 1
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val REFRESH_MS = 250L
        const val VISIBLE_MS = 3_000L
        /** A paused picture is already still; do not also leave bright controls on it for long. */
        const val PAUSED_VISIBLE_MS = 10_000L
        const val SKIP_LABEL_MS = 1_200L
        const val NOTICE_MS = 4_000L
    }
}

/** The bar itself: track, downloaded part, played part and a marker. Fractions are 0..1. */
internal class TimelineView(context: Context) : View(context) {
    private var played = 0f
    private var buffered = 0f
    private val density = resources.displayMetrics.density
    private val trackPaint = paint(R.color.text_primary, alpha = 60)
    private val bufferedPaint = paint(R.color.text_primary, alpha = 120)
    private val playedPaint = paint(R.color.accent_blue, alpha = 255)

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun set(played: Float, buffered: Float) {
        val newPlayed = if (played.isFinite()) played.coerceIn(0f, 1f) else 0f
        val newBuffered = if (buffered.isFinite()) buffered.coerceIn(0f, 1f) else 0f
        if (newPlayed == this.played && newBuffered == this.buffered) return
        this.played = newPlayed
        this.buffered = newBuffered
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val radius = MARKER_RADIUS_DP * density
        val half = BAR_HALF_HEIGHT_DP * density
        val length = width - radius * 2
        if (length <= 0f) return
        val middle = height / 2f
        fun bar(fraction: Float, paint: Paint) =
            canvas.drawRoundRect(radius, middle - half, radius + length * fraction, middle + half, half, half, paint)
        bar(1f, trackPaint)
        bar(buffered, bufferedPaint)
        bar(played, playedPaint)
        canvas.drawCircle(radius + length * played, middle, radius, playedPaint)
    }

    private fun paint(colorRes: Int, alpha: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(colorRes)
        this.alpha = alpha
    }

    private companion object {
        const val MARKER_RADIUS_DP = 7f
        const val BAR_HALF_HEIGHT_DP = 2.5f
    }
}
