package com.airplay.tv.media

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Low-latency H.264 / H.265 Hardware Decoder with Adaptive Compressed-Frame Jitter Pacing.
 *
 * Design principles:
 *
 *  1. NEVER DROP P-FRAMES.
 *     Dropping a P-frame corrupts the decoder's reference picture buffer until the next IDR.
 *
 *  2. Dedicated HandlerThread serialises all MediaCodec calls.
 *     decodeNalUnit() copies the payload into a pooled buffer, posts a Runnable, and returns
 *     immediately so the native receive socket thread is never blocked on MediaCodec.
 *
 *  3. Check + (re-)init + decode run atomically on codecThread.
 *     Prevents SPS/PPS/IDR from splitting across different codec instances.
 *
 *  4. Adaptive compressed-frame jitter pacer (BEFORE MediaCodec, never after!).
 *     Unlike holding decoded OMX output buffers (which exhausts MStar's tiny output pool),
 *     pacing compressed H.264/HEVC ByteArrays costs <1 MB RAM, holds zero GPU buffers, and
 *     smooths periodic Wi-Fi/AWDL bursts (e.g. macOS 95 ms off-channel hops every ~500 ms)
 *     into steady 16.67 ms frames. Starts at 0 ms on clean networks and adapts automatically
 *     when arrival jitter is detected.
 *
 *  5. Drain-before-wait input handling + on-demand 8 ms output-drain timer.
 *     Drains finished output buffers before waiting on input backpressure, and only runs
 *     the periodic drain timer while frames are actively streaming (zero idle CPU burn).
 *
 *  6. Reusable BufferInfo & ByteArray pool minimize GC pauses on memory-constrained TVs.
 *
 *  7. KEY_COLOR_FORMAT intentionally omitted for Surface output — the HAL negotiates the
 *     pixel format with SurfaceFlinger automatically.
 */
class H264Decoder(
    private val surface: Surface,
    private val targetFps: Int = 60
) {

    private val tag = "H264Decoder"

    private data class QueuedPacket(
        val data: ByteArray,
        val length: Int,
        val ptsUs: Long,
        val mimeType: String,
        val arrivalNs: Long,
        val releaseNs: Long
    )

    // Accessed only from codecThread
    private var codec: MediaCodec? = null
    private var codecName: String = "unknown"
    private var isConfigured = false
    private var currentMimeType = MediaFormat.MIMETYPE_VIDEO_AVC
    private var currentWidth = 1920
    private var currentHeight = 1080
    private var drainTimerActive = false
    private var pacerScheduled = false
    private var lastFrameAtMs = 0L

    // Compressed-frame jitter queue (accessed only on codecThread)
    private val paceQueue = ArrayDeque<QueuedPacket>()
    private var minOffsetCurrNs = Long.MAX_VALUE
    private var minOffsetPrevNs = Long.MAX_VALUE
    private var minOffsetWindowStartNs = 0L
    private var activeJitterMs = 0.0
    private var windowMaxJitterNs = 0L
    private var lastJitterAdjustNs = 0L
    private var lastPtsUs = Long.MIN_VALUE
    private var lastAcceptedPtsUs = Long.MIN_VALUE
    private var loggedFirstPts = false

    // Reused on codecThread to avoid per-frame allocations
    private val bufferInfo = MediaCodec.BufferInfo()

    // Bounded buffer pool to reduce GC churn from 60 fps NAL copies
    private val bufferPool = ConcurrentLinkedQueue<ByteArray>()
    private val pooledBufferCount = AtomicInteger(0)
    private val pendingFrames = AtomicInteger(0)
    private val isReleased = AtomicBoolean(false)

    private val codecThread = HandlerThread(
        "BloomAir-Decoder", Process.THREAD_PRIORITY_URGENT_DISPLAY
    ).also { it.start() }
    private val codecHandler = Handler(codecThread.looper)

    @Volatile
    var currentFps: Int = 0
        private set

    // Per-second telemetry (accessed only on codecThread)
    private var frameCount = 0L
    private var lastFpsTs = SystemClock.elapsedRealtime()
    private var inputWaitTotalUs = 0L
    private var inputWaitMaxUs = 0L
    private var inputFrameCount = 0L
    private var maxQueueDepth = 0
    private var statsMaxJitterMs = 0.0

    // Periodic drain Runnable — active only while frames are flowing so idle TVs burn 0 CPU.
    private val drainRunnable: Runnable = object : Runnable {
        override fun run() {
            if (isReleased.get()) return
            codec?.let { drainOutput(it) }
            val idleMs = SystemClock.elapsedRealtime() - lastFrameAtMs
            if (isConfigured && (pendingFrames.get() > 0 || paceQueue.isNotEmpty() || idleMs < DRAIN_IDLE_TIMEOUT_MS)) {
                codecHandler.postDelayed(this, DRAIN_INTERVAL_MS)
            } else {
                drainTimerActive = false
            }
        }
    }

    // Dispatches paced compressed packets to MediaCodec at their target release timestamp.
    private val paceDispatchRunnable: Runnable = Runnable {
        pacerScheduled = false
        if (!isReleased.get()) {
            flushDuePackets()
        }
    }

    // -------------------------------------------------------------------------
    // Public API — safe to call from any thread
    // -------------------------------------------------------------------------

    fun initialize(
        width: Int = 1920,
        height: Int = 1080,
        mimeType: String = MediaFormat.MIMETYPE_VIDEO_AVC
    ) {
        if (isReleased.get()) return
        val w = if (width > 0) width else 1920
        val h = if (height > 0) height else 1080
        postSafely {
            initIfNeeded(w, h, mimeType)
        }
    }

    fun decodeNalUnit(
        nalData: ByteArray,
        offset: Int,
        length: Int,
        ptsUs: Long,
        isH265: Boolean = false
    ) {
        if (isReleased.get()) return
        if (offset < 0 || length <= 0 || offset > nalData.size - length) {
            Log.w(tag, "Ignoring invalid NAL unit range: offset=$offset length=$length size=${nalData.size}")
            return
        }
        val targetMime = if (isH265) MediaFormat.MIMETYPE_VIDEO_HEVC
        else MediaFormat.MIMETYPE_VIDEO_AVC

        val arrivalNs = System.nanoTime()
        val pooled = borrowBuffer(length)
        System.arraycopy(nalData, offset, pooled, 0, length)
        val queued = pendingFrames.incrementAndGet()

        val posted = postSafely {
            var enqueued = false
            try {
                if (queued > maxQueueDepth) maxQueueDepth = queued
                if (queued == QUEUE_WARN_THRESHOLD) {
                    Log.w(tag, "Decoder backlog rising: queued=$queued frames (${length}B)")
                }
                enqueuePaced(pooled, length, ptsUs, targetMime, arrivalNs)
                enqueued = true
                flushDuePackets()
            } finally {
                if (!enqueued) {
                    pendingFrames.decrementAndGet()
                    returnBuffer(pooled)
                }
            }
        }
        if (!posted) {
            pendingFrames.decrementAndGet()
            returnBuffer(pooled)
        }
    }

    fun stopDraining() {
        if (isReleased.get()) return
        postSafely {
            codecHandler.removeCallbacks(drainRunnable)
            codecHandler.removeCallbacks(paceDispatchRunnable)
            drainTimerActive = false
            pacerScheduled = false
            clearPaceQueue()
            resetPacerState()
            resetTelemetry()
        }
    }

    fun release() {
        if (!isReleased.compareAndSet(false, true)) return
        codecHandler.removeCallbacks(drainRunnable)
        codecHandler.removeCallbacks(paceDispatchRunnable)
        codecHandler.post {
            clearPaceQueue()
            releaseSync()
        }
        codecThread.quitSafely()
        bufferPool.clear()
        pooledBufferCount.set(0)
    }

    // -------------------------------------------------------------------------
    // Adaptive compressed-frame jitter pacer (runs exclusively on codecThread)
    // -------------------------------------------------------------------------

    private fun enqueuePaced(
        data: ByteArray,
        length: Int,
        ptsUs: Long,
        mimeType: String,
        arrivalNs: Long
    ) {
        val releaseNs = computeReleaseTimeNs(ptsUs, arrivalNs)
        paceQueue.addLast(QueuedPacket(data, length, ptsUs, mimeType, arrivalNs, releaseNs))
        val total = paceQueue.size
        if (total > maxQueueDepth) maxQueueDepth = total
    }

    private fun computeReleaseTimeNs(ptsUs: Long, arrivalNs: Long): Long {
        if (ptsUs <= 0L) return arrivalNs

        val ptsNs = ptsUs * 1_000L
        if (!loggedFirstPts) {
            loggedFirstPts = true
            Log.i(tag, "First video PTS=${ptsUs}us (targetFps=$targetFps)")
        }

        // Detect non-monotonic or discontinuous PTS jumps (>500ms) and reset baseline.
        if (lastAcceptedPtsUs != Long.MIN_VALUE) {
            val deltaUs = ptsUs - lastAcceptedPtsUs
            if (deltaUs < -50_000L || deltaUs > 500_000L) {
                resetPacerState()
            } else if (deltaUs in 0L..1_000L) {
                // Config NAL (SPS/PPS) sharing the same PTS as the frame — keep in lockstep.
                val prev = paceQueue.peekLast()
                if (prev != null) return prev.releaseNs
            }
        }
        lastAcceptedPtsUs = ptsUs
        lastPtsUs = ptsUs

        // Rotate the sliding minimum-offset window so slow clock drift cannot bias pacing.
        if (minOffsetWindowStartNs == 0L) {
            minOffsetWindowStartNs = arrivalNs
        } else if (arrivalNs - minOffsetWindowStartNs >= OFFSET_WINDOW_NS) {
            minOffsetPrevNs = minOffsetCurrNs
            minOffsetCurrNs = Long.MAX_VALUE
            minOffsetWindowStartNs = arrivalNs
            // Decay jitter target gently if the window stayed clean.
            updateAdaptiveJitter(arrivalNs)
        }

        val offsetNs = arrivalNs - ptsNs
        if (offsetNs < minOffsetCurrNs) minOffsetCurrNs = offsetNs
        val baselineOffsetNs = minOf(minOffsetCurrNs, minOffsetPrevNs)

        val transitJitterNs = (offsetNs - baselineOffsetNs).coerceAtLeast(0L)
        if (transitJitterNs in 1L..MAX_VALID_JITTER_NS) {
            val jitterMs = transitJitterNs / 1_000_000.0
            if (jitterMs > statsMaxJitterMs) statsMaxJitterMs = jitterMs
            if (transitJitterNs > windowMaxJitterNs) windowMaxJitterNs = transitJitterNs
            // React quickly when a real network burst (>25 ms jitter) appears.
            if (transitJitterNs > activeJitterMs * 1_000_000.0 && transitJitterNs >= JITTER_ENGAGE_NS) {
                val targetMs = (jitterMs + JITTER_SAFETY_MARGIN_MS).coerceAtMost(MAX_JITTER_BUFFER_MS)
                if (targetMs > activeJitterMs) {
                    activeJitterMs = targetMs
                    lastJitterAdjustNs = arrivalNs
                }
            }
        }

        if (activeJitterMs < 1.0) return arrivalNs

        val scheduledNs = baselineOffsetNs + ptsNs + (activeJitterMs * 1_000_000.0).toLong()
        return when {
            scheduledNs <= arrivalNs -> arrivalNs
            scheduledNs - arrivalNs > MAX_HOLD_NS -> {
                // Unreasonable future hold — reset baseline rather than stalling.
                minOffsetCurrNs = offsetNs
                minOffsetPrevNs = offsetNs
                arrivalNs
            }
            else -> scheduledNs
        }
    }

    private fun updateAdaptiveJitter(nowNs: Long) {
        val peakMs = windowMaxJitterNs / 1_000_000.0
        windowMaxJitterNs = 0L
        val desiredMs = if (peakMs >= JITTER_ENGAGE_NS / 1_000_000.0) {
            (peakMs + JITTER_SAFETY_MARGIN_MS).coerceAtMost(MAX_JITTER_BUFFER_MS)
        } else {
            0.0
        }
        if (desiredMs < activeJitterMs && nowNs - lastJitterAdjustNs >= JITTER_DECAY_HOLD_NS) {
            // Decay gently so periodic 500 ms bursts never cause buffer oscillation.
            activeJitterMs = (activeJitterMs - JITTER_DECAY_STEP_MS).coerceAtLeast(desiredMs)
            lastJitterAdjustNs = nowNs
        }
    }

    private fun flushDuePackets() {
        val nowNs = System.nanoTime()
        while (paceQueue.isNotEmpty()) {
            val head = paceQueue.peekFirst() ?: break
            val overLimit = paceQueue.size > MAX_PACE_QUEUE_FRAMES
            // Allow 1.5 ms early dispatch tolerance to avoid extra timer wakeups.
            if (!overLimit && head.releaseNs > nowNs + EARLY_DISPATCH_NS) {
                break
            }
            paceQueue.removeFirst()
            try {
                if (!isConfigured || currentMimeType != head.mimeType) {
                    initSync(currentWidth, currentHeight, head.mimeType)
                }
                if (isConfigured) {
                    decodeSync(head.data, head.length, head.ptsUs)
                }
            } finally {
                pendingFrames.decrementAndGet()
                returnBuffer(head.data)
            }
        }

        val next = paceQueue.peekFirst()
        if (next != null && !pacerScheduled && !isReleased.get()) {
            val waitNs = (next.releaseNs - System.nanoTime()).coerceAtLeast(0L)
            val waitMs = ((waitNs + 500_000L) / 1_000_000L).coerceAtMost(MAX_HOLD_MS)
            pacerScheduled = true
            codecHandler.postDelayed(paceDispatchRunnable, waitMs)
        }
    }

    private fun clearPaceQueue() {
        while (paceQueue.isNotEmpty()) {
            val pkt = paceQueue.removeFirst()
            pendingFrames.decrementAndGet()
            returnBuffer(pkt.data)
        }
    }

    private fun resetPacerState() {
        minOffsetCurrNs = Long.MAX_VALUE
        minOffsetPrevNs = Long.MAX_VALUE
        minOffsetWindowStartNs = 0L
        windowMaxJitterNs = 0L
        lastAcceptedPtsUs = Long.MIN_VALUE
        lastPtsUs = Long.MIN_VALUE
    }

    // -------------------------------------------------------------------------
    // Buffer pool — minimizes GC pauses during 60 fps mirroring
    // -------------------------------------------------------------------------

    private fun borrowBuffer(minSize: Int): ByteArray {
        if (minSize <= MAX_POOLED_BUFFER_BYTES) {
            val iterator = bufferPool.iterator()
            while (iterator.hasNext()) {
                val candidate = iterator.next()
                if (candidate.size >= minSize) {
                    iterator.remove()
                    pooledBufferCount.decrementAndGet()
                    return candidate
                }
            }
        }
        return ByteArray(minSize)
    }

    private fun returnBuffer(buf: ByteArray) {
        if (isReleased.get() || buf.size > MAX_POOLED_BUFFER_BYTES) return
        if (pooledBufferCount.get() < MAX_POOL_SIZE) {
            pooledBufferCount.incrementAndGet()
            bufferPool.offer(buf)
        }
    }

    private fun postSafely(block: () -> Unit): Boolean {
        if (isReleased.get()) return false
        return try {
            codecHandler.post {
                if (!isReleased.get()) block()
            }
        } catch (_: IllegalStateException) {
            false
        }
    }

    // -------------------------------------------------------------------------
    // Private — runs exclusively on codecThread
    // -------------------------------------------------------------------------

    private fun ensureDrainTimer() {
        lastFrameAtMs = SystemClock.elapsedRealtime()
        if (!drainTimerActive && !isReleased.get()) {
            drainTimerActive = true
            codecHandler.postDelayed(drainRunnable, DRAIN_INTERVAL_MS)
        }
    }

    private fun initIfNeeded(width: Int, height: Int, mimeType: String) {
        if (isConfigured && currentWidth == width && currentHeight == height &&
            currentMimeType == mimeType && codec != null
        ) return
        initSync(width, height, mimeType)
    }

    private fun initSync(width: Int, height: Int, mimeType: String) {
        releaseSync()
        if (!surface.isValid) {
            Log.w(tag, "Skipping decoder init — surface is not valid")
            return
        }

        val info = selectDecoderInfo(mimeType)
        val caps = try {
            info?.getCapabilitiesForType(mimeType)
        } catch (_: Exception) {
            null
        }
        val supportsLowLatency = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            caps?.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency) == true
        val maxInputSize = maxOf(width * height, MIN_INPUT_BUFFER_BYTES)
            .coerceAtMost(MAX_INPUT_BUFFER_BYTES)

        val configured = tryConfigureAndStart(
            info, mimeType, width, height, maxInputSize, supportsLowLatency, setOperatingRate = true
        ) || tryConfigureAndStart(
            info, mimeType, width, height, maxInputSize, supportsLowLatency, setOperatingRate = false
        )

        if (!configured) {
            Log.e(tag, "initSync failed for $mimeType ${width}x${height}")
            isConfigured = false
        }
    }

    private fun tryConfigureAndStart(
        info: MediaCodecInfo?,
        mimeType: String,
        width: Int,
        height: Int,
        maxInputSize: Int,
        supportsLowLatency: Boolean,
        setOperatingRate: Boolean
    ): Boolean {
        var c: MediaCodec? = null
        return try {
            val format = MediaFormat.createVideoFormat(mimeType, width, height).apply {
                if (supportsLowLatency && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    if (setOperatingRate) {
                        setInteger(MediaFormat.KEY_OPERATING_RATE, targetFps)
                    }
                }
                setInteger(MediaFormat.KEY_FRAME_RATE, targetFps)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxInputSize)
                // KEY_COLOR_FORMAT intentionally omitted — see class comment
            }
            c = if (info != null) {
                MediaCodec.createByCodecName(info.name)
            } else {
                MediaCodec.createDecoderByType(mimeType)
            }
            c.configure(format, surface, null, 0)
            c.start()
            codec = c
            codecName = c.name
            currentWidth = width
            currentHeight = height
            currentMimeType = mimeType
            isConfigured = true
            resetTelemetry()
            Log.i(
                tag,
                "Decoder started [$codecName $mimeType ${width}x${height} " +
                    "targetFps=$targetFps lowLatency=$supportsLowLatency " +
                    "operatingRate=$setOperatingRate maxInput=${maxInputSize / 1024}KB]"
            )
            true
        } catch (e: Exception) {
            Log.w(
                tag,
                "Configure attempt failed (${info?.name ?: mimeType} ${width}x${height} " +
                    "operatingRate=$setOperatingRate): ${e.message}"
            )
            try {
                c?.release()
            } catch (_: Exception) {
            }
            false
        }
    }

    private fun selectDecoderInfo(mimeType: String): MediaCodecInfo? {
        return try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            val decoders = list.filter { info ->
                !info.isEncoder && info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) }
            }
            decoders.firstOrNull { info ->
                !info.name.endsWith(".secure", ignoreCase = true) &&
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        info.isHardwareAccelerated
                    } else {
                        !info.name.startsWith("OMX.google.", ignoreCase = true) &&
                            !info.name.startsWith("c2.android.", ignoreCase = true)
                    }
            } ?: decoders.firstOrNull { !it.name.endsWith(".secure", ignoreCase = true) }
        } catch (e: Exception) {
            Log.w(tag, "selectDecoderInfo failed for $mimeType: ${e.message}")
            null
        }
    }

    private fun decodeSync(data: ByteArray, length: Int, ptsUs: Long) {
        val c = codec ?: return
        ensureDrainTimer()
        try {
            val waitStartNs = System.nanoTime()
            drainOutput(c)
            var inIdx = c.dequeueInputBuffer(0L)
            if (inIdx < 0) {
                val deadline = SystemClock.elapsedRealtime() + INPUT_WAIT_DEADLINE_MS
                while (inIdx < 0 && SystemClock.elapsedRealtime() < deadline) {
                    drainOutput(c)
                    inIdx = c.dequeueInputBuffer(INPUT_POLL_TIMEOUT_US)
                }
            }
            val waitedUs = (System.nanoTime() - waitStartNs) / 1000L
            inputWaitTotalUs += waitedUs
            if (waitedUs > inputWaitMaxUs) inputWaitMaxUs = waitedUs
            inputFrameCount++

            if (inIdx >= 0) {
                val buf = c.getInputBuffer(inIdx)
                if (buf != null) {
                    buf.clear()
                    if (length > buf.remaining()) {
                        c.queueInputBuffer(inIdx, 0, 0, ptsUs, 0)
                        Log.w(tag, "Dropping oversized NAL unit: $length bytes (cap=${buf.remaining()})")
                    } else {
                        buf.put(data, 0, length)
                        c.queueInputBuffer(inIdx, 0, length, ptsUs, 0)
                    }
                } else {
                    c.queueInputBuffer(inIdx, 0, 0, ptsUs, 0)
                }
            } else {
                Log.e(tag, "Decoder input stalled for ${INPUT_WAIT_DEADLINE_MS} ms; reinitialising codec")
                initSync(currentWidth, currentHeight, currentMimeType)
                return
            }
            drainOutput(c)
        } catch (e: MediaCodec.CodecException) {
            Log.e(tag, "CodecException: ${e.message} recoverable=${e.isRecoverable}")
            if (e.isRecoverable) {
                try {
                    c.reset()
                } catch (_: Exception) {
                }
                initSync(currentWidth, currentHeight, currentMimeType)
            } else {
                releaseSync()
            }
        } catch (e: IllegalStateException) {
            Log.e(tag, "IllegalState in decodeSync: ${e.message} — reinitialising")
            initSync(currentWidth, currentHeight, currentMimeType)
        } catch (e: Exception) {
            Log.e(tag, "decodeSync error: ${e.message}")
        }
    }

    private fun drainOutput(c: MediaCodec) {
        var idx = c.dequeueOutputBuffer(bufferInfo, 0L)
        while (true) {
            when {
                idx >= 0 -> {
                    c.releaseOutputBuffer(idx, true)
                    updateFps()
                    idx = c.dequeueOutputBuffer(bufferInfo, 0L)
                }
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val outFormat = try {
                        c.outputFormat
                    } catch (_: Exception) {
                        null
                    }
                    Log.i(tag, "Output format changed [$codecName]: $outFormat")
                    idx = c.dequeueOutputBuffer(bufferInfo, 0L)
                }
                else -> break
            }
        }
    }

    private fun releaseSync() {
        drainTimerActive = false
        pacerScheduled = false
        try {
            codec?.stop()
        } catch (_: Exception) {
        }
        try {
            codec?.release()
        } catch (e: Exception) {
            Log.e(tag, "releaseSync: ${e.message}")
        } finally {
            codec = null
            isConfigured = false
            resetTelemetry()
        }
    }

    private fun resetTelemetry() {
        frameCount = 0L
        lastFpsTs = SystemClock.elapsedRealtime()
        inputWaitTotalUs = 0L
        inputWaitMaxUs = 0L
        inputFrameCount = 0L
        maxQueueDepth = 0
        statsMaxJitterMs = 0.0
    }

    private fun updateFps() {
        frameCount++
        val now = SystemClock.elapsedRealtime()
        val elapsedMs = now - lastFpsTs
        if (elapsedMs >= 1000L) {
            val fps = ((frameCount * 1000L) / elapsedMs).toInt()
            currentFps = fps
            val avgWaitMs = if (inputFrameCount > 0) (inputWaitTotalUs / inputFrameCount) / 1000.0 else 0.0
            val maxWaitMs = inputWaitMaxUs / 1000.0
            Log.d(
                tag,
                String.format(
                    "stats [%s]: fps=%d inWaitAvg=%.2fms inWaitMax=%.2fms jitterMax=%.1fms paceBuf=%.0fms paceQ=%d maxQueue=%d",
                    codecName, fps, avgWaitMs, maxWaitMs, statsMaxJitterMs, activeJitterMs, paceQueue.size, maxQueueDepth
                )
            )
            frameCount = 0L
            lastFpsTs = now
            inputWaitTotalUs = 0L
            inputWaitMaxUs = 0L
            inputFrameCount = 0L
            maxQueueDepth = 0
            statsMaxJitterMs = 0.0
        }
    }

    companion object {
        private const val DRAIN_INTERVAL_MS = 8L
        private const val DRAIN_IDLE_TIMEOUT_MS = 250L
        private const val INPUT_POLL_TIMEOUT_US = 2_000L
        private const val INPUT_WAIT_DEADLINE_MS = 250L
        private const val MIN_INPUT_BUFFER_BYTES = 1024 * 1024
        private const val MAX_INPUT_BUFFER_BYTES = 2 * 1024 * 1024
        private const val MAX_POOLED_BUFFER_BYTES = 1024 * 1024
        private const val MAX_POOL_SIZE = 16
        private const val QUEUE_WARN_THRESHOLD = 16

        // Adaptive compressed-frame jitter pacing constants
        private const val OFFSET_WINDOW_NS = 2_500_000_000L
        private const val JITTER_ENGAGE_NS = 25_000_000L
        private const val MAX_VALID_JITTER_NS = 250_000_000L
        private const val JITTER_SAFETY_MARGIN_MS = 18.0
        private const val MAX_JITTER_BUFFER_MS = 150.0
        private const val MAX_HOLD_NS = 200_000_000L
        private const val MAX_HOLD_MS = 200L
        private const val JITTER_DECAY_HOLD_NS = 4_000_000_000L
        private const val JITTER_DECAY_STEP_MS = 12.0
        private const val EARLY_DISPATCH_NS = 1_500_000L
        private const val MAX_PACE_QUEUE_FRAMES = 24
    }
}
