package com.mioppo.watchcam.bridge

import android.content.Context
import android.os.ParcelFileDescriptor
import com.mioppo.watchcam.proto.WatchAgentProtocol
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.io.OutputStream
import java.lang.reflect.Proxy

/**
 * Coordinates an active OPPO Watch <-> Xiaomi Camera preview session inside OPPO Health's process.
 *
 * Pipeline:
 *   Xiaomi Camera (RCS Direct Surface, target_ability_level=3)
 *     -> WatchH264Encoder.inputSurface (MediaCodec video/avc)
 *     -> WatchAgentProtocol.frameH264WithInfo / frameH264Legacy
 *     -> ParcelFileDescriptor Pipe -> OAF StreamTransfer.send(peerAgent, inputStream, 32768)
 *     -> OPPO Watch Camera Assistant
 */
class OppoWatchCameraSession(
    private val context: Context,
    private val hostClassLoader: ClassLoader,
    private val sendControlBytes: (channelId: Int, data: ByteArray) -> Unit,
    private val openOafStream: (inputStream: ParcelFileDescriptor.AutoCloseInputStream) -> Unit
) {
    companion object {
        private const val TAG = "MiOppoBridge-Session"
    }

    private var encoder: WatchH264Encoder? = null
    private var rcsClient: XiaomiCameraRcsClient? = null
    private var pipeOut: ParcelFileDescriptor.AutoCloseOutputStream? = null
    private var pipeIn: ParcelFileDescriptor.AutoCloseInputStream? = null

    @Volatile
    private var currentZoom: Float = 1.0f

    fun onWatchControlPacket(channelId: Int, packet: ByteArray) {
        val cmdId = WatchAgentProtocol.parseControlCmdId(packet)
        val payload = WatchAgentProtocol.parseControlPayload(packet)
        XposedBridge.log("$TAG: recv ch=$channelId cmd=$cmdId len=${payload.size}")

        when (cmdId) {
            WatchAgentProtocol.CMD_WATCH_CONNECT_PREVIEW -> {
                val cfg = WatchAgentProtocol.decodeWatchConnectPreview(payload)
                XposedBridge.log("$TAG: WatchConnectPreview ${cfg.previewWidth}x${cfg.previewHeight} " +
                    "fps=${cfg.frameRate} br=${cfg.bitRate} devType=${cfg.deviceType}")
                startPreviewBridge(cfg)
            }
            WatchAgentProtocol.CMD_WATCH_CAPTURE -> {
                val countDown = WatchAgentProtocol.decodeSingleIntField(payload, 1)
                XposedBridge.log("$TAG: WatchCapture countDown=$countDown")
                if (countDown > 0) {
                    rcsClient?.setTimerDuration(countDown)
                }
                rcsClient?.triggerShutter()
            }
            WatchAgentProtocol.CMD_WATCH_ZOOM -> {
                val zoomCmd = WatchAgentProtocol.decodeSingleIntField(payload, 1)
                XposedBridge.log("$TAG: WatchZoom cmd=$zoomCmd")
                rcsClient?.adjustZoom(zoomCmd > 0)
            }
            WatchAgentProtocol.CMD_WATCH_COUNTDOWN -> {
                val seconds = WatchAgentProtocol.decodeSingleIntField(payload, 1)
                XposedBridge.log("$TAG: WatchCountDown seconds=$seconds")
                rcsClient?.setTimerDuration(seconds)
            }
            WatchAgentProtocol.CMD_WATCH_RESTORE_PREVIEW -> {
                XposedBridge.log("$TAG: WatchRestorePreview")
                sendCameraReady(true)
            }
        }
    }

    @Synchronized
    private fun startPreviewBridge(cfg: WatchAgentProtocol.WatchConnectPreview) {
        stop()

        // 1. Reply to watch with CameraConnectPreviewMessage (cmd=1)
        val alignedW = ((cfg.previewWidth / 16) * 16).coerceAtLeast(160)
        val alignedH = ((cfg.previewHeight / 16) * 16).coerceAtLeast(160)
        val connectResp = WatchAgentProtocol.encodeCameraConnectPreview(
            codecWidth = alignedW,
            codecHeight = alignedH,
            orientation = 90,
            defaultZoomValue = currentZoom,
            supportFullScreen = true
        )
        sendControlBytes(
            WatchAgentProtocol.CHANNEL_CONTROL,
            WatchAgentProtocol.wrapControlPacket(WatchAgentProtocol.CMD_CAMERA_CONNECT_PREVIEW, connectResp)
        )

        // 2. Create PFD pipe and kick off OAF StreamTransfer
        try {
            val pipe = ParcelFileDescriptor.createPipe()
            pipeIn = ParcelFileDescriptor.AutoCloseInputStream(pipe[0])
            pipeOut = ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])
            openOafStream(pipeIn!!)
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: Failed to create OAF stream pipe: ${t.message}")
            XposedBridge.log(t)
        }

        // 3. Start hardware H.264 encoder
        val useExtended = cfg.deviceType >= 2 || cfg.supportPreviewExitOptimize
        val enc = WatchH264Encoder(
            width = alignedW,
            height = alignedH,
            bitRate = cfg.bitRate,
            fps = cfg.frameRate,
            iFrameInterval = cfg.frameInterval,
            useExtendedHeader = useExtended,
            streamOutputProvider = { pipeOut },
            zoomProvider = { currentZoom }
        )
        val inputSurface = enc.start()
        if (inputSurface == null) {
            XposedBridge.log("$TAG: H264 encoder surface is null, aborting preview bridge")
            stop()
            return
        }
        encoder = enc

        // 4. Bind Xiaomi Camera RCS and stream directly into encoder's inputSurface
        val client = XiaomiCameraRcsClient(context, object : XiaomiCameraRcsClient.Listener {
            override fun onCameraReady() {
                sendCameraReady(true)
            }

            override fun onCameraDisconnected() {
                sendCameraReady(false)
            }

            override fun onZoomRatioChanged(zoomRatio: Float) {
                currentZoom = zoomRatio
            }

            override fun onCameraFacingChanged(facing: Int) = Unit
            override fun onRecordingStateChanged(state: Int) = Unit
        })
        rcsClient = client
        client.connectAndStartStreaming(inputSurface, alignedW, alignedH, cfg.frameRate)
        sendCameraReady(true)
    }

    private fun sendCameraReady(ready: Boolean) {
        val body = WatchAgentProtocol.encodeCameraConfigState(ready)
        sendControlBytes(
            WatchAgentProtocol.CHANNEL_CONTROL,
            WatchAgentProtocol.wrapControlPacket(WatchAgentProtocol.CMD_CAMERA_CONFIG_STATE, body)
        )
    }

    @Synchronized
    fun stop() {
        rcsClient?.stopAndDisconnect()
        rcsClient = null
        encoder?.stop()
        encoder = null
        try {
            pipeOut?.close()
        } catch (_: Throwable) {
        }
        try {
            pipeIn?.close()
        } catch (_: Throwable) {
        }
        pipeOut = null
        pipeIn = null
        XposedBridge.log("$TAG: Session stopped")
    }

    /**
     * Helper to start OAF StreamTransfer.send(peerAgent, inputStream, 32768) using
     * OPPO Health's embedded com.heytap.accessory.stream.StreamTransfer classes via reflection.
     */
    fun invokeOafStreamTransfer(baseJobAgent: Any, peerAgent: Any, inputStream: ParcelFileDescriptor.AutoCloseInputStream) {
        try {
            val initClass = XposedHelpers.findClass(
                "com.heytap.accessory.stream.StreamInitializer",
                hostClassLoader
            )
            XposedHelpers.callStaticMethod(initClass, "initialize", context.applicationContext)

            val listenerClass = XposedHelpers.findClass(
                "com.heytap.accessory.stream.StreamTransfer\$EventListener",
                hostClassLoader
            )
            val listenerProxy = Proxy.newProxyInstance(hostClassLoader, arrayOf(listenerClass)) { _, method, args ->
                XposedBridge.log("$TAG: StreamTransfer.${method.name}(${args?.joinToString()})")
                null
            }

            val stClass = XposedHelpers.findClass(
                "com.heytap.accessory.stream.StreamTransfer",
                hostClassLoader
            )
            val st = XposedHelpers.newInstance(stClass, baseJobAgent, listenerProxy)
            val transId = XposedHelpers.callMethod(
                st,
                "send",
                peerAgent,
                inputStream,
                WatchAgentProtocol.STREAM_CHUNK_SIZE
            )
            XposedBridge.log("$TAG: StreamTransfer.send started transId=$transId")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: invokeOafStreamTransfer failed: ${t.message}")
            XposedBridge.log(t)
        }
    }
}
