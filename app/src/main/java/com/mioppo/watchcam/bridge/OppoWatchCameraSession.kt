package com.mioppo.watchcam.bridge

import android.content.Context
import android.content.Intent
import android.os.ParcelFileDescriptor
import com.mioppo.watchcam.BridgeLog
import com.mioppo.watchcam.hooks.XiaomiCameraHook
import com.mioppo.watchcam.proto.WatchAgentProtocol
import java.io.InputStream
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

/**
 * Coordinates an active OPPO Watch <-> Xiaomi Camera preview session inside OPPO Health's process.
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
    private var lastConnectConfig: WatchAgentProtocol.WatchConnectPreview? = null
    private val sessionGen = AtomicInteger(0)

    @Volatile
    private var currentZoom: Float = 1.0f

    @Volatile
    private var currentWatchMode: String = "common"

    @Volatile
    private var currentCodecW: Int = 464

    @Volatile
    private var currentCodecH: Int = 464

    @Volatile
    private var isRecording: Boolean = false

    @Volatile
    private var recordStartMs: Long = 0L

    private var recordTimerThread: Thread? = null

    fun onWatchControlPacket(channelId: Int, packet: ByteArray) {
        val cmdId = WatchAgentProtocol.parseControlCmdId(packet)
        val payload = WatchAgentProtocol.parseControlPayload(packet)
        BridgeLog.i(TAG, "recv ch=$channelId cmd=$cmdId len=${payload.size}")

        when (cmdId) {
            WatchAgentProtocol.CMD_WATCH_CONNECT_PREVIEW -> {
                val cfg = WatchAgentProtocol.decodeWatchConnectPreview(payload)
                BridgeLog.i(
                    TAG,
                    "WatchConnectPreview ${cfg.previewWidth}x${cfg.previewHeight} " +
                        "fps=${cfg.frameRate} br=${cfg.bitRate} devType=${cfg.deviceType}"
                )
                startPreviewBridge(cfg)
            }
            WatchAgentProtocol.CMD_WATCH_CAPTURE -> {
                val countDown = WatchAgentProtocol.decodeSingleIntField(payload, 1)
                BridgeLog.i(TAG, "WatchCapture countDown=$countDown")
                val changed = rcsClient?.setTimerDuration(countDown) == true
                if (changed) {
                    // Give CameraAgentProvider's FreshLiveData.postValue a brief moment to apply on main thread
                    try { Thread.sleep(80L) } catch (_: InterruptedException) {}
                }
                rcsClient?.triggerShutter()
            }
            WatchAgentProtocol.CMD_WATCH_RECORD -> {
                BridgeLog.i(TAG, "WatchRecord (cmd=6) -> toggling Xiaomi Camera video recording")
                rcsClient?.triggerShutter()
            }
            WatchAgentProtocol.CMD_WATCH_ZOOM -> {
                val zoomCmd = WatchAgentProtocol.decodeSingleIntField(payload, 1)
                BridgeLog.i(TAG, "WatchZoom cmd=$zoomCmd")
                rcsClient?.adjustZoom(zoomCmd > 0)
            }
            WatchAgentProtocol.CMD_WATCH_COUNTDOWN -> {
                val seconds = WatchAgentProtocol.decodeSingleIntField(payload, 1)
                BridgeLog.i(TAG, "WatchCountDown seconds=$seconds")
                rcsClient?.setTimerDuration(seconds)
            }
            WatchAgentProtocol.CMD_WATCH_RESTORE_PREVIEW -> {
                BridgeLog.i(TAG, "WatchRestorePreview (active=${encoder != null})")
                val lastCfg = lastConnectConfig
                if (encoder == null && lastCfg != null) {
                    startPreviewBridge(lastCfg)
                } else {
                    sendCameraReady(true)
                }
            }
            21 -> {
                // Watch streamDisconnect command (rp.F)
                BridgeLog.i(TAG, "WatchStreamDisconnect (cmd=21), stopping session & closing phone camera")
                stop(closePhoneCamera = true)
            }
        }
    }

    @Synchronized
    private fun startPreviewBridge(cfg: WatchAgentProtocol.WatchConnectPreview) {
        stop(closePhoneCamera = false)
        lastConnectConfig = cfg
        currentWatchMode = "common"
        isRecording = false
        val gen = sessionGen.incrementAndGet()

        val alignedW = ((cfg.previewWidth / 16) * 16).coerceAtLeast(160)
        val alignedH = ((cfg.previewHeight / 16) * 16).coerceAtLeast(160)
        currentCodecW = alignedW
        currentCodecH = alignedH
        sendCameraModeToWatch(currentWatchMode)

        try {
            val pipe = ParcelFileDescriptor.createPipe()
            pipeIn = ParcelFileDescriptor.AutoCloseInputStream(pipe[0])
            pipeOut = ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])
            openOafStream(pipeIn!!)
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "Failed to create OAF stream pipe: ${t.message}", t)
        }

        val useExtended = cfg.deviceType >= 2 || cfg.supportPreviewExitOptimize
        val enc = WatchH264Encoder(
            width = alignedW,
            height = alignedH,
            bitRate = cfg.bitRate,
            fps = cfg.frameRate,
            iFrameInterval = cfg.frameInterval,
            useExtendedHeader = useExtended,
            streamOutputProvider = { pipeOut },
            zoomProvider = { currentZoom },
            onStreamBroken = {
                if (sessionGen.get() == gen) {
                    BridgeLog.i(TAG, "Encoder stream broken/stalled (gen=$gen), closing phone camera & session")
                    stop(closePhoneCamera = true)
                }
            }
        )
        val inputSurface = enc.start()
        if (inputSurface == null) {
            BridgeLog.e(TAG, "H264 encoder surface is null, aborting preview bridge")
            stop()
            return
        }
        encoder = enc

        val client = XiaomiCameraRcsClient(context, object : XiaomiCameraRcsClient.Listener {
            override fun onCameraReady() = sendCameraReady(true)
            override fun onCameraDisconnected() = sendCameraReady(false)
            override fun onZoomRatioChanged(zoomRatio: Float) { currentZoom = zoomRatio }
            override fun onCameraFacingChanged(facing: Int) = Unit
            override fun onCapturingModeChanged(mode: Int) {
                val watchMode = if (isXiaomiVideoMode(mode)) "commonVideo" else "common"
                if (watchMode != currentWatchMode) {
                    if (isRecording && watchMode != "commonVideo") {
                        stopRecordTimer()
                        isRecording = false
                    }
                    currentWatchMode = watchMode
                    BridgeLog.i(TAG, "Syncing Xiaomi mode=$mode -> watchMode=$watchMode")
                    sendCameraModeToWatch(watchMode)
                }
            }
            override fun onRecordingStateChanged(state: Int) {
                // Xiaomi recordingState: 0=stopped/idle, 1=recording, 2=paused, 3=resumed
                // Watch PreviewActivity.b0: 1=start, 2=pause, 3=resume, 6=stop (shows red button + "video saved" toast!), 7=syncTime
                // IMPORTANT: Never send videoState=6 when not actively recording (e.g. initial idle state=0 in photo mode),
                // otherwise PreviewActivity.g0() turns the photo shutter into a red dot and pops "video saved".
                BridgeLog.i(TAG, "onRecordingStateChanged(state=$state, isRecording=$isRecording, watchMode=$currentWatchMode)")
                when (state) {
                    1 -> {
                        if (currentWatchMode != "commonVideo") {
                            currentWatchMode = "commonVideo"
                            sendCameraModeToWatch("commonVideo")
                        }
                        if (!isRecording) {
                            isRecording = true
                            recordStartMs = android.os.SystemClock.elapsedRealtime()
                            sendCameraRecord(1, 0L)
                            startRecordTimer(gen)
                        }
                    }
                    2 -> {
                        if (isRecording) {
                            stopRecordTimer()
                            sendCameraRecord(2, android.os.SystemClock.elapsedRealtime() - recordStartMs)
                        }
                    }
                    3 -> {
                        if (isRecording) {
                            sendCameraRecord(3, android.os.SystemClock.elapsedRealtime() - recordStartMs)
                            startRecordTimer(gen)
                        }
                    }
                    0 -> {
                        if (isRecording) {
                            isRecording = false
                            stopRecordTimer()
                            sendCameraRecord(6, 0L)
                        }
                    }
                }
            }
        })
        rcsClient = client
        client.connectAndStartStreaming(inputSurface, alignedW, alignedH, cfg.frameRate)
        sendCameraReady(true)
    }

    private fun sendCameraRecord(videoState: Int, recordTimeMs: Long) {
        val body = WatchAgentProtocol.encodeCameraRecord(videoState, recordTimeMs)
        sendControlBytes(
            WatchAgentProtocol.CHANNEL_CONTROL,
            WatchAgentProtocol.wrapControlPacket(WatchAgentProtocol.CMD_CAMERA_RECORD, body)
        )
    }

    private fun startRecordTimer(gen: Int) {
        stopRecordTimer()
        val t = Thread({
            while (isRecording && sessionGen.get() == gen) {
                try {
                    Thread.sleep(1000L)
                } catch (_: InterruptedException) {
                    break
                }
                if (!isRecording || sessionGen.get() != gen) break
                val elapsed = (android.os.SystemClock.elapsedRealtime() - recordStartMs).coerceAtLeast(1000L)
                sendCameraRecord(7, elapsed)
            }
        }, "MiOppoRecordTimer")
        t.isDaemon = true
        t.start()
        recordTimerThread = t
    }

    private fun stopRecordTimer() {
        val t = recordTimerThread
        recordTimerThread = null
        if (t != null && Thread.currentThread() !== t) {
            try { t.interrupt() } catch (_: Throwable) {}
        }
    }

    private fun isXiaomiVideoMode(mode: Int): Boolean {
        return mode in setOf(162, 169, 172, 180, 183, 204, 209, 210, 214, 227)
    }

    private fun sendCameraModeToWatch(watchMode: String) {
        val modeName = if (watchMode == "commonVideo") "录像" else "拍照"
        val connectResp = WatchAgentProtocol.encodeCameraConnectPreview(
            currentMode = watchMode,
            currentModeName = modeName,
            codecWidth = currentCodecW,
            codecHeight = currentCodecH,
            orientation = 0,
            defaultZoomValue = currentZoom,
            supportFullScreen = true
        )
        sendControlBytes(
            WatchAgentProtocol.CHANNEL_CONTROL,
            WatchAgentProtocol.wrapControlPacket(WatchAgentProtocol.CMD_CAMERA_CONNECT_PREVIEW, connectResp)
        )
    }

    private fun sendCameraReady(ready: Boolean) {
        val body = WatchAgentProtocol.encodeCameraConfigState(ready)
        sendControlBytes(
            WatchAgentProtocol.CHANNEL_CONTROL,
            WatchAgentProtocol.wrapControlPacket(WatchAgentProtocol.CMD_CAMERA_CONFIG_STATE, body)
        )
    }

    @Synchronized
    fun stop(closePhoneCamera: Boolean = false) {
        isRecording = false
        stopRecordTimer()
        val hadRcs = rcsClient != null
        rcsClient?.stopAndDisconnect()
        rcsClient = null
        encoder?.stop()
        encoder = null
        try { pipeOut?.close() } catch (_: Throwable) {}
        try { pipeIn?.close() } catch (_: Throwable) {}
        pipeOut = null
        pipeIn = null
        if (closePhoneCamera && hadRcs) {
            try {
                val closeIntent = Intent(XiaomiCameraHook.ACTION_CLOSE_CAMERA).apply {
                    setPackage(XiaomiCameraRcsClient.PACKAGE_MI_CAMERA)
                }
                context.sendBroadcast(closeIntent)
                BridgeLog.i(TAG, "Sent ACTION_CLOSE_CAMERA to close Xiaomi Camera")
            } catch (t: Throwable) {
                BridgeLog.e(TAG, "Failed to send ACTION_CLOSE_CAMERA: ${t.message}")
            }
        }
        BridgeLog.i(TAG, "Session stopped (closePhoneCamera=$closePhoneCamera)")
    }

    fun invokeOafStreamTransfer(
        baseJobAgent: Any,
        peerAgent: Any,
        inputStream: ParcelFileDescriptor.AutoCloseInputStream
    ) {
        try {
            val initClass = hostClassLoader.loadClass("com.heytap.accessory.stream.StreamInitializer")
            initClass.getMethod("initialize", Context::class.java).invoke(null, context.applicationContext)

            val activeGen = sessionGen.get()
            val listenerClass = hostClassLoader.loadClass("com.heytap.accessory.stream.StreamTransfer\$EventListener")
            val listenerProxy = Proxy.newProxyInstance(hostClassLoader, arrayOf(listenerClass)) { _, method, args ->
                BridgeLog.i(TAG, "StreamTransfer.${method.name}(${args?.joinToString()})")
                if ((method.name == "onTransferCompleted" || method.name == "onCancelAllCompleted") &&
                    sessionGen.get() == activeGen
                ) {
                    BridgeLog.i(TAG, "OAF stream ended (gen=$activeGen), tearing down RCS & closing phone camera")
                    stop(closePhoneCamera = true)
                }
                null
            }

            val baseJobAgentClass = hostClassLoader.loadClass("com.heytap.accessory.BaseJobAgent")
            val stClass = hostClassLoader.loadClass("com.heytap.accessory.stream.StreamTransfer")
            val st = stClass.getConstructor(baseJobAgentClass, listenerClass)
                .newInstance(baseJobAgent, listenerProxy)

            val peerAgentClass = hostClassLoader.loadClass("com.heytap.accessory.bean.PeerAgent")
            val sendMethod = stClass.getMethod(
                "send",
                peerAgentClass,
                InputStream::class.java,
                Int::class.javaPrimitiveType
            )
            val transId = sendMethod.invoke(st, peerAgent, inputStream, WatchAgentProtocol.STREAM_CHUNK_SIZE)
            BridgeLog.i(TAG, "StreamTransfer.send started transId=$transId")
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "invokeOafStreamTransfer failed: ${t.message}", t)
        }
    }
}
