package com.mioppo.watchcam.bridge

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import com.mioppo.watchcam.BridgeLog
import com.mioppo.watchcam.proto.WatchAgentProtocol
import java.io.OutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hardware H.264 (video/avc) encoder matching OPPO Camera's Lbr/c (WatchAgentCodec).
 * Uses a bounded drop-oldest queue + dedicated writer thread so a stalled OAF pipe
 * can NEVER block the MediaCodec callback thread or crash Xiaomi Camera.
 */
class WatchH264Encoder(
    private val width: Int,
    private val height: Int,
    private val bitRate: Int,
    private val fps: Int,
    private val iFrameInterval: Int,
    private val useExtendedHeader: Boolean,
    private val streamOutputProvider: () -> OutputStream?,
    private val zoomProvider: () -> Float,
    private val onStreamBroken: () -> Unit = {}
) {
    companion object {
        private const val TAG = "MiOppoBridge-H264"
        private const val MAX_QUEUED_FRAMES = 4
        private const val WRITE_STALL_TIMEOUT_MS = 3500L
    }

    private var codec: MediaCodec? = null
    private var codecThread: HandlerThread? = null
    private var writerThread: Thread? = null
    private var watchdogThread: Thread? = null
    private val frameQueue = ArrayBlockingQueue<ByteArray>(MAX_QUEUED_FRAMES)
    private var spsPps: ByteArray? = null
    private val running = AtomicBoolean(false)
    @Volatile
    private var writeStartMs: Long = 0L
    private var framesSent = 0L
    private var framesDropped = 0L

    var inputSurface: Surface? = null
        private set

    fun start(): Surface? {
        if (!running.compareAndSet(false, true)) return inputSurface

        val alignedW = (width / 16) * 16
        val alignedH = (height / 16) * 16
        val finalW = if (alignedW >= 64) alignedW else 352
        val finalH = if (alignedH >= 64) alignedH else 352

        try {
            val thread = HandlerThread("MiOppoWatchCodec").apply { start() }
            codecThread = thread
            val handler = Handler(thread.looper)

            val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, finalW, finalH).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitRate.coerceIn(200_000, 4_000_000))
                setInteger(MediaFormat.KEY_FRAME_RATE, fps.coerceIn(10, 30))
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameInterval.coerceIn(1, 5))
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
            }

            encoder.setCallback(object : MediaCodec.Callback() {
                override fun onInputBufferAvailable(mc: MediaCodec, index: Int) = Unit

                override fun onOutputBufferAvailable(
                    mc: MediaCodec,
                    index: Int,
                    info: MediaCodec.BufferInfo
                ) {
                    if (!running.get()) return
                    try {
                        val buf = mc.getOutputBuffer(index)
                        if (buf != null && info.size > 0) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            val raw = ByteArray(info.size)
                            buf.get(raw)

                            if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                                spsPps = raw
                            } else {
                                val isKeyFrame = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                val payload = if (isKeyFrame && spsPps != null) {
                                    val cfg = spsPps!!
                                    ByteArray(cfg.size + raw.size).also {
                                        System.arraycopy(cfg, 0, it, 0, cfg.size)
                                        System.arraycopy(raw, 0, it, cfg.size, raw.size)
                                    }
                                } else {
                                    raw
                                }
                                writeFramedPacket(payload, info.presentationTimeUs)
                            }
                        }
                    } catch (t: Throwable) {
                        BridgeLog.e(TAG, "output frame error: ${t.message}")
                    } finally {
                        try {
                            mc.releaseOutputBuffer(index, false)
                        } catch (_: Throwable) {
                        }
                    }
                }

                override fun onError(mc: MediaCodec, e: MediaCodec.CodecException) {
                    BridgeLog.e(TAG, "MediaCodec error: ${e.message}")
                }

                override fun onOutputFormatChanged(mc: MediaCodec, format: MediaFormat) {
                    BridgeLog.d(TAG, "output format changed: $format")
                }
            }, handler)

            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = encoder.createInputSurface()
            encoder.start()

            codec = encoder
            inputSurface = surface
            startWriterThread()
            BridgeLog.d(TAG, "H.264 encoder started (${finalW}x${finalH}@${fps}fps, bitrate=$bitRate)")
            return surface
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "Failed to start H.264 encoder: ${t.message}", t)
            stop()
            return null
        }
    }

    private fun startWriterThread() {
        frameQueue.clear()
        val wt = Thread({
            while (running.get()) {
                val packet = try {
                    frameQueue.poll(250, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                } ?: continue

                val os = streamOutputProvider()
                if (os == null) {
                    if (running.get()) {
                        BridgeLog.d(TAG, "Stream output closed, notifying session")
                        onStreamBroken()
                    }
                    break
                }
                try {
                    writeStartMs = android.os.SystemClock.uptimeMillis()
                    os.write(packet)
                    writeStartMs = 0L
                    framesSent++
                    if (framesSent == 1L || framesSent % 60L == 0L) {
                        BridgeLog.d(
                            TAG,
                            "Sent H.264 frame #$framesSent (bytes=${packet.size}, dropped=$framesDropped, ext=$useExtendedHeader)"
                        )
                    }
                } catch (t: Throwable) {
                    writeStartMs = 0L
                    if (running.get()) {
                        BridgeLog.e(TAG, "stream write failed (broken pipe): ${t.message}")
                        onStreamBroken()
                    }
                    break
                }
            }
        }, "MiOppoStreamWriter")
        wt.isDaemon = true
        wt.start()
        writerThread = wt

        // Watchdog detects when the watch backgrounds/freezes and stops draining the OAF pipe
        val wd = Thread({
            while (running.get()) {
                try {
                    Thread.sleep(1000L)
                } catch (_: InterruptedException) {
                    break
                }
                val start = writeStartMs
                if (start > 0L && android.os.SystemClock.uptimeMillis() - start > WRITE_STALL_TIMEOUT_MS) {
                    BridgeLog.d(TAG, "OAF pipe write stalled > ${WRITE_STALL_TIMEOUT_MS}ms (watch backgrounded?), closing stream")
                    writeStartMs = 0L
                    try { streamOutputProvider()?.close() } catch (_: Throwable) {}
                    if (running.get()) {
                        onStreamBroken()
                    }
                    break
                }
            }
        }, "MiOppoStreamWatchdog")
        wd.isDaemon = true
        wd.start()
        watchdogThread = wd
    }

    private fun writeFramedPacket(nalPayload: ByteArray, ptsUs: Long) {
        if (!running.get()) return
        val packet = if (useExtendedHeader) {
            WatchAgentProtocol.frameH264WithInfo(nalPayload, zoomProvider(), ptsUs)
        } else {
            WatchAgentProtocol.frameH264Legacy(nalPayload)
        }
        if (!frameQueue.offer(packet)) {
            frameQueue.poll()
            frameQueue.offer(packet)
            framesDropped++
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        writeStartMs = 0L
        frameQueue.clear()
        val wt = writerThread
        writerThread = null
        if (wt != null && Thread.currentThread() !== wt) {
            try { wt.interrupt() } catch (_: Throwable) {}
        }
        val wd = watchdogThread
        watchdogThread = null
        if (wd != null && Thread.currentThread() !== wd) {
            try { wd.interrupt() } catch (_: Throwable) {}
        }
        try { codec?.signalEndOfInputStream() } catch (_: Throwable) {}
        try { codec?.stop() } catch (_: Throwable) {}
        try { codec?.release() } catch (_: Throwable) {}
        codec = null
        try { inputSurface?.release() } catch (_: Throwable) {}
        inputSurface = null
        spsPps = null
        codecThread?.quitSafely()
        codecThread = null
        BridgeLog.d(TAG, "H.264 encoder stopped (sent=$framesSent, dropped=$framesDropped)")
    }
}
