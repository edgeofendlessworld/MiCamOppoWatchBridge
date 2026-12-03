package com.mioppo.watchcam.hooks

import android.content.Intent
import com.mioppo.watchcam.BridgeLog
import io.github.libxposed.api.XposedModule

/**
 * Hooks Xiaomi Camera (com.android.camera) using libxposed API 102 so OPPO Health (com.heytap.health)
 * and our module are authorized to register with RemoteControlService and use Direct Surface streaming.
 */
object XiaomiCameraHook {

    private const val TAG = "MiOppoBridge-MiCam"
    private const val PROP_RCS_AUTH_DEFAULT = "camera.rcs.isAuthorised.default"

    fun init(module: XposedModule, cl: ClassLoader, processName: String) {
        BridgeLog.i(TAG, "Hooking com.android.camera (process=$processName)")

        // 1. Force SystemProperties.getBoolean("camera.rcs.isAuthorised.default", ...) -> true
        try {
            val sysProps = cl.loadClass("android.os.SystemProperties")
            val getBool = sysProps.getDeclaredMethod("getBoolean", String::class.java, Boolean::class.javaPrimitiveType)
            module.hook(getBool).intercept { chain ->
                if (PROP_RCS_AUTH_DEFAULT == chain.args[0]) {
                    true
                } else {
                    chain.proceed()
                }
            }
            BridgeLog.i(TAG, "Hooked SystemProperties.getBoolean($PROP_RCS_AUTH_DEFAULT)")
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "Failed to hook SystemProperties: ${t.message}", t)
        }

        // 2. Also hook Xiaomi's wrapper ac.f.c(String, boolean) if present (MiuiCamera 6.4)
        try {
            val propWrapper = cl.loadClass("ac.f")
            val methodC = propWrapper.getDeclaredMethod("c", String::class.java, Boolean::class.javaPrimitiveType)
            module.hook(methodC).intercept { chain ->
                if (PROP_RCS_AUTH_DEFAULT == chain.args[0]) {
                    true
                } else {
                    chain.proceed()
                }
            }
            BridgeLog.i(TAG, "Hooked ac.f.c($PROP_RCS_AUTH_DEFAULT)")
        } catch (_: ClassNotFoundException) {
            // Different MiuiCamera version
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "ac.f hook skipped: ${t.message}")
        }

        // 3. Log RemoteControlService.onBind
        try {
            val rcsClass = cl.loadClass("com.xiaomi.camera.rcs.service.RemoteControlService")
            val onBind = rcsClass.getDeclaredMethod("onBind", Intent::class.java)
            module.hook(onBind).intercept { chain ->
                BridgeLog.i(TAG, "RemoteControlService.onBind(${chain.args[0]})")
                chain.proceed()
            }
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "RemoteControlService hook failed: ${t.message}")
        }
    }
}
