package com.mioppo.watchcam.bridge

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import com.mioppo.watchcam.proto.WatchAgentProtocol
import de.robv.android.xposed.XposedBridge
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hardware H.264 (video/avc) encoder matching OPPO Camera's Lbr/c (WatchAgentCodec).
 * Exposes an input Surface that plugs directly into Xiaomi Camera's RCS codec_surface,
 * and writes OPPO Watch framed H.264 NAL units into the OAF StreamTransfer pipe.
 */
class WatchH264Encoder(
    private val width: Int,
    private val height: Int,
    private val bitRate: Int,
    private val fps: Int,
    private val iFrameInterval: Int,
    private val useExtendedHeader: Boolean,
    private val streamOutputProvider: () -> OutputStream?,
    private val zoomProvider: () -> Float
) {
    companion object {
        private const val TAG = "MiOppoBridge-H264"
    }

    private var codec: MediaCodec? = null
    private var codecThread: HandlerThread? = null
    private var spsPps: ByteArray? = null
    private val running = AtomicBoolean(false)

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
                        XposedBridge.log("$TAG: output frame error: ${t.message}")
                    } finally {
                        try {
                            mc.releaseOutputBuffer(index, false)
                        } catch (_: Throwable) {
                        }
                    }
                }

                override fun onError(mc: MediaCodec, e: MediaCodec.CodecException) {
                    XposedBridge.log("$TAG: MediaCodec error: ${e.message}")
                }

                override fun onOutputFormatChanged(mc: MediaCodec, format: MediaFormat) {
                    XposedBridge.log("$TAG: output format changed: $format")
                }
            }, handler)

            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = encoder.createInputSurface()
            encoder.start()

            codec = encoder
            inputSurface = surface
            XposedBridge.log("$TAG: H.264 encoder started (${finalW}x${finalH}@${fps}fps, bitrate=$bitRate)")
            return surface
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: Failed to start H.264 encoder: ${t.message}")
            XposedBridge.log(t)
            stop()
            return null
        }
    }

    private fun writeFramedPacket(nalPayload: ByteArray, ptsUs: Long) {
        val os = streamOutputProvider() ?: return
        val packet = if (useExtendedHeader) {
            WatchAgentProtocol.frameH264WithInfo(nalPayload, zoomProvider(), ptsUs)
        } else {
            WatchAgentProtocol.frameH264Legacy(nalPayload)
        }
        try {
            os.write(packet)
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: stream write failed: ${t.message}")
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        try {
            codec?.signalEndOfInputStream()
        } catch (_: Throwable) {
        }
        try {
            codec?.stop()
        } catch (_: Throwable) {
        }
        try {
            codec?.release()
        } catch (_: Throwable) {
        }
        codec = null
        try {
            inputSurface?.release()
        } catch (_: Throwable) {
        }
        inputSurface = null
        spsPps = null
        codecThread?.quitSafely()
        codecThread = null
        XposedBridge.log("$TAG: H.264 encoder stopped")
    }
}
