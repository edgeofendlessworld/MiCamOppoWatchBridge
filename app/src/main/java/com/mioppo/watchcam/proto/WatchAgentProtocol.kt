package com.mioppo.watchcam.proto

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * Exact wire-level implementation of OPPO Camera's WatchAgentProto (com.oplus.camera.watch.proto)
 * and Lbr/j packet framing extracted from com.oplus.camera 7.016.29.
 *
 * Control channel (OAF channel 104):
 *   [0x00, cmdId] + proto3Bytes
 *
 * Preview H.264 stream (OAF StreamTransfer pipe, chunkSize = 32768):
 *   Legacy 6-byte header:  [0x00, 0x03] + bigEndianInt(len) + nalBytes
 *   Extended 18-byte hdr:  [0x00, 0x03] + bigEndianInt(floatToIntBits(zoom))
 *                          + bigEndianLong(ptsUs) + bigEndianInt(len) + nalBytes
 */
object WatchAgentProtocol {

    const val OAF_URN = "app:camera.helper.provider:2.0"
    const val CHANNEL_CONTROL = 104
    const val CHANNEL_STREAM = 110
    const val STREAM_CHUNK_SIZE = 32768

    // Command IDs (Watch -> Phone)
    const val CMD_WATCH_CONNECT_PREVIEW = 1
    const val CMD_WATCH_CAPTURE = 5
    const val CMD_WATCH_RECORD = 6
    const val CMD_CAMERA_RECORD = 6
    const val CMD_WATCH_ZOOM = 23
    const val CMD_WATCH_MIRROR = 24
    const val CMD_WATCH_COUNTDOWN = 25
    const val CMD_WATCH_FULLSCREEN = 28
    const val CMD_WATCH_GESTURE_SWITCH = 30
    const val CMD_WATCH_RESTORE_PREVIEW = 32
    const val CMD_WATCH_TOUCH_PREVENTION = 33

    // Command IDs (Phone -> Watch)
    const val CMD_CAMERA_CONNECT_PREVIEW = 1
    const val CMD_CAMERA_CONFIG_STATE = 26

    data class WatchConnectPreview(
        val previewWidth: Int = 360,
        val previewHeight: Int = 360,
        val bitRate: Int = 800_000,
        val frameInterval: Int = 1,
        val frameRate: Int = 20,
        val isNeedLauncherCamera: Boolean = true,
        val captureQuality: Int = 85,
        val singlePackageSize: Int = 1024,
        val singlePackageDelay: Int = 0,
        val deviceType: Int = 0,
        val isMirror: Boolean = false,
        val isFullScreen: Boolean = false,
        val gesturePhotoStatus: Int = 0,
        val supportPreviewExitOptimize: Boolean = false,
        val touchPreventionStatus: Int = 0
    )

    fun wrapControlPacket(cmdId: Int, protoPayload: ByteArray): ByteArray {
        val out = ByteArray(2 + protoPayload.size)
        out[0] = 0x00
        out[1] = (cmdId and 0xFF).toByte()
        System.arraycopy(protoPayload, 0, out, 2, protoPayload.size)
        return out
    }

    fun parseControlCmdId(packet: ByteArray): Int {
        if (packet.size < 2) return -1
        return packet[1].toInt() and 0xFF
    }

    fun parseControlPayload(packet: ByteArray): ByteArray {
        if (packet.size <= 2) return ByteArray(0)
        return packet.copyOfRange(2, packet.size)
    }

    /** Lbr/j.a([B)[B -> 6-byte header [0x00, 0x03, len(4B BE)] + data */
    fun frameH264Legacy(data: ByteArray): ByteArray {
        val out = ByteArray(6 + data.size)
        out[0] = 0x00
        out[1] = 0x03
        writeIntBE(out, 2, data.size)
        System.arraycopy(data, 0, out, 6, data.size)
        return out
    }

    /** Lbr/j.b([BFJ)[B -> 18-byte header [0x00, 0x03, zoom(4B BE), ptsUs(8B BE), len(4B BE)] + data */
    fun frameH264WithInfo(data: ByteArray, zoom: Float, ptsUs: Long): ByteArray {
        val out = ByteArray(18 + data.size)
        out[0] = 0x00
        out[1] = 0x03
        writeIntBE(out, 2, java.lang.Float.floatToIntBits(zoom))
        writeLongBE(out, 6, ptsUs)
        writeIntBE(out, 14, data.size)
        System.arraycopy(data, 0, out, 18, data.size)
        return out
    }

    fun decodeWatchConnectPreview(payload: ByteArray): WatchConnectPreview {
        var previewWidth = 360
        var previewHeight = 360
        var bitRate = 800_000
        var frameInterval = 1
        var frameRate = 20
        var isNeedLauncherCamera = true
        var captureQuality = 85
        var singlePackageSize = 1024
        var singlePackageDelay = 0
        var deviceType = 0
        var isMirror = false
        var isFullScreen = false
        var gesturePhotoStatus = 0
        var supportPreviewExitOptimize = false
        var touchPreventionStatus = 0

        val r = ProtoReader(payload)
        while (r.hasRemaining()) {
            val tag = r.readVarint().toInt()
            val fieldNum = tag ushr 3
            val wireType = tag and 0x07
            if (wireType == 0) {
                val v = r.readVarint()
                when (fieldNum) {
                    1 -> previewWidth = v.toInt()
                    2 -> previewHeight = v.toInt()
                    3 -> bitRate = v.toInt()
                    4 -> frameInterval = v.toInt()
                    5 -> frameRate = v.toInt()
                    6 -> isNeedLauncherCamera = v != 0L
                    7 -> captureQuality = v.toInt()
                    8 -> singlePackageSize = v.toInt()
                    9 -> singlePackageDelay = v.toInt()
                    10 -> deviceType = v.toInt()
                    11 -> isMirror = v != 0L
                    12 -> isFullScreen = v != 0L
                    13 -> gesturePhotoStatus = v.toInt()
                    14 -> supportPreviewExitOptimize = v != 0L
                    15 -> touchPreventionStatus = v.toInt()
                }
            } else {
                r.skipField(wireType)
            }
        }
        return WatchConnectPreview(
            previewWidth = if (previewWidth > 0) previewWidth else 360,
            previewHeight = if (previewHeight > 0) previewHeight else 360,
            bitRate = if (bitRate > 0) bitRate else 800_000,
            frameInterval = if (frameInterval > 0) frameInterval else 1,
            frameRate = if (frameRate > 0) frameRate else 20,
            isNeedLauncherCamera = isNeedLauncherCamera,
            captureQuality = captureQuality,
            singlePackageSize = singlePackageSize,
            singlePackageDelay = singlePackageDelay,
            deviceType = deviceType,
            isMirror = isMirror,
            isFullScreen = isFullScreen,
            gesturePhotoStatus = gesturePhotoStatus,
            supportPreviewExitOptimize = supportPreviewExitOptimize,
            touchPreventionStatus = touchPreventionStatus
        )
    }

    fun decodeSingleIntField(payload: ByteArray, targetField: Int = 1): Int {
        val r = ProtoReader(payload)
        while (r.hasRemaining()) {
            val tag = r.readVarint().toInt()
            val fieldNum = tag ushr 3
            val wireType = tag and 0x07
            if (wireType == 0) {
                val v = r.readVarint().toInt()
                if (fieldNum == targetField) return v
            } else {
                r.skipField(wireType)
            }
        }
        return 0
    }

    /**
     * CameraConnectPreviewMessage:
     * 1: string currentMode
     * 2: string currentModeName
     * 3: repeated string photoModeList
     * 4: int32 codecWidth
     * 5: int32 codecHeight
     * 6: int32 orientation
     * 7: float defaultZoomValue
     * 8: bool supportFullScreen
     * 9: int32 gesturePhotoStatus
     * 10: bool supportPreviewExitOptimize
     * 11: int32 touchPreventionStatus
     */
    fun encodeCameraConnectPreview(
        currentMode: String = "common",
        currentModeName: String = "Photo",
        photoModeList: List<String> = listOf("common", "commonVideo"),
        codecWidth: Int,
        codecHeight: Int,
        orientation: Int = 90,
        defaultZoomValue: Float = 1.0f,
        supportFullScreen: Boolean = true
    ): ByteArray {
        val w = ProtoWriter()
        w.writeString(1, currentMode)
        w.writeString(2, currentModeName)
        for (m in photoModeList) {
            w.writeString(3, m)
        }
        w.writeInt32(4, codecWidth)
        w.writeInt32(5, codecHeight)
        w.writeInt32(6, orientation)
        w.writeFloat(7, defaultZoomValue)
        w.writeBool(8, supportFullScreen)
        w.writeBool(10, true)
        return w.toByteArray()
    }

    /** CameraConfigStateMessage: 1: bool isReady */
    fun encodeCameraConfigState(isReady: Boolean): ByteArray {
        val w = ProtoWriter()
        w.writeBool(1, isReady)
        return w.toByteArray()
    }

    /**
     * CameraRecordMessage (cmd=6):
     * 1: int32 videoState (1=start, 2=pause, 3=resume, 6=stop, 7=syncTime)
     * 2: int64 recordTime
     */
    fun encodeCameraRecord(videoState: Int, recordTimeMs: Long = 0L): ByteArray {
        val w = ProtoWriter()
        w.writeInt32(1, videoState)
        if (recordTimeMs > 0L) {
            w.writeInt64(2, recordTimeMs)
        }
        return w.toByteArray()
    }

    private fun writeIntBE(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value ushr 24).toByte()
        buf[offset + 1] = (value ushr 16).toByte()
        buf[offset + 2] = (value ushr 8).toByte()
        buf[offset + 3] = value.toByte()
    }

    private fun writeLongBE(buf: ByteArray, offset: Int, value: Long) {
        buf[offset] = (value ushr 56).toByte()
        buf[offset + 1] = (value ushr 48).toByte()
        buf[offset + 2] = (value ushr 40).toByte()
        buf[offset + 3] = (value ushr 32).toByte()
        buf[offset + 4] = (value ushr 24).toByte()
        buf[offset + 5] = (value ushr 16).toByte()
        buf[offset + 6] = (value ushr 8).toByte()
        buf[offset + 7] = value.toByte()
    }

    private class ProtoWriter {
        private val out = ByteArrayOutputStream()

        fun writeVarint(v: Long) {
            var x = v
            while ((x and -128L) != 0L) {
                out.write(((x and 127L) or 128L).toInt())
                x = x ushr 7
            }
            out.write((x and 127L).toInt())
        }

        fun writeTag(fieldNum: Int, wireType: Int) {
            writeVarint(((fieldNum shl 3) or wireType).toLong())
        }

        fun writeInt32(fieldNum: Int, v: Int) {
            if (v == 0) return
            writeTag(fieldNum, 0)
            writeVarint(v.toLong())
        }

        fun writeBool(fieldNum: Int, v: Boolean) {
            if (!v) return
            writeTag(fieldNum, 0)
            writeVarint(1L)
        }

        fun writeFloat(fieldNum: Int, v: Float) {
            if (v == 0f) return
            writeTag(fieldNum, 5)
            val bits = java.lang.Float.floatToIntBits(v)
            out.write(bits and 0xFF)
            out.write((bits ushr 8) and 0xFF)
            out.write((bits ushr 16) and 0xFF)
            out.write((bits ushr 24) and 0xFF)
        }

        fun writeInt64(fieldNum: Int, value: Long) {
            if (value == 0L) return
            writeTag(fieldNum, 0)
            writeVarint(value)
        }

        fun writeString(fieldNum: Int, s: String) {
            if (s.isEmpty()) return
            val bytes = s.toByteArray(StandardCharsets.UTF_8)
            writeTag(fieldNum, 2)
            writeVarint(bytes.size.toLong())
            out.write(bytes)
        }

        fun toByteArray(): ByteArray = out.toByteArray()
    }

    private class ProtoReader(private val buf: ByteArray) {
        private var pos = 0

        fun hasRemaining(): Boolean = pos < buf.size

        fun readVarint(): Long {
            var result = 0L
            var shift = 0
            while (pos < buf.size && shift < 64) {
                val b = buf[pos++].toInt()
                result = result or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            return result
        }

        fun skipField(wireType: Int) {
            when (wireType) {
                0 -> readVarint()
                1 -> pos = minOf(buf.size, pos + 8)
                2 -> {
                    val len = readVarint().toInt()
                    pos = minOf(buf.size, pos + maxOf(0, len))
                }
                5 -> pos = minOf(buf.size, pos + 4)
                else -> pos = buf.size
            }
        }
    }
}
