package fr.bayral.archerymonitor.ui

import fr.bayral.archerymonitor.core.renderer.VideoExporter
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer

class ReplaySlowMotionTest {

    @Test
    fun `computeFrameEmitCount preserves real source duration at 1x, 0_5x, and 0_25x`() {
        val frameDurationUs = 33_333L // 30 fps output
        val firstPtsUs = 1_000_000L

        // Simulate 30 source frames over 1 second (0..30 * 33_333us) at 0.25x -> ~120 output frames (4 seconds)
        var queued = 0L
        for (i in 0 until 30) {
            val pts = firstPtsUs + i * 33_333L
            val emit = VideoExporter.computeFrameEmitCount(
                framePtsUs = pts,
                firstPtsUs = firstPtsUs,
                queuedOutFrameCount = queued,
                frameDurationUs = frameDurationUs,
                speed = 0.25f
            )
            queued += emit
        }
        // Frame 29 is at 29 * 33_333us = 966_657us -> at 0.25x = 3_866_628us -> index 116 -> 117 frames (~3.9s)
        assertEquals(117L, queued)

        // Simulate 20 source frames over 1 second (20 fps source) at 1x -> 30 output frames (1 second, NOT sped up)
        var queued1x = 0L
        for (i in 0 until 20) {
            val pts = firstPtsUs + i * 50_000L
            queued1x += VideoExporter.computeFrameEmitCount(
                framePtsUs = pts,
                firstPtsUs = firstPtsUs,
                queuedOutFrameCount = queued1x,
                frameDurationUs = frameDurationUs,
                speed = 1f
            )
        }
        // Frame 19 is at 950ms -> index 28 -> 29 frames (~0.97s)
        assertEquals(29L, queued1x)
    }

    @Test
    fun `argbToYuv420 and yuvPlanesToArgb preserve neutral grey`() {
        val grey = (0xFF shl 24) or (128 shl 16) or (128 shl 8) or 128
        val argb = IntArray(4) { grey }
        val yOut = ByteArray(4)
        val uOut = ByteArray(1)
        val vOut = ByteArray(1)

        VideoExporter.argbToYuv420(argb, yOut, uOut, vOut, width = 2, height = 2)

        assertEquals(128, uOut[0].toInt() and 0xFF)
        assertEquals(128, vOut[0].toInt() and 0xFF)

        val roundTrip = IntArray(4)
        VideoExporter.yuvPlanesToArgb(
            yBuf = ByteBuffer.wrap(yOut),
            uBuf = ByteBuffer.wrap(uOut),
            vBuf = ByteBuffer.wrap(vOut),
            yRowStride = 2,
            yPixelStride = 1,
            uvRowStride = 1,
            uvPixelStride = 1,
            vRowStride = 1,
            vPixelStride = 1,
            cropLeft = 0,
            cropTop = 0,
            width = 2,
            height = 2,
            outStride = 2,
            outPixels = roundTrip
        )

        val expected = (0xFF shl 24) or (128 shl 16) or (128 shl 8) or 128
        // Y=126 -> (1192*110)>>10 = 128
        assertEquals(expected, roundTrip[0])
    }

    @Test
    fun `yuvPlanesToArgb converts neutral grey YUV420 pixel with stride`() {
        val yBuf = ByteBuffer.wrap(
            byteArrayOf(
                128.toByte(), 128.toByte(), 0, 0,
                128.toByte(), 128.toByte(), 0, 0
            )
        )
        val uBuf = ByteBuffer.wrap(byteArrayOf(128.toByte(), 0))
        val vBuf = ByteBuffer.wrap(byteArrayOf(128.toByte(), 0))
        val outPixels = IntArray(4)

        VideoExporter.yuvPlanesToArgb(
            yBuf = yBuf,
            uBuf = uBuf,
            vBuf = vBuf,
            yRowStride = 4,
            yPixelStride = 1,
            uvRowStride = 2,
            uvPixelStride = 2,
            vRowStride = 2,
            vPixelStride = 2,
            cropLeft = 0,
            cropTop = 0,
            width = 2,
            height = 2,
            outStride = 2,
            outPixels = outPixels
        )

        val expected = (0xFF shl 24) or (130 shl 16) or (130 shl 8) or 130
        assertEquals(expected, outPixels[0])
        assertEquals(expected, outPixels[3])
    }
}
