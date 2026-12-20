package fr.bayral.archerymonitor.feature_camera

import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import android.view.Surface
import fr.bayral.archerymonitor.core.interfaces.EncodedPacket
import fr.bayral.archerymonitor.core.interfaces.IBufferManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import javax.inject.Inject
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * H.264 Video Decoder for both delayed live playback and Zero-Copy slow-motion replay.
 *
 * All frames are decoded directly on hardware [MediaCodec] to a target [Surface]
 * without intermediate CPU bitmap copies.
 *
 * @property bufferManager Source of encoded H.264 packets.
 */
class H264Decoder @Inject constructor(
    private val bufferManager: IBufferManager
) {
    /** The Android hardware codec instance. */
    private var mediaCodec: MediaCodec? = null

    /** Job for the asynchronous decoding and playback loop. */
    private var decoderJob: Job? = null

    /** Coroutine scope for playback timing and decoding. */
    private val scope = CoroutineScope(Dispatchers.Default)

    /** Lock protecting codec lifecycle across stop/start transitions. */
    private val codecLock = Any()

    /** Internal flow for tracking the current frame's presentation timestamp. */
    private val _currentPlaybackTimestamp = MutableStateFlow(0L)

    /** [StateFlow] emitting the timestamp of the frame currently being displayed. */
    val currentPlaybackTimestamp: StateFlow<Long> = _currentPlaybackTimestamp.asStateFlow()

    /** Current frame index during Replay mode. */
    private val _replayIndex = MutableStateFlow(0)
    val replayIndex: StateFlow<Int> = _replayIndex.asStateFlow()

    /** Whether Replay mode is currently playing automatically. */
    private val _isReplayPlaying = MutableStateFlow(false)
    val isReplayPlaying: StateFlow<Boolean> = _isReplayPlaying.asStateFlow()

    /** Active playback speed multiplier during Replay mode (1f, 0.5f, 0.25f). */
    private val _replaySpeed = MutableStateFlow(1f)
    val replaySpeed: StateFlow<Float> = _replaySpeed.asStateFlow()

    @Volatile
    private var pendingSeekIndex: Int? = null

    @Volatile
    private var desiredPlaying: Boolean = false

    @Volatile
    private var replayPacketCount: Int = 0

    private var replayWakeChannel = Channel<Unit>(Channel.CONFLATED)

    /**
     * Starts the decoder for continuous delayed live playback.
     *
     * @param surface The destination surface for video output.
     * @param width Expected frame width.
     * @param height Expected frame height.
     * @param delaySeconds The replay delay in seconds.
     * @param onStarted Callback invoked once the decoder is initialized.
     */
    fun start(surface: Surface, width: Int, height: Int, delaySeconds: Float, onStarted: () -> Unit) {
        stop()
        Log.d(TAG, "Starting delayed live decoder - Delay: ${delaySeconds}s ($width x $height)")
        val codec = createConfiguredDecoder(surface, width, height, bufferManager.getCodecConfigPacket()) ?: return
        synchronized(codecLock) {
            mediaCodec = codec
        }
        onStarted()

        decoderJob = scope.launch {
            val info = MediaCodec.BufferInfo()
            var hasKeyFrameStart = false
            var lastQueuedPts = -1L

            while (isActive) {
                val activeCodec = synchronized(codecLock) { mediaCodec } ?: break

                val latestPts = bufferManager.getLatestTimestamp()
                if (latestPts == 0L) {
                    delay(50)
                    continue
                }

                val targetTimeUs = latestPts - (delaySeconds * 1_000_000).toLong()

                if (!hasKeyFrameStart) {
                    val candidates = bufferManager.getPacketsForRange(
                        targetTimeUs - 1_500_000L,
                        targetTimeUs + 200_000L
                    )
                    val startPacket = candidates
                        .filter { it.isKeyFrame && (it.info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 }
                        .minByOrNull { abs(it.info.presentationTimeUs - targetTimeUs) }

                    if (startPacket != null && queuePacket(activeCodec, startPacket)) {
                        hasKeyFrameStart = true
                        lastQueuedPts = startPacket.info.presentationTimeUs
                    }
                } else {
                    val pending = bufferManager.getPacketsForRange(lastQueuedPts + 1L, targetTimeUs)
                        .filter { (it.info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 }

                    if (pending.size > MAX_LIVE_CATCHUP_PACKETS) {
                        val jumpKeyFrame = pending.lastOrNull { it.isKeyFrame } ?: pending.first()
                        if (queuePacket(activeCodec, jumpKeyFrame)) {
                            lastQueuedPts = jumpKeyFrame.info.presentationTimeUs
                        }
                    } else {
                        for (packet in pending) {
                            if (!isActive) break
                            if (queuePacket(activeCodec, packet, timeoutUs = 2000L)) {
                                lastQueuedPts = packet.info.presentationTimeUs
                            } else {
                                break
                            }
                        }
                    }
                }

                drainOutputs(activeCodec, info, render = true)
                delay(10)
            }
        }
    }

    /**
     * Starts hardware-accelerated Zero-Copy playback for [AppState.REPLAY].
     *
     * @param surface Destination [TextureView] surface.
     * @param width Decoded video width.
     * @param height Decoded video height.
     * @param packets Chronological H.264 packets starting on a keyframe.
     * @param codecConfig Optional SPS/PPS codec configuration packet.
     * @param initialIndex Initial frame index to display.
     * @param startPlaying Whether looped playback should begin immediately.
     * @param initialSpeed Initial speed multiplier (1f, 0.5f, 0.25f).
     */
    fun startReplay(
        surface: Surface,
        width: Int,
        height: Int,
        packets: List<EncodedPacket>,
        codecConfig: EncodedPacket?,
        initialIndex: Int = 0,
        startPlaying: Boolean = true,
        initialSpeed: Float = 1f
    ) {
        stop()
        if (packets.isEmpty()) return

        val codec = createConfiguredDecoder(surface, width, height, codecConfig) ?: return
        synchronized(codecLock) {
            mediaCodec = codec
        }

        replayPacketCount = packets.size
        val clampedInitial = initialIndex.coerceIn(0, packets.lastIndex)
        _replayIndex.value = clampedInitial
        _replaySpeed.value = initialSpeed
        desiredPlaying = startPlaying
        _isReplayPlaying.value = startPlaying
        pendingSeekIndex = clampedInitial
        replayWakeChannel = Channel(Channel.CONFLATED)

        decoderJob = scope.launch {
            val info = MediaCodec.BufferInfo()
            var lastDecodedIndex = -1

            while (isActive) {
                val activeCodec = synchronized(codecLock) { mediaCodec } ?: break

                val seekTarget = pendingSeekIndex
                if (seekTarget != null) {
                    pendingSeekIndex = null
                    val target = seekTarget.coerceIn(0, packets.lastIndex)
                    lastDecodedIndex = decodeAndRenderToIndex(
                        codec = activeCodec,
                        packets = packets,
                        targetIndex = target,
                        lastDecodedIndex = lastDecodedIndex,
                        info = info
                    )
                    if (lastDecodedIndex >= 0) {
                        _replayIndex.value = lastDecodedIndex
                    }
                    continue
                }

                if (desiredPlaying && packets.size > 1) {
                    val currentIdx = lastDecodedIndex.coerceIn(0, packets.lastIndex)
                    val nextIdx = if (currentIdx + 1 < packets.size) currentIdx + 1 else 0
                    val isLoopWrap = nextIdx == 0

                    val delayMs = computeStepDelayMs(
                        currentPtsUs = packets[currentIdx].info.presentationTimeUs,
                        nextPtsUs = packets[nextIdx].info.presentationTimeUs,
                        isLoopWrap = isLoopWrap,
                        speed = _replaySpeed.value
                    )

                    // Wait for step interval, waking up immediately if user pauses, seeks, or changes speed
                    withTimeoutOrNull(delayMs) {
                        replayWakeChannel.receive()
                    }
                    if (!isActive) break
                    if (pendingSeekIndex != null || !desiredPlaying) continue

                    lastDecodedIndex = decodeAndRenderToIndex(
                        codec = activeCodec,
                        packets = packets,
                        targetIndex = nextIdx,
                        lastDecodedIndex = lastDecodedIndex,
                        info = info
                    )
                    if (lastDecodedIndex >= 0) {
                        _replayIndex.value = lastDecodedIndex
                    }
                } else {
                    withTimeoutOrNull(100L) {
                        replayWakeChannel.receive()
                    }
                }
            }
        }
    }

    fun toggleReplayPlayback() {
        if (replayPacketCount <= 1) return
        desiredPlaying = !desiredPlaying
        _isReplayPlaying.value = desiredPlaying
        replayWakeChannel.trySend(Unit)
    }

    fun pauseReplayPlayback() {
        if (!desiredPlaying && !_isReplayPlaying.value) return
        desiredPlaying = false
        _isReplayPlaying.value = false
        replayWakeChannel.trySend(Unit)
    }

    fun cycleReplaySpeed(): Float {
        val nextSpeed = when (_replaySpeed.value) {
            1f -> 0.5f
            0.5f -> 0.25f
            else -> 1f
        }
        _replaySpeed.value = nextSpeed
        replayWakeChannel.trySend(Unit)
        return nextSpeed
    }

    fun seekReplayTo(index: Int, pausePlayback: Boolean = true) {
        if (replayPacketCount <= 0) return
        if (pausePlayback) {
            desiredPlaying = false
            _isReplayPlaying.value = false
        }
        val clamped = index.coerceIn(0, replayPacketCount - 1)
        _replayIndex.value = clamped
        pendingSeekIndex = clamped
        replayWakeChannel.trySend(Unit)
    }

    /**
     * Cancels the playback loop and releases hardware resources.
     */
    fun stop() {
        decoderJob?.cancel()
        decoderJob = null
        desiredPlaying = false
        _isReplayPlaying.value = false
        pendingSeekIndex = null
        replayPacketCount = 0
        replayWakeChannel.close()

        synchronized(codecLock) {
            mediaCodec?.let { codec ->
                runCatching { codec.stop() }
                runCatching { codec.release() }
            }
            mediaCodec = null
        }
        _currentPlaybackTimestamp.value = 0L
    }

    private fun createConfiguredDecoder(
        surface: Surface,
        width: Int,
        height: Int,
        codecConfig: EncodedPacket?
    ): MediaCodec? {
        return try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            format.setInteger(MediaFormat.KEY_ROTATION, 0)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            if (codecConfig != null && codecConfig.info.size > 0) {
                val csdCopy = ByteBuffer.allocate(codecConfig.info.size)
                csdCopy.put(codecConfig.data.duplicate().apply { rewind() })
                csdCopy.flip()
                format.setByteBuffer("csd-0", csdCopy)
            }

            val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            try {
                codec.configure(format, surface, null, 0)
                codec.start()
                codec
            } catch (e: Exception) {
                runCatching { codec.release() }
                throw e
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start decoder: ${e.message}")
            null
        }
    }

    private fun decodeAndRenderToIndex(
        codec: MediaCodec,
        packets: List<EncodedPacket>,
        targetIndex: Int,
        lastDecodedIndex: Int,
        info: MediaCodec.BufferInfo
    ): Int {
        val targetPts = packets[targetIndex].info.presentationTimeUs

        // Sequential fast path (+1 frame) — avoids flushing or decoding from keyframe
        if (lastDecodedIndex >= 0 && targetIndex == lastDecodedIndex + 1) {
            var queued = false
            var attempts = 0
            while (!queued && attempts < 20) {
                queued = queuePacket(codec, packets[targetIndex], timeoutUs = 5000L)
                if (!queued) {
                    drainOutputs(codec, info, render = true)
                    attempts++
                }
            }
            if (queued) {
                waitForOutputUpTo(codec, info, targetPts, renderOnlyTarget = false)
                return targetIndex
            }
        }

        // Random seek / backward step / loop wrap: start from nearest preceding keyframe
        val keyFrameIndex = (targetIndex downTo 0).firstOrNull { packets[it].isKeyFrame } ?: 0
        try {
            codec.flush()
        } catch (e: Exception) {
            Log.e(TAG, "Flush failed during seek: ${e.message}")
            return lastDecodedIndex
        }

        var idx = keyFrameIndex
        var renderedTarget = false
        var idleAttempts = 0

        while ((idx <= targetIndex || !renderedTarget) && idleAttempts < 60) {
            var progressed = false

            if (idx <= targetIndex) {
                if (queuePacket(codec, packets[idx], timeoutUs = 2000L)) {
                    idx++
                    progressed = true
                }
            }

            var outIdx = try {
                codec.dequeueOutputBuffer(info, 2000L)
            } catch (_: IllegalStateException) {
                break
            }

            while (outIdx >= 0) {
                progressed = true
                val isTargetOrBeyond = info.presentationTimeUs >= targetPts
                codec.releaseOutputBuffer(outIdx, isTargetOrBeyond)
                if (isTargetOrBeyond) {
                    _currentPlaybackTimestamp.value = info.presentationTimeUs
                    renderedTarget = true
                }
                outIdx = try {
                    codec.dequeueOutputBuffer(info, 0L)
                } catch (_: IllegalStateException) {
                    break
                }
            }

            idleAttempts = if (progressed) 0 else idleAttempts + 1
        }

        return if (renderedTarget) targetIndex else lastDecodedIndex
    }

    private fun waitForOutputUpTo(
        codec: MediaCodec,
        info: MediaCodec.BufferInfo,
        targetPts: Long,
        renderOnlyTarget: Boolean
    ) {
        var rendered = false
        var attempts = 0
        while (!rendered && attempts < 15) {
            val outIdx = try {
                codec.dequeueOutputBuffer(info, 5000L)
            } catch (_: IllegalStateException) {
                break
            }
            if (outIdx >= 0) {
                val shouldRender = !renderOnlyTarget || info.presentationTimeUs >= targetPts
                codec.releaseOutputBuffer(outIdx, shouldRender)
                if (shouldRender) {
                    _currentPlaybackTimestamp.value = info.presentationTimeUs
                }
                if (info.presentationTimeUs >= targetPts) {
                    rendered = true
                }
            } else {
                attempts++
            }
        }
    }

    private fun drainOutputs(codec: MediaCodec, info: MediaCodec.BufferInfo, render: Boolean) {
        try {
            var outIdx = codec.dequeueOutputBuffer(info, 5000L)
            while (outIdx >= 0) {
                codec.releaseOutputBuffer(outIdx, render)
                if (render) {
                    _currentPlaybackTimestamp.value = info.presentationTimeUs
                }
                outIdx = codec.dequeueOutputBuffer(info, 0L)
            }
        } catch (e: Exception) {
            if (e !is IllegalStateException) {
                Log.e(TAG, "Dequeuing error: ${e.message}")
            }
        }
    }

    private fun queuePacket(codec: MediaCodec, packet: EncodedPacket, timeoutUs: Long = 5000L): Boolean {
        return try {
            val inputIndex = codec.dequeueInputBuffer(timeoutUs)
            if (inputIndex >= 0) {
                val inputBuffer = codec.getInputBuffer(inputIndex)
                if (inputBuffer != null) {
                    val data = packet.data.duplicate()
                    data.rewind()
                    inputBuffer.clear()
                    inputBuffer.put(data)
                    codec.queueInputBuffer(
                        inputIndex,
                        0,
                        packet.info.size,
                        packet.info.presentationTimeUs,
                        packet.info.flags
                    )
                    return true
                }
            }
            false
        } catch (e: Exception) {
            if (e !is IllegalStateException) {
                Log.e(TAG, "Queuing error: ${e.message}")
            }
            false
        }
    }

    companion object {
        private const val TAG = "H264Decoder"
        private const val MAX_LIVE_CATCHUP_PACKETS = 45
        private const val DEFAULT_FRAME_DELAY_MS = 33L
        private const val MIN_RAW_DELTA_MS = 15L
        private const val MAX_RAW_DELTA_MS = 200L
        private const val LOOP_END_PAUSE_MS = 300L

        internal fun computeStepDelayMs(
            currentPtsUs: Long,
            nextPtsUs: Long,
            isLoopWrap: Boolean,
            speed: Float
        ): Long {
            if (isLoopWrap) return LOOP_END_PAUSE_MS
            val rawDeltaMs = if (nextPtsUs > currentPtsUs) {
                ((nextPtsUs - currentPtsUs) / 1000L).coerceIn(MIN_RAW_DELTA_MS, MAX_RAW_DELTA_MS)
            } else {
                DEFAULT_FRAME_DELAY_MS
            }
            return (rawDeltaMs / speed.coerceAtLeast(0.1f)).roundToLong().coerceAtLeast(10L)
        }
    }
}
