package fr.bayral.archerymonitor.feature_camera

import org.junit.Assert.assertEquals
import org.junit.Test

class H264DecoderTest {

    @Test
    fun `computeStepDelayMs scales PTS delta across 1x, 0_5x, and 0_25x`() {
        val t0 = 1_000_000L
        val t1 = 1_033_000L

        assertEquals(33L, H264Decoder.computeStepDelayMs(t0, t1, isLoopWrap = false, speed = 1f))
        assertEquals(66L, H264Decoder.computeStepDelayMs(t0, t1, isLoopWrap = false, speed = 0.5f))
        assertEquals(132L, H264Decoder.computeStepDelayMs(t0, t1, isLoopWrap = false, speed = 0.25f))
    }

    @Test
    fun `computeStepDelayMs clamps gaps and handles loop wrap`() {
        assertEquals(400L, H264Decoder.computeStepDelayMs(1_000_000L, 3_000_000L, isLoopWrap = false, speed = 0.5f))
        assertEquals(60L, H264Decoder.computeStepDelayMs(1_000_000L, 1_002_000L, isLoopWrap = false, speed = 0.25f))
        assertEquals(300L, H264Decoder.computeStepDelayMs(2_000_000L, 1_000_000L, isLoopWrap = true, speed = 0.25f))
    }
}
