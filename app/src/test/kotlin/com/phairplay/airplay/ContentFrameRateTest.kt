package com.phairplay.airplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ContentFrameRateTest {
    private fun measure(startUs: Long = 0L, frames: Int = 120, at: (Int) -> Long): Float? {
        val estimator = ContentFrameRateEstimator()
        return (0 until frames).firstNotNullOfOrNull { estimator.onFrame(startUs + at(it)) }
    }

    @Test fun `film television and web rates are told apart`() {
        assertEquals(23.976f, measure { it * 1_001_000L / 24 })
        assertEquals(24f, measure { it * 1_000_000L / 24 })
        assertEquals(25f, measure { it * 40_000L })
        assertEquals(29.97f, measure(startUs = 7_000_000L) { it * 1_001_000L / 30 })
        assertEquals(60f, measure { it * 1_000_000L / 60 })
    }

    @Test fun `timestamps rounded to milliseconds still give the rate`() {
        assertEquals(24f, measure { (it * 1_000L / 24) * 1_000L }!!, 0.05f)
    }

    @Test fun `a seek restarts the measurement instead of spoiling it`() {
        assertEquals(25f, measure { if (it < 20) it * 40_000L else 90_000_000L + it * 40_000L })
    }

    @Test fun `uneven or too short runs give no answer`() {
        assertNull(measure { it * 40_000L + if (it % 2 == 0) 0L else 15_000L })
        assertNull(measure(frames = 20) { it * 40_000L })
    }

    private val tv = listOf(24f, 25f, 30f, 50f, 60f).mapIndexed { i, hz -> DisplayRate(i + 1, 3840, 2160, hz) } +
        DisplayRate(9, 1920, 1080, 120f)
    private val at60 = tv.first { it.hz == 60f }

    @Test fun `only a rate that shows every frame equally long is chosen`() {
        assertEquals(24f, DisplayRateChooser.choose(24f, at60, tv)?.hz)
        assertEquals(24f, DisplayRateChooser.choose(23.976f, at60, tv)?.hz)
        assertEquals("The faster of the two that fit", 50f, DisplayRateChooser.choose(25f, at60, tv)?.hz)
    }

    @Test fun `the TV is left alone when it already fits or nothing would`() {
        assertNull(DisplayRateChooser.choose(30f, at60, tv))
        assertNull(DisplayRateChooser.choose(29.97f, at60, tv))
        assertNull(DisplayRateChooser.choose(60f, at60, tv))
        assertNull(DisplayRateChooser.choose(24f, at60, listOf(at60)))
        assertNull(DisplayRateChooser.choose(0f, at60, tv))
        assertNull(DisplayRateChooser.choose(Float.NaN, at60, tv))
    }

    @Test fun `the resolution never changes`() {
        val hd = DisplayRate(7, 1920, 1080, 60f)
        assertEquals(120f, DisplayRateChooser.choose(24f, hd, tv + hd)?.hz)
        assertNull(DisplayRateChooser.choose(25f, hd, tv + hd))
    }
}
