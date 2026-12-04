package com.mioppo.watchcam.bridge

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.Surface
import com.mioppo.watchcam.BridgeLog
import com.xiaomi.camera.rcs.IRemoteControl
import com.xiaomi.camera.rcs.IRemoteControlClient

/**
 * Binds to Xiaomi Camera's RemoteControlService (com.xiaomi.camera.REMOTE_CONTROL_SERVICE_BIND)
 * using target_ability_level = 3 (Direct Surface mode) so Xiaomi Camera's StreamingSurfaceRenderThread
 * renders live preview frames directly into our MediaCodec input Surface.
 */
class XiaomiCameraRcsClient(
    private val context: Context,
    private val listener: Listener
) {
    interface Listener {
        fun onCameraReady()
        fun onCameraDisconnected()
        fun onZoomRatioChanged(zoomRatio: Float)
        fun onCameraFacingChanged(facing: Int)
        fun onCapturingModeChanged(mode: Int)
        fun onRecordingStateChanged(state: Int)
    }

    companion object {
        private const val TAG = "MiOppoBridge-RCS"
        const val ACTION_BIND = "com.xiaomi.camera.REMOTE_CONTROL_SERVICE_BIND"
        const val PACKAGE_MI_CAMERA = "com.android.camera"
        const val ABILITY_LEVEL_DIRECT_SURFACE = 3

        const val KEY_TARGET_ABILITY_LEVEL = "target_ability_level"
        const val KEY_START_CAMERA_ACTIVITY = "start_camera_activity"
        const val KEY_CAMERA_FACING = "camera_facing"
        const val KEY_LAUNCH_SOURCE = "camera_launch_source"

        const val KEY_CODEC_SURFACE = "codec_surface"
        const val KEY_VIDEO_RES_X = "video_res_x"
        const val KEY_VIDEO_RES_Y = "video_res_y"
        const val KEY_VIDEO_FPS = "video_frame_rate"

        const val REQ_ZOOM_IN = "com.xiaomi.camera.rcs.zoomIn"
        const val REQ_ZOOM_OUT = "com.xiaomi.camera.rcs.zoomOut"
        const val REQ_SET_TIMER = "com.xiaomi.camera.rcs.setTimerDuration"

        const val CB_ZOOM_CHANGED = "com.xiaomi.wearable.onZoomRatioChanged"
        const val CB_FACING_CHANGED = "com.xiaomi.wearable.onCameraFacingChanged"
        const val CB_MODE_CHANGED = "com.xiaomi.wearable.onCapturingModeChanged"
        const val CB_RECORDING_CHANGED = "com.xiaomi.wearable.onRecordingStateChanged"
        const val CB_GROUP_OWNER_DIED = "com.xiaomi.wearable.onGroupOwnerDied"
    }

    @Volatile
    private var service: IRemoteControl? = null

    @Volatile
    private var bound = false

    @Volatile
    private var streaming = false

    private var pendingSurface: Surface? = null
    private var pendingWidth: Int = 360
    private var pendingHeight: Int = 360
    private var pendingFps: Int = 20

    private val clientStub = object : IRemoteControlClient.Stub() {
        override fun onStreamingServerStateChanged(state: Int, extras: Bundle?) {
            BridgeLog.i(TAG, "onStreamingServerStateChanged state=$state")
            when (state) {
                2 -> {
                    listener.onCameraReady()
                    // Camera activity is now ready/resumed: always (re)send startStreaming with codec_surface
                    maybeStartStreaming(force = true)
                }
                3, 0 -> {
                    streaming = false
                }
            }
        }

        override fun onStreamingSessionStateChanged(state: Int, extras: Bundle?) {
            BridgeLog.i(TAG, "onStreamingSessionStateChanged state=$state")
        }

        override fun customCallback(extensionName: String?, payload: Bundle?) {
            if (extensionName == null || payload == null) return
            when (extensionName) {
                CB_ZOOM_CHANGED -> listener.onZoomRatioChanged(payload.getFloat("zoom_ratio", 1.0f))
                CB_FACING_CHANGED -> listener.onCameraFacingChanged(payload.getInt("camera_facing", 0))
                CB_MODE_CHANGED -> {
                    val mode = payload.getInt("capturing_mode", payload.getInt("curr_mode", 163))
                    BridgeLog.i(TAG, "onCapturingModeChanged mode=$mode")
                    listener.onCapturingModeChanged(mode)
                }
                CB_RECORDING_CHANGED -> {
                    val state = payload.getInt("com.xiaomi.camera.rcs.recordingState", 0)
                    BridgeLog.i(TAG, "onRecordingStateChanged state=$state")
                    listener.onRecordingStateChanged(state)
                }
                CB_GROUP_OWNER_DIED -> listener.onCameraDisconnected()
            }
        }

        override fun getCustomOptions(): Bundle {
            return Bundle().apply {
                putInt(KEY_TARGET_ABILITY_LEVEL, ABILITY_LEVEL_DIRECT_SURFACE)
                putBoolean(KEY_START_CAMERA_ACTIVITY, true)
                putInt(KEY_CAMERA_FACING, -1)
                putString(KEY_LAUNCH_SOURCE, "miwatch")
            }
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            BridgeLog.i(TAG, "Connected to Xiaomi RemoteControlService")
            val rcs = IRemoteControl.Stub.asInterface(binder)
            service = rcs
            try {
                val ret = rcs.register(clientStub)
                BridgeLog.i(TAG, "register() returned $ret")
                maybeStartStreaming()
            } catch (t: Throwable) {
                BridgeLog.e(TAG, "register() failed: ${t.message}", t)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            BridgeLog.i(TAG, "Disconnected from Xiaomi RemoteControlService")
            service = null
            streaming = false
            listener.onCameraDisconnected()
        }
    }

    fun connectAndStartStreaming(surface: Surface, width: Int, height: Int, fps: Int) {
        pendingSurface = surface
        pendingWidth = width
        pendingHeight = height
        pendingFps = fps

        if (service != null) {
            maybeStartStreaming()
            return
        }
        val intent = Intent(ACTION_BIND).apply {
            setPackage(PACKAGE_MI_CAMERA)
        }
        try {
            bound = context.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
            BridgeLog.i(TAG, "bindService($ACTION_BIND) = $bound")
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "bindService error: ${t.message}", t)
        }
    }

    @Synchronized
    private fun maybeStartStreaming(force: Boolean = false) {
        val rcs = service ?: return
        val surface = pendingSurface ?: return
        if (!surface.isValid || (!force && streaming)) return

        val extras = Bundle().apply {
            putParcelable(KEY_CODEC_SURFACE, surface)
            putInt(KEY_VIDEO_RES_X, pendingWidth)
            putInt(KEY_VIDEO_RES_Y, pendingHeight)
            putInt(KEY_VIDEO_FPS, pendingFps)
        }
        try {
            rcs.startStreaming(clientStub, extras)
            streaming = true
            BridgeLog.i(TAG, "startStreaming sent (${pendingWidth}x${pendingHeight}@${pendingFps}fps, force=$force)")
            // Clear Xiaomi Camera's default 3s RCS timer so immediate capture works out of the box
            setTimerDuration(0)
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "startStreaming failed: ${t.message}")
        }
    }

    fun triggerShutter() {
        val rcs = service ?: return
        try {
            val now = SystemClock.uptimeMillis()
            // Use KEYCODE_CAMERA (27) with SOURCE_KEYBOARD instead of KEYCODE_VOLUME_DOWN,
            // because MiuiCamera's volume key setting can override timer behavior (e.g. fixed 3s countdown).
            val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_CAMERA, 0, 0, -1, 0, 0, InputDevice.SOURCE_KEYBOARD)
            val up = KeyEvent(now, now + 40, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_CAMERA, 0, 0, -1, 0, 0, InputDevice.SOURCE_KEYBOARD)
            rcs.injectKeyEvent(clientStub, down)
            rcs.injectKeyEvent(clientStub, up)
            BridgeLog.i(TAG, "triggerShutter() injected KEYCODE_CAMERA")
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "triggerShutter failed: ${t.message}")
        }
    }

    fun adjustZoom(zoomIn: Boolean) {
        val rcs = service ?: return
        try {
            rcs.customClientRequest(clientStub, if (zoomIn) REQ_ZOOM_IN else REQ_ZOOM_OUT, Bundle())
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "adjustZoom failed: ${t.message}")
        }
    }

    @Volatile
    private var lastTimerMs: Int = -1

    fun setTimerDuration(rawDuration: Int): Boolean {
        val rcs = service ?: return false
        // WatchCaptureMessage.countDown is an enum in OPPO Watch CameraAssistant:
        //   0 -> off (0ms, immediate)
        //   1 -> 3s  (3000ms)
        //   2 -> 10s (10000ms)
        // Also support raw seconds (3/5/10) or milliseconds (3000/5000/10000).
        val durMs = when (rawDuration) {
            0 -> 0
            1, 3, 3000 -> 3000
            2, 10, 10000 -> 10000
            5, 5000 -> 5000
            else -> if (rawDuration <= 0) 0 else if (rawDuration >= 8 || rawDuration >= 8000) 10000 else 3000
        }
        val changed = (durMs != lastTimerMs)
        try {
            // CameraAgentProvider.call reads Bundle.getInt("timer_duration", -1) in MILLISECONDS: 0 / 3000 / 5000 / 10000
            val b = Bundle().apply { putInt("timer_duration", durMs) }
            val res = rcs.customClientRequest(clientStub, REQ_SET_TIMER, b)
            val resStr = res?.keySet()?.joinToString { k -> "$k=${res.get(k)}" } ?: "null"
            lastTimerMs = durMs
            BridgeLog.i(TAG, "setTimerDuration(raw=$rawDuration -> ${durMs}ms, changed=$changed, res={$resStr})")
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "setTimerDuration failed: ${t.message}")
        }
        return changed
    }

    fun stopAndDisconnect() {
        val rcs = service
        if (rcs != null) {
            try {
                if (streaming) {
                    rcs.stopStreaming(clientStub, Bundle())
                }
                rcs.unregister(clientStub)
            } catch (t: Throwable) {
                BridgeLog.e(TAG, "stop/unregister error: ${t.message}")
            }
        }
        streaming = false
        pendingSurface = null
        service = null
        if (bound) {
            try {
                context.unbindService(serviceConnection)
            } catch (_: Throwable) {
            }
            bound = false
        }
    }
}
