package fr.bayral.archerymonitor.core.renderer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import fr.bayral.archerymonitor.core.interfaces.AnalysisResult
import fr.bayral.archerymonitor.core.interfaces.EncodedPacket
import fr.bayral.archerymonitor.core.interfaces.Laterality
import fr.bayral.archerymonitor.core.interfaces.PoseResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.roundToLong

/**
 * Exporter responsible for converting raw H.264 packets into an MP4 video
 * with deterministic presentation timestamps and optional AI skeleton overlay.
 */
class VideoExporter {

    private val TAG = "VideoExporter"

    /**
     * Decodes H.264 [packets] off the UI thread, optionally overlays AI posture diagnostics,
     * and encodes the resulting sequence into a 30 fps MP4 at the chosen playback [speed].
     *
     * Uses ByteBuffer YUV420 input rather than a Surface input so explicit presentation timestamps
     * are respected without hardware Surface frame-dropping.
     */
    suspend fun exportFromPackets(
        packets: List<EncodedPacket>,
        codecConfig: EncodedPacket?,
        outputFile: File,
        width: Int,
        height: Int,
        frameRate: Int = 30,
        speed: Float = 1f,
        overlayProvider: ((ptsUs: Long) -> Pair<PoseResult?, AnalysisResult?>)? = null,
        transformationMatrix: Matrix? = null,
        laterality: Laterality = Laterality.RIGHT_HANDED
    ): Boolean = withContext(Dispatchers.IO) {
        if (packets.isEmpty() || width <= 0 || height <= 0) return@withContext false

        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        try {
            // 1. Setup temporary H.264 decoder (byte-buffer / Image output)
            val decFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            decFormat.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
            )
            if (codecConfig != null && codecConfig.info.size > 0) {
                val csdCopy = ByteBuffer.allocate(codecConfig.info.size)
                csdCopy.put(codecConfig.data.duplicate().apply { rewind() })
                csdCopy.flip()
                decFormat.setByteBuffer("csd-0", csdCopy)
            }
            decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            decoder.configure(decFormat, null, null, 0)
            decoder.start()

            // 2. Setup H.264 encoder with ByteBuffer YUV420 input for deterministic PTS control
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val capabilities = encoder.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val supportedColors = capabilities?.colorFormats ?: intArrayOf()
            val colorFormat = if (MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible in supportedColors) {
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
            } else {
                supportedColors.firstOrNull {
                    it != MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                } ?: MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
            }

            val encFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            encFormat.setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat)
            encFormat.setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
            encFormat.setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
            encFormat.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)

            encoder.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inputFormat = encoder.inputFormat
            val encStride = if (inputFormat.containsKey(MediaFormat.KEY_STRIDE)) {
                inputFormat.getInteger(MediaFormat.KEY_STRIDE)
            } else {
                width
            }
            val encSliceHeight = if (inputFormat.containsKey(MediaFormat.KEY_SLICE_HEIGHT)) {
                inputFormat.getInteger(MediaFormat.KEY_SLICE_HEIGHT)
            } else {
                height
            }
            encoder.start()

            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var trackIndex = -1

            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            val frameDurationUs = 1_000_000L / frameRate
            val effectiveSpeed = speed.coerceIn(0.1f, 1f)
            val firstPtsUs = packets.first().info.presentationTimeUs

            var queuedOutFrameCount = 0L
            var muxedFrameCount = 0L

            val argbPixels = IntArray(width * height)
            val yBytes = ByteArray(width * height)
            val uvW = width / 2
            val uvH = height / 2
            val uBytes = ByteArray(uvW * uvH)
            val vBytes = ByteArray(uvW * uvH)

            val frameBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val bitmapCanvas = Canvas(frameBitmap)
            val frameComposer = FrameComposer()

            var pktIdx = 0
            var inputEosSent = false
            var outputDone = false

            while (!outputDone) {
                if (!inputEosSent) {
                    val decInIdx = decoder.dequeueInputBuffer(5000L)
                    if (decInIdx >= 0) {
                        if (pktIdx < packets.size) {
                            val packet = packets[pktIdx++]
                            val inBuf = decoder.getInputBuffer(decInIdx)
                            if (inBuf != null) {
                                inBuf.clear()
                                inBuf.put(packet.data.duplicate().apply { rewind() })
                                decoder.queueInputBuffer(
                                    decInIdx,
                                    0,
                                    packet.info.size,
                                    packet.info.presentationTimeUs,
                                    packet.info.flags
                                )
                            }
                        } else {
                            decoder.queueInputBuffer(decInIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEosSent = true
                        }
                    }
                }

                val decOutIdx = decoder.dequeueOutputBuffer(decInfo, 5000L)
                if (decOutIdx >= 0) {
                    if ((decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true
                    }
                    if (decInfo.size > 0 && !outputDone) {
                        val image = decoder.getOutputImage(decOutIdx)
                        if (image != null) {
                            try {
                                if (overlayProvider != null && transformationMatrix != null) {
                                    yuvImageToArgb(image, argbPixels, width, height)
                                    frameBitmap.setPixels(argbPixels, 0, width, 0, 0, width, height)
                                    val (pose, analysis) = overlayProvider(decInfo.presentationTimeUs)
                                    frameComposer.compose(
                                        canvas = bitmapCanvas,
                                        poseResult = pose,
                                        analysisResult = analysis,
                                        transformationMatrix = transformationMatrix,
                                        isCalibrationMode = false,
                                        calibrationText = null,
                                        laterality = laterality
                                    )
                                    frameBitmap.getPixels(argbPixels, 0, width, 0, 0, width, height)
                                    argbToYuv420(argbPixels, yBytes, uBytes, vBytes, width, height)
                                } else {
                                    extractYuvPlanes(image, yBytes, uBytes, vBytes, width, height)
                                }
                            } finally {
                                image.close()
                            }

                            val repeatCount = computeFrameEmitCount(
                                framePtsUs = decInfo.presentationTimeUs,
                                firstPtsUs = firstPtsUs,
                                queuedOutFrameCount = queuedOutFrameCount,
                                frameDurationUs = frameDurationUs,
                                speed = effectiveSpeed
                            )

                            repeat(repeatCount) {
                                val ptsUs = queuedOutFrameCount * frameDurationUs
                                var queued = false
                                var attempts = 0
                                while (!queued && attempts < 40) {
                                    queued = queueYuvToEncoder(
                                        encoder = encoder,
                                        yBytes = yBytes,
                                        uBytes = uBytes,
                                        vBytes = vBytes,
                                        width = width,
                                        height = height,
                                        stride = encStride,
                                        sliceHeight = encSliceHeight,
                                        ptsUs = ptsUs
                                    )
                                    val drainResult = drainEncoderToMuxer(
                                        encoder = encoder,
                                        muxer = muxer,
                                        encInfo = encInfo,
                                        trackIndex = trackIndex,
                                        muxerStarted = muxerStarted,
                                        muxedFrameCount = muxedFrameCount,
                                        frameDurationUs = frameDurationUs,
                                        timeoutUs = if (queued) 0L else 5000L
                                    )
                                    trackIndex = drainResult.trackIndex
                                    muxerStarted = drainResult.muxerStarted
                                    muxedFrameCount = drainResult.muxedFrameCount
                                    attempts++
                                }
                                if (queued) {
                                    queuedOutFrameCount++
                                }
                            }
                        }
                    }
                    decoder.releaseOutputBuffer(decOutIdx, false)
                }
            }

            // Signal EOS to encoder via ByteBuffer input
            var eosQueued = false
            var eosAttempts = 0
            while (!eosQueued && eosAttempts < 40) {
                val encInIdx = encoder.dequeueInputBuffer(5000L)
                if (encInIdx >= 0) {
                    encoder.queueInputBuffer(
                        encInIdx,
                        0,
                        0,
                        queuedOutFrameCount * frameDurationUs,
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM
                    )
                    eosQueued = true
                } else {
                    val drainResult = drainEncoderToMuxer(
                        encoder = encoder,
                        muxer = muxer,
                        encInfo = encInfo,
                        trackIndex = trackIndex,
                        muxerStarted = muxerStarted,
                        muxedFrameCount = muxedFrameCount,
                        frameDurationUs = frameDurationUs,
                        timeoutUs = 5000L
                    )
                    trackIndex = drainResult.trackIndex
                    muxerStarted = drainResult.muxerStarted
                    muxedFrameCount = drainResult.muxedFrameCount
                    eosAttempts++
                }
            }

            var encDone = false
            var idleDrain = 0
            while (!encDone && idleDrain < 50) {
                val prevCount = muxedFrameCount
                val drainResult = drainEncoderToMuxer(
                    encoder = encoder,
                    muxer = muxer,
                    encInfo = encInfo,
                    trackIndex = trackIndex,
                    muxerStarted = muxerStarted,
                    muxedFrameCount = muxedFrameCount,
                    frameDurationUs = frameDurationUs,
                    timeoutUs = 10_000L
                )
                trackIndex = drainResult.trackIndex
                muxerStarted = drainResult.muxerStarted
                muxedFrameCount = drainResult.muxedFrameCount
                encDone = drainResult.endOfStream
                idleDrain = if (muxedFrameCount == prevCount && !encDone) idleDrain + 1 else 0
            }

            frameBitmap.recycle()
            muxedFrameCount > 0L
        } catch (e: Exception) {
            Log.e(TAG, "Export from packets failed", e)
            false
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            if (muxerStarted) {
                runCatching { muxer?.stop() }
            }
            runCatching { muxer?.release() }
        }
    }

    private fun queueYuvToEncoder(
        encoder: MediaCodec,
        yBytes: ByteArray,
        uBytes: ByteArray,
        vBytes: ByteArray,
        width: Int,
        height: Int,
        stride: Int,
        sliceHeight: Int,
        ptsUs: Long
    ): Boolean {
        var encInIdx = encoder.dequeueInputBuffer(10_000L)
        if (encInIdx < 0) return false

        val inputImage = runCatching { encoder.getInputImage(encInIdx) }.getOrNull()
        if (inputImage != null) {
            try {
                writeYuvToImage(inputImage, yBytes, uBytes, vBytes, width, height)
            } finally {
                inputImage.close()
            }
            val cap = encoder.getInputBuffer(encInIdx)?.capacity() ?: (width * height * 3 / 2)
            encoder.queueInputBuffer(encInIdx, 0, cap, ptsUs, 0)
            return true
        }

        val inputBuffer = encoder.getInputBuffer(encInIdx) ?: return false
        writeNv12ToBuffer(inputBuffer, yBytes, uBytes, vBytes, width, height, stride, sliceHeight)
        encoder.queueInputBuffer(encInIdx, 0, inputBuffer.capacity(), ptsUs, 0)
        return true
    }

    private fun writeYuvToImage(
        image: Image,
        yBytes: ByteArray,
        uBytes: ByteArray,
        vBytes: ByteArray,
        width: Int,
        height: Int
    ) {
        val planes = image.planes
        writePlane(planes[0], yBytes, width, height)
        writePlane(planes[1], uBytes, width / 2, height / 2)
        writePlane(planes[2], vBytes, width / 2, height / 2)
    }

    private fun writePlane(plane: Image.Plane, src: ByteArray, planeW: Int, planeH: Int) {
        val buf = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride

        if (pixelStride == 1 && rowStride == planeW) {
            buf.position(0)
            buf.put(src, 0, minOf(src.size, buf.remaining()))
            return
        }

        if (pixelStride == 1) {
            for (y in 0 until planeH) {
                buf.position(y * rowStride)
                buf.put(src, y * planeW, minOf(planeW, buf.remaining()))
            }
            return
        }

        for (y in 0 until planeH) {
            val dstRow = y * rowStride
            val srcRow = y * planeW
            for (x in 0 until planeW) {
                val dstIdx = dstRow + x * pixelStride
                if (dstIdx < buf.capacity()) {
                    buf.put(dstIdx, src[srcRow + x])
                }
            }
        }
    }

    private fun writeNv12ToBuffer(
        dst: ByteBuffer,
        yBytes: ByteArray,
        uBytes: ByteArray,
        vBytes: ByteArray,
        width: Int,
        height: Int,
        stride: Int,
        sliceHeight: Int
    ) {
        dst.clear()
        val effectiveStride = if (stride > 0) stride else width
        val effectiveSlice = if (sliceHeight > 0) sliceHeight else height

        for (y in 0 until height) {
            val dstRow = y * effectiveStride
            val srcRow = y * width
            if (dstRow + width <= dst.capacity()) {
                dst.position(dstRow)
                dst.put(yBytes, srcRow, width)
            }
        }

        val uvOffset = effectiveStride * effectiveSlice
        val uvW = width / 2
        val uvH = height / 2
        for (y in 0 until uvH) {
            val dstRow = uvOffset + y * effectiveStride
            val srcRow = y * uvW
            for (x in 0 until uvW) {
                val pos = dstRow + x * 2
                if (pos + 1 < dst.capacity()) {
                    dst.put(pos, uBytes[srcRow + x])
                    dst.put(pos + 1, vBytes[srcRow + x])
                }
            }
        }
    }

    private fun extractYuvPlanes(
        image: Image,
        yOut: ByteArray,
        uOut: ByteArray,
        vOut: ByteArray,
        targetW: Int,
        targetH: Int
    ) {
        val planes = image.planes
        val crop = image.cropRect
        val cropLeft = crop.left.coerceAtLeast(0)
        val cropTop = crop.top.coerceAtLeast(0)
        val copyW = minOf(targetW, crop.width().takeIf { it > 0 } ?: image.width)
        val copyH = minOf(targetH, crop.height().takeIf { it > 0 } ?: image.height)

        copyPlaneBytes(planes[0].buffer, planes[0].rowStride, planes[0].pixelStride, cropLeft, cropTop, copyW, copyH, yOut, targetW)
        copyPlaneBytes(planes[1].buffer, planes[1].rowStride, planes[1].pixelStride, cropLeft / 2, cropTop / 2, copyW / 2, copyH / 2, uOut, targetW / 2)
        copyPlaneBytes(planes[2].buffer, planes[2].rowStride, planes[2].pixelStride, cropLeft / 2, cropTop / 2, copyW / 2, copyH / 2, vOut, targetW / 2)
    }

    private fun copyPlaneBytes(
        src: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        cropLeft: Int,
        cropTop: Int,
        copyW: Int,
        copyH: Int,
        dst: ByteArray,
        dstStride: Int
    ) {
        for (y in 0 until copyH) {
            val srcRow = (y + cropTop) * rowStride
            val dstRow = y * dstStride
            if (pixelStride == 1) {
                val dup = src.duplicate()
                dup.position(srcRow + cropLeft)
                dup.get(dst, dstRow, copyW)
            } else {
                for (x in 0 until copyW) {
                    dst[dstRow + x] = src.get(srcRow + (x + cropLeft) * pixelStride)
                }
            }
        }
    }

    private data class DrainResult(
        val trackIndex: Int,
        val muxerStarted: Boolean,
        val muxedFrameCount: Long,
        val endOfStream: Boolean
    )

    private fun drainEncoderToMuxer(
        encoder: MediaCodec,
        muxer: MediaMuxer,
        encInfo: MediaCodec.BufferInfo,
        trackIndex: Int,
        muxerStarted: Boolean,
        muxedFrameCount: Long,
        frameDurationUs: Long,
        timeoutUs: Long
    ): DrainResult {
        var currentTrack = trackIndex
        var started = muxerStarted
        var count = muxedFrameCount
        var eos = false

        while (true) {
            val status = encoder.dequeueOutputBuffer(encInfo, timeoutUs)
            if (status == MediaCodec.INFO_TRY_AGAIN_LATER) {
                break
            } else if (status == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (started) throw RuntimeException("Format changed twice")
                currentTrack = muxer.addTrack(encoder.outputFormat)
                muxer.start()
                started = true
            } else if (status >= 0) {
                val encodedData = encoder.getOutputBuffer(status) ?: throw RuntimeException("Buffer was null")
                if ((encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    encInfo.size = 0
                }
                if (encInfo.size != 0 && started) {
                    if (encInfo.presentationTimeUs < 0L) {
                        encInfo.presentationTimeUs = count * frameDurationUs
                    }
                    muxer.writeSampleData(currentTrack, encodedData, encInfo)
                    count++
                }
                encoder.releaseOutputBuffer(status, false)
                if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    eos = true
                    break
                }
            }
        }

        return DrainResult(currentTrack, started, count, eos)
    }

    private fun yuvImageToArgb(image: Image, outPixels: IntArray, targetW: Int, targetH: Int) {
        val planes = image.planes
        val crop = image.cropRect
        val cropLeft = crop.left.coerceAtLeast(0)
        val cropTop = crop.top.coerceAtLeast(0)
        val copyW = minOf(targetW, crop.width().takeIf { it > 0 } ?: image.width)
        val copyH = minOf(targetH, crop.height().takeIf { it > 0 } ?: image.height)

        yuvPlanesToArgb(
            yBuf = planes[0].buffer,
            uBuf = planes[1].buffer,
            vBuf = planes[2].buffer,
            yRowStride = planes[0].rowStride,
            yPixelStride = planes[0].pixelStride,
            uvRowStride = planes[1].rowStride,
            uvPixelStride = planes[1].pixelStride,
            vRowStride = planes[2].rowStride,
            vPixelStride = planes[2].pixelStride,
            cropLeft = cropLeft,
            cropTop = cropTop,
            width = copyW,
            height = copyH,
            outStride = targetW,
            outPixels = outPixels
        )
    }

    companion object {
        private const val MAX_EMIT_PER_SOURCE_FRAME = 30

        internal fun computeFrameEmitCount(
            framePtsUs: Long,
            firstPtsUs: Long,
            queuedOutFrameCount: Long,
            frameDurationUs: Long,
            speed: Float
        ): Int {
            val effectiveSpeed = speed.coerceIn(0.1f, 1f)
            val srcElapsedUs = (framePtsUs - firstPtsUs).coerceAtLeast(0L)
            val targetTimeUs = (srcElapsedUs / effectiveSpeed).roundToLong()
            val targetIndex = targetTimeUs / frameDurationUs
            val needed = (targetIndex - queuedOutFrameCount + 1L).toInt()
            return needed.coerceIn(1, MAX_EMIT_PER_SOURCE_FRAME)
        }

        internal fun argbToYuv420(
            argb: IntArray,
            yOut: ByteArray,
            uOut: ByteArray,
            vOut: ByteArray,
            width: Int,
            height: Int
        ) {
            val uvW = width / 2
            for (y in 0 until height) {
                val rowOff = y * width
                val uvRowOff = (y shr 1) * uvW
                for (x in 0 until width) {
                    val px = argb[rowOff + x]
                    val r = (px shr 16) and 0xFF
                    val g = (px shr 8) and 0xFF
                    val b = px and 0xFF

                    val yVal = (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).coerceIn(0, 255)
                    yOut[rowOff + x] = yVal.toByte()

                    if ((y and 1) == 0 && (x and 1) == 0) {
                        val uVal = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).coerceIn(0, 255)
                        val vVal = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).coerceIn(0, 255)
                        val uvIdx = uvRowOff + (x shr 1)
                        uOut[uvIdx] = uVal.toByte()
                        vOut[uvIdx] = vVal.toByte()
                    }
                }
            }
        }

        internal fun yuvPlanesToArgb(
            yBuf: ByteBuffer,
            uBuf: ByteBuffer,
            vBuf: ByteBuffer,
            yRowStride: Int,
            yPixelStride: Int,
            uvRowStride: Int,
            uvPixelStride: Int,
            vRowStride: Int,
            vPixelStride: Int,
            cropLeft: Int,
            cropTop: Int,
            width: Int,
            height: Int,
            outStride: Int,
            outPixels: IntArray
        ) {
            for (y in 0 until height) {
                val srcY = y + cropTop
                val yRowOff = srcY * yRowStride
                val uvY = srcY shr 1
                val uRowOff = uvY * uvRowStride
                val vRowOff = uvY * vRowStride
                val outRowOff = y * outStride

                for (x in 0 until width) {
                    val srcX = x + cropLeft
                    val uvX = srcX shr 1

                    val yVal = (yBuf.get(yRowOff + srcX * yPixelStride).toInt() and 0xFF) - 16
                    val uVal = (uBuf.get(uRowOff + uvX * uvPixelStride).toInt() and 0xFF) - 128
                    val vVal = (vBuf.get(vRowOff + uvX * vPixelStride).toInt() and 0xFF) - 128

                    val y1192 = 1192 * yVal.coerceAtLeast(0)
                    val r = ((y1192 + 1634 * vVal) shr 10).coerceIn(0, 255)
                    val g = ((y1192 - 833 * vVal - 400 * uVal) shr 10).coerceIn(0, 255)
                    val b = ((y1192 + 2066 * uVal) shr 10).coerceIn(0, 255)

                    outPixels[outRowOff + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }
    }
}
