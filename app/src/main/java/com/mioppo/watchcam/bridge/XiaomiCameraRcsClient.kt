package com.mioppo.watchcam.bridge

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.view.KeyEvent
import android.view.Surface
import com.xiaomi.camera.rcs.IRemoteControl
import com.xiaomi.camera.rcs.IRemoteControlClient
import de.robv.android.xposed.XposedBridge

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
            XposedBridge.log("$TAG: onStreamingServerStateChanged state=$state")
            if (state == 2) {
                listener.onCameraReady()
                maybeStartStreaming()
            }
        }

        override fun onStreamingSessionStateChanged(state: Int, extras: Bundle?) {
            XposedBridge.log("$TAG: onStreamingSessionStateChanged state=$state")
        }

        override fun customCallback(extensionName: String?, payload: Bundle?) {
            if (extensionName == null || payload == null) return
            when (extensionName) {
                CB_ZOOM_CHANGED -> {
                    val zoom = payload.getFloat("zoom_ratio", 1.0f)
                    listener.onZoomRatioChanged(zoom)
                }
                CB_FACING_CHANGED -> {
                    val facing = payload.getInt("camera_facing", 0)
                    listener.onCameraFacingChanged(facing)
                }
                CB_RECORDING_CHANGED -> {
                    val recState = payload.getInt("com.xiaomi.camera.rcs.recordingState", 0)
                    listener.onRecordingStateChanged(recState)
                }
                CB_GROUP_OWNER_DIED -> {
                    listener.onCameraDisconnected()
                }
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
            XposedBridge.log("$TAG: Connected to Xiaomi RemoteControlService")
            val rcs = IRemoteControl.Stub.asInterface(binder)
            service = rcs
            try {
                val ret = rcs.register(clientStub)
                XposedBridge.log("$TAG: register() returned $ret")
                maybeStartStreaming()
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: register() failed: ${t.message}")
                XposedBridge.log(t)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            XposedBridge.log("$TAG: Disconnected from Xiaomi RemoteControlService")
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
            XposedBridge.log("$TAG: bindService($ACTION_BIND) = $bound")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: bindService error: ${t.message}")
            XposedBridge.log(t)
        }
    }

    @Synchronized
    private fun maybeStartStreaming() {
        val rcs = service ?: return
        val surface = pendingSurface ?: return
        if (!surface.isValid || streaming) return

        val extras = Bundle().apply {
            putParcelable(KEY_CODEC_SURFACE, surface)
            putInt(KEY_VIDEO_RES_X, pendingWidth)
            putInt(KEY_VIDEO_RES_Y, pendingHeight)
            putInt(KEY_VIDEO_FPS, pendingFps)
        }
        try {
            rcs.startStreaming(clientStub, extras)
            streaming = true
            XposedBridge.log("$TAG: startStreaming sent (${pendingWidth}x${pendingHeight}@${pendingFps}fps)")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: startStreaming failed: ${t.message}")
        }
    }

    fun triggerShutter() {
        val rcs = service ?: return
        try {
            val now = SystemClock.uptimeMillis()
            rcs.injectKeyEvent(clientStub, KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN, 0))
            rcs.injectKeyEvent(clientStub, KeyEvent(now, now + 40, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_DOWN, 0))
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: triggerShutter failed: ${t.message}")
        }
    }

    fun adjustZoom(zoomIn: Boolean) {
        val rcs = service ?: return
        try {
            rcs.customClientRequest(clientStub, if (zoomIn) REQ_ZOOM_IN else REQ_ZOOM_OUT, Bundle())
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: adjustZoom failed: ${t.message}")
        }
    }

    fun setTimerDuration(seconds: Int) {
        val rcs = service ?: return
        try {
            val b = Bundle().apply { putInt("timer_duration", seconds) }
            rcs.customClientRequest(clientStub, REQ_SET_TIMER, b)
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: setTimerDuration failed: ${t.message}")
        }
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
                XposedBridge.log("$TAG: stop/unregister error: ${t.message}")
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
