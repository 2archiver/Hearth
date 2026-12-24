package com.phairplay.airplay

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteTransportTest {
    private val right = KeyEvent.KEYCODE_DPAD_RIGHT
    private val left = KeyEvent.KEYCODE_DPAD_LEFT
    private val ok = KeyEvent.KEYCODE_DPAD_CENTER

    // ─── Cast video ──────────────────────────────────────────────────────────

    @Test fun `ok toggles a cast video once per press and never reaches the sender`() {
        val rig = Rig(video(100.0))
        assertTrue(rig.remote.onKey(ok, true, 0))
        assertTrue(rig.remote.onKey(ok, true, 1))
        assertTrue(rig.remote.onKey(ok, false, 0))
        rig.remote.onKey(KeyEvent.KEYCODE_MEDIA_PAUSE, true, 0)
        rig.remote.onKey(KeyEvent.KEYCODE_MEDIA_PLAY, true, 0)
        assertEquals(listOf<Boolean?>(null, true, false), rig.pauses)
        assertEquals(emptyList<String>(), rig.sent)
    }

    @Test fun `a tap skips ten seconds as soon as the key is released`() {
        val rig = Rig(video(100.0))
        rig.remote.onKey(right, true, 0)
        assertEquals("Only previewed while the key is down", emptyList<Double>(), rig.seeks)
        assertEquals(SkipPreview(110.0, 10.0, committed = false), rig.shown.last())
        rig.remote.onKey(right, false, 0)
        assertEquals(listOf(110.0), rig.seeks)
        assertEquals(SkipPreview(110.0, 10.0, committed = true), rig.shown.last())
    }

    @Test fun `quick taps add up instead of being lost and are gathered into one seek`() {
        val rig = Rig(video(100.0))
        rig.tap(right)
        repeat(3) { rig.advance(150); rig.tap(right) }
        assertEquals(listOf(110.0), rig.seeks)
        rig.advance(RemoteTransport.TAP_GATHER_MS)
        assertEquals(listOf(110.0, 140.0), rig.seeks)
        assertEquals(40.0, rig.shown.last()!!.deltaSec, 0.0)
    }

    @Test fun `holding moves the target in growing steps and seeks once on release`() {
        val rig = Rig(video(100.0, duration = 7_200.0))
        rig.remote.onKey(right, true, 0)
        val targets = mutableListOf(rig.shown.last()!!.targetSec)
        rig.advance(400)
        for (repeat in 1..160) {
            rig.remote.onKey(right, true, repeat)
            targets += rig.shown.last()!!.targetSec
            rig.advance(50)
        }
        assertEquals(emptyList<Double>(), rig.seeks)
        val steps = targets.zipWithNext { a, b -> b - a }.filter { it > 0 }
        assertEquals("Steps never shrink during a hold", steps.sorted(), steps)
        assertEquals(10.0, steps.first(), 0.0)
        assertEquals(120.0, steps.last(), 0.0)
        assertTrue("Eight seconds must cross well over ten minutes", targets.last() > 1_000.0)
        rig.remote.onKey(right, false, 0)
        assertEquals(listOf(targets.last()), rig.seeks)
    }

    @Test fun `hold speed does not depend on how fast the remote repeats`() {
        fun distance(repeatMs: Long): Double {
            val rig = Rig(video(0.0, duration = 7_200.0))
            rig.remote.onKey(right, true, 0)
            for (n in 1..(4_000 / repeatMs).toInt()) {
                rig.advance(repeatMs)
                rig.remote.onKey(right, true, n)
            }
            return rig.shown.last()!!.targetSec
        }
        assertEquals(distance(25), distance(50), 60.0)
    }

    @Test fun `skips stay inside the video`() {
        val rig = Rig(video(4.0, duration = 60.0))
        rig.tap(left)
        assertEquals(0.0, rig.seeks.last(), 0.0)
        rig.advance(5_000)
        rig.info = video(55.0, duration = 60.0)
        rig.tap(right)
        assertEquals(60.0 - RemoteSkip.END_MARGIN_SECONDS, rig.seeks.last(), 0.0)
    }

    @Test fun `a remote that never reports key-up still seeks`() {
        val rig = Rig(video(100.0))
        rig.remote.onKey(right, true, 0)
        rig.advance(RemoteTransport.KEY_UP_TIMEOUT_MS)
        assertEquals(listOf(110.0), rig.seeks)
        rig.remote.onKey(right, false, 0)
        rig.advance(5_000)
        assertEquals("A late key-up does not seek again", 1, rig.seeks.size)
    }

    @Test fun `pressing ok during a gathered skip seeks first and then pauses`() {
        val rig = Rig(video(100.0))
        rig.tap(right)
        rig.tap(right)
        rig.remote.onKey(ok, true, 0)
        assertEquals(listOf(110.0, 120.0), rig.seeks)
        assertEquals(1, rig.pauses.size)
        rig.advance(5_000)
        assertEquals(2, rig.seeks.size)
    }

    @Test fun `media that cannot seek is left alone`() {
        val rig = Rig(video(100.0).copy(seekable = false))
        rig.tap(right)
        rig.advance(5_000)
        assertEquals(emptyList<Double>(), rig.seeks)
        assertEquals(emptyList<String>(), rig.sent)
        assertNull(rig.shown.last())
    }

    @Test fun `up and down only show the bar and only for a cast video`() {
        val rig = Rig(video(100.0))
        assertTrue(rig.remote.onKey(KeyEvent.KEYCODE_DPAD_UP, true, 0))
        assertEquals(1, rig.shown.size)
        rig.info = null
        assertFalse(rig.remote.onKey(KeyEvent.KEYCODE_DPAD_UP, true, 0))
        assertFalse(rig.remote.onKey(KeyEvent.KEYCODE_BACK, true, 0))
    }

    @Test fun `a skip is dropped when the cast ends before it was made`() {
        val rig = Rig(video(100.0))
        rig.remote.onKey(right, true, 0)
        rig.info = null
        rig.remote.onKey(right, false, 0)
        rig.advance(5_000)
        assertEquals(emptyList<Double>(), rig.seeks)
        assertEquals("The key-up is not a track change", emptyList<String>(), rig.sent)
    }

    // ─── Mirroring and audio ─────────────────────────────────────────────────

    @Test fun `a tap asks the sender for the next or previous track`() {
        val rig = Rig(null)
        rig.tap(right)
        rig.tap(left)
        rig.tap(ok)
        assertEquals(listOf("nextitem", "previtem", "playpause"), rig.sent)
        assertEquals(emptyList<Double>(), rig.seeks)
    }

    @Test fun `holding moves through the track and release always ends it`() {
        val rig = Rig(null)
        rig.remote.onKey(right, true, 0)
        repeat(5) { rig.remote.onKey(right, true, it + 1) }
        rig.remote.onKey(right, false, 0)
        assertEquals(listOf("beginff", "playresume"), rig.sent)
    }

    @Test fun `dedicated rewind keys start at once and end on release`() {
        val rig = Rig(null)
        rig.remote.onKey(KeyEvent.KEYCODE_MEDIA_REWIND, true, 0)
        assertEquals(listOf("beginrew"), rig.sent)
        rig.remote.onKey(KeyEvent.KEYCODE_MEDIA_REWIND, false, 0)
        assertEquals(listOf("beginrew", "playresume"), rig.sent)
    }

    @Test fun `leaving the app ends a hold on the sender`() {
        val rig = Rig(null)
        rig.remote.onKey(left, true, 0)
        rig.remote.onKey(left, true, 1)
        rig.remote.cancel()
        rig.remote.onKey(left, false, 0)
        assertEquals(listOf("beginrew", "playresume"), rig.sent)
    }

    // ─── Numbers ─────────────────────────────────────────────────────────────

    @Test fun `short videos keep small steps`() {
        assertEquals(10.0, RemoteSkip.holdStepSeconds(10_000, 300.0), 0.0)
        assertEquals(30.0, RemoteSkip.holdStepSeconds(10_000, 1_200.0), 0.0)
        assertEquals(120.0, RemoteSkip.holdStepSeconds(10_000, 7_200.0), 0.0)
        assertEquals(30.0, RemoteSkip.holdStepSeconds(10_000, 0.0), 0.0)
    }

    @Test fun `times read like a player`() {
        assertEquals("0:00", RemoteSkip.clock(-3.0))
        assertEquals("1:05", RemoteSkip.clock(65.9))
        assertEquals("2:03:04", RemoteSkip.clock(7_384.0))
        assertEquals("+30s", RemoteSkip.signed(30.0))
        assertEquals("\u22121:20", RemoteSkip.signed(-80.0))
    }

    private fun video(position: Double, duration: Double = 600.0) = PlaybackInfo(
        durationSec = duration, positionSec = position, rate = 1.0, readyToPlay = true,
    )

    private class Rig(var info: PlaybackInfo?) {
        val seeks = mutableListOf<Double>()
        val pauses = mutableListOf<Boolean?>()
        val sent = mutableListOf<String>()
        val shown = mutableListOf<SkipPreview?>()
        private var now = 10_000L
        private val tasks = mutableListOf<Pair<Long, Runnable>>()

        val remote = RemoteTransport(
            target = object : RemoteTransportTarget {
                override fun videoInfo() = info
                override fun setVideoPaused(paused: Boolean?) { pauses += paused }
                override fun seekVideo(positionSec: Double) {
                    seeks += positionSec
                    info = info?.copy(positionSec = positionSec)
                }
                override fun sendToSender(command: String) { sent += command }
                override fun showControls(skip: SkipPreview?) { shown += skip }
            },
            scheduler = object : UrlVideoScheduler {
                override fun dispatch(action: () -> Unit) = action()
                override fun postDelayed(task: Runnable, delayMillis: Long) { tasks += now + delayMillis to task }
                override fun removeCallbacks(task: Runnable) { tasks.removeAll { it.second === task } }
            },
            clockMillis = { now },
        )

        fun tap(key: Int) {
            remote.onKey(key, true, 0)
            remote.onKey(key, false, 0)
        }

        fun advance(millis: Long) {
            now += millis
            val due = tasks.filter { it.first <= now }
            tasks.removeAll(due)
            due.forEach { it.second.run() }
        }
    }
}
